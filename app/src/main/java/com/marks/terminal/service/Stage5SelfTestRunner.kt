package com.marks.terminal.service

import android.content.Context
import android.os.Environment
import com.marks.terminal.BuildConfig
import com.marks.terminal.state.TerminalAppState
import java.io.File

/**
 * Debug-only Stage 5 real-device verification drill: verified backup + tamper reject
 * + atomic rollback + Reset Type 1 persistence + security/audit + redacted doctor.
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

        // 1. Seed marker inside /root persist layer and verify backup + SHA-256 verification.
        val seedOut = RootDaemonManager.execCommand(sockPath, "printf 'stage5-persist-v1\\n' > /root/.tmp_persist_check.txt && cat /root/.tmp_persist_check.txt")
        val backupMgr = appState.backupManager
        val manifest = backupMgr.createBackup(BackupScope.FULL_PERSIST)
        val verifyOk = backupMgr.verifyBackup(manifest.id)

        // 2. Tamper test copy & confirm verify/restore rejects before touching persist.
        val tamperId = "${manifest.id}-tamper"
        val origDir = File(context.filesDir, "backups/${manifest.id}")
        val tamperDir = File(context.filesDir, "backups/$tamperId").apply { mkdirs() }
        origDir.copyRecursively(tamperDir, overwrite = true)
        File(tamperDir, "manifest.json").writeText(File(tamperDir, "manifest.json").readText().replace(manifest.id, tamperId))
        val badArc = File(tamperDir, manifest.archiveName)
        val ab = badArc.readBytes().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        badArc.writeBytes(ab)
        val tamperVerify = backupMgr.verifyBackup(tamperId)
        val tamperRestore = backupMgr.restoreBackup(tamperId)

        // 3. Simulated mid-restore failure triggers full rollback preserving persist marker.
        val rollbackRes = backupMgr.restoreBackup(manifest.id) { error("simulated mid-swap crash") }

        // 4. Reset Type 1 (REBUILD_BASE, preserve persist) & assert zero orphan daemon/ns processes mid-reset.
        RootfsInstaller.resetContainer(context, clearPersist = false) {}
        val suBin = RootfsInstaller.findSuBinary()
        val (_, orphanPs) = RootfsInstaller.runSuCommand(suBin, "ps -A | grep -E 'libmarks_rootd|marks-pty|marks-ns-hold' | grep -v grep || true")
        val orphanCount = orphanPs.lines().count { it.isNotBlank() }

        // 5. Re-start daemon & verify /root marker + /sdcard marker survived intact.
        val restarted = RootDaemonManager.ensureDaemonRunning(context)
        val postResetMarker = if (restarted) RootDaemonManager.execCommand(sockPath, "cat /root/.tmp_persist_check.txt || true").trim() else ""
        val sdSurvived = sdCheck.isFile && sdCheck.readText() == "sdcard-intact-check"

        // 6. Security blocklist + path-rejection audit + redacted doctor check.
        val secCmd = listOf(
            "asu -- rm -rf /system/bin 2>&1; echo \"ASU_DESTRUCT_RC=\$?\"",
            "marks-open /data/data/com.android.settings/shared_prefs 2>&1; echo \"OPEN_PRIV_RC=\$?\"",
            "DOCTOR_OUT=\$(marks-doctor); echo \"\$DOCTOR_OUT\"",
        ).joinToString("; ")
        val secOut = RootDaemonManager.execCommand(sockPath, secCmd)
        val (_, rootAuditTail) = RootfsInstaller.runSuCommand(suBin, "tail -n 5 '${context.filesDir.absolutePath}/run/audit.log' 2>/dev/null || true")
        val bridgeAuditTail = RootSecurityManager.readRecentAudit(File(context.filesDir, "logs/security-audit.log"), 5).joinToString(" | ")

        // Cleanup drill artifacts & re-attach UI sessions.
        backupMgr.deleteBackup(manifest.id)
        backupMgr.deleteBackup(tamperId)
        RootDaemonManager.execCommand(sockPath, "rm -f /root/.tmp_persist_check.txt")
        sdCheck.delete()
        appState.startOrReconnect(null)

        val pass = seedOut.contains("stage5-persist-v1") &&
            verifyOk.ok && !tamperVerify.ok && !tamperRestore.ok && !tamperRestore.rolledBack &&
            !rollbackRes.ok && rollbackRes.rolledBack &&
            orphanCount == 0 && restarted && postResetMarker == "stage5-persist-v1" && sdSurvived &&
            secOut.contains("ASU_DESTRUCT_RC=126") && secOut.contains("OPEN_PRIV_RC=1") &&
            secOut.contains("marks-doctor (HEALTHY)") && rootAuditTail.contains("HOSTEXEC_BLOCKED") &&
            bridgeAuditTail.contains("BRIDGE_REJECTED")

        log.appendText(
            buildString {
                appendLine("BACKUP_ID=${manifest.id} BYTES=${manifest.archiveBytes} VERIFY=${verifyOk.ok}")
                appendLine("TAMPER_VERIFY=${tamperVerify.ok} TAMPER_RESTORE=${tamperRestore.ok} ROLLBACK_OK=${!rollbackRes.ok && rollbackRes.rolledBack}")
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
