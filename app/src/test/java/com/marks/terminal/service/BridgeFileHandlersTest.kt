package com.marks.terminal.service

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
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

    @Test
    fun stageFileForProvider_stagesExternalFilesIntoSharedCacheAndKeepsAlreadySharedFilesInPlace() {
        val externalDir = tempFolder.newFolder("external")
        val sharedFiles = tempFolder.newFolder("files_shared")
        val sharedCache = tempFolder.newFolder("cache_shared")

        val extFile = File(externalDir, "report 1.pdf").apply { writeText("pdf-body") }
        val staged = BridgeFileHandlers.stageFileForProvider(
            file = extFile,
            allowedDirs = listOf(sharedFiles, sharedCache),
            stageDir = sharedCache,
            nowMs = 1234L,
        )
        assertEquals(sharedCache.canonicalFile, staged.parentFile?.canonicalFile)
        assertEquals("1234-report 1.pdf", staged.name)
        assertEquals("pdf-body", staged.readText())

        val inShared = File(sharedFiles, "clip.png").apply { writeText("png-body") }
        val kept = BridgeFileHandlers.stageFileForProvider(
            file = inShared,
            allowedDirs = listOf(sharedFiles, sharedCache),
            stageDir = sharedCache,
            nowMs = 5678L,
        )
        assertEquals(inShared.canonicalPath, kept.canonicalPath)
    }

    @Test
    fun pickViaSaf_failsFastWhenHostNotInForeground() {
        val launched = java.util.concurrent.atomic.AtomicBoolean(false)
        BridgeFileHandlers.registerSafHost(object : SafHost {
            override fun isForegroundForSaf(): Boolean = false
            override fun launchSafOpen(multiple: Boolean, mimeTypes: Array<String>, onResult: (List<android.net.Uri>) -> Unit) {
                launched.set(true)
                onResult(emptyList())
            }
            override fun launchSafTree(onResult: (List<android.net.Uri>) -> Unit) { launched.set(true); onResult(emptyList()) }
            override fun launchSafCreate(suggestedName: String, mimeType: String, onResult: (List<android.net.Uri>) -> Unit) {
                launched.set(true); onResult(emptyList())
            }
        })
        try {
            val err = runCatching { BridgeFileHandlers.pickViaSaf(emptyList(), timeoutMs = 1_000L) }.exceptionOrNull()
            assertTrue("Expected ERR_UI_BACKGROUND, got $err", err?.message?.contains("ERR_UI_BACKGROUND") == true)
            assertFalse("SAF launcher must not run while backgrounded", launched.get())
        } finally {
            BridgeFileHandlers.registerSafHost(null)
        }
    }

    @Test
    fun pickViaSaf_rejectsConcurrentSecondRequestWithSingleFlight() {
        val started = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        BridgeFileHandlers.registerSafHost(object : SafHost {
            override fun isForegroundForSaf(): Boolean = true
            override fun launchSafOpen(multiple: Boolean, mimeTypes: Array<String>, onResult: (List<android.net.Uri>) -> Unit) {
                started.countDown()
                pool.execute {
                    releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    onResult(listOf(android.net.Uri.parse("content://marks/doc/1")))
                }
            }
            override fun launchSafTree(onResult: (List<android.net.Uri>) -> Unit) = onResult(emptyList())
            override fun launchSafCreate(suggestedName: String, mimeType: String, onResult: (List<android.net.Uri>) -> Unit) = onResult(emptyList())
        })
        try {
            val firstFuture = java.util.concurrent.CompletableFuture.supplyAsync {
                BridgeFileHandlers.pickViaSaf(emptyList(), timeoutMs = 5_000L)
            }
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))

            val secondErr = runCatching {
                BridgeFileHandlers.pickViaSaf(emptyList(), timeoutMs = 1_000L)
            }.exceptionOrNull()
            assertTrue("Expected ERR_BUSY for concurrent pickViaSaf, got $secondErr", secondErr?.message?.contains("ERR_BUSY") == true)

            releaseFirst.countDown()
            assertEquals("content://marks/doc/1", firstFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))

            val nextErr = runCatching {
                BridgeFileHandlers.pickViaSaf(emptyList(), timeoutMs = 1_000L)
            }.exceptionOrNull()
            assertEquals(null, nextErr)
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
            BridgeFileHandlers.registerSafHost(null)
        }
    }
}
