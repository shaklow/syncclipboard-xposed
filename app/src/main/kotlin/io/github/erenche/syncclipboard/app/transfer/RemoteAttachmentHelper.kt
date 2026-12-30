package io.github.erenche.syncclipboard.app.transfer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.github.erenche.syncclipboard.app.net.ServerApi
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.util.ClipboardGroup
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile

/**
 * 远端附件通用操作工具：
 * - 文件下载（优先复用本地预览缓存 / SystemUI 引擎已下载文件，未命中再直连服务器并上报进度）
 * - Group 压缩包安全展开（扁平文件组展开为独立文件，便于多图分享、复制和分别保存）
 * - 准确 MIME 类型推导、系统分享（单/多文件）、系统打开、写入剪贴板、保存到相册/下载专属目录
 */
object RemoteAttachmentHelper {

    private const val TAG = "RemoteAttachment"
    private const val MAX_GROUP_EXTRACT_BYTES = 256L * 1024L * 1024L
    private const val SAVE_SUBDIR = "SyncClipboard"

    /** 从文件名推导 MIME 类型，未知时按剪贴板类型回退。 */
    fun resolveMimeType(fileName: String?, contentType: ClipboardContentType): String {
        val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return when (contentType) {
            ClipboardContentType.Image -> "image/*"
            ClipboardContentType.Group -> "application/zip"
            else -> "*/*"
        }
    }

    // 合并多个 MIME 类型为系统分享可用的公共类型（如全部为图片则返回 image/*）。
    fun commonMimeType(mimes: List<String>): String {
        val distinct = mimes.distinct()
        if (distinct.isEmpty()) return "*/*"
        if (distinct.size == 1) return distinct.first()
        val prefixes = distinct.map { it.substringBefore('/') }.distinct()
        return if (prefixes.size == 1 && prefixes.first() != "*") "${prefixes.first()}/*" else "*/*"
    }

    fun isImageFile(file: File): Boolean =
        resolveMimeType(file.name, ClipboardContentType.File).startsWith("image/")

