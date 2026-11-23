package com.marks.terminal.service

import android.content.Context
import android.os.Environment
import com.marks.terminal.BuildConfig
import com.marks.terminal.state.TerminalAppState
import kotlinx.coroutines.delay
import java.io.File

/**
 * Debug-only automated Stage 4 real-device verification drills (`stage4_drill`,
 * `stage4_verify_reconnect`, `stage4_cleanup`).
 */
object Stage4SelfTestRunner {
    suspend fun run(context: Context, appState: TerminalAppState, action: String): Boolean {
        if (!BuildConfig.DEBUG) return false
        return when (action) {
            "stage4_drill" -> { runDrill(context, appState); true }
            "stage4_verify_reconnect" -> { runVerifyReconnect(context, appState); true }
            "stage4_cleanup" -> { runCleanup(context); true }
            else -> false
        }
    }

    private suspend fun runDrill(context: Context, appState: TerminalAppState) {
        val log = logFile().apply { parentFile?.mkdirs(); writeText("=== STAGE4_DRILL_START ===\n") }
        val sockPath = appState.socketPathValue()
        repeat(50) { if (TerminalForegroundService.isBridgeListening) return@repeat; delay(100L) }
        val health = RootDaemonManager.queryHealth(sockPath)
        pidFile(context).writeText((health?.pid ?: -1).toString())

        val asuCmd = listOf(
            "echo \"ASU_ID=\$(asu -c id)\"",
            "asu -- false; echo \"ASU_FALSE_RC=\$?\"",
            "echo \"ASU_PWD=\$(cd /sdcard && asu -c pwd)\"",
            "timeout -s INT 1 asu -- /system/bin/logcat >/dev/null 2>&1 || true",
            "sleep 0.2",
            "echo \"LOGCAT_ORPHANS=\$(asu -c 'ps -A | grep /system/bin/logcat | grep -v grep | wc -l')\"",
        ).joinToString("; ")
        val asuOut = RootDaemonManager.execCommand(sockPath, asuCmd)

        val pngB64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val bridgeCmd = listOf(
            "printf 'hello-中文-42' | pbcopy",
            "echo \"CLIP_TEXT=\$(pbpaste)\"",
            "printf '%s' '$pngB64' | base64 -d | marks-clip --image",
            "echo \"CLIP_PNG_HEAD=\$(marks-clip -o --image | od -An -tx1 -N4 | tr -d ' \\n')\"",
            "for i in 1 2 3 4 5 6; do (printf \"burst-\$i\" | pbcopy) & (marks-notify --id 42 -t 'MarkS Burst' -c \"Item \$i\") & done; wait",
            "echo \"MEDIA_SCAN=\$(marks-media-scan /sdcard/Claude/03-代码项目/MarkS/.tmp_stage4_drill.log | tr '\\n' ' ')\"",
            "echo \"NOTIFY_RES=\$(marks-notify --id 42 -t 'MarkS Stage4' -c 'Notification test')\"",
            "printf 'file-copy-ok\\n' > /sdcard/.tmp_s4_src.txt",
            "echo \"FILE_COPY=\$(marks-file-copy /sdcard/.tmp_s4_src.txt /tmp/marks-shared/s4_dst.txt)\"",
            "echo \"FILE_INFO=\$(marks-file-info /sdcard/.tmp_s4_src.txt | tr '\\n' ' ')\"",
            "marks-file-copy /system/build.prop /tmp/marks-shared/bad.txt 2>/dev/null; echo \"PRIV_BLOCK_RC=\$?\"",
            "rm -f /sdcard/.tmp_s4_src.txt",
            "DEV_INFO=\$(marks-device-info | tr -d '\\n'); echo \"DEV_INFO=\$DEV_INFO\"",
            "NET_DIAG=\$(marks-net-diag | tr -d '\\n'); echo \"NET_DIAG_OK=\$(printf '%s' \"\$NET_DIAG\" | grep -c dnsServers)\"",
            "echo \"VIBRATE_STATUS=\$(marks-vibrate --status)\"",
            "marks-proxy --set 'http://alice:TopSecret99@127.0.0.1:8888' --scope persistent >/dev/null",
            "echo \"PROXY_STATUS=\$(marks-proxy status | tr '\\n' ' ')\"",
            "marks-proxy --unset --scope all >/dev/null",
            "echo \"RESOLV_HEAD=\$(head -n 3 /etc/resolv.conf | tr '\\n' '|')\"",
            "echo \"DOCTOR_OK=\$(marks-doctor | grep -c 'bridge_sock=true')\"",
        ).joinToString("; ")
        val bridgeOut = RootDaemonManager.execCommand(sockPath, bridgeCmd)
        File(BridgeClipboardAndInfo.sharedDir(context), "s4_dst.txt").delete()

        val fallbackRes = BridgeClipboardAndInfo.stageClipboardPngFallback(
            BridgeClipboardAndInfo.sharedDir(context),
            android.util.Base64.decode(pngB64, android.util.Base64.DEFAULT),
            nowMs = 999888L,
        )
        File(BridgeClipboardAndInfo.sharedDir(context), "clip-999888.png").delete()

        val combined = "$asuOut\n$bridgeOut"
        val pass = combined.contains("uid=0") &&
            !combined.contains("ASU_FALSE_RC=0") &&
            (combined.contains("ASU_PWD=/sdcard") || combined.contains("ASU_PWD=/storage/emulated/0")) &&
            combined.contains("LOGCAT_ORPHANS=0") &&
            combined.contains("CLIP_TEXT=hello-中文-42") &&
            combined.contains("CLIP_PNG_HEAD=89504e47") &&
            combined.contains("NOTIFY_RES=notified id=42") &&
            combined.contains("FILE_COPY=copied ") &&
            combined.contains("PRIV_BLOCK_RC=1") &&
            combined.contains("\"model\":") &&
            !combined.contains("TopSecret99") &&
            combined.contains("http://***@127.0.0.1:8888") &&
            combined.contains("VIBRATE_STATUS=vibrate=disabled") &&
            combined.contains("RESOLV_HEAD=options timeout:1 attempts:2|") &&
            combined.contains("DOCTOR_OK=1") &&
            fallbackRes == "/tmp/marks-shared/clip-999888.png"

        log.appendText(
            "ROOTD_PID=${health?.pid ?: -1}\n$asuOut\n$bridgeOut\nPNG_FALLBACK=$fallbackRes\nSTAGE4_DRILL=${if (pass) "PASS" else "FAIL"}\n",
        )
    }

