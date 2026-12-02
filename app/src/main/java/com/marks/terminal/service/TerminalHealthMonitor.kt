package com.marks.terminal.service

import android.content.Context
import java.io.File

enum class HealthStatus { HEALTHY, DEGRADED, RECOVERING, FAILED }

data class HealthProbeReport(
    val status: HealthStatus,
    val rootdAlive: Boolean,
    val rootdPid: Int,
    val aliveSessions: Int,
    val nsOk: Boolean,
    val bridgeListening: Boolean,
    val rootfsOk: Boolean,
    val resolvServers: Int,
    val zombieCount: Int,
    val resource: ResourceSnapshot,
    val recentAudit: List<String>,
    val logsSummary: String = "",
)

/**
 * Bounded exponential-backoff state tracker (1s -> 2s -> 4s -> FAILED after 3 retries).
 */
class HealthBackoffTracker(
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val scheduleMs: LongArray = DEFAULT_DELAYS_MS,
) {
    var consecutiveFailures: Int = 0
        private set
    var status: HealthStatus = HealthStatus.HEALTHY
        private set

    fun recordSuccess() {
        consecutiveFailures = 0
        status = HealthStatus.HEALTHY
    }

    /** Returns delay in ms before next retry, or null once retries are exhausted (`FAILED`). */
    fun recordFailure(): Long? {
        consecutiveFailures++
        if (consecutiveFailures > maxRetries) {
            status = HealthStatus.FAILED
            return null
        }
        status = HealthStatus.RECOVERING
        val idx = (consecutiveFailures - 1).coerceIn(0, scheduleMs.lastIndex)
        return scheduleMs[idx]
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 3
        val DEFAULT_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L)
    }
}

/**
 * Probes container runtime health (`marks-rootd`, `marks-pty`, namespaces, `app-bridge.sock`,
 * rootfs, resolv.conf, zombies, resources) and produces redacted `marks-doctor` reports.
 */
object TerminalHealthMonitor {

    fun probe(
        context: Context,
        proxyManager: ProxyEnvironmentManager,
        sessionId: String? = null,
        bridgeInFlight: Int = 0,
    ): Pair<HealthProbeReport, String> {
        val sockPath = RootDaemonManager.socketPath(context)
        val health = RootDaemonManager.queryHealth(sockPath)
        val rootdAlive = health != null && health.pid > 0
        val rootfsDir = File(context.filesDir, "rootfs")
        val rootfsHostOk = File(rootfsDir, "usr/bin/bash").exists() || File(rootfsDir, "bin/bash").exists()
        val rootfsContainerOk = rootdAlive && RootDaemonManager.execCommand(sockPath, "[ -x /bin/bash ] && echo ok || true").trim() == "ok"
        val rootfsOk = RootfsInstaller.isInstalled(context.filesDir) && (rootfsHostOk || rootfsContainerOk)
        val resolvFile = File(context.filesDir, "run/net/resolv.conf")
        val resolvServers = if (resolvFile.isFile) resolvFile.readLines().count { it.startsWith("nameserver") } else 0
        val zombieCount = if (rootdAlive) {
            RootDaemonManager.execCommand(sockPath, "ps -eo stat= 2>/dev/null | grep -c '^Z' || true")
                .lines().lastOrNull()?.trim()?.toIntOrNull() ?: 0
        } else 0
        val aliveSessions = health?.aliveSessions ?: 0
        val bridgeOk = TerminalForegroundService.isBridgeListening
        val res = ResourceMonitor.sample(context, emptyList(), aliveSessions, bridgeInFlight)

        val status = when {
            !rootdAlive || !rootfsOk || !bridgeOk -> HealthStatus.DEGRADED
            !(health?.nsOk ?: false) || resolvServers == 0 || zombieCount > 5 -> HealthStatus.DEGRADED
            else -> HealthStatus.HEALTHY
        }

        val auditCandidates = listOf(
            File(context.filesDir, "run/audit.log"),
            File(context.filesDir, "run/host/audit.log"),
            File(context.filesDir, "logs/security-audit.log"),
        ).flatMap { f -> RootSecurityManager.readRecentAudit(f, 5) }.takeLast(8)

        val report = HealthProbeReport(
            status = status,
            rootdAlive = rootdAlive,
            rootdPid = health?.pid ?: -1,
            aliveSessions = aliveSessions,
            nsOk = health?.nsOk ?: false,
            bridgeListening = bridgeOk,
            rootfsOk = rootfsOk,
            resolvServers = resolvServers,
            zombieCount = zombieCount,
            resource = res,
            recentAudit = auditCandidates,
            logsSummary = MarksDiagnostics.buildLogsSummary(File(context.filesDir, "logs")).toDoctorLine(),
        )
        return report to formatDoctorReport(
            report = report,
            rawProxyStatus = proxyManager.formatRedactedStatus(sessionId),
            vibrateEnabled = BridgeClipboardAndInfo.isVibrateEnabled(context),
        )
    }

    fun formatDoctorReport(
        report: HealthProbeReport,
        rawProxyStatus: String,
        vibrateEnabled: Boolean = false,
    ): String {
        val raw = buildString {
            appendLine("marks-doctor (${report.status}):")
            appendLine("  rootd_alive=${report.rootdAlive} rootd_pid=${report.rootdPid} alive_sessions=${report.aliveSessions} ns_ok=${report.nsOk}")
            appendLine("  bridge_sock=${report.bridgeListening} bridge_inflight=${report.resource.bridgeInFlight} rootfs_ok=${report.rootfsOk}")
            appendLine("  resolv_conf_servers=${report.resolvServers} zombies=${report.zombieCount}")
            appendLine("  free_disk_mib=${report.resource.freeDiskBytes / (1024L * 1024L)} pty_ring_mib=${report.resource.estimatedPtyRingBytes / (1024L * 1024L)}")
            appendLine("  vibrate=$vibrateEnabled max_sessions=${report.resource.maxSessions}")
            appendLine("  proxy=${rawProxyStatus.replace('\n', ' ')}")
            if (report.logsSummary.isNotBlank()) {
                appendLine("  logs=${report.logsSummary}")
            }
            if (report.resource.warnings.isNotEmpty()) {
                appendLine("  warnings=${report.resource.warnings.joinToString("; ")}")
            }
            if (report.recentAudit.isNotEmpty()) {
                appendLine("  recent_audit:")
                report.recentAudit.forEach { line -> appendLine("    $line") }
            }
        }.trimEnd()
        return RootSecurityManager.redactSensitive(raw)
    }
}