    fun formatFileSize(bytes: Long): String {
        if (bytes < 0) return ""
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
            else -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
        }
    }

    /**
     * 解析或下载当前远端 [ProfileDto] 对应的本地文件。
     *
     * 查找顺序：
     * 1. App 侧 `clipboard-preview` 缓存命中
     * 2. SystemUI 引擎已下载文件（通过 `GET_DOWNLOADED_FILE` 零拷贝 FD 传输）
     * 3. App 侧直连服务器下载（带进度回调）
     */
    suspend fun fetchRemoteProfileFile(
        context: Context,
        profile: ProfileDto,
        engineReady: Boolean,
        onProgress: ((Float) -> Unit)? = null,
    ): File? = withContext(Dispatchers.IO) {
        val config = Prefs.loadConfig(context)
        val server = config.servers.getOrNull(config.activeServerIndex) ?: return@withContext null
        val name = profile.dataName?.takeIf {
            it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\\' !in it
        } ?: return@withContext null

        val key = HashUtils.sha256("${profile.type}|${profile.hash}|$name")
        val directory = File(context.cacheDir, "clipboard-preview/$key")
        if (!directory.isDirectory && !directory.mkdirs()) return@withContext null
        val destFile = File(directory, name)

        if (destFile.isFile && destFile.length() > 0 &&
            (profile.type == ClipboardContentType.Group || profile.size == null || profile.size == destFile.length())
        ) {
            onProgress?.invoke(1f)
            return@withContext destFile
        }

        if (engineReady && copyFromEngine(context, profile, destFile, onProgress)) {
            return@withContext destFile
        }
        // 即使 engineReady 为 false，Root 联网模式下引擎可能也已经落盘，快速尝试一次
        if (!engineReady && config.useRootNetworkModule && copyFromEngine(context, profile, destFile, onProgress)) {
            return@withContext destFile
        }

        val callCtx = currentCoroutineContext()
        val api = ServerApi(server)
        val result = when (server.type) {
            ServerType.s3 -> api.downloadFileS3(name, destFile, onProgress) { !callCtx.isActive }
            else -> api.downloadFile(name, destFile, onProgress) { !callCtx.isActive }
        }
        result
    }

    private suspend fun copyFromEngine(
        context: Context,
        profile: ProfileDto,
        destFile: File,
        onProgress: ((Float) -> Unit)? = null,
    ): Boolean {
        return try {
            val bundle = SyncClipboardBridge.with(context)
                .to(PackageNames.SYSTEM_UI)
                .key(BridgeKeys.GET_DOWNLOADED_FILE)
                .payload(Bundle().apply {
                    putString("fileName", profile.dataName)
                    putString("hash", profile.hash)
                })
                .await(timeout = 4000)
            val pfd = if (Build.VERSION.SDK_INT >= 33) {
                bundle.getParcelable("pfd", ParcelFileDescriptor::class.java)
            } else {
                @Suppress("DEPRECATION")
                bundle.getParcelable<ParcelFileDescriptor>("pfd")
            } ?: return false
            val expectedSize = bundle.getLong("size", -1L)
            val callCtx = currentCoroutineContext()
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                val tmp = File.createTempFile("preview-", ".part", destFile.parentFile)
                try {
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    tmp.outputStream().buffered().use { output ->
                        while (true) {
                            callCtx.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (expectedSize > 0 && onProgress != null) {
                                onProgress((copied.toFloat() / expectedSize).coerceIn(0f, 1f))
                            }
                        }
                    }
                    check(expectedSize < 0 || copied == expectedSize)
                    if (!tmp.renameTo(destFile)) {
                        tmp.copyTo(destFile, overwrite = true)
                    }
                    onProgress?.invoke(1f)
                } finally {
                    tmp.delete()
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.debug(TAG, "copyFromEngine miss: ${SafeDiagnostics.failure(e)}")
            false
        }
    }

    /**
     * 对于扁平的 Group 压缩包，展开到相邻目录以便多文件分享/复制/分别保存；
     * 若包含目录结构、超限或不是合法 zip，则安全回退为返回原文件本身。
     */
    fun resolveActionableFiles(file: File, contentType: ClipboardContentType): List<File> {
        if (contentType != ClipboardContentType.Group) return listOf(file)
        val extractDir = File(file.parentFile, "group-items-${file.length()}-${file.lastModified()}")
        val existing = extractDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        if (extractDir.isDirectory && existing.isNotEmpty()) return existing

        return runCatching {
            ZipFile(file).use { zip ->
                val entries = zip.entries().asSequence().toList()
                if (entries.isEmpty() || entries.size > ClipboardGroup.MAX_ENTRIES ||
                    entries.any { it.isDirectory || !ClipboardGroup.validName(it.name) || '/' in it.name }
                ) {
                    return@use listOf(file)
                }
                val tempDir = File(file.parentFile, "group-tmp-${System.nanoTime()}")
                require(tempDir.mkdirs())
                try {
                    var remaining = MAX_GROUP_EXTRACT_BYTES
                    val outFiles = entries.map { entry ->
                        require(entry.size in 0..remaining)
                        remaining -= entry.size
                        val target = File(tempDir, entry.name)
                        zip.getInputStream(entry).use { input ->
                            target.outputStream().buffered().use { output ->
                                val written = ClipboardGroup.copyBounded(input, entry.size) { bytes, count ->
                                    output.write(bytes, 0, count)
                                }
                                require(written == entry.size)
                            }
                        }
                        target
                    }
                    extractDir.deleteRecursively()
                    if (tempDir.renameTo(extractDir)) {
                        extractDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: listOf(file)
                    } else {
                        outFiles
                    }
                } catch (e: Exception) {
                    tempDir.deleteRecursively()
                    throw e
                }
            }
        }.getOrElse { listOf(file) }
    }

    /** 复制文本到系统剪贴板。 */
    fun copyTextToClipboard(context: Context, text: String): Result<Unit> = runCatching {
        val cm = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        cm.setPrimaryClip(ClipData.newPlainText("SyncClipboard", text))
    }

    /** 复制单个或多个附件（URI）到系统剪贴板。 */
    fun copyFilesToClipboard(
        context: Context,
        file: File,
        contentType: ClipboardContentType,
    ): Result<Int> = runCatching {
        val files = resolveActionableFiles(file, contentType)
        val authority = "${context.packageName}.fileprovider"
        val uris = files.map { FileProvider.getUriForFile(context, authority, it) }
        val mimeTypes = files.map { resolveMimeType(it.name, contentType) }.distinct().toTypedArray()
        val clip = ClipData("SyncClipboard", mimeTypes, ClipData.Item(uris.first())).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        val cm = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        cm.setPrimaryClip(clip)
        files.size
    }

    /** 打开文件（系统查看器）。对于 Group 压缩包，若仅 1 个文件则直接打开该文件，否则打开压缩包。 */
    fun openFile(context: Context, file: File, contentType: ClipboardContentType): Result<Unit> = runCatching {
        val target = if (contentType == ClipboardContentType.Group) {
            val extracted = resolveActionableFiles(file, contentType)
            if (extracted.size == 1) extracted.first() else file
        } else {
            file
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        val mime = resolveMimeType(target.name, contentType)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** 分享文本到其他应用。 */
    fun shareText(context: Context, text: String, chooserTitle: String): Result<Unit> = runCatching {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(intent, chooserTitle).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    /** 分享单个或多个附件到其他应用（Group 自动展开为多文件分享）。 */
    fun shareFiles(
        context: Context,
        file: File,
        contentType: ClipboardContentType,
        chooserTitle: String,
    ): Result<Unit> = runCatching {
        val files = resolveActionableFiles(file, contentType)
        val authority = "${context.packageName}.fileprovider"
        val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(context, authority, it) })
        val mime = commonMimeType(files.map { resolveMimeType(it.name, contentType) })

        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris.first())
                clipData = ClipData.newUri(context.contentResolver, files.first().name, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = ClipData("SyncClipboard", arrayOf(mime), ClipData.Item(uris.first())).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val chooser = Intent.createChooser(intent, chooserTitle).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    /** 保存结果摘要：分别统计保存到相册和下载目录的数量。 */
    data class SaveResult(val imagesSaved: Int, val filesSaved: Int) {
        val total: Int get() = imagesSaved + filesSaved
    }

    /**
     * 保存文件到相册（`Pictures/SyncClipboard`）或下载目录（`Download/SyncClipboard`）。
     * 对于扁平 Group，逐个文件按类型分别归档。
     */
    suspend fun saveToDevice(
        context: Context,
        file: File,
        contentType: ClipboardContentType,
        displayNameOverride: String? = null,
    ): Result<SaveResult> = withContext(Dispatchers.IO) {
        runCatching {
            val targets = resolveActionableFiles(file, contentType)
            var images = 0
            var files = 0
            targets.forEach { target ->
                val displayName = if (targets.size == 1 && !displayNameOverride.isNullOrBlank()) {
                    displayNameOverride
                } else {
                    target.name.removePrefix("preview_")
                }
                val treatAsImage = (contentType == ClipboardContentType.Image) ||
                    (contentType == ClipboardContentType.Group && isImageFile(target))
                saveSingleToMediaStore(context, target, displayName, treatAsImage)
                if (treatAsImage) images++ else files++
            }
            SaveResult(imagesSaved = images, filesSaved = files)
        }
    }

    private fun saveSingleToMediaStore(
        context: Context,
        file: File,
        displayName: String,
        asImage: Boolean,
    ) {
        val resolver = context.contentResolver
        val mime = resolveMimeType(
            displayName,
            if (asImage) ClipboardContentType.Image else ClipboardContentType.File,
        )
        val collection = if (asImage) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relativePath = if (asImage) {
            "${Environment.DIRECTORY_PICTURES}/$SAVE_SUBDIR"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/$SAVE_SUBDIR"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Failed to insert into MediaStore")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().buffered().use { input -> input.copyTo(out) }
            } ?: throw IOException("Failed to open output stream")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
