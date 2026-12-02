package com.marks.terminal.service

import android.content.Context
import android.os.Environment
import com.marks.terminal.BuildConfig
import com.marks.terminal.state.TerminalAppState
import java.io.File

/**
 * Debug-only Stage 5 real-device verification drill: Reset Type 1 persistence,
 * zero orphan processes, security/audit guardrails, and redacted doctor output.
 */
object Stage5SelfTestRunner {
    suspend fun run(context: Context, appState: TerminalAppState, action: String): Boolean {
        if (!BuildConfig.DEBUG || action != "stage5_drill") return false
        runDrill(context, appState)
        return true
    }

    private fun runDrill(context: Context, appState: TerminalAppState) {
        val log = logFile().apply { parentFile?.mkdirs(); writeText("=== STAGE5_DRILL_START ===\n") }
        val sockPath = appState.socketPathValue()
        val sdCheck = File(Environment.getExternalStorageDirectory(), ".tmp_stage5_sd_check.txt").apply {
            writeText("sdcard-intact-check")
        }

        // 1. Seed marker inside /root persist layer.
        val seedOut = RootDaemonManager.execCommand(sockPath, "printf 'stage5-persist-v1\\n' > /root/.tmp_persist_check.txt && cat /root/.tmp_persist_check.txt")

        // 2. Reset Type 1 (REBUILD_BASE, preserve persist) & assert zero orphan daemon/ns processes mid-reset.
        RootfsInstaller.resetContainer(context, clearPersist = false) {}
        val suBin = RootfsInstaller.findSuBinary()
        val (_, orphanPs) = RootfsInstaller.runSuCommand(suBin, "ps -A | grep -E 'libmarks_rootd|marks-pty|marks-ns-hold' | grep -v grep || true")
        val orphanCount = orphanPs.lines().count { it.isNotBlank() }

        // 3. Re-start daemon & verify /root marker + /sdcard marker survived intact.
        val restarted = RootDaemonManager.ensureDaemonRunning(context)
        val postResetMarker = if (restarted) RootDaemonManager.execCommand(sockPath, "cat /root/.tmp_persist_check.txt || true").trim() else ""
        val sdSurvived = sdCheck.isFile && sdCheck.readText() == "sdcard-intact-check"

        // 4. Security blocklist + path-rejection audit + redacted doctor check.
        val secCmd = listOf(
            "asu -- rm -rf /system/bin 2>&1; echo \"ASU_DESTRUCT_RC=\$?\"",
            "marks-open /data/data/com.android.settings/shared_prefs 2>&1; echo \"OPEN_PRIV_RC=\$?\"",
            "DOCTOR_OUT=\$(marks-doctor); echo \"\$DOCTOR_OUT\"",
        ).joinToString("; ")
        val secOut = RootDaemonManager.execCommand(sockPath, secCmd)
        val ownRoots = listOf(
            context.filesDir.absolutePath,
            runCatching { context.filesDir.canonicalPath }.getOrDefault(context.filesDir.absolutePath),
        ).distinct()
        val (_, rootAuditTail) = RootfsInstaller.runSuCommand(
            suBin,
            "tail -n 5 '${context.filesDir.absolutePath}/run/audit.log' 2>/dev/null || true",
            allowedOwnRoots = ownRoots,
        )
        val bridgeAuditTail = RootSecurityManager.readRecentAudit(File(context.filesDir, "logs/security-audit.log"), 5).joinToString(" | ")

        // Cleanup drill artifacts & re-attach UI sessions.
        RootDaemonManager.execCommand(sockPath, "rm -f /root/.tmp_persist_check.txt")
        sdCheck.delete()
        appState.startOrReconnect(resetContainer = false)

        val pass = seedOut.contains("stage5-persist-v1") &&
            orphanCount == 0 && restarted && postResetMarker == "stage5-persist-v1" && sdSurvived &&
            secOut.contains("ASU_DESTRUCT_RC=126") && secOut.contains("OPEN_PRIV_RC=1") &&
            secOut.contains("marks-doctor (HEALTHY)") && rootAuditTail.contains("HOSTEXEC_BLOCKED") &&
            bridgeAuditTail.contains("BRIDGE_REJECTED")

        log.appendText(
            buildString {
                appendLine("RESET_ORPHANS=$orphanCount DAEMON_RESTARTED=$restarted")
                appendLine("PERSIST_SURVIVED=$postResetMarker SDCARD_SURVIVED=$sdSurvived")
                appendLine("SEC_OUT:\n$secOut")
                appendLine("ROOT_AUDIT=$rootAuditTail")
                appendLine("BRIDGE_AUDIT=$bridgeAuditTail")
                appendLine("STAGE5_DRILL=${if (pass) "PASS" else "FAIL"}")
            },
        )
    }

    private fun logFile(): File = File(Environment.getExternalStorageDirectory(), "Claude/03-代码项目/MarkS/.tmp_stage5_drill.log")
}
