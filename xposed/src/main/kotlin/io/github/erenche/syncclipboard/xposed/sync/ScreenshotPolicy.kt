package io.github.erenche.syncclipboard.xposed.sync

import io.github.erenche.syncclipboard.common.util.ClipboardGroup

/** MediaStore 图片查询结果的一条精简记录（纯 Kotlin，便于单测）。 */
internal data class ScreenshotMediaRow(
    val id: Long,
    val displayName: String,
    val relativePath: String,
    val bucketDisplayName: String,
    val mimeType: String,
    val dateAddedSec: Long,
    val sizeBytes: Long,
    val isPending: Boolean,
    val isTrashed: Boolean = false,
)

/** 单次扫描判定结果：ready 按时间升序排列（最新的最后处理），hasPending 表示仍有写入中的截屏。 */
internal data class ScreenshotScanResult(
    val ready: List<ScreenshotMediaRow>,
    val hasPending: Boolean,
)

/**
 * 屏幕截图识别、筛选、文件名清理与重试窗口策略。
 *
 * 与 Android 框架解耦，所有判定规则可在 JVM 单元测试中完整覆盖。
 */
internal object ScreenshotPolicy {
    /** 自动上传单张截图的大小上限（20 MB），防止超长滚动截屏卡死上传或撑爆服务端限制。 */
    const val MAX_SCREENSHOT_BYTES = 20L * 1024L * 1024L

    /** 仅处理最近 90 秒内新增的截图（兼顾长截屏耗时，同时屏蔽历史旧图）。 */
    const val RECENT_WINDOW_SEC = 90L

    /** 每次查询 MediaStore 最多检查的最新图片条数。 */
    const val QUERY_LIMIT = 10

    /** MediaStore 变化后的去抖与重试延迟序列（毫秒）：首次 400ms，随后最多 3 次退避重试。 */
    val RETRY_DELAYS_MS = longArrayOf(400L, 800L, 1_500L, 3_000L)

    /** 检测到 IS_PENDING=1 / 0 字节截屏时的续轮询间隔与次数上限（覆盖约 15 秒长截屏写入）。 */
    const val PENDING_POLL_DELAY_MS = 2_500L
    const val MAX_PENDING_POLLS = 6

    private val DIRECTORY_MARKERS = arrayOf(
        "screenshots",
        "screenshot",
        "screen_shots",
        "screen_shot",
        "screen-shots",
        "screen-shot",
        "截屏",
        "屏幕截图",
        "截图",
    )

    private val IMAGE_EXTENSIONS = arrayOf(
        ".png", ".jpg", ".jpeg", ".webp", ".heic", ".heif", ".bmp"
    )

    /**
     * 通过相对目录路径或相册名判定是否属于系统截屏目录。
     *
     * 优先按目录而非文件名匹配，避免把浏览器/社交应用下载的、仅文件名碰巧含 screenshot 的图片误传。
     */
    fun isScreenshotDirectory(relativePath: String, bucketDisplayName: String): Boolean {
        val bucket = bucketDisplayName.trim().lowercase()
        if (bucket.isNotEmpty() && matchesMarker(bucket)) return true

        if (relativePath.isBlank()) return false
        return relativePath
            .split('/', '\\')
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .any(::matchesMarker)
    }

    private fun matchesMarker(segment: String): Boolean =
        DIRECTORY_MARKERS.any { marker -> segment.contains(marker) }

    fun isHiddenOrTempName(displayName: String): Boolean {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(".")) return true
        val lower = trimmed.lowercase()
        return lower.endsWith(".tmp") || lower.endsWith(".part")
    }

    fun isSupportedImage(mimeType: String, displayName: String): Boolean {
        val mime = mimeType.trim().lowercase()
        if (mime.isNotEmpty()) return mime.startsWith("image/")
        val lower = displayName.trim().lowercase()
        return IMAGE_EXTENSIONS.any { lower.endsWith(it) }
    }

    /**
     * 从最新 MediaStore 行中筛选本轮可上传的截屏，并报告是否仍有正在写入的截屏。
     *
     * 仅以 DATE_ADDED 作为时间基准（不使用 DATE_MODIFIED），避免修图或云相册同步修改旧图属性导致误上传。
     */
    fun evaluate(
        rows: List<ScreenshotMediaRow>,
        startedAtSec: Long,
        nowSec: Long,
        handledIds: Set<Long>,
        ignoredIds: Set<Long>,
        maxBytes: Long = MAX_SCREENSHOT_BYTES,
    ): ScreenshotScanResult {
        val ready = mutableListOf<ScreenshotMediaRow>()
        var hasPending = false

        for (row in rows) {
            if (row.id < 0L || row.isTrashed) continue
            if (row.id in handledIds || row.id in ignoredIds) continue
            if (row.dateAddedSec < startedAtSec) continue
            if (nowSec - row.dateAddedSec > RECENT_WINDOW_SEC) continue
            if (!isScreenshotDirectory(row.relativePath, row.bucketDisplayName)) continue

            // Android 10/11 写入期间 MediaProvider 可能将文件名暂改为 .pending-*，需先于隐藏名检查判定 pending
            if (row.isPending || row.sizeBytes <= 0L) {
                val mime = row.mimeType.trim().lowercase()
                if (mime.isEmpty() || mime.startsWith("image/")) {
                    hasPending = true
                }
                continue
            }

            if (isHiddenOrTempName(row.displayName)) continue
            if (!isSupportedImage(row.mimeType, row.displayName)) continue
            if (row.sizeBytes > maxBytes) continue

            ready.add(row)
        }

        // 多张连拍时按时间升序依次上传，使最新的一张留在服务器最顶部
        ready.sortWith(compareBy<ScreenshotMediaRow>({ it.dateAddedSec }, { it.id }))
        return ScreenshotScanResult(ready = ready, hasPending = hasPending)
    }

    /** 清洗截图文件名，保证跨平台/服务器安全且带有图片扩展名。 */
    fun sanitizeFileName(displayName: String, mimeType: String, mediaId: Long): String {
        val ext = extensionForMime(mimeType)
        val raw = displayName.substringAfterLast('/').substringAfterLast('\\').trim()
        val withExt = if (raw.isNotEmpty() && !raw.startsWith(".") && '.' !in raw) "$raw$ext" else raw
        return withExt.takeIf {
            it.isNotEmpty() &&
                !it.startsWith(".") &&
                '/' !in it &&
                '\\' !in it &&
                ClipboardGroup.validName(it) &&
                it.toByteArray(Charsets.UTF_8).size <= 255
        } ?: "screenshot_${mediaId}$ext"
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.trim().lowercase()) {
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/webp" -> ".webp"
        "image/heic" -> ".heic"
        "image/heif" -> ".heif"
        "image/bmp" -> ".bmp"
        else -> ".png"
    }
}

/** 线程安全的定容有界 ID 集合（FIFO 淘汰最旧项），用于已处理截图与自保存回环忽略集合。 */
internal class BoundedIdSet(private val maxSize: Int = 256) {
    private val items = LinkedHashSet<Long>()

    @Synchronized
    fun add(id: Long): Boolean {
        if (id < 0L) return false
        val added = items.add(id)
        while (items.size > maxSize) {
            val iterator = items.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        return added
    }

    @Synchronized
    operator fun contains(id: Long): Boolean = id in items

    @Synchronized
    fun snapshot(): Set<Long> = items.toSet()

    @Synchronized
    fun clear() {
        items.clear()
    }
}
