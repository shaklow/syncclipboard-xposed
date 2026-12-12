package io.github.erenche.syncclipboard.xposed.sync

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.util.ClipboardGroup
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object ClipboardAttachments {
    private const val MAX_GROUP_BYTES = 256L * 1024L * 1024L
    private const val CLIP_LABEL = "SyncClipboard"

    fun displayName(context: Context, uri: Uri, fallback: String): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: fallback
        return name.takeIf { ClipboardGroup.validName(it) && '/' !in it && it.toByteArray().size <= 255 } ?: fallback
    }

    fun isOwn(uri: Uri): Boolean = uri.authority == "${PackageNames.APPLICATION}.fileprovider" &&
        uri.pathSegments.firstOrNull() == "cache" &&
        uri.pathSegments.getOrNull(1) in setOf("clipboard-received", "clipboard-preview")

    fun createGroup(context: Context, uris: List<Uri>): ClipboardContent {
        require(uris.size in 2..ClipboardGroup.MAX_ENTRIES && uris.none(::isOwn))
        val directory = EngineStorage.uploadTempDir(context).also { it.mkdirs() }
        val file = File.createTempFile("clipboard-group-", ".zip", directory)
        try {
            val entries = mutableListOf<ClipboardGroup.Entry>()
            val used = mutableSetOf<String>()
            var remaining = MAX_GROUP_BYTES
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                uris.forEachIndexed { index, uri ->
                    val name = displayName(context, uri, "file-${index + 1}")
                    // Keep distinct files even when their content providers return identical display names.
                    val unique = if (used.add(name)) name else generateSequence(1) { it + 1 }
                        .map { copy -> "copy-$copy-${name.takeLast(50)}" }
                        .first { used.add(it) }
                    val digest = MessageDigest.getInstance("SHA-256")
                    zip.putNextEntry(ZipEntry(unique))
                    val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Clipboard URI unavailable")
                    val size = input.use {
                        ClipboardGroup.copyBounded(it, remaining) { data, count ->
                            zip.write(data, 0, count)
                            digest.update(data, 0, count)
                        }
                    }
                    zip.closeEntry()
                    remaining -= size
                    entries.add(ClipboardGroup.Entry(unique, size, digest.digest().joinToString("") { "%02x".format(it) }))
                }
            }
            val hash = ClipboardGroup.profileHash(entries)
            return ClipboardContent(
                type = ClipboardContentType.Group,
                text = entries.joinToString("\n") { it.name },
                fileUri = file.path, fileName = "group-$hash.zip",
                fileSize = MAX_GROUP_BYTES - remaining, profileHash = hash, hasData = true
            )
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun publish(context: Context, file: File, name: String, type: ClipboardContentType): ClipData {
        val authority = Uri.parse("content://${PackageNames.APPLICATION}.clipboard-transfer")
        val uris = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            context.contentResolver.call(authority, "publish", null, Bundle().apply {
                putParcelable("file", descriptor)
                putString("name", name)
                putBoolean("group", type == ClipboardContentType.Group)
            })?.getStringArrayList("uris")?.map(Uri::parse).orEmpty()
        }
        require(uris.isNotEmpty() && uris.all(::isOwn)) { "Clipboard attachment was not published" }
        val types = uris.map { uri ->
            val extension = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
            extension?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
                ?: "application/octet-stream"
        }.distinct().toTypedArray()
        return ClipData(CLIP_LABEL, types, ClipData.Item(uris.first())).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
    }
}
