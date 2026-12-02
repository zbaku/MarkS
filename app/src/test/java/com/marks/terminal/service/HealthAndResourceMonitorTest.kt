package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthAndResourceMonitorTest {

    @Test
    fun backoffStopsAtMaxThreeRetriesAndRecoversOnSuccess() {
        val tracker = HealthBackoffTracker(maxRetries = 3)
        assertEquals(HealthStatus.HEALTHY, tracker.status)

        assertEquals(1_000L, tracker.recordFailure())
        assertEquals(HealthStatus.RECOVERING, tracker.status)
        assertEquals(2_000L, tracker.recordFailure())
        assertEquals(4_000L, tracker.recordFailure())
        // 4th attempt exceeds max 3 retries -> stops permanently in FAILED until reset/success.
        assertNull(tracker.recordFailure())
        assertEquals(HealthStatus.FAILED, tracker.status)

        tracker.recordSuccess()
        assertEquals(HealthStatus.HEALTHY, tracker.status)
        assertEquals(0, tracker.consecutiveFailures)
    }

    @Test
    fun enforcesSessionCapAndPowerLockPolicy() {
        assertTrue(ResourceMonitor.canCreateSession(0))
        assertTrue(ResourceMonitor.canCreateSession(15))
        assertFalse(ResourceMonitor.canCreateSession(16))
        assertFalse(ResourceMonitor.canCreateSession(17))

        assertFalse(ResourceMonitor.shouldHoldPowerLocks(0))
        assertTrue(ResourceMonitor.shouldHoldPowerLocks(1))
        assertTrue(ResourceMonitor.shouldHoldPowerLocks(4))

        val warnings = ResourceMonitor.evaluateWarnings(
            sessionCount = 16,
            vtResidentBytes = 200L * 1024L * 1024L,
            freeDiskBytes = 100L * 1024L * 1024L,
            bridgeInFlight = 8,
        )
        assertEquals(4, warnings.size)
    }

    @Test
    fun doctorReportRedactsAllPrivateKeysTokensAndProxyCredentials() {
        val report = HealthProbeReport(
            status = HealthStatus.HEALTHY,
            rootdAlive = true,
            rootdPid = 1234,
            aliveSessions = 2,
            nsOk = true,
            bridgeListening = true,
            rootfsOk = true,
            resolvServers = 2,
            zombieCount = 0,
            resource = ResourceSnapshot(2, 16, 1024L, 0L, 4L * 1024 * 1024, 10L * 1024 * 1024 * 1024, 0),
            recentAudit = listOf("OPENAI_API_KEY=sk-secret-999", "-----BEGIN RSA PRIVATE KEY-----\nABC\n-----END RSA PRIVATE KEY-----"),
            logsSummary = "crash=0 stall=1 app=128B io=64B pty_raw=off(0B) Bearer tok_in_logs",
        )
        val formatted = TerminalHealthMonitor.formatDoctorReport(report, "HTTP_PROXY=http://u:mypass@127.0.0.1:8080")
        assertFalse(formatted.contains("sk-secret-999"))
        assertFalse(formatted.contains("mypass"))
        assertFalse(formatted.contains("ABC\n-----END"))
        assertFalse(formatted.contains("tok_in_logs"))
        assertTrue(formatted.contains("http://***@127.0.0.1:8080"))
        assertTrue(formatted.contains("[REDACTED_PRIVATE_KEY]"))
        assertTrue(formatted.contains("logs=crash=0 stall=1"))
    }

    @Test
    fun foregroundServiceSessionCountPreservesZeroAndRebindWithoutForcingOne() {
        var count = 0
        count = TerminalForegroundService.resolveNextSessionCount(
            action = TerminalForegroundService.ACTION_REBIND_BRIDGE,
            hasCountExtra = false,
            countExtra = 0,
            currentCount = count,
        )
        assertEquals(0, count)
        assertFalse(ResourceMonitor.shouldHoldPowerLocks(count))

        count = TerminalForegroundService.resolveNextSessionCount(
            action = "com.marks.terminal.ACTION_UPDATE",
            hasCountExtra = true,
            countExtra = 2,
            currentCount = count,
        )
        assertEquals(2, count)
        assertTrue(ResourceMonitor.shouldHoldPowerLocks(count))

        count = TerminalForegroundService.resolveNextSessionCount(
            action = TerminalForegroundService.ACTION_REBIND_BRIDGE,
            hasCountExtra = false,
            countExtra = 0,
            currentCount = count,
        )
        assertEquals(2, count)

        count = TerminalForegroundService.resolveNextSessionCount(
            action = "com.marks.terminal.ACTION_UPDATE",
            hasCountExtra = true,
            countExtra = 0,
            currentCount = count,
        )
        assertEquals(0, count)
        assertFalse(ResourceMonitor.shouldHoldPowerLocks(count))
    }
}
