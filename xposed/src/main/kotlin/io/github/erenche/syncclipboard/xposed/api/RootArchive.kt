package io.github.erenche.syncclipboard.xposed.api

import android.os.Bundle
import io.github.erenche.syncclipboard.common.model.*
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.xposed.history.HistoryService
import kotlinx.serialization.json.*
import java.io.File

internal class RootArchive(private val transport: RootNetworkTransport, private val key: String) {
    private val codec = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun command(action: String, id: String? = null, extra: JsonObjectBuilder.() -> Unit = {}): JsonElement =
        transport.local(key, buildJsonObject {
            put("action", action)
            id?.let { put("id", it) }
            extra()
        })

    suspend fun imported() = command("probe").jsonObject["imported"]?.jsonPrimitive?.boolean == true

    suspend fun migrate(old: HistoryService, historyRoot: File) {
        if (imported()) return
        var offset = 0
        while (true) {
            val batch = old.migrationBatch(offset)
            if (batch.isEmpty()) break
            for (v in batch) {
                if (!v.hasData || v.isDeleted) continue
                val file = v.fileUri?.let { File(it).canonicalFile } ?: continue
                if (file.isFile && file.startsWith(historyRoot.canonicalFile)) {
                    transport.importFile(key, v.profileHash, file)
                }
            }
            val records = batch.map { codec.encodeToJsonElement(HistoryItem.serializer(), it.copy(fileUri = null)) }
            if (records.sumOf { it.toString().length } > 180_000) {
                records.forEach { command("import") { put("items", JsonArray(listOf(it))) } }
            } else command("import") { put("items", JsonArray(records)) }
            offset += batch.size
        }
        command("commit")
    }

    suspend fun page(args: Bundle): Bundle {
        val result = command("page") {
            put("offset", args.getInt("offset", 0))
            put("limit", args.getInt("limit", 50))
            put("search", args.getString("searchText").orEmpty())
            put("filter", args.getString("typeFilter").orEmpty())
        }.jsonObject
        return Bundle().apply {
            putString("items", result.getValue("items").toString())
            putInt("totalCount", result.getValue("totalCount").jsonPrimitive.int)
        }
    }

    suspend fun get(id: String) = codec.decodeFromJsonElement(HistoryItem.serializer(), command("get", id))

    suspend fun record(content: ClipboardContent, published: Boolean, due: Long = 0) {
        val file = content.fileUri?.let(::File)?.takeIf { it.isFile }
        val hash = content.profileHash ?: if (file != null && content.fileName != null)
            HashUtils.computeFileHash(checkNotNull(content.fileName), file) else HashUtils.sha256(content.text)
        if (file != null) transport.importFile(key, hash, file)
        transport.local(key, buildJsonObject {
            put("action", if (published) "published" else "capture")
            put("due", due)
        }, ProfileDto(content.type, hash, content.text, content.hasData, content.fileName, content.fileSize))
    }
}
