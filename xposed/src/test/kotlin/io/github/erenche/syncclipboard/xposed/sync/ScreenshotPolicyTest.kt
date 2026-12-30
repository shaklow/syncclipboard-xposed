package io.github.erenche.syncclipboard.xposed.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotPolicyTest {

    private fun row(
        id: Long = 100L,
        displayName: String = "Screenshot_20261230-233712.png",
        relativePath: String = "Pictures/Screenshots/",
        bucketDisplayName: String = "Screenshots",
        mimeType: String = "image/png",
        dateAddedSec: Long = 1_000L,
        sizeBytes: Long = 512_000L,
        isPending: Boolean = false,
        isTrashed: Boolean = false,
    ) = ScreenshotMediaRow(
        id = id,
        displayName = displayName,
        relativePath = relativePath,
        bucketDisplayName = bucketDisplayName,
        mimeType = mimeType,
        dateAddedSec = dateAddedSec,
        sizeBytes = sizeBytes,
        isPending = isPending,
        isTrashed = isTrashed,
    )

    @Test fun matchesStandardAndOemScreenshotDirectories() {
        assertTrue(ScreenshotPolicy.isScreenshotDirectory("Pictures/Screenshots/", "Screenshots"))
        assertTrue(ScreenshotPolicy.isScreenshotDirectory("DCIM/Screenshots/", "Screenshots"))
        assertTrue(ScreenshotPolicy.isScreenshotDirectory("DCIM/ScreenShots/", ""))
        assertTrue(ScreenshotPolicy.isScreenshotDirectory("Pictures/截屏/", "截屏"))
        assertTrue(ScreenshotPolicy.isScreenshotDirectory("", "屏幕截图"))
    }

    @Test fun rejectsDownloadedImagesWithScreenshotInFilenameOnly() {
        val downloaded = row(
            displayName = "Screenshot_from_wechat.png",
            relativePath = "Pictures/WeiXin/",
            bucketDisplayName = "WeiXin",
        )
        val result = ScreenshotPolicy.evaluate(
            rows = listOf(downloaded),
            startedAtSec = 900L,
            nowSec = 1_010L,
            handledIds = emptySet(),
            ignoredIds = emptySet(),
        )
        assertTrue(result.ready.isEmpty())
        assertFalse(result.hasPending)
    }

    @Test fun filtersPreStartAndStaleRows() {
        val beforeStart = row(id = 1L, dateAddedSec = 999L)
        val tooOld = row(id = 2L, dateAddedSec = 1_000L)
        val fresh = row(id = 3L, dateAddedSec = 1_100L)

        val result = ScreenshotPolicy.evaluate(
            rows = listOf(fresh, tooOld, beforeStart),
            startedAtSec = 1_000L,
            nowSec = 1_120L,
            handledIds = emptySet(),
            ignoredIds = emptySet(),
        )
        assertEquals(listOf(3L), result.ready.map { it.id })
    }

    @Test fun marksPendingAndZeroByteRowsAsPendingEvenWithHiddenPendingPrefix() {
        val pendingRow = row(
            id = 10L,
            displayName = ".pending-1700000000-Screenshot.png",
            isPending = true,
            sizeBytes = 0L,
        )
        val zeroSizeRow = row(
            id = 11L,
            displayName = "Screenshot_1.png",
            isPending = false,
            sizeBytes = 0L,
        )

        val result = ScreenshotPolicy.evaluate(
            rows = listOf(pendingRow, zeroSizeRow),
            startedAtSec = 900L,
            nowSec = 1_005L,
            handledIds = emptySet(),
            ignoredIds = emptySet(),
        )
        assertTrue(result.ready.isEmpty())
        assertTrue(result.hasPending)
    }

    @Test fun skipsHandledIgnoredTrashedHiddenAndOversizedRows() {
        val handled = row(id = 1L)
        val ignored = row(id = 2L)
        val trashed = row(id = 3L, isTrashed = true)
        val hidden = row(id = 4L, displayName = ".temp_screenshot.png")
        val oversized = row(id = 5L, sizeBytes = ScreenshotPolicy.MAX_SCREENSHOT_BYTES + 1)
        val valid = row(id = 6L)

        val result = ScreenshotPolicy.evaluate(
            rows = listOf(handled, ignored, trashed, hidden, oversized, valid),
            startedAtSec = 900L,
            nowSec = 1_005L,
            handledIds = setOf(1L),
            ignoredIds = setOf(2L),
        )
        assertEquals(listOf(6L), result.ready.map { it.id })
        assertFalse(result.hasPending)
    }

    @Test fun ordersMultipleReadyScreenshotsChronologicallySoNewestWinsLast() {
        val newest = row(id = 20L, dateAddedSec = 1_012L)
        val middle = row(id = 19L, dateAddedSec = 1_010L)
        val oldest = row(id = 18L, dateAddedSec = 1_010L)

        val result = ScreenshotPolicy.evaluate(
            rows = listOf(newest, middle, oldest),
            startedAtSec = 1_000L,
            nowSec = 1_015L,
            handledIds = emptySet(),
            ignoredIds = emptySet(),
        )
        assertEquals(listOf(18L, 19L, 20L), result.ready.map { it.id })
    }

    @Test fun sanitizesFileNamesAndInfersExtensions() {
        assertEquals(
            "Screenshot_2026.png",
            ScreenshotPolicy.sanitizeFileName("Screenshot_2026.png", "image/png", 1L)
        )
        assertEquals(
            "Screenshot_2026.jpg",
            ScreenshotPolicy.sanitizeFileName("Screenshot_2026", "image/jpeg", 2L)
        )
        assertEquals(
            "screenshot_3.webp",
            ScreenshotPolicy.sanitizeFileName("..", "image/webp", 3L)
        )
        assertEquals(
            "screenshot_4.png",
            ScreenshotPolicy.sanitizeFileName(".hidden", "image/png", 4L)
        )
    }

    @Test fun boundedIdSetEvictsOldestEntriesAtCapacity() {
        val set = BoundedIdSet(maxSize = 3)
        set.add(1L)
        set.add(2L)
        set.add(3L)
        set.add(4L)

        assertFalse(1L in set)
        assertTrue(2L in set)
        assertTrue(3L in set)
        assertTrue(4L in set)
        assertEquals(setOf(2L, 3L, 4L), set.snapshot())
    }
}
