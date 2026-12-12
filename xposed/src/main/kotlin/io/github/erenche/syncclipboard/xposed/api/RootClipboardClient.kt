package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto
import io.github.erenche.syncclipboard.common.model.HistoryStatisticsDto
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.storageKey
import io.github.erenche.syncclipboard.common.util.ClipboardGroup
import io.github.erenche.syncclipboard.common.util.HashUtils
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean

internal class RootClipboardClient(
    private val server: ServerConfig,
    private val transport: RootNetworkTransport,
    private val stagingDirectory: File,
    private val appClient: Boolean = false
) : SyncClipboardApi {
    private val closed = AtomicBoolean()
    @Volatile private var native = appClient
    val archive = RootArchive(transport, server.storageKey())
    fun archiveFor(key: String) = RootArchive(transport, key)

    override suspend fun getClipboard(): ProfileDto? = exchange("get")?.let { profile ->
        if (!profile.hasData && profile.hash.isNullOrBlank()) profile.copy(hash = HashUtils.sha256(profile.text)) else profile
    }

    override suspend fun putClipboard(profile: ProfileDto) {
        exchange("put", profile)
    }

    override suspend fun putContent(content: ClipboardContent, onProgress: ((Long, Long) -> Unit)?) =
        sendContent(content, null, onProgress).also {
            if (appClient) runCatching { archive.record(content, true) }
        }

    suspend fun enqueueContent(content: ClipboardContent, key: String) = sendContent(content, key, null)

    suspend fun configure(key: String, settings: RootEngineSettings): RootEngineStatus =
        transport.configure(server, key, settings, ::isOpen).also { native = it.native }

    private suspend fun sendContent(content: ClipboardContent, engineKey: String?, progress: ((Long, Long) -> Unit)?) {
        if (content.type == ClipboardContentType.Text && !content.hasData) {
            val hash = HashUtils.sha256(content.text)
            if (content.text.length <= TEXT_PREVIEW_CHARS) {
                val profile = ProfileDto(content.type, hash, content.text, false, size = content.text.length.toLong())
                if (engineKey == null) putClipboard(profile) else transport.enqueue(server, engineKey, profile, ::isOpen)
                return
            }

            withLongTextAttachment(content.text, hash) { file, preview, name ->
                val profile = ProfileDto(content.type, hash, preview, true,
                    name, content.text.length.toLong(), hash.uppercase())
                sendFile(name, file, profile, engineKey, progress)
            }
            return
        }

        val name = content.fileName ?: throw RootNetworkException("Missing clipboard filename")
        val file = readableFile(content.fileUri)
        val dataHash = HashUtils.sha256(file.inputStream()).uppercase()
        val hash = when (content.type) {
            ClipboardContentType.Group, ClipboardContentType.Text ->
                content.profileHash ?: throw RootNetworkException("Missing clipboard profile hash")
            ClipboardContentType.Image, ClipboardContentType.File -> HashUtils.sha256("$name|$dataHash")
        }
        val profile = ProfileDto(content.type, hash, content.text, true, name, content.fileSize ?: file.length(), dataHash)
        sendFile(name, file, profile, engineKey, progress)
    }

    private suspend fun sendFile(
        name: String, file: File, profile: ProfileDto, engineKey: String?, progress: ((Long, Long) -> Unit)?
    ) {
        val operation = if (engineKey == null) "uploadFile" else "engineQueueFile"
        transport.upload(server, name, file, profile, progress, operation, engineKey, ::isOpen)
    }

    override suspend fun testConnection() {
        exchange("test")
    }

    override fun close() {
        closed.set(true)
    }

    private fun isOpen() = !closed.get()

    private suspend fun exchange(operation: String, profile: ProfileDto? = null): ProfileDto? =
        transport.exchange(operation, server, profile, ::isOpen)

    override suspend fun downloadFile(fileName: String, destinationPath: String, onProgress: ((Float) -> Unit)?): String =
        transport.download(server, fileName, destinationPath, null, null, onProgress, ::isOpen)

    suspend fun downloadClipboardFile(profile: ProfileDto, destinationPath: String, maxSize: Long): String {
        val digest = profile.transferDataHash ?: profile.hash?.takeIf { profile.type == ClipboardContentType.Text }
        val validate: (File) -> Unit = { file ->
            val hash = checkNotNull(profile.hash)
            when (profile.type) {
                ClipboardContentType.Group -> ClipboardGroup.verify(file, hash, maxSize)
                ClipboardContentType.Image, ClipboardContentType.File -> if (profile.transferDataHash == null) {
                    require(HashUtils.computeFileHash(checkNotNull(profile.dataName), file).equals(hash, true))
                } else Unit
                ClipboardContentType.Text -> Unit
            }
        }

        if (native) transport.readCache(server.storageKey(), checkNotNull(profile.hash),
            destinationPath, maxSize, digest, ::isOpen, validate)?.let { return it }
        return transport.download(server, checkNotNull(profile.dataName), destinationPath, maxSize,
            digest, null, ::isOpen, validate)
    }

    override suspend fun putFile(fileName: String, filePath: String, onProgress: ((Long, Long) -> Unit)?) {
        transport.upload(server, fileName, readableFile(filePath), null, onProgress, isOpen = ::isOpen)
    }

    private fun readableFile(path: String?): File =
        path?.let(::File)?.takeIf { it.isFile && it.canRead() }
            ?: throw RootNetworkException("Clipboard file is unavailable")

    override suspend fun queryHistoryRecords(page: Int, modifiedAfter: String?, types: Int): List<HistoryRecordDto> =
        transport.history(server, "historyQuery", page = page, modifiedAfter = modifiedAfter, types = types, isOpen = ::isOpen)
            ?.let { json.decodeFromJsonElement(ListSerializer(HistoryRecordDto.serializer()), it) }
            ?: throw RootNetworkException("Missing history query response")

    override suspend fun uploadHistoryRecord(record: HistoryRecordDto, filePath: String?): HistoryRecordDto? {
        val text = record.text
        if (record.type == ClipboardContentType.Text && record.hasData != true && text != null &&
            text.length > TEXT_PREVIEW_CHARS) {
            return withLongTextAttachment(text, record.hash) { file, preview, name ->
                sendHistoryRecord(record.copy(text = preview, size = text.length.toLong(), hasData = true), file, name)
            }
        }
        val file = if (record.hasData == true) readableFile(filePath) else null
        return sendHistoryRecord(record, file, file?.name?.removePrefix("${record.hash}_"))
    }

    private suspend fun sendHistoryRecord(record: HistoryRecordDto, file: File?, name: String?): HistoryRecordDto? {
        val result = transport.history(
            server, if (file == null) "historyPut" else "historyUploadFile",
            profileId = "${record.type.name}-${record.hash}",
            payload = json.encodeToJsonElement(HistoryRecordDto.serializer(), record),
            file = file, fileName = name, dataHash = file?.inputStream()?.let { HashUtils.sha256(it).uppercase() },
            isOpen = ::isOpen
        )
        return result?.let { json.decodeFromJsonElement(HistoryRecordDto.serializer(), it) }
    }

    private suspend fun <T> withLongTextAttachment(
        text: String, hash: String, transfer: suspend (File, String, String) -> T
    ): T {
        val end = if (text[TEXT_PREVIEW_CHARS - 1].isHighSurrogate()) TEXT_PREVIEW_CHARS - 1 else TEXT_PREVIEW_CHARS
        stagingDirectory.mkdirs()
        val file = File.createTempFile("clipboard-text-", ".part", stagingDirectory)
        try {
            file.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
            return transfer(file, text.substring(0, end), "${hash.uppercase()}.txt")
        } finally {
            file.delete()
        }
    }

    override suspend fun updateHistoryRecord(
        type: ClipboardContentType, hash: String, update: HistoryRecordUpdateDto
    ): HistoryRecordDto? = transport.history(
        server, "historyPatch", profileId = "${type.name}-$hash",
        payload = json.encodeToJsonElement(HistoryRecordUpdateDto.serializer(), update), isOpen = ::isOpen
    )?.let { json.decodeFromJsonElement(HistoryRecordDto.serializer(), it) }

    override suspend fun getHistoryRecord(profileId: String): HistoryRecordDto? =
        transport.history(server, "historyGet", profileId, isOpen = ::isOpen)
            ?.let { json.decodeFromJsonElement(HistoryRecordDto.serializer(), it) }

    override suspend fun getHistoryStatistics(): HistoryStatisticsDto? =
        transport.history(server, "historyStatistics", isOpen = ::isOpen)
            ?.let { json.decodeFromJsonElement(HistoryStatisticsDto.serializer(), it) }

    override suspend fun downloadHistoryData(hash: String, destinationPath: String): String? {
        if (native) transport.readCache(server.storageKey(), hash.substringAfter('-'), destinationPath,
            null, null, ::isOpen)?.let { return it }
        return transport.downloadHistory(server, hash, destinationPath, ::isOpen)
    }

    override suspend fun getServerTime(): Long? =
        transport.history(server, "historyTime", isOpen = ::isOpen)?.jsonPrimitive?.contentOrNull
            ?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() }

    private companion object {
        const val TEXT_PREVIEW_CHARS = 10240
        val json = Json { ignoreUnknownKeys = true }
    }
}