    private suspend fun runVerifyReconnect(context: Context, appState: TerminalAppState) {
        val log = logFile()
        val sockPath = appState.socketPathValue()
        repeat(50) { if (TerminalForegroundService.isBridgeListening) return@repeat; delay(100L) }
        val prevPid = runCatching { pidFile(context).readText().trim().toInt() }.getOrDefault(-1)
        val healthNow = RootDaemonManager.queryHealth(sockPath)
        val cmdOut = RootDaemonManager.execCommand(
            sockPath,
            "printf 'reconnected-bridge-中文' | pbcopy; echo \"RECONNECT_CLIP=\$(pbpaste)\"; echo \"RECONNECT_DEV=\$(marks-device-info | grep -c androidVersion)\"",
        )
        val pass = prevPid > 0 && healthNow?.pid == prevPid &&
            cmdOut.contains("RECONNECT_CLIP=reconnected-bridge-中文") &&
            cmdOut.contains("RECONNECT_DEV=1")
        log.appendText(
            "=== STAGE4_RECONNECT ===\nPREV_ROOTD_PID=$prevPid NOW_ROOTD_PID=${healthNow?.pid ?: -1}\n$cmdOut\nSTAGE4_RECONNECT=${if (pass) "PASS" else "FAIL"}\n",
        )
    }

    private fun runCleanup(context: Context) {
        pidFile(context).delete()
        logFile().appendText("=== STAGE4_CLEANUP=DONE ===\n")
    }

    private fun pidFile(context: Context): File = File(context.filesDir, "stage4_rootd_pid.txt")
    private fun logFile(): File = File(Environment.getExternalStorageDirectory(), "Claude/03-代码项目/MarkS/.tmp_stage4_drill.log")
}
