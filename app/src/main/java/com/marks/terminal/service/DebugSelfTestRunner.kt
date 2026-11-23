package com.marks.terminal.service

import android.content.Context
import android.os.Environment
import com.marks.terminal.BuildConfig
import com.marks.terminal.state.GhosttySearchBackend
import com.marks.terminal.state.GhosttyVtRecoverySession
import com.marks.terminal.state.SessionLifecycleEvent
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.vt.GhosttySession
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
private data class SavedSessionRecord(val id: Int, val uuid: String, val pid: Int)

@Serializable
private data class Stage3DrillState(
    val rootdPid: Int,
    val primaryId: Int,
    val s2Id: Int,
    val setsidId: Int,
    val sessions: List<SavedSessionRecord>,
)

/**
 * Debug-only automated Stage 3 verification drills driven via MainActivity intent extras.
 */
object DebugSelfTestRunner {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    suspend fun run(context: Context, appState: TerminalAppState, action: String) {
        if (!BuildConfig.DEBUG) return
        if (Stage4SelfTestRunner.run(context, appState, action)) return
        if (Stage5SelfTestRunner.run(context, appState, action)) return
        if (Stage6CompatRunner.run(context, appState, action)) return
        when (action) {
            "stage3_drill" -> runStage3Drill(context, appState)
            "stage3_verify_reattach" -> runStage3VerifyReattach(context, appState)
            "stage3_cleanup" -> runStage3Cleanup(context, appState)
            "stage3_reset_daemon" -> {
                RootDaemonManager.execCommand(appState.socketPathValue(), "pkill -9 -f 'sleep 30[01]' || true")
                RootfsInstaller.gracefulStopDaemon(context, killSessions = true)
                appState.startOrReconnect(null)
            }
        }
    }

