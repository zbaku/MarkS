package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class LogsBridgeHandlerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun status_handlesEmptyMissingDirAndReportsPtyStats() {
        val missingDir = File(tmp.root, "nonexistent/logs")
        val rawEnabled = AtomicBoolean(false)
        val handler = LogsBridgeHandler(
            logsDirProvider = { missingDir },
            isRawIoEnabled = { rawEnabled.get() },
            setRawIoEnabled = { rawEnabled.set(it) },
            ptyStatsProvider = {
                listOf(
                    PtyIoSnapshot(
                        sessionId = 2,
                        rxBytes = 4096L,
                        txBytes = 512L,
                        rxChunks = 10L,
                        txChunks = 4L,
                        readErrors = 0L,
                        writeErrors = 1L,
                        slowWrites = 2L,
                        maxWriteUs = 75_000L,
                        lastErrno = 32,
                    ),
                )
            },
        )

        val out = handler.handleCli(listOf("status"))
        assertTrue(out.contains("raw_pty_recording=off"))
        assertTrue(out.contains("crash_count=0 stall_count=0"))
        assertTrue(out.contains("s2 rx=4096 tx=512 err=1 slow=2"))

        val tailMissing = handler.handleCli(listOf("tail", "app"))
        assertTrue(tailMissing.contains("empty"))
    }

    @Test
    fun tail_picksLatestCrashOrStallAndRedactsSecrets() {
        val logsDir = tmp.newFolder("logs")
        File(logsDir, "app.log").writeText("line1 ok\nline2 Bearer tok_secret_app\n")
        File(logsDir, "crash-20261201-100000.log").writeText("old crash\n")
        val latestCrash = File(logsDir, "crash-20261201-110000.log")
        latestCrash.writeText("new crash http://u:pw99@127.0.0.1:8888\n")
        File(logsDir, "crash-20261201-100000.log").setLastModified(1_000L)
        latestCrash.setLastModified(2_000L)

        val handler = LogsBridgeHandler(
            logsDirProvider = { logsDir },
            isRawIoEnabled = { false },
            setRawIoEnabled = {},
        )

        val appTail = handler.handleCli(listOf("tail", "app", "-n", "2"))
        assertTrue(appTail.contains("line1 ok"))
        assertFalse(appTail.contains("tok_secret_app"))
        assertTrue(appTail.contains("[REDACTED]"))

        val crashTail = handler.handleCli(listOf("tail", "crash", "-n", "10"))
        assertTrue(crashTail.contains("new crash"))
        assertFalse(crashTail.contains("old crash"))
        assertFalse(crashTail.contains("pw99"))
        assertTrue(crashTail.contains("http://***@127.0.0.1:8888"))
    }

    @Test
    fun ioToggleAndClearProtectSecurityAuditLogAndRejectInvalidArgs() {
        val logsDir = tmp.newFolder("logs")
        val audit = File(logsDir, "security-audit.log").apply { writeText("audit keep me\n") }
        val app = File(logsDir, "app.log").apply { writeText("app line\n") }
        val io = File(logsDir, "io.log").apply { writeText("io line\n") }
        val crash = File(logsDir, "crash-20261201-120000.log").apply { writeText("crash\n") }
        val stall = File(logsDir, "stall-20261201-120000.log").apply { writeText("stall\n") }
        val pty = File(logsDir, "pty-io-s1.log").apply { writeText("pty\n") }

        val rawEnabled = AtomicBoolean(false)
        val handler = LogsBridgeHandler(
            logsDirProvider = { logsDir },
            isRawIoEnabled = { rawEnabled.get() },
            setRawIoEnabled = { rawEnabled.set(it) },
        )

        assertEquals("pty_raw_io=off", handler.handleCli(listOf("io", "status")))
        assertEquals("pty_raw_io=on", handler.handleCli(listOf("io", "on")))
        assertTrue(rawEnabled.get())
        assertEquals("pty_raw_io=off", handler.handleCli(listOf("io", "off")))
        assertFalse(rawEnabled.get())

        handler.handleCli(listOf("clear", "crash"))
        assertFalse(crash.exists())
        assertTrue(stall.exists())
        assertTrue(audit.exists())

        handler.handleCli(listOf("clear", "all"))
        assertFalse(app.exists())
        assertFalse(io.exists())
        assertFalse(stall.exists())
        assertFalse(pty.exists())
        assertTrue("security-audit.log must never be deleted by clear", audit.exists())

        val badCmd = runCatching { handler.handleCli(listOf("../etc/passwd")) }.exceptionOrNull()
        assertTrue(badCmd is IllegalArgumentException)
        val badClear = runCatching { handler.handleCli(listOf("clear", "audit")) }.exceptionOrNull()
        assertTrue(badClear is IllegalArgumentException)
        val badTail = runCatching { handler.handleCli(listOf("tail", "../secret")) }.exceptionOrNull()
        assertTrue(badTail is IllegalArgumentException)
    }
}
