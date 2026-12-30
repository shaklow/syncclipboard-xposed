package io.github.erenche.syncclipboard.xposed.history

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.util.HashUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class HistoryServiceHashTest {

    @Test
    fun textContent_hashesTextDirectly() {
        val content = ClipboardContent(
            type = ClipboardContentType.Text,
            text = "hello clipboard",
            hasData = false,
        )
        assertEquals(
            HashUtils.sha256("hello clipboard"),
            HistoryService.resolveLocalContentHash(content) { null },
        )
    }

    @Test
    fun readableAttachment_hashesFilenameAndBytes() {
        val bytes = "file-body".toByteArray()
        val content = ClipboardContent(
            type = ClipboardContentType.File,
            text = "",
            fileUri = "content://example/doc/1",
            fileName = "demo.txt",
            hasData = true,
        )
        val actual = HistoryService.resolveLocalContentHash(content) { ByteArrayInputStream(bytes) }
        assertEquals(HashUtils.computeFileHash("demo.txt", bytes), actual)
    }

    @Test
    fun unreadableAttachment_returnsNullInsteadOfEmptyTextHash() {
        val content = ClipboardContent(
            type = ClipboardContentType.File,
            text = "",
            fileUri = "content://com.miui.clipboard/BAE1E59E_78",
            fileName = "BAE1E59E_78",
            hasData = true,
        )
        assertNull(HistoryService.resolveLocalContentHash(content) { null })
    }

    @Test
    fun attachmentMissingMetadata_returnsNull() {
        val content = ClipboardContent(
            type = ClipboardContentType.Image,
            text = "",
            fileUri = null,
            fileName = "orphan.png",
            hasData = true,
        )
        assertNull(HistoryService.resolveLocalContentHash(content) { ByteArrayInputStream(byteArrayOf(1)) })
    }
}
