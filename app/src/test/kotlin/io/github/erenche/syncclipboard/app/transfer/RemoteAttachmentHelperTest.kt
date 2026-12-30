package io.github.erenche.syncclipboard.app.transfer

import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RemoteAttachmentHelperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun commonMimeType_mergesSameFamilyAndMixed() {
        assertEquals("*/*", RemoteAttachmentHelper.commonMimeType(emptyList()))
        assertEquals("image/png", RemoteAttachmentHelper.commonMimeType(listOf("image/png", "image/png")))
        assertEquals("image/*", RemoteAttachmentHelper.commonMimeType(listOf("image/png", "image/jpeg")))
        assertEquals("*/*", RemoteAttachmentHelper.commonMimeType(listOf("image/png", "application/pdf")))
        assertEquals("*/*", RemoteAttachmentHelper.commonMimeType(listOf("*/*", "*/*")))
    }

    @Test
    fun formatFileSize_formatsUnits() {
        assertEquals("512 B", RemoteAttachmentHelper.formatFileSize(512))
        assertEquals("1.5 KB", RemoteAttachmentHelper.formatFileSize(1536))
        assertEquals("2.0 MB", RemoteAttachmentHelper.formatFileSize(2L * 1024 * 1024))
    }

    @Test
    fun resolveActionableFiles_extractsFlatGroupZip() {
        val zipFile = File(tempFolder.root, "group-test.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("b.txt"))
            zos.write("hello-b".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("a.png"))
            zos.write("fake-png".toByteArray())
            zos.closeEntry()
        }

        val extracted = RemoteAttachmentHelper.resolveActionableFiles(zipFile, ClipboardContentType.Group)
        assertEquals(listOf("a.png", "b.txt"), extracted.map { it.name })
        assertEquals("fake-png", extracted[0].readText())
        assertEquals("hello-b", extracted[1].readText())
    }

    @Test
    fun resolveActionableFiles_keepsArchiveWhenNestedDirectoryPresent() {
        val zipFile = File(tempFolder.root, "group-nested.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("dir/sub.txt"))
            zos.write("nested".toByteArray())
            zos.closeEntry()
        }

        val result = RemoteAttachmentHelper.resolveActionableFiles(zipFile, ClipboardContentType.Group)
        assertEquals(1, result.size)
        assertTrue(result.first().absolutePath == zipFile.absolutePath)
    }
}
