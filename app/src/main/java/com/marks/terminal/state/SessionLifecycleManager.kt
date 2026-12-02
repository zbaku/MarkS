package com.marks.terminal.state

import com.marks.terminal.service.ForegroundInfo
import com.marks.terminal.service.NewSessionResult
import com.marks.terminal.service.ResourceMonitor
import com.marks.terminal.service.RootDaemonManager
import com.marks.terminal.service.RootdSessionInfo
import com.marks.terminal.ui.SessionUiItem
import com.marks.terminal.vt.GhosttyNative
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class SessionState {
    CREATING,
    RUNNING,
    DETACHED,
    ATTACHING,
    CLOSING,
    EXITED_CLEAN,
    EXITED_ABNORMAL,
    DISPOSED,
}

enum class ExitClassification { NORMAL, NONZERO_EXIT, SIGNALED }

data class ManagedSessionRecord(
    val id: Int,
    val uuid: String,
    val pid: Int = 0,
    val cols: Int = 80,
    val rows: Int = 24,
    val state: SessionState = SessionState.DETACHED,
    val customName: String = "",
    val oscTitle: String = "",
    val cwd: String = "/root",
    val fgProcess: String = "bash",
    val exitCode: Int = 0,
    val exitSig: Int = 0,
    val byteSeq: Long = 0L,
    val programState: Int = GhosttyNative.PROGRAM_STATUS_CLEAR,
    val programLabel: String = "",
) {
    val isAlive: Boolean
        get() = state == SessionState.CREATING ||
            state == SessionState.RUNNING ||
            state == SessionState.DETACHED ||
            state == SessionState.ATTACHING

    fun toUiItem(): SessionUiItem = SessionUiItem(
        id = id,
        uuid = uuid,
        pid = pid,
        customName = customName,
        oscTitle = oscTitle,
        cwd = cwd,
        fgProcess = fgProcess,
        alive = isAlive,
        exitCode = exitCode,
        exitSig = exitSig,
        programState = programState,
        programLabel = programLabel,
    )
}

sealed interface SessionLifecycleEvent {
    data class SessionCreated(val id: Int, val uuid: String) : SessionLifecycleEvent
    data class SessionRecovered(val activeId: Int, val totalCount: Int) : SessionLifecycleEvent
    data class SessionAttached(val id: Int) : SessionLifecycleEvent
    data class SessionExited(val id: Int, val classification: ExitClassification, val exitCode: Int, val exitSig: Int) : SessionLifecycleEvent
    data class SessionKilled(val id: Int, val uuid: String) : SessionLifecycleEvent
    data class LastSessionProtected(val id: Int) : SessionLifecycleEvent
}

interface DaemonSessionBackend {
    suspend fun listSessions(): List<RootdSessionInfo>
    suspend fun createSession(cols: Int, rows: Int, title: String): NewSessionResult
    suspend fun queryForegroundInfo(id: Int): ForegroundInfo?
    suspend fun killSession(id: Int)
}

class RootdDaemonSessionBackend(private val sockPath: String) : DaemonSessionBackend {
    override suspend fun listSessions(): List<RootdSessionInfo> = RootDaemonManager.listSessions(sockPath)
    override suspend fun createSession(cols: Int, rows: Int, title: String): NewSessionResult =
        RootDaemonManager.createSessionV2(sockPath, cols, rows, title)

    override suspend fun queryForegroundInfo(id: Int): ForegroundInfo? = RootDaemonManager.queryForegroundInfo(sockPath, id)
    override suspend fun killSession(id: Int) { RootDaemonManager.killSession(sockPath, id) }
}

/**
 * Dual-process session state machine reconciling local UI state with `marks-rootd` truth.
 */