    private suspend fun runStage3Drill(context: Context, appState: TerminalAppState) {
        delay(450L)
        val log = logFile()
        log.parentFile?.mkdirs()
        log.writeText("=== STAGE3_DRILL_START ===\n")
        val sockPath = appState.socketPathValue()
        val primaryId = appState.activeSessionId ?: error("no active session")
        val gs1 = appState.ghosttySession(primaryId) ?: error("no attached GhosttySession")

        // 1. Feed 12,000 CJK + mixed-case lines without marker collision.
        val cmd = "seq 1 12000 | awk '{printf \"ROW_%05d_中文匹配_%s\\n\", \$1, (\$1%2==0?\"Alpha\":\"alpha\")}' && printf '__MARKS_%s__\\n' 'GEN_DONE'\n"
        gs1.writeBytes(cmd.toByteArray())
        val foundGen = waitForSearchMarker(gs1, "__MARKS_GEN_DONE__", timeoutMs = 12_000L)
        val memBefore = gs1.getMemoryUsage()
        val compressOutcome = appState.scrollbackManager.maybeCompressIncremental(GhosttyVtRecoverySession(gs1))
        val memAfter = gs1.getMemoryUsage()

        // 2. CJK + case-sensitive search test.
        val searchBackend = GhosttySearchBackend(gs1)
        appState.searchController.open(searchBackend)
        appState.searchController.updateQuery("中文匹配", searchBackend)?.join()
        val cjkTotal = appState.searchController.snapshot.total
        appState.searchController.updateQuery("Alpha", searchBackend)?.join()
        val ciTotal = appState.searchController.snapshot.total
        appState.searchController.toggleCaseSensitive(searchBackend)?.join()
        val csTotal = appState.searchController.snapshot.total
        appState.searchController.close(searchBackend)

        // 3. VT Snapshot encode -> save -> load -> restore roundtrip.
        val byteSeq1 = RootDaemonManager.listSessions(sockPath).firstOrNull { it.id == primaryId }?.byteSeq ?: 0L
        val encoded = gs1.encodeSnapshot()
        val primaryUuid = appState.sessionItems.firstOrNull { it.id == primaryId }?.uuid ?: "primary"
        val snapSaved = encoded != null && appState.scrollbackManager.saveSnapshot(
            primaryUuid, appState.terminalCols, appState.terminalRows, byteSeq1, encoded,
        )
        val loaded = appState.scrollbackManager.loadSnapshot(primaryUuid)
        var snapRestoredMatch = 0
        if (loaded != null) {
            val probe = GhosttySession(9001, loaded.cols, loaded.rows)
            try {
                if (probe.restoreSnapshot(loaded.payload) && probe.searchStart("ROW_12000", true)) {
                    repeat(20) {
                        val step = probe.searchStep() ?: return@repeat
                        snapRestoredMatch = step[1]
                        if (step[0] == 2) return@repeat
                    }
                }
            } finally {
                probe.close()
            }
        }

        // 4. Spawn S2 (background sleep 300) and S3 (setsid sleep 301).
        val s2Id = appState.createSessionAwait("bash") ?: error("create s2 failed")
        appState.renameSession(s2Id, "drill-s2")
        appState.ghosttySession(s2Id)?.writeBytes("sleep 300 >/dev/null 2>&1 &\n".toByteArray())

        val s3Id = appState.createSessionAwait("bash") ?: error("create s3 failed")
        appState.renameSession(s3Id, "drill-setsid")
        appState.ghosttySession(s3Id)?.writeBytes("setsid sleep 301 >/dev/null 2>&1 </dev/null &\n".toByteArray())

        delay(500L)
        val psOut = RootDaemonManager.execCommand(sockPath, "ps -eo pid,ppid,pgid,sid,args | grep -E 'sleep 30[01]' | grep -v grep || true")
        val health = RootDaemonManager.queryHealth(sockPath)
        val sessions = RootDaemonManager.listSessions(sockPath).filter { it.alive }
        val savedSnaps = appState.saveAllSnapshotsNow()

        val state = Stage3DrillState(
            rootdPid = health?.pid ?: -1,
            primaryId = primaryId,
            s2Id = s2Id,
            setsidId = s3Id,
            sessions = sessions.map { SavedSessionRecord(it.id, it.uuid, it.pid) },
        )
        stateFile(context).writeText(json.encodeToString(state))

        val ok = foundGen && cjkTotal >= 1000 && ciTotal > csTotal && csTotal > 0 &&
            snapSaved && snapRestoredMatch >= 1 && sessions.size >= 3 &&
            psOut.contains("sleep 300") && psOut.contains("sleep 301")
        log.appendText(
            buildString {
                append("DRILL_FOUND_GEN=$foundGen\n")
                append("MEM_BEFORE=${memBefore?.totalResidentBytes ?: -1} MEM_AFTER=${memAfter?.totalResidentBytes ?: -1} COMPRESS=$compressOutcome\n")
                append("SEARCH_CJK_TOTAL=$cjkTotal SEARCH_CI=$ciTotal SEARCH_CS=$csTotal\n")
                append("SNAP_BYTES=${encoded?.size ?: -1} SNAP_SAVED=$snapSaved SNAP_RESTORE_MATCH=$snapRestoredMatch\n")
                append("ROOTD_PID=${health?.pid ?: -1} ALIVE_SESSIONS=${sessions.size} SAVED_SNAPS=$savedSnaps\n")
                append("PS_BEFORE:\n$psOut\n")
                append("STAGE3_DRILL=${if (ok) "PASS" else "FAIL"}\n")
            },
        )
        val shut = RootDaemonManager.shutdownDaemon(sockPath)
        log.appendText("ROOTD_SHUTDOWN_AFTER_DRILL=$shut\n")
    }

