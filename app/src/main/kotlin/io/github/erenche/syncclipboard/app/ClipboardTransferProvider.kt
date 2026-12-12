package io.github.erenche.syncclipboard.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.util.ClipboardGroup
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/** Publishes only files supplied by SystemUI. Ordinary apps obtain read access from the clipboard. */
class ClipboardTransferProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    @Synchronized
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = requireNotNull(context)
        check(callingPackage == PackageNames.SYSTEM_UI && BridgeSecurity.isTrustedCallback(context, PackageNames.SYSTEM_UI)) {
            "Clipboard publisher is not SystemUI"
        }
        require(method == "publish" && extras != null)
        val name = requireNotNull(extras.getString("name"))
        require(ClipboardGroup.validName(name) && '/' !in name && name.toByteArray().size <= 255)
        val descriptor = if (Build.VERSION.SDK_INT >= 33) {
            extras.getParcelable("file", ParcelFileDescriptor::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable<ParcelFileDescriptor>("file")
        }
        val identity = Binder.clearCallingIdentity()
        val parent = File(context.cacheDir, "clipboard-received")
        val directory = File(parent, UUID.randomUUID().toString())
        try {
            val archive = File(directory, name)
            ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(descriptor)).use { input ->
                require(directory.mkdirs())
                archive.outputStream().buffered().use { output ->
                    ClipboardGroup.copyBounded(input, MAX_BYTES) { bytes, size -> output.write(bytes, 0, size) }
                }
            }
            val files = if (extras.getBoolean("group")) flatGroupFiles(archive) else listOf(archive)
            val uris = files.map { file ->
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).also {
                    context.grantUriPermission(PackageNames.SYSTEM_UI, it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.toString()
            }
            // Retain a few recent clipboard clips to allow paste after a selection change.
            parent.listFiles()?.sortedByDescending { it.lastModified() }?.filter { it != directory }
                ?.drop(2)?.forEach { it.deleteRecursively() }
            return Bundle().apply { putStringArrayList("uris", ArrayList(uris)) }
        } catch (e: Exception) {
            directory.deleteRecursively()
            throw e
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun flatGroupFiles(archive: File): List<File> = ZipFile(archive).use { zip ->
        val entries = zip.entries().asSequence().toList()
        // Directory selections can be pasted as the original ZIP.
        if (entries.isEmpty() || entries.size > ClipboardGroup.MAX_ENTRIES ||
            entries.any { it.isDirectory || !ClipboardGroup.validName(it.name) || '/' in it.name }) {
            return@use listOf(archive)
        }
        val destination = File(archive.parentFile, "items").also { require(it.mkdir()) }
        var remaining = MAX_BYTES
        val files = entries.map { entry ->
            require(entry.size in 0..remaining)
            remaining -= entry.size
            val target = File(destination, entry.name)
            require(target.createNewFile())
            zip.getInputStream(entry).use { input ->
                target.outputStream().buffered().use { output ->
                    val size = ClipboardGroup.copyBounded(input, entry.size) { bytes, count -> output.write(bytes, 0, count) }
                    require(size == entry.size)
                }
            }
            target
        }
        archive.delete()
        files
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val MAX_BYTES = 256L * 1024L * 1024L
    }
}
