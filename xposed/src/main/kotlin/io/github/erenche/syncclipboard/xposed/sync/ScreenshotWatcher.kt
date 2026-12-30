package io.github.erenche.syncclipboard.xposed.sync

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 已落盘到暂存区、可直接进入历史归档与上传流程的新截屏。 */
internal data class CapturedScreenshot(
    val mediaId: Long,
    val file: File,
    val fileName: String,
    val fileSize: Long,
    val contentSha256: String,
    val profileHash: String,
)

/**
 * 基于 MediaStore ContentObserver 的屏幕截图监听器（运行在 SystemUI 进程）。
 *
 * - 纯事件驱动：仅在收到 MediaStore 变更后执行短窗口去抖与退避重试，无常驻轮询
 * - 全部查询与文件读取均在后台 IO 协程执行，不触碰主线程
 * - 通过 [ignoreMediaId] 屏蔽本机 autoSaveToFile 写入的图片，防止远端截图回传死循环
 * - 通过 [stop] 彻底释放 ContentObserver 与后台协程，兼容 LSPosed 热重载
 */
internal class ScreenshotWatcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val canUpload: () -> Boolean,
    private val onScreenshotReady: suspend (CapturedScreenshot) -> Unit,
) {
    companion object {
        private const val TAG = "ScreenshotWatcher"
    }

    private val handledIds = BoundedIdSet(256)
    private val ignoredIds = BoundedIdSet(128)

    @Volatile private var registered = false
    @Volatile private var startedAtSec = 0L
    @Volatile private var permissionWarned = false

    private var wakeChannel: Channel<Unit>? = null
    private var workerJob: Job? = null

    /** 不绑定主线程 Handler，onChange 直接经无锁 conflated Channel 唤醒 IO 协程。 */
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            wakeChannel?.trySend(Unit)
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            wakeChannel?.trySend(Unit)
        }
    }

    /** 记录本机自动保存到相册的图片 MediaStore ID，避免被当作新截屏回传。 */
    fun ignoreMediaId(mediaId: Long) {
        ignoredIds.add(mediaId)
    }

    /** 根据当前开关与暂停状态启用或停用监听。 */
    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (enabled == registered) return
        if (enabled) startLocked() else stopLocked()
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun startLocked() {
        val nowSec = System.currentTimeMillis() / 1000L
        startedAtSec = nowSec
        val wake = Channel<Unit>(Channel.CONFLATED)
        wakeChannel = wake
        registered = true
        try {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
        } catch (e: Exception) {
            registered = false
            wake.close()
            wakeChannel = null
            Logger.warn(TAG, "Failed to register screenshot observer: ${SafeDiagnostics.failure(e)}")
            return
        }

        workerJob = scope.launch {
            probeMediaStoreAccess()
            runWorkerLoop(wake)
        }
        Logger.info(TAG, "Screenshot watcher started (since=$startedAtSec)")
    }

    private fun stopLocked() {
        if (!registered && workerJob == null) return
        registered = false
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
            .onFailure { Logger.warn(TAG, "Failed to unregister screenshot observer: ${SafeDiagnostics.failure(it)}") }
        wakeChannel?.close()
        wakeChannel = null
        workerJob?.cancel()
        workerJob = null
        Logger.info(TAG, "Screenshot watcher stopped")
    }

    /** 首次启用时探测一次 SystemUI 对 MediaStore 的读权限，便于在受限 ROM 上快速定位问题。 */
    private fun probeMediaStoreAccess() {
        try {
            val args = Bundle().apply {
                putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            }
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                args,
                null
            )?.close()
            permissionWarned = false
        } catch (e: SecurityException) {
            logPermissionWarning(e)
        } catch (e: Exception) {
            Logger.debug(TAG, "MediaStore probe note: ${SafeDiagnostics.failure(e)}")
        }
    }

    private suspend fun runWorkerLoop(wake: Channel<Unit>) {
        for (signal in wake) {
            if (!scope.isActive || !registered) break
            // 首次短去抖：合并 MediaStore 同一次截屏的连续通知，给写入留出缓冲时间
            delay(ScreenshotPolicy.RETRY_DELAYS_MS[0])
            drainPendingSignals(wake)

            var attempt = 0
            var pendingPolls = 0
            while (scope.isActive && registered) {
                if (!canUpload()) {
                    // 离线/暂停期间出现的新截屏直接标为已跳过，避免数小时后恢复联网时回放旧截屏
                    skipCurrentlyReady()
                    break
                }
                val outcome = scanAndProcessOnce()
                if (outcome.processedCount > 0 && !outcome.hasPending) {
                    break
                }
                val nextDelay = when {
                    outcome.hasPending && pendingPolls < ScreenshotPolicy.MAX_PENDING_POLLS -> {
                        pendingPolls++
                        ScreenshotPolicy.PENDING_POLL_DELAY_MS
                    }
                    outcome.processedCount == 0 && attempt + 1 < ScreenshotPolicy.RETRY_DELAYS_MS.size -> {
                        attempt++
                        ScreenshotPolicy.RETRY_DELAYS_MS[attempt]
                    }
                    else -> null
                } ?: break

                val wokeEarly = withTimeoutOrNull(nextDelay) { wake.receive() } != null
                if (wokeEarly) {
                    delay(ScreenshotPolicy.RETRY_DELAYS_MS[0])
                    drainPendingSignals(wake)
                    attempt = 0
                }
            }
        }
    }

    private fun drainPendingSignals(wake: Channel<Unit>) {
        while (wake.tryReceive().isSuccess) {
            // 合并突发通知
        }
    }

    private data class ScanOutcome(val processedCount: Int, val hasPending: Boolean)

    private fun skipCurrentlyReady() {
        val rows = queryRecentImages() ?: return
        val nowSec = System.currentTimeMillis() / 1000L
        val result = ScreenshotPolicy.evaluate(
            rows = rows,
            startedAtSec = startedAtSec,
            nowSec = nowSec,
            handledIds = handledIds.snapshot(),
            ignoredIds = ignoredIds.snapshot(),
        )
        result.ready.forEach { row ->
            handledIds.add(row.id)
            Logger.debug(TAG, "Screenshot skipped (sync unavailable): id=${row.id}, name=${row.displayName}")
        }
    }

    private suspend fun scanAndProcessOnce(): ScanOutcome {
        val rows = queryRecentImages() ?: return ScanOutcome(0, false)
        val nowSec = System.currentTimeMillis() / 1000L
        val result = ScreenshotPolicy.evaluate(
            rows = rows,
            startedAtSec = startedAtSec,
            nowSec = nowSec,
            handledIds = handledIds.snapshot(),
            ignoredIds = ignoredIds.snapshot(),
        )
        var processed = 0
        var stillPending = result.hasPending

        for (row in result.ready) {
            if (!registered || !canUpload()) {
                handledIds.add(row.id)
                continue
            }
            when (val staged = stageScreenshot(row)) {
                is StageResult.Ready -> {
                    handledIds.add(row.id)
                    processed++
                    try {
                        onScreenshotReady(staged.captured)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.warn(TAG, "Screenshot dispatch failed: ${SafeDiagnostics.failure(e)}")
                    } finally {
                        staged.captured.file.delete()
                    }
                }
                StageResult.RetryLater -> {
                    stillPending = true
                }
                StageResult.SkipPermanently -> {
                    handledIds.add(row.id)
                }
            }
        }
        return ScanOutcome(processedCount = processed, hasPending = stillPending)
    }

    private fun queryRecentImages(): List<ScreenshotMediaRow>? {
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.RELATIVE_PATH)
            add(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            add(MediaStore.Images.Media.MIME_TYPE)
            add(MediaStore.Images.Media.DATE_ADDED)
            add(MediaStore.Images.Media.SIZE)
            add(MediaStore.Images.Media.IS_PENDING)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.Images.Media.IS_TRASHED)
            }
        }.toTypedArray()

        val nowSec = System.currentTimeMillis() / 1000L
        val minDateAdded = maxOf(startedAtSec, nowSec - ScreenshotPolicy.RECENT_WINDOW_SEC)

        val queryArgs = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Images.Media.DATE_ADDED} >= ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(minDateAdded.toString()))
            putStringArray(
                ContentResolver.QUERY_ARG_SORT_COLUMNS,
                arrayOf(MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media._ID)
            )
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, ScreenshotPolicy.QUERY_LIMIT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 包含 IS_PENDING=1 条目，以便识别正在写入的普通/长截屏并延长等待窗口
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
        }

        val queryUri = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            MediaStore.setIncludePending(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        return try {
            context.contentResolver.query(
                queryUri,
                projection,
                queryArgs,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val pathIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val bucketIdx = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
                val addedIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                val pendingIdx = cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                val trashedIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Images.Media.IS_TRASHED)
                } else {
                    -1
                }
                if (idIdx < 0 || addedIdx < 0) return@use emptyList()

                val list = ArrayList<ScreenshotMediaRow>(ScreenshotPolicy.QUERY_LIMIT)
                while (cursor.moveToNext() && list.size < ScreenshotPolicy.QUERY_LIMIT) {
                    list.add(
                        ScreenshotMediaRow(
                            id = cursor.getLong(idIdx),
                            displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else "",
                            relativePath = if (pathIdx >= 0) cursor.getString(pathIdx).orEmpty() else "",
                            bucketDisplayName = if (bucketIdx >= 0) cursor.getString(bucketIdx).orEmpty() else "",
                            mimeType = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else "",
                            dateAddedSec = cursor.getLong(addedIdx),
                            sizeBytes = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L,
                            isPending = pendingIdx >= 0 && cursor.getInt(pendingIdx) != 0,
                            isTrashed = trashedIdx >= 0 && cursor.getInt(trashedIdx) != 0,
                        )
                    )
                }
                list
            }
        } catch (e: SecurityException) {
            logPermissionWarning(e)
            null
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to query recent screenshots: ${SafeDiagnostics.failure(e)}")
            null
        }
    }

    private sealed class StageResult {
        data class Ready(val captured: CapturedScreenshot) : StageResult()
        data object RetryLater : StageResult()
        data object SkipPermanently : StageResult()
    }

    /**
     * 单遍流式读取截图到临时文件，同时完成大小限制校验与 SHA-256 计算。
     * 保证 fileSize 与实际字节数完全一致（满足 Root 联网守护进程的严格元数据校验）。
     */
    private fun stageScreenshot(row: ScreenshotMediaRow): StageResult {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, row.id)
        val tempDir = EngineStorage.uploadTempDir(context).also { it.mkdirs() }
        val tempFile = try {
            File.createTempFile("screenshot-", ".part", tempDir)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to create screenshot temp file: ${SafeDiagnostics.failure(e)}")
            return StageResult.SkipPermanently
        }

        return try {
            val stream = context.contentResolver.openInputStream(uri)
            if (stream == null) {
                tempFile.delete()
                return StageResult.RetryLater
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val buffer = ByteArray(64 * 1024)
            stream.use { input ->
                tempFile.outputStream().buffered().use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        totalBytes += read
                        if (totalBytes > ScreenshotPolicy.MAX_SCREENSHOT_BYTES) {
                            throw OversizedScreenshotException()
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                    }
                }
            }
            if (totalBytes <= 0L) {
                tempFile.delete()
                return StageResult.RetryLater
            }
            val contentSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            val fileName = ScreenshotPolicy.sanitizeFileName(row.displayName, row.mimeType, row.id)
            val profileHash = HashUtils.sha256("$fileName|${contentSha256.uppercase()}")
            StageResult.Ready(
                CapturedScreenshot(
                    mediaId = row.id,
                    file = tempFile,
                    fileName = fileName,
                    fileSize = totalBytes,
                    contentSha256 = contentSha256,
                    profileHash = profileHash,
                )
            )
        } catch (_: OversizedScreenshotException) {
            tempFile.delete()
            Logger.info(TAG, "Screenshot exceeds size limit (${ScreenshotPolicy.MAX_SCREENSHOT_BYTES} bytes), skipping id=${row.id}")
            StageResult.SkipPermanently
        } catch (e: SecurityException) {
            tempFile.delete()
            logPermissionWarning(e)
            StageResult.SkipPermanently
        } catch (e: IOException) {
            tempFile.delete()
            Logger.debug(TAG, "Screenshot not ready to read yet (id=${row.id}): ${SafeDiagnostics.failure(e)}")
            StageResult.RetryLater
        } catch (e: Exception) {
            tempFile.delete()
            Logger.warn(TAG, "Failed to read screenshot id=${row.id}: ${SafeDiagnostics.failure(e)}")
            StageResult.SkipPermanently
        }
    }

    private fun logPermissionWarning(e: SecurityException) {
        if (permissionWarned) return
        permissionWarned = true
        Logger.warn(TAG, "SystemUI lacks MediaStore image read permission on this ROM: ${SafeDiagnostics.failure(e)}")
    }

    private class OversizedScreenshotException : RuntimeException()
}