class SessionLifecycleManager(
    private val backend: DaemonSessionBackend,
    private val metaStore: SessionMetaStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val sessionMutex = Mutex()
    private val records = LinkedHashMap<Int, ManagedSessionRecord>()
    var activeSessionId: Int? = null
        private set

    fun classifyExit(exitCode: Int, exitSig: Int): ExitClassification = when {
        exitSig != 0 -> ExitClassification.SIGNALED
        exitCode != 0 -> ExitClassification.NONZERO_EXIT
        else -> ExitClassification.NORMAL
    }

    @Synchronized
    fun snapshotRecords(): List<ManagedSessionRecord> = records.values.filter { it.state != SessionState.DISPOSED }

    @Synchronized
    fun toUiItems(): List<SessionUiItem> = snapshotRecords().map { it.toUiItem() }

    @Synchronized
    fun getRecord(id: Int): ManagedSessionRecord? = records[id]?.takeIf { it.state != SessionState.DISPOSED }

    @Synchronized
    fun setActiveSession(id: Int): Boolean {
        val rec = records[id]?.takeIf { it.state != SessionState.DISPOSED } ?: return false
        activeSessionId = id
        if (rec.uuid.isNotBlank()) {
            metaStore.markActive(rec.uuid, clockMs())
        }
        return true
    }

    @Synchronized
    fun markAttaching(id: Int) {
        records[id]?.let { if (it.isAlive) records[id] = it.copy(state = SessionState.ATTACHING) }
    }

    @Synchronized
    fun markDetached(id: Int) {
        records[id]?.let {
            if (it.state == SessionState.ATTACHING || it.state == SessionState.RUNNING) {
                records[id] = it.copy(state = SessionState.DETACHED)
            }
        }
    }

    @Synchronized
    fun markAttached(id: Int): SessionLifecycleEvent.SessionAttached? {
        val rec = records[id] ?: return null
        if (!rec.isAlive) return null
        records[id] = rec.copy(state = SessionState.RUNNING)
        return SessionLifecycleEvent.SessionAttached(id)
    }

    @Synchronized
    fun markExited(id: Int, exitCode: Int, exitSig: Int): SessionLifecycleEvent.SessionExited? {
        val rec = records[id] ?: return null
        val cls = classifyExit(exitCode, exitSig)
        val nextState = if (cls == ExitClassification.NORMAL) SessionState.EXITED_CLEAN else SessionState.EXITED_ABNORMAL
        if (rec.state == nextState) return null
        records[id] = rec.copy(state = nextState, exitCode = exitCode, exitSig = exitSig)
        return SessionLifecycleEvent.SessionExited(id, cls, exitCode, exitSig)
    }

    @Synchronized
    fun updateMetadata(id: Int, transform: (ManagedSessionRecord) -> ManagedSessionRecord) {
        val rec = records[id] ?: return
        val next = transform(rec)
        records[id] = next
        if (next.uuid.isNotBlank() && next.cwd != rec.cwd) {
            val prev = metaStore.get(next.uuid) ?: SessionMeta(uuid = next.uuid)
            metaStore.put(prev.copy(lastCwd = next.cwd))
        }
    }

    @Synchronized
    fun renameSession(id: Int, customName: String) {
        val rec = records[id] ?: return
        records[id] = rec.copy(customName = customName)
        if (rec.uuid.isNotBlank()) {
            val prev = metaStore.get(rec.uuid) ?: SessionMeta(uuid = rec.uuid)
            metaStore.put(prev.copy(customName = customName))
        }
    }

    @Synchronized
    fun reconcile(daemonList: List<RootdSessionInfo>, fgMap: Map<Int, ForegroundInfo?>): List<SessionLifecycleEvent> {
        val events = ArrayList<SessionLifecycleEvent>()
        val daemonById = daemonList.associateBy { it.id }
        records.keys.retainAll { it in daemonById.keys }

        daemonList.forEach { info ->
            val old = records[info.id]?.takeIf {
                it.uuid == info.uuid || it.uuid.isBlank() || info.uuid.isBlank()
            }
            val saved = if (info.uuid.isNotBlank()) metaStore.get(info.uuid) else null
            val fg = fgMap[info.id]
            val targetState = when {
                !info.alive -> if (classifyExit(info.exitCode, info.exitSig) == ExitClassification.NORMAL) SessionState.EXITED_CLEAN else SessionState.EXITED_ABNORMAL
                old?.state == SessionState.RUNNING -> SessionState.RUNNING
                old?.state == SessionState.ATTACHING -> SessionState.ATTACHING
                old?.state == SessionState.CLOSING -> SessionState.CLOSING
                else -> SessionState.DETACHED
            }
            val next = ManagedSessionRecord(
                id = info.id,
                uuid = info.uuid,
                pid = info.pid,
                cols = info.cols,
                rows = info.rows,
                state = targetState,
                customName = old?.customName?.ifBlank { saved?.customName.orEmpty() } ?: saved?.customName.orEmpty(),
                oscTitle = old?.oscTitle ?: info.title,
                cwd = fg?.cwd ?: old?.cwd ?: saved?.lastCwd ?: "/root",
                fgProcess = fg?.processName ?: old?.fgProcess ?: "bash",
                exitCode = info.exitCode,
                exitSig = info.exitSig,
                byteSeq = info.byteSeq,
                programState = old?.programState ?: GhosttyNative.PROGRAM_STATUS_CLEAR,
                programLabel = old?.programLabel ?: "",
            )
            records[info.id] = next
            if (old != null && old.isAlive && !next.isAlive) {
                events += SessionLifecycleEvent.SessionExited(info.id, classifyExit(info.exitCode, info.exitSig), info.exitCode, info.exitSig)
            }
        }
        val aliveIds = records.values.filter { it.isAlive }.map { it.id }.toSet()
        if (activeSessionId !in aliveIds) {
            val preferredUuid = metaStore.getLastActiveUuid()
            activeSessionId = records.values.firstOrNull { it.isAlive && it.uuid == preferredUuid }?.id
                ?: records.values.firstOrNull { it.isAlive }?.id
                ?: records.keys.firstOrNull()
        }
        return events
    }

    suspend fun ensureInitialSession(cols: Int, rows: Int, preferredFocusId: Int? = null): List<SessionLifecycleEvent> =
        sessionMutex.withLock {
            val existing = backend.listSessions().filter { it.alive }
            if (existing.isNotEmpty()) {
                val fgMap = existing.associate { it.id to backend.queryForegroundInfo(it.id) }
                val events = reconcile(existing, fgMap).toMutableList()
                val target = preferredFocusId?.takeIf { id -> existing.any { it.id == id } } ?: activeSessionId ?: existing.first().id
                setActiveSession(target)
                events += SessionLifecycleEvent.SessionRecovered(target, existing.size)
                return@withLock events
            }
            val created = backend.createSession(cols, rows, "bash")
            val placeholder = RootdSessionInfo(created.id, created.uuid, 0, cols, rows, true, 0, 0, 0L, "bash")
            val events = reconcile(listOf(placeholder), emptyMap()).toMutableList()
            setActiveSession(created.id)
            metaStore.put(SessionMeta(uuid = created.uuid, lastActiveAtMs = clockMs()))
            events += SessionLifecycleEvent.SessionCreated(created.id, created.uuid)
            events
        }

    suspend fun createSession(cols: Int, rows: Int, title: String = "bash"): SessionLifecycleEvent.SessionCreated =
        sessionMutex.withLock {
            val activeCount = synchronized(this) { snapshotRecords().size }
            require(ResourceMonitor.canCreateSession(activeCount)) {
                "已达到最大会话上限 (${ResourceMonitor.MAX_SESSIONS})"
            }
            val created = backend.createSession(cols, rows, title)
            synchronized(this) {
                records[created.id] = ManagedSessionRecord(id = created.id, uuid = created.uuid, cols = cols, rows = rows, state = SessionState.DETACHED, oscTitle = title)
                setActiveSession(created.id)
                metaStore.put(SessionMeta(uuid = created.uuid, lastActiveAtMs = clockMs()))
            }
            SessionLifecycleEvent.SessionCreated(created.id, created.uuid)
        }

    suspend fun killSession(id: Int): SessionLifecycleEvent =
        sessionMutex.withLock {
            val pending = synchronized(this) {
                val visible = snapshotRecords()
                val target = records[id]
                val aliveCount = visible.count { it.isAlive }
                if (visible.size <= 1 || (target?.isAlive == true && aliveCount <= 1)) {
                    null
                } else {
                    val prevState = target?.state
                    if (target != null) {
                        records[id] = target.copy(state = SessionState.CLOSING)
                    }
                    prevState to target?.uuid.orEmpty()
                }
            } ?: return@withLock SessionLifecycleEvent.LastSessionProtected(id)
            val (prevState, uuid) = pending
            try {
                backend.killSession(id)
            } catch (t: Throwable) {
                synchronized(this) {
                    val cur = records[id]
                    if (cur != null && cur.state == SessionState.CLOSING && prevState != null) {
                        records[id] = cur.copy(state = prevState)
                    }
                }
                throw t
            }
            synchronized(this) {
                records.remove(id)
                if (uuid.isNotBlank()) metaStore.remove(uuid)
                if (activeSessionId == id) {
                    activeSessionId = records.values.firstOrNull { it.isAlive }?.id ?: records.keys.firstOrNull()
                    activeSessionId?.let { setActiveSession(it) }
                }
            }
            SessionLifecycleEvent.SessionKilled(id, uuid)
        }

    suspend fun refreshForegroundInfo(): Map<Int, ForegroundInfo?> {
        val ids = synchronized(this) { records.values.filter { it.isAlive }.map { it.id } }
        val updates = LinkedHashMap<Int, ForegroundInfo?>(ids.size)
        for (id in ids) {
            updates[id] = backend.queryForegroundInfo(id)
        }
        synchronized(this) {
            updates.forEach { (id, fg) ->
                if (fg != null) updateMetadata(id) { it.copy(cwd = fg.cwd, fgProcess = fg.processName) }
            }
        }
        return updates
    }

    @Synchronized
    fun clearAllLocal() {
        records.clear()
        activeSessionId = null
    }
}
