package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto
import io.github.erenche.syncclipboard.common.model.HistoryStatisticsDto
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.util.HashUtils
import java.util.concurrent.atomic.AtomicBoolean

internal class RootTextClipboardClient(
    private val server: ServerConfig,
    private val transport: RootNetworkTransport
) : SyncClipboardApi {
    private val closed = AtomicBoolean()

    override suspend fun getClipboard(): ProfileDto? = exchange("get")?.let { profile ->
        if (profile.hash.isNullOrBlank()) profile.copy(hash = HashUtils.sha256(profile.text)) else profile
    }

    override suspend fun putClipboard(profile: ProfileDto) {
        if (profile.type != ClipboardContentType.Text || profile.hasData) unsupported()
        exchange("put", profile)
    }

    override suspend fun putContent(content: ClipboardContent, onProgress: ((Long, Long) -> Unit)?) =
        putClipboard(ProfileDto(content.type, HashUtils.computeContentHash(content), content.text, content.hasData))

    override suspend fun testConnection() {
        exchange("test")
    }

    override fun close() {
        closed.set(true)
    }

    private suspend fun exchange(operation: String, profile: ProfileDto? = null): ProfileDto? {
        if (server.type != ServerType.syncclipboard && server.type != ServerType.webdav) {
            throw RootNetworkException("Root networking supports SyncClipboard Server and WebDAV")
        }
        return transport.exchange(operation, server, profile) { !closed.get() }
    }

    override suspend fun downloadFile(fileName: String, destinationPath: String, onProgress: ((Float) -> Unit)?): String =
        unsupported()

    override suspend fun putFile(fileName: String, filePath: String, onProgress: ((Long, Long) -> Unit)?): Unit =
        unsupported()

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

    private fun unsupported(): Nothing = throw RootNetworkException("Root networking supports text clipboard only")

    companion object {
        fun supports(content: ClipboardContent): Boolean = content.type == ClipboardContentType.Text && !content.hasData
    }
}
