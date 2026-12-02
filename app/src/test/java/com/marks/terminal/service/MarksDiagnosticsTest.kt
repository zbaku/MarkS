package com.marks.terminal.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MarksDiagnosticsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        MarksDiagnostics.resetForTest()
    }

    @Test
    fun rollingFileSink_rotatesAtMaxBytesAndRedactsSecrets() {
        val logFile = File(tmp.root, "logs/app.log")
        val sink = RollingFileSink(logFile, maxBytes = 220L, redact = true, enforcePrivatePerm = false)
        assertEquals(512L * 1024L, RollingFileSink(logFile).maxBytes)

        repeat(6) { idx ->
            sink.appendLineSync(
                "row=$idx Bearer secret_tok_$idx http://alice:pw99@127.0.0.1:8888 OPENAI_API_KEY=sk-xyz-$idx " +
                    "-----BEGIN RSA PRIVATE KEY-----\nTOPSECRET\n-----END RSA PRIVATE KEY-----",
            )
        }

        val backup = File(tmp.root, "logs/app.log.1")
        assertTrue("rotated .1 file should exist", backup.isFile)
        assertTrue("active file should exist", logFile.isFile)
        val allText = backup.readText() + "\n" + logFile.readText()
        assertFalse(allText.contains("secret_tok_"))
        assertFalse(allText.contains("pw99"))
        assertFalse(allText.contains("sk-xyz-"))
        assertFalse(allText.contains("TOPSECRET"))
        assertTrue(allText.contains("[REDACTED]"))
        assertTrue(allText.contains("http://***@127.0.0.1:8888"))
        assertTrue(allText.contains("[REDACTED_PRIVATE_KEY]"))

        val tail = sink.readTail(2)
        assertEquals(2, tail.size)
        assertTrue(tail.last().contains("row=5"))
    }

    @Test
    fun appCrashHandler_writesCrashFilePrunesToMaxAndChainsPrevious() {
        val logsDir = tmp.newFolder("logs")
        val clock = AtomicLong(1_796_120_000_000L)
        val prevCount = AtomicInteger(0)
        val handler = AppCrashHandler(
            logsDir = logsDir,
            maxFiles = 10,
            previous = Thread.UncaughtExceptionHandler { _, _ -> prevCount.incrementAndGet() },
            metadataProvider = { "version=2.0.0 proxy=http://u:secretpass@127.0.0.1:9000" },
            clockMs = { clock.get() },
        )

        repeat(12) { i ->
            clock.addAndGet(1_000L)
            val err = IllegalStateException("boom #$i Bearer token_leak_$i")
            val written = handler.writeCrashReport(Thread.currentThread(), err)
            assertNotNull(written)
            written?.setLastModified(clock.get())
        }

        val crashFiles = logsDir.listFiles { _, name ->
            name.startsWith("crash-") && name.endsWith(".log")
        }?.sortedBy { it.name }.orEmpty()
        assertEquals(10, crashFiles.size)

        val newestContent = crashFiles.last().readText()
        assertTrue(newestContent.contains("IllegalStateException"))
        assertTrue(newestContent.contains("boom #11"))
        assertFalse(newestContent.contains("token_leak_11"))
        assertFalse(newestContent.contains("secretpass"))
        assertTrue(newestContent.contains("[REDACTED]"))
        assertTrue(newestContent.contains("http://***@127.0.0.1:9000"))

        handler.uncaughtException(Thread.currentThread(), RuntimeException("chain test"))
        assertEquals(1, prevCount.get())
    }

    @Test
    fun strictModeGuard_classifiesAppVsFrameworkOrigins() {
        val appStack = arrayOf(
            StackTraceElement("android.os.StrictMode", "readDisk", "StrictMode.java", 10),
            StackTraceElement("com.marks.terminal.state.TerminalAppState", "init", "TerminalAppState.kt", 94),
        )
        val frameworkStack = arrayOf(
            StackTraceElement("android.os.StrictMode", "readDisk", "StrictMode.java", 10),
            StackTraceElement("android.app.ActivityThread", "handleLaunchActivity", "ActivityThread.java", 4000),
            StackTraceElement("com.miui.internal.ViewHelper", "check", "ViewHelper.java", 42),
        )

        val oemHookStack = arrayOf(
            StackTraceElement("android.os.StrictMode", "readDisk", "StrictMode.java", 10),
            StackTraceElement("miui.turbosched.TurboSchedMonitorImpl", "checkFileAvailable", "TurboSchedMonitorImpl.java", 722),
            StackTraceElement("android.view.LayoutInflater", "inflate", "LayoutInflater.java", 524),
            StackTraceElement("com.marks.terminal.MainActivity", "onCreate", "MainActivity.kt", 60),
        )

        assertEquals(StrictModeOrigin.APP, StrictModeGuard.classifyStackTrace(appStack))
        assertEquals(StrictModeOrigin.FRAMEWORK, StrictModeGuard.classifyStackTrace(frameworkStack))
        assertEquals(StrictModeOrigin.FRAMEWORK, StrictModeGuard.classifyStackTrace(oemHookStack))

        val formatted = StrictModeGuard.formatViolation(
            kind = "THREAD",
            origin = StrictModeOrigin.APP,
            message = "disk read Bearer secret_abc",
            frames = appStack,
        )
        assertTrue(formatted.contains("origin=APP"))
        assertTrue(formatted.contains("com.marks.terminal.state.TerminalAppState"))
        assertFalse(formatted.contains("secret_abc"))
    }

    @Test
    fun marksDiagnostics_recordsAppAndIoLogsAsynchronouslyAndNotifiesListeners() {
        val logsDir = tmp.newFolder("diag_logs")
        MarksDiagnostics.initForTest(logsDir)

        val listenerEvents = ArrayList<Boolean>()
        val unreg = MarksDiagnostics.registerRawRecordingListener { listenerEvents.add(it) }
        assertFalse(MarksDiagnostics.isRawPtyRecordingEnabled())
        MarksDiagnostics.setRawPtyRecordingEnabled(null, true)
        assertTrue(MarksDiagnostics.isRawPtyRecordingEnabled())
        MarksDiagnostics.setRawPtyRecordingEnabled(null, false)
        assertFalse(MarksDiagnostics.isRawPtyRecordingEnabled())
        assertEquals(listOf(true, false), listenerEvents)
        unreg()

        MarksLog.w("TestComp", "warn with Bearer tok_999", RuntimeException("io fail http://a:pw@127.0.0.1:8080"))
        MarksDiagnostics.recordIoEvent("BRIDGE", "slow_rpc op=doctor elapsed_ms=321 token=OPENAI_API_KEY=sk-123456")
        MarksDiagnostics.flushSync(2_000L)

        val appLog = File(logsDir, "app.log").readText()
        val ioLog = File(logsDir, "io.log").readText()
        assertTrue(appLog.contains("[W] [TestComp]"))
        assertFalse(appLog.contains("tok_999"))
        assertFalse(appLog.contains("pw@"))
        assertTrue(ioLog.contains("[BRIDGE] slow_rpc op=doctor elapsed_ms=321"))
        assertFalse(ioLog.contains("sk-123456"))

        val ptyFile = MarksDiagnostics.ptyIoLogFile(7)
        assertEquals(File(logsDir, "pty-io-s7.log").absolutePath, ptyFile?.absolutePath)
    }
}
