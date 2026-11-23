package com.marks.terminal.service

import android.content.Context
import android.os.StatFs
import com.marks.terminal.vt.GhosttySession
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class ResourceSnapshot(
    val sessionCount: Int,
    val maxSessions: Int = ResourceMonitor.MAX_SESSIONS,
    val vtResidentBytes: Long,
    val vtCompressedBytes: Long,
    val estimatedPtyRingBytes: Long,
    val freeDiskBytes: Long,
    val bridgeInFlight: Int,
    val warnings: List<String> = emptyList(),
)

/**
 * Samples runtime VT/PTY/disk/bridge resource metrics and enforces caps & WakeLock policy.
 */
object ResourceMonitor {
    const val MAX_SESSIONS = 16
    const val PTY_RING_BYTES_PER_SESSION = 2L * 1024L * 1024L
    const val WARN_VT_RESIDENT_BYTES = 128L * 1024L * 1024L
    const val WARN_FREE_DISK_BYTES = 256L * 1024L * 1024L

    fun canCreateSession(currentSessionCount: Int): Boolean = currentSessionCount < MAX_SESSIONS

    fun shouldHoldPowerLocks(activeSessions: Int): Boolean = activeSessions > 0

    fun evaluateWarnings(
        sessionCount: Int,
        vtResidentBytes: Long,
        freeDiskBytes: Long,
        bridgeInFlight: Int,
    ): List<String> {
        val list = ArrayList<String>()
        if (sessionCount >= MAX_SESSIONS) list += "会话数已达上限 ($sessionCount/$MAX_SESSIONS)"
        if (vtResidentBytes > WARN_VT_RESIDENT_BYTES) list += "VT 内存较高 (${vtResidentBytes / (1024 * 1024)} MiB)"
        if (freeDiskBytes in 0 until WARN_FREE_DISK_BYTES) list += "磁盘可用空间低于 256 MiB"
        if (bridgeInFlight >= AndroidBridgeServer.DEFAULT_MAX_CONCURRENT) list += "Bridge 并发请求接近饱和 ($bridgeInFlight)"
        return list
    }

    fun sample(context: Context, sessions: List<GhosttySession>, aliveSessionCount: Int, bridgeInFlight: Int): ResourceSnapshot {
        var resBytes = 0L
        var compBytes = 0L
        sessions.forEach { gs ->
            val u = gs.getMemoryUsage()
            if (u != null) {
                resBytes += u.totalResidentBytes
                compBytes += u.primaryCompressedBytes
            }
        }
        val freeBytes = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(-1L)
        val ringBytes = aliveSessionCount.coerceAtLeast(0).toLong() * PTY_RING_BYTES_PER_SESSION
        val warnings = evaluateWarnings(aliveSessionCount, resBytes, freeBytes, bridgeInFlight)
        return ResourceSnapshot(
            sessionCount = aliveSessionCount,
            vtResidentBytes = resBytes,
            vtCompressedBytes = compBytes,
            estimatedPtyRingBytes = ringBytes,
            freeDiskBytes = freeBytes,
            bridgeInFlight = bridgeInFlight,
            warnings = warnings,
        )
    }
}
