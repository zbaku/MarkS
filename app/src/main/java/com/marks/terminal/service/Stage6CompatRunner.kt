package com.marks.terminal.service

import android.content.Context
import android.os.Environment
import com.marks.terminal.BuildConfig
import com.marks.terminal.state.TerminalAppState
import java.io.File

/**
 * Debug-only Stage 6 live compatibility matrix & resource probe inside Ubuntu container.
 */
object Stage6CompatRunner {
    suspend fun run(context: Context, appState: TerminalAppState, action: String): Boolean {
        if (!BuildConfig.DEBUG) return false
        return when (action) {
            "stage6_compat" -> {
                runCompatProbe(context, appState)
                true
            }
            "apt_probe" -> {
                runAptProbe(context, appState)
                true
            }
            else -> false
        }
    }

    private fun runCompatProbe(context: Context, appState: TerminalAppState) {
        val log = logFile().apply { parentFile?.mkdirs(); writeText("=== STAGE6_COMPAT_START ===\n") }
        val sockPath = appState.socketPathValue()
        RootDaemonManager.ensureDaemonRunning(context)

        val probeCmd = listOf(
            "echo \"OS=\$(grep PRETTY_NAME /etc/os-release | cut -d= -f2 | tr -d '\"')\"",
            "echo \"UNAME=\$(uname -m -r)\"",
            "echo \"LOCALE=\$(locale | grep -E '^(LANG|LC_ALL)=' | tr '\\n' ' ')\"",
            "echo \"BASH=\$(bash --version | head -n1)\"",
            "echo \"APT=\$(apt --version 2>/dev/null | head -n1 || echo missing)\"",
            "echo \"DPKG=\$(dpkg --version 2>/dev/null | head -n1 || echo missing)\"",
            "echo \"USR_LOCAL_BIN_COUNT=\$(ls -1 /usr/local/bin | wc -l)\"",
            "echo \"BRIDGE_VER=\$(marks-bridge --version)\"",
            "for t in python3 pip3 uv node npm gcc g++ clang cmake make rustc cargo java git ssh ssh-keygen tmux vim less man curl tar; do " +
                "if command -v \"\$t\" >/dev/null 2>&1; then " +
                "ver=\$(\"\$t\" --version 2>&1 | head -n1 | tr '\\n' ' '); " +
                "echo \"TOOL \$t=INSTALLED(\$ver)\"; " +
                "else echo \"TOOL \$t=NOT_PREINSTALLED\"; fi; done",
            "printf '\\033[38;2;91;168;255mTRUECOLOR_中文_🚀\\033[0m\\n'",
            "seq 1 10000 | wc -l | awk '{print \"BURST_LINES=\"\$1}'",
            "echo \"DOCTOR_STATUS=\$(marks-doctor | head -n 1)\"",
            "echo \"DEV_INFO=\$(marks-device-info | tr -d '\\n ')\"",
        ).joinToString("; ")
        val out = RootDaemonManager.execCommand(sockPath, probeCmd)

        // Probe Ghostty active sessions & ResourceMonitor metrics.
        val sessions = appState.sessionItems.mapNotNull { appState.ghosttySession(it.id) }
        val res = ResourceMonitor.sample(context, sessions, appState.sessionItems.count { it.alive }, 0)
        log.appendText(
            buildString {
                appendLine(out)
                appendLine("RES_SESSIONS=${res.sessionCount}/${res.maxSessions}")
                appendLine("RES_VT_RESIDENT_BYTES=${res.vtResidentBytes} RES_VT_COMPRESSED_BYTES=${res.vtCompressedBytes}")
                appendLine("RES_PTY_RING_BYTES=${res.estimatedPtyRingBytes} RES_FREE_DISK_MIB=${res.freeDiskBytes / (1024L * 1024L)}")
                appendLine("RES_WARNINGS=${res.warnings}")
                appendLine("STAGE6_COMPAT=${if (out.contains("BRIDGE_VER=marks-bridge proto=2") && out.contains("BURST_LINES=10000")) "PASS" else "FAIL"}")
            },
        )
    }

    private fun runAptProbe(context: Context, appState: TerminalAppState) {
        val log = aptProbeLogFile().apply { parentFile?.mkdirs(); writeText("=== APT_PROBE_START ===\n") }
        val sockPath = appState.socketPathValue()
        RootDaemonManager.ensureDaemonRunning(context)
        val probeCmd = listOf(
            "echo '=== RESOLV ==='",
            "cat /etc/resolv.conf 2>&1 || true",
            "echo '=== APT_CONF ==='",
            "cat /etc/apt/apt.conf.d/99marks-android 2>&1 || true",
            "echo '=== APT_UPDATE ==='",
            "DEBIAN_FRONTEND=noninteractive apt-get update 2>&1; rc_upd=\$?; echo \"APT_UPDATE_RC=\$rc_upd\"",
            "echo '=== NPM_CHECK ==='",
            "apt-cache policy npm 2>&1; DEBIAN_FRONTEND=noninteractive apt-get install -s npm 2>&1; rc_npm=\$?; echo \"NPM_SIM_RC=\$rc_npm\"",
        ).joinToString("; ")
        val out = runCatching { RootDaemonManager.execCommand(sockPath, probeCmd, timeoutMs = 90_000) }
            .getOrElse { t -> "EXEC_ERROR=${t.javaClass.simpleName}: ${t.message}\n" }
        val pass = out.contains("APT_UPDATE_RC=0") && out.contains("NPM_SIM_RC=0")
        log.appendText(
            buildString {
                appendLine(out)
                appendLine("APT_PROBE=${if (pass) "PASS" else "FAIL"}")
            },
        )
    }

    private fun logFile(): File = File(Environment.getExternalStorageDirectory(), "Claude/03-代码项目/MarkS/.tmp_stage6_compat.log")
    private fun aptProbeLogFile(): File = File(Environment.getExternalStorageDirectory(), "Claude/03-代码项目/MarkS/.tmp_apt_probe.log")
}
