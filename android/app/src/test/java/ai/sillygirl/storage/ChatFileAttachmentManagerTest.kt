package ai.sillygirl.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatFileAttachmentManagerTest {

    @Test
    fun sanitizeFileName_handlesUnicodeTraversalAndLongNames() {
        assertEquals("销售报表.xlsx", ChatFileAttachmentManager.sanitizeFileName("销售报表.xlsx"))
        assertEquals("secret.txt", ChatFileAttachmentManager.sanitizeFileName("...secret.txt"))
        assertFalse(ChatFileAttachmentManager.sanitizeFileName("../../etc/passwd").contains(".."))
        assertFalse(ChatFileAttachmentManager.sanitizeFileName("dir/sub\\file\n.csv").contains("/"))
        assertFalse(ChatFileAttachmentManager.sanitizeFileName("dir/sub\\file\n.csv").contains("\\"))
        assertEquals("attachment", ChatFileAttachmentManager.sanitizeFileName("   "))

        val longName = "a".repeat(200) + ".pdf"
        val sanitized = ChatFileAttachmentManager.sanitizeFileName(longName)
        assertTrue(sanitized.length <= 120)
        assertTrue(sanitized.endsWith(".pdf"))
    }

    @Test
    fun resolveUniqueFile_avoidsOverwritingExistingFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "test_unique_uploads").apply {
            deleteRecursively()
            mkdirs()
        }

        val first = ChatFileAttachmentManager.resolveUniqueFile(dir, "report.csv")
        assertEquals("report.csv", first.name)
        first.writeText("v1")

        val second = ChatFileAttachmentManager.resolveUniqueFile(dir, "report.csv")
        assertNotEquals("report.csv", second.name)
        assertTrue(second.name.startsWith("report_"))
        assertTrue(second.name.endsWith(".csv"))
        second.writeText("v2")

        val third = ChatFileAttachmentManager.resolveUniqueFile(dir, "report.csv")
        assertNotEquals(second.name, third.name)
        assertTrue(third.name.endsWith(".csv"))
    }

    @Test
    fun importFromUri_copiesArbitraryFileToSharedUploadsAndMapsSandboxPath() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uploadsDir = ChatFileAttachmentManager.uploadsDir(context)
        uploadsDir.deleteRecursively()

        val source = File(context.cacheDir, "sample_data.bin")
        val payload = byteArrayOf(0x00, 0x11, 0x22, 0x7F, 0x80.toByte(), 0xFF.toByte())
        source.writeBytes(payload)

        val result = ChatFileAttachmentManager.importFromUri(context, Uri.fromFile(source))
        assertTrue("Import should succeed: ${result.exceptionOrNull()}", result.isSuccess)
        val attached = result.getOrThrow()

        assertEquals("sample_data.bin", attached.displayName)
        assertEquals("${ChatFileAttachmentManager.SANDBOX_DIR}/sample_data.bin", attached.sandboxPath)
        assertEquals(payload.size.toLong(), attached.sizeBytes)

        val copiedFile = File(attached.hostPath)
        assertTrue(copiedFile.exists())
        assertArrayEquals(payload, copiedFile.readBytes())

        ChatFileAttachmentManager.deleteStagedFile(attached)
        assertFalse(copiedFile.exists())
    }

    @Test
    fun buildMessageWithAttachments_formatsUserPromptAndFilesOnlyPrompt() {
        val files = listOf(
            ChatFileAttachmentManager.AttachedFile(
                displayName = "notes.md",
                sandboxPath = "/var/sillygirl/shared/uploads/notes.md",
                hostPath = "/tmp/notes.md",
                sizeBytes = 2048L,
            ),
            ChatFileAttachmentManager.AttachedFile(
                displayName = "archive.zip",
                sandboxPath = "/var/sillygirl/shared/uploads/archive.zip",
                hostPath = "/tmp/archive.zip",
                sizeBytes = 2 * 1024 * 1024L,
            ),
        )

        val withText = ChatFileAttachmentManager.buildMessageWithAttachments(
            userText = "帮我总结这些文件",
            files = files,
            headerLabel = "[附件文件]",
            filesOnlyInstruction = "请查看并读取以下附件文件",
        )
        assertTrue(withText.startsWith("帮我总结这些文件\n\n[附件文件]\n"))
        assertTrue(withText.contains("- notes.md (2.0 KB): /var/sillygirl/shared/uploads/notes.md"))
        assertTrue(withText.contains("- archive.zip (2.0 MB): /var/sillygirl/shared/uploads/archive.zip"))

        val filesOnly = ChatFileAttachmentManager.buildMessageWithAttachments(
            userText = "   ",
            files = files,
            headerLabel = "[附件文件]",
            filesOnlyInstruction = "请查看并读取以下附件文件",
        )
        assertTrue(filesOnly.startsWith("请查看并读取以下附件文件\n\n[附件文件]\n"))
        assertTrue(filesOnly.contains("/var/sillygirl/shared/uploads/notes.md"))
    }
}