    private suspend fun runStage3VerifyReattach(context: Context, appState: TerminalAppState) {
        val log = logFile()
        val sFile = stateFile(context)
        if (!sFile.isFile) {
            log.appendText("STAGE3_VERIFY=FAIL reason=missing_state_file\n")
            return
        }
        val prev = json.decodeFromString<Stage3DrillState>(sFile.readText())
        val sockPath = appState.socketPathValue()
        val healthAfter = RootDaemonManager.queryHealth(sockPath)
        val listAfter = RootDaemonManager.listSessions(sockPath).filter { it.alive }
        val reattachedCountBeforeKill = appState.sessionItems.size
        val pidsPreserved = prev.sessions.all { old -> listAfter.any { it.id == old.id && it.uuid == old.uuid && it.pid == old.pid } }
        val setsidItem = appState.sessionItems.firstOrNull { it.id == prev.setsidId }
        val renamePreserved = setsidItem?.customName == "drill-setsid"
        val psBeforeKill = RootDaemonManager.execCommand(sockPath, "ps -eo pid,ppid,pgid,sid,args | grep -E 'sleep 30[01]' | grep -v grep || true")

        val killEvt = appState.killSessionAwait(prev.setsidId)
        delay(400L)
        val psAfterKill = RootDaemonManager.execCommand(sockPath, "ps -eo pid,ppid,pgid,sid,args | grep -E 'sleep 30[01]' | grep -v grep || true")
        val listAfterKill = RootDaemonManager.listSessions(sockPath).filter { it.alive }

        val setsidGone = !psAfterKill.contains("sleep 301") && psAfterKill.contains("sleep 300")
        val rootdNewPid = (healthAfter?.pid ?: -1) > 0 && healthAfter?.pid != prev.rootdPid
        val ok = reattachedCountBeforeKill >= 3 && pidsPreserved && renamePreserved && setsidGone && rootdNewPid &&
            killEvt is SessionLifecycleEvent.SessionKilled && listAfterKill.size == listAfter.size - 1
        log.appendText(
            buildString {
                append("=== STAGE3_VERIFY_REATTACH ===\n")
                append("ROOTD_PID_BEFORE=${prev.rootdPid} ROOTD_PID_AFTER=${healthAfter?.pid ?: -1} ROOTD_NEW_PID=$rootdNewPid\n")
                append("REATTACHED_SESSIONS=$reattachedCountBeforeKill PIDS_PRESERVED=$pidsPreserved RENAME_PRESERVED=$renamePreserved\n")
                append("PS_REATTACH:\n$psBeforeKill\n")
                append("PS_AFTER_KILL_SETSID:\n$psAfterKill\n")
                append("KILL_EVENT=${killEvt.javaClass.simpleName} SETS_GONE_300_ALIVE=$setsidGone REMAINING=${listAfterKill.size}\n")
                append("STAGE3_VERIFY=${if (ok) "PASS" else "FAIL"}\n")
            },
        )
    }

    private suspend fun runStage3Cleanup(context: Context, appState: TerminalAppState) {
        val sockPath = appState.socketPathValue()
        RootDaemonManager.execCommand(sockPath, "pkill -f 'sleep 30[01]' || true")
        val ids = RootDaemonManager.listSessions(sockPath).filter { it.alive }.map { it.id }
        ids.drop(1).forEach { id -> appState.killSessionAwait(id) }
        stateFile(context).delete()
        logFile().appendText("=== STAGE3_CLEANUP=DONE ===\n")
    }

    private suspend fun waitForSearchMarker(gs: GhosttySession, marker: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (gs.searchStart(marker, true)) {
                repeat(40) {
                    val res = gs.searchStep() ?: return@repeat
                    if (res[1] >= 1) { gs.searchClear(); return true }
                    if (res[0] == 2) return@repeat
                }
                gs.searchClear()
            }
            delay(150L)
        }
        return false
    }

    private fun stateFile(context: Context): File = File(context.filesDir, "stage3_drill_state.json")
    private fun logFile(): File = File(Environment.getExternalStorageDirectory(), "Claude/03-代码项目/MarkS/.tmp_stage3_drill.log")
}
