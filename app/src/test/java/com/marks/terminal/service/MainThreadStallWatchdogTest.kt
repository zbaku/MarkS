package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MainThreadStallWatchdogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun triggersStallReportWhenForegroundBlockedAndRespectsCooldown() {
        val logsDir = tmp.newFolder("logs")
        val posted = AtomicInteger(0)
        val watchdog = MainThreadStallWatchdog(
            logsDir = logsDir,
            probeIntervalMs = 20L,
            stallThresholdMs = 60L,
            cooldownMs = 500L,
            maxFiles = 10,
            postProbe = {
                posted.incrementAndGet()
                true // Simulate blocked main looper: never executes the posted runnable
            },
            stackProvider = { "main@1 blocked at TerminalAppState.kt:123" },
        )

        watchdog.setForeground(true)
        watchdog.start()
        try {
            val deadline = System.currentTimeMillis() + 1_500L
            var stalls: List<File> = emptyList()
            while (System.currentTimeMillis() < deadline) {
                stalls = logsDir.listFiles { _, n -> n.startsWith("stall-") && n.endsWith(".log") }?.toList().orEmpty()
                if (stalls.isNotEmpty()) break
                Thread.sleep(20L)
            }
            assertTrue("expected stall file to be written", stalls.isNotEmpty())
            assertEquals("cooldown should prevent duplicate stall files within 500ms", 1, stalls.size)
            val content = stalls.first().readText()
            assertTrue(content.contains("blocked_ms="))
            assertTrue(content.contains("TerminalAppState.kt:123"))
            assertTrue(posted.get() >= 1)
        } finally {
            watchdog.stop()
        }
    }

    @Test
    fun doesNotTriggerWhenBackgrounded() {
        val logsDir = tmp.newFolder("logs_bg")
        val watchdog = MainThreadStallWatchdog(
            logsDir = logsDir,
            probeIntervalMs = 15L,
            stallThresholdMs = 45L,
            cooldownMs = 100L,
            maxFiles = 10,
            postProbe = { true },
            stackProvider = { "should not dump" },
        )

        watchdog.setForeground(false)
        watchdog.start()
        try {
            Thread.sleep(180L)
            val stalls = logsDir.listFiles { _, n -> n.startsWith("stall-") }?.toList().orEmpty()
            assertTrue("backgrounded app must not emit stall logs", stalls.isEmpty())
        } finally {
            watchdog.stop()
        }
    }

    @Test
    fun prunesStallFilesToMaxAndStopsCleanly() {
        val logsDir = tmp.newFolder("logs_prune")
        val clock = AtomicLong(1_796_120_000_000L)
        val allowRun = AtomicBoolean(true)
        val watchdog = MainThreadStallWatchdog(
            logsDir = logsDir,
            probeIntervalMs = 15L,
            stallThresholdMs = 40L,
            cooldownMs = 100L,
            maxFiles = 10,
            postProbe = { r ->
                if (allowRun.get()) r.run()
                true
            },
            stackProvider = { "stack dump Bearer leak_token_abc" },
            clockMs = { clock.get() },
        )

        repeat(12) { idx ->
            clock.addAndGet(1_000L)
            val f = watchdog.writeStallReport(1200L + idx, "stack dump Bearer leak_token_$idx")
            f?.setLastModified(clock.get())
        }

        val kept = logsDir.listFiles { _, n -> n.startsWith("stall-") && n.endsWith(".log") }?.toList().orEmpty()
        assertEquals(10, kept.size)
        assertFalse(kept.maxByOrNull { it.name }!!.readText().contains("leak_token_"))

        watchdog.setForeground(true)
        watchdog.start()
        Thread.sleep(60L)
        watchdog.stop()
        allowRun.set(false)
        Thread.sleep(100L)
        val afterStop = logsDir.listFiles { _, n -> n.startsWith("stall-") && n.endsWith(".log") }?.toList().orEmpty()
        assertEquals(10, afterStop.size)
    }
}
