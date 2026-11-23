package com.marks.terminal.service

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

class BridgeFileHandlersTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun incomingActionSendCopiesTextNeverTouchesPtyAndSanitizesCjkFilenames() {
        val shared = tempFolder.newFolder("shared")
        val copied = ArrayList<String>()
        val toasts = ArrayList<String>()
        val sink = object : IncomingShareSink {
            override fun copyTextToClipboard(text: String) { copied += text }
            override fun showToast(message: String) { toasts += message }
            override fun sharedFilesDir(): File = shared
            override fun openUriInput(uri: android.net.Uri): Pair<String, InputStream>? = null
        }

        val handled = BridgeFileHandlers.processIncomingShare(
            action = Intent.ACTION_SEND,
            extraText = "https://example.com/文档?a=1",
            streamUri = null,
            sink = sink,
        )
        assertTrue(handled)
        assertEquals(listOf("https://example.com/文档?a=1"), copied)
        assertEquals(1, toasts.size)

        val badAction = BridgeFileHandlers.processIncomingShare(Intent.ACTION_VIEW, "ignored", null, sink)
        assertFalse(badAction)

        assertEquals("报告：版本_1_.pdf", BridgeFileHandlers.sanitizeFilename("报告：版本/1?.pdf"))
        assertEquals("text/plain", BridgeFileHandlers.inferMimeType("notes.md"))
        assertEquals("image/png", BridgeFileHandlers.inferMimeType("pic.PNG"))
        assertEquals("application/pdf", BridgeFileHandlers.inferMimeType("spec.pdf"))
    }

    @Test
    fun atomicCopyWritesViaTempFileAndRejectsUnauthorizedPrivatePaths() {
        val dir = tempFolder.newFolder("copy")
        val target = File(dir, "测试 文件.txt")
        val bytes = BridgeFileHandlers.atomicCopyStreamToFile(ByteArrayInputStream("中文内容-123".toByteArray()), target)
        assertEquals("中文内容-123".toByteArray().size.toLong(), bytes)
        assertEquals("中文内容-123", target.readText())
        assertEquals(listOf("测试 文件.txt"), dir.list()?.toList())

        assertTrue(BridgeFileHandlers.isUnauthorizedPrivatePath("/data/data/com.android.chrome/Cookies"))
        assertTrue(BridgeFileHandlers.isUnauthorizedPrivatePath("/data/user/0/other.app/files/secret"))
        assertTrue(BridgeFileHandlers.isUnauthorizedPrivatePath("/system/build.prop"))
        assertFalse(BridgeFileHandlers.isUnauthorizedPrivatePath("/sdcard/Download/report.pdf"))
        assertFalse(BridgeFileHandlers.isUnauthorizedPrivatePath("content://com.android.providers.downloads.documents/document/42"))
    }
}
