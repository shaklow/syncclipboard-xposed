package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto
import io.github.erenche.syncclipboard.common.model.HistoryStatisticsDto
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.util.HashUtils
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal class RootClipboardClient(
    private val server: ServerConfig,
    private val transport: RootNetworkTransport
) : SyncClipboardApi {
    private val closed = AtomicBoolean()

    override suspend fun getClipboard(): ProfileDto? = exchange("get")?.let { profile ->
        if (!profile.hasData && profile.hash.isNullOrBlank()) profile.copy(hash = HashUtils.sha256(profile.text)) else profile
    }

    override suspend fun putClipboard(profile: ProfileDto) {
        exchange("put", profile)
    }

    override suspend fun putContent(content: ClipboardContent, onProgress: ((Long, Long) -> Unit)?) {
        if (content.type == ClipboardContentType.Text && !content.hasData) {
            putClipboard(ProfileDto(content.type, HashUtils.sha256(content.text), content.text, false))
            return
        }
        if (content.type != ClipboardContentType.Image && content.type != ClipboardContentType.File) {
            throw RootNetworkException("Unsupported clipboard type")
        }
        val name = content.fileName ?: throw RootNetworkException("Missing clipboard filename")
        val file = readableFile(content.fileUri)
        val dataHash = HashUtils.sha256(file.inputStream()).uppercase()
        val profile = ProfileDto(
            content.type, HashUtils.sha256("$name|$dataHash"), content.text, true, name, file.length(), dataHash
        )
        transport.upload(server, name, file, profile, onProgress, ::isOpen)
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

    suspend fun downloadClipboardFile(profile: ProfileDto, destinationPath: String, maxSize: Long): String =
        transport.download(server, checkNotNull(profile.dataName), destinationPath, maxSize, profile.transferDataHash, null, ::isOpen)

    override suspend fun putFile(fileName: String, filePath: String, onProgress: ((Long, Long) -> Unit)?) {
        transport.upload(server, fileName, readableFile(filePath), null, onProgress, ::isOpen)
    }

    private fun readableFile(path: String?): File =
        path?.let(::File)?.takeIf { it.isFile && it.canRead() }
            ?: throw RootNetworkException("Clipboard file is unavailable")

    override suspend fun queryHistoryRecords(page: Int, modifiedAfter: String?, types: Int): List<HistoryRecordDto> =
        unsupported()

    override suspend fun uploadHistoryRecord(record: HistoryRecordDto, filePath: String?): HistoryRecordDto? =
        unsupported()

    override suspend fun updateHistoryRecord(
        type: ClipboardContentType, hash: String, update: HistoryRecordUpdateDto
    ): HistoryRecordDto? = unsupported()

    override suspend fun getHistoryRecord(profileId: String): HistoryRecordDto? = unsupported()

    override suspend fun getHistoryStatistics(): HistoryStatisticsDto? = unsupported()

    override suspend fun downloadHistoryData(hash: String, destinationPath: String): String? = unsupported()

    override suspend fun getServerTime(): Long? = unsupported()

    private fun unsupported(): Nothing = throw RootNetworkException("Remote history is unavailable through the Root module")
}
