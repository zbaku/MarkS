package com.marks.terminal.state

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.TypedValue
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.marks.terminal.BuildConfig
import com.marks.terminal.service.BridgeClipboardAndInfo
import com.marks.terminal.service.DebugSelfTestRunner
import com.marks.terminal.service.LogsBridgeHandler
import com.marks.terminal.service.LogsSummary
import com.marks.terminal.service.MarksDiagnostics
import com.marks.terminal.service.MarksLog
import com.marks.terminal.service.RootDaemonManager
import com.marks.terminal.service.RootdSessionInfo
import com.marks.terminal.service.RootfsInstaller
import com.marks.terminal.service.TerminalForegroundService
import com.marks.terminal.ui.ExtraKeyAction
import com.marks.terminal.ui.SessionUiItem
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import com.marks.terminal.ui.terminal.SelectionAnchorRect
import com.marks.terminal.vt.CursorEffect
import com.marks.terminal.vt.CursorShape
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalTheme
import com.marks.terminal.vt.ThemeAppearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal inline fun <S> attachOrReuseSession(
    id: Int,
    uuid: String,
    sessionMap: MutableMap<Int, S>,
    sessionUuidMap: MutableMap<Int, String>,
    isAlive: (S) -> Boolean,
    closeSession: (S) -> Unit,
    attachNew: () -> S?,
    onAttached: (Int) -> Unit = {},
    onDetached: (Int) -> Unit = {},
): S? {
    val existing = sessionMap[id]
    if (existing != null) {
        if (sessionUuidMap[id] == uuid && isAlive(existing)) {
            onAttached(id)
            return existing
        }
        sessionMap.remove(id, existing)
        sessionUuidMap.remove(id)
        runCatching { closeSession(existing) }
    }
    val fresh = attachNew()
    if (fresh != null) {
        sessionMap[id] = fresh
        sessionUuidMap[id] = uuid
        onAttached(id)
        return fresh
    }
    onDetached(id)
    return null
}

internal fun resolveSnapshotDims(
    sessionCols: Int,
    sessionRows: Int,
    recordCols: Int,
    recordRows: Int,
    fallbackCols: Int,
    fallbackRows: Int,
): Pair<Int, Int> = when {
    sessionCols > 0 && sessionRows > 0 -> sessionCols to sessionRows
    recordCols > 0 && recordRows > 0 -> recordCols to recordRows
    else -> fallbackCols.coerceAtLeast(1) to fallbackRows.coerceAtLeast(1)
}

internal fun launchExclusiveOp(
    scope: CoroutineScope,
    mutex: Mutex,
    onBusy: () -> Unit,
    onBusyChanged: (Boolean) -> Unit,
    block: suspend () -> Unit,
): Boolean {
    if (!scope.coroutineContext.isActive) return false
    val owner = Any()
    if (!mutex.tryLock(owner)) {
        onBusy()
        return false
    }
    val released = AtomicBoolean(false)
    fun release() {
        if (released.compareAndSet(false, true)) {
            try {
                onBusyChanged(false)
            } finally {
                mutex.unlock(owner)
            }
        }
    }
    onBusyChanged(true)
    return try {
        val job = scope.launch {
            try {
                block()
            } finally {
                release()
            }
        }
        job.invokeOnCompletion { release() }
        if (!scope.coroutineContext.isActive) {
            release()
        }
        true
    } catch (t: Throwable) {
        release()
        throw t
    }
}

internal sealed interface SessionReconnectOutcome<out T> {
    data class Reattached<T>(val session: T) : SessionReconnectOutcome<T>
    data object AlreadyAttached : SessionReconnectOutcome<Nothing>
    data class Exited(val exitCode: Int, val exitSig: Int) : SessionReconnectOutcome<Nothing>
    data object Detached : SessionReconnectOutcome<Nothing>
}

internal suspend fun <T> executeBoundedSessionReconnect(
    backoffDelaysMs: LongArray = longArrayOf(0L, 150L, 500L, 1500L),
    isAlreadyAttached: () -> Boolean,
    queryDaemonInfo: suspend () -> RootdSessionInfo?,
    tryAttach: suspend (RootdSessionInfo) -> T?,
    delayFn: suspend (Long) -> Unit = { delay(it) },
): SessionReconnectOutcome<T> {
    var lastAlive = false
    for (waitMs in backoffDelaysMs) {
        if (waitMs > 0L) delayFn(waitMs)
        if (isAlreadyAttached()) return SessionReconnectOutcome.AlreadyAttached
        var info = queryDaemonInfo()
        if (info == null) {
            delayFn(60L)
            if (isAlreadyAttached()) return SessionReconnectOutcome.AlreadyAttached
            info = queryDaemonInfo()
        }
        if (info == null) {
            return SessionReconnectOutcome.Exited(0, 0)
        }
        if (!info.alive) {
            return SessionReconnectOutcome.Exited(info.exitCode, info.exitSig)
        }
        lastAlive = true
        val attached = tryAttach(info)
        if (attached != null) {
            return SessionReconnectOutcome.Reattached(attached)
        }
    }
    return if (lastAlive) SessionReconnectOutcome.Detached else SessionReconnectOutcome.Exited(0, 0)
}

private class LazyPrefsSessionMetaStore(
    prefsProvider: () -> android.content.SharedPreferences,
) : SessionMetaStore {
    private val delegate by lazy { SharedPreferencesSessionMetaStore(prefsProvider()) }
    override fun get(uuid: String): SessionMeta? = delegate.get(uuid)
    override fun put(meta: SessionMeta) = delegate.put(meta)
    override fun remove(uuid: String) = delegate.remove(uuid)
    override fun loadAll(): Map<String, SessionMeta> = delegate.loadAll()
    override fun getLastActiveUuid(): String? = delegate.getLastActiveUuid()
    override fun setLastActiveUuid(uuid: String?) = delegate.setLastActiveUuid(uuid)
    override fun markActive(uuid: String, activeAtMs: Long) = delegate.markActive(uuid, activeAtMs)
    override fun pruneExcept(activeUuids: Set<String>) = delegate.pruneExcept(activeUuids)
}

@Stable
class TerminalAppState(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val prefs by lazy { context.applicationContext.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE) }
    private val resolvedFilesDir: File = MarksDiagnostics.cachedFilesDir ?: context.filesDir
    private val sockPath = File(resolvedFilesDir, "run/rootd.sock").absolutePath
    private val sessionMap = ConcurrentHashMap<Int, GhosttySession>()
    private val sessionUuidMap = ConcurrentHashMap<Int, String>()
    private data class PtyResizeSpec(val sessionId: Int, val cols: Int, val rows: Int, val wPx: Int, val hPx: Int)
    private val ptyResizeMutex = Mutex()
    private val bootOpMutex = Mutex()
    private val snapshotIoMutex = Mutex()
    private val snapshotSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionAttachMutex = Mutex()
    private val reconnectingIds = ConcurrentHashMap.newKeySet<Int>()
    private val desiredPtyResize = AtomicReference<PtyResizeSpec?>(null)
    private var terminalViewRef: GhosttyTerminalView? = null
    private var toastJob: Job? = null
    private var pendingDebugView: String? = null
    private var pendingDebugAction: String? = null
    private var pendingFocusSessionId: Int? = null
    private var prefsHydrated = false
    private var viewportState by mutableStateOf(ScrollViewportState())

    val scrollbackManager = TerminalScrollbackManager(File(resolvedFilesDir, "vt_snapshots"))
    val lifecycleManager = SessionLifecycleManager(RootdDaemonSessionBackend(sockPath), LazyPrefsSessionMetaStore { prefs })

    var bootStatus by mutableStateOf("正在初始化 MarkS...")
    var bootError by mutableStateOf<String?>(null)
    var isReady by mutableStateOf(false)
    var isHeavyBootWork by mutableStateOf(false)
        private set
    var isContainerBusy by mutableStateOf(false)
    val sessionItems = mutableStateListOf<SessionUiItem>()
    var activeSessionId by mutableStateOf<Int?>(null)
    var ctrlActive by mutableStateOf(false)
    var altActive by mutableStateOf(false)
    private val initialAdaptiveFontSizeSp = computeAdaptiveDefaultFontSize(context)
    var fontSizeSp by mutableFloatStateOf(initialAdaptiveFontSizeSp)
    var terminalCols by mutableIntStateOf(estimateGrid(context, initialAdaptiveFontSizeSp).first)
    var terminalRows by mutableIntStateOf(estimateGrid(context, initialAdaptiveFontSizeSp).second)

    private val unregisterRawIoListener: () -> Unit = MarksDiagnostics.registerRawRecordingListener { enabled ->
        if (scope.coroutineContext.isActive) {
            scope.launch(Dispatchers.Main) { rawPtyRecording = enabled }
        }
        applyRawIoRecordingToActiveSessions(enabled)
    }

    init {
        MarksDiagnostics.registerPtyStatsProvider {
            sessionMap.values.mapNotNull { runCatching { it.getIoStats() }.getOrNull() }
        }
    }

    var showSettings by mutableStateOf(false)
    var vibrationEnabled by mutableStateOf(false)
        private set
    var rawPtyRecording by mutableStateOf(MarksDiagnostics.isRawPtyRecordingEnabled())
        private set
    var logsSummary by mutableStateOf<LogsSummary?>(null)
    var isRootdHealthy by mutableStateOf(true)
    var isBridgeListeningUi by mutableStateOf(false)
    var debugBootPreview by mutableStateOf<String?>(null)
    var selectionAnchor by mutableStateOf(SelectionAnchorRect())
    var isScrolledOffBottom by mutableStateOf(false)
        private set
    var toastMessage by mutableStateOf<String?>(null)
    var themeAppearance by mutableStateOf(ThemeAppearance())
        private set
    val terminalTheme: TerminalTheme get() = themeAppearance.theme
    var initialOpenThemeSettings by mutableStateOf(false)
        private set

    fun socketPathValue(): String = sockPath
    fun ghosttySession(id: Int): GhosttySession? = sessionMap[id]
    fun bindTerminalView(view: GhosttyTerminalView) {
        terminalViewRef = view
        view.setThemeAppearance(themeAppearance)
        activeSessionId?.let { view.attachSession(sessionMap[it]) }
    }

    fun startOrReconnect(resetContainer: Boolean = false) {
        launchExclusiveContainerOp {
            startOrReconnectLocked(resetContainer)
        }
    }

    private fun launchExclusiveContainerOp(block: suspend () -> Unit) {
        launchExclusiveOp(
            scope = scope,
            mutex = bootOpMutex,
            onBusy = { showToast("操作正在进行中") },
            onBusyChanged = { busy -> isContainerBusy = busy },
            block = block,
        )
    }

    private suspend fun startOrReconnectLocked(resetContainer: Boolean) {
        isReady = false
        bootError = null
        isHeavyBootWork = resetContainer
        try {
            withContext(Dispatchers.IO) {
                if (!prefsHydrated) {
                    val loadedSp = initAndResolveFontSize(context, prefs)
                    val est = estimateGrid(context, loadedSp)
                    val loadedCols = prefs.getInt("full_cols", est.first)
                    val loadedRows = prefs.getInt("full_rows", est.second)
                    val loadedVibrate = BridgeClipboardAndInfo.isVibrateEnabled(context)
                    val loadedRawIo = MarksDiagnostics.isRawPtyRecordingEnabled()
                    val loadedTheme = TerminalTheme.resolve(prefs.getString(KEY_SELECTED_THEME, null))
                    val loadedShape = CursorShape.fromId(prefs.getString(KEY_CURSOR_SHAPE, null))
                        ?: loadedTheme.defaultCursorShape
                    val loadedEffect = CursorEffect.fromId(prefs.getString(KEY_CURSOR_EFFECT, null))
                        ?: loadedTheme.defaultCursorEffect
                    val loadedOled = prefs.getBoolean(KEY_PURE_BLACK_OLED, false)
                    val loadedAppearance = ThemeAppearance(
                        theme = loadedTheme,
                        cursorShape = loadedShape,
                        cursorEffect = loadedEffect,
                        pureBlackOled = loadedOled,
                    )
                    prefsHydrated = true
                    withContext(Dispatchers.Main) {
                        fontSizeSp = loadedSp
                        terminalCols = loadedCols
                        terminalRows = loadedRows
                        vibrationEnabled = loadedVibrate
                        rawPtyRecording = loadedRawIo
                        themeAppearance = loadedAppearance
                        terminalViewRef?.setThemeAppearance(loadedAppearance)
                        terminalViewRef?.setFontSizeSp(loadedSp)
                    }
                }
                if (!resetContainer && RootfsInstaller.needsInstallOrBootstrap(context.filesDir)) {
                    withContext(Dispatchers.Main) { isHeavyBootWork = true }
                }
                if (resetContainer) performResetOnIo() else RootfsInstaller.ensureInstalled(context) { updateBootStatus(it) }
                updateBootStatus("正在启动 marks-rootd 守护进程...")
                check(RootDaemonManager.ensureDaemonRunning(context)) { "marks-rootd 未能在 rootd.sock 上正常响应" }
                lifecycleManager.ensureInitialSession(terminalCols, terminalRows, pendingFocusSessionId)
                pendingFocusSessionId = null
                val records = lifecycleManager.snapshotRecords()
                val recById = records.associateBy { it.id }
                sessionMap.keys.toList().forEach { sid ->
                    val existing = sessionMap[sid]
                    val rec = recById[sid]
                    if (existing == null || rec == null || sessionUuidMap[sid] != rec.uuid || !existing.isSocketAlive()) {
                        sessionMap.remove(sid)?.let { runCatching { it.close() } }
                        sessionUuidMap.remove(sid)
                    }
                }
                records.forEach { rec -> attachSessionWithRecovery(rec.id, rec.uuid, rec.byteSeq) }
            }
            syncUiSessions()
            activeSessionId?.let { terminalViewRef?.attachSession(sessionMap[it]) }
            updateForegroundNotification()
            isHeavyBootWork = false
            isReady = true
            pendingDebugView?.let { v -> pendingDebugView = null; applyDebugView(v) }
            pendingDebugAction?.let { a -> pendingDebugAction = null; scope.launch(Dispatchers.IO) { DebugSelfTestRunner.run(context, this@TerminalAppState, a) } }
        } catch (t: Throwable) {
            MarksLog.e("TerminalAppState", "startOrReconnectLocked failed", t)
            isHeavyBootWork = false
            bootError = t.message ?: t.javaClass.simpleName
        }
    }

    private suspend fun performResetOnIo() {
        closeAllLocalSessions(); lifecycleManager.clearAllLocal()
        withContext(Dispatchers.Main) { sessionItems.clear(); activeSessionId = null }
        RootfsInstaller.resetContainer(context, clearPersist = true) { updateBootStatus(it) }
    }

    private fun attachSessionWithRecovery(id: Int, uuid: String, daemonByteSeq: Long): GhosttySession? =
        attachOrReuseSession(
            id = id,
            uuid = uuid,
            sessionMap = sessionMap,
            sessionUuidMap = sessionUuidMap,
            isAlive = { it.isSocketAlive() },
            closeSession = { it.close() },
            attachNew = {
                lifecycleManager.markAttaching(id)
                var current = buildGhosttySession(id)
                val result = scrollbackManager.attachWithRecovery(
                    session = GhosttyVtRecoverySession(current),
                    sockPath = sockPath,
                    uuid = uuid,
                    cols = terminalCols,
                    rows = terminalRows,
                    daemonByteSeq = daemonByteSeq,
                    resetForCleanFallback = {
                        current.close()
                        current = buildGhosttySession(id)
                        GhosttyVtRecoverySession(current)
                    },
                )
                if (result.attached) {
                    current
                } else {
                    current.close()
                    null
                }
            },
            onAttached = { lifecycleManager.markAttached(it) },
            onDetached = { lifecycleManager.markDetached(it) },
        )

    private fun buildGhosttySession(id: Int): GhosttySession {
        val session = GhosttySession(id, terminalCols, terminalRows)
        session.setColors(themeAppearance)
        if (MarksDiagnostics.isRawPtyRecordingEnabled()) {
            session.setRawIoLogPath(MarksDiagnostics.ptyIoLogFile(id)?.absolutePath)
        }
        return session.apply {
            onTitleChanged = { t -> scope.launch(Dispatchers.Main) { lifecycleManager.updateMetadata(id) { it.copy(oscTitle = t) }; syncUiSessions() } }
            onPwdChanged = { p -> val c = parseOscPwd(p); scope.launch(Dispatchers.Main) { lifecycleManager.updateMetadata(id) { it.copy(cwd = c) }; syncUiSessions() } }
            onClipboardWrite = { txt -> scope.launch(Dispatchers.Main) { copyTextToClipboard(txt) } }
            onClipboardRead = {
                val (mime, bytes) = BridgeClipboardAndInfo.readClipboard(context, wantImage = false)
                if (mime.startsWith("text/") && bytes.isNotEmpty()) String(bytes, Charsets.UTF_8) else null
            }
            onClipboardWriteMime = { mime, data -> scope.launch(Dispatchers.IO) { BridgeClipboardAndInfo.writeClipboard(context, mime, data) } }
            onClipboardReadMime = { req ->
                val wantImage = req.any { it.startsWith("image/") }
                val (mime, bytes) = BridgeClipboardAndInfo.readClipboard(context, wantImage)
                val matched = bytes.isNotEmpty() && req.any {
                    it == mime || it == "*/*" || (mime.startsWith("text/") && it.startsWith("text/"))
                }
                if (matched) GhosttyNative.packClipboardMime(mime, bytes) else null
            }
            onBell = { BridgeClipboardAndInfo.vibrateIfEnabled(context) }
            onNotification = { nt, nb -> TerminalForegroundService.postAlert(context, nt.ifBlank { "MarkS" }, nb, sessionId = id) }
            onProgramStatus = { st, _, prog, _, app, pt, msg -> handleProgramStatus(id, st, prog, app, pt, msg) }
            onClosed = { handleSessionSocketClosed(id, session) }
        }
    }

    private fun handleSessionSocketClosed(id: Int, closedSession: GhosttySession) {
        scope.launch(Dispatchers.IO) {
            if (sessionMap[id] !== closedSession) return@launch
            if (!reconnectingIds.add(id)) return@launch
            try {
                if (sessionMap[id] !== closedSession) return@launch
                sessionMap.remove(id, closedSession)
                val outcome = executeBoundedSessionReconnect(
                    isAlreadyAttached = {
                        sessionMap[id]?.let { it !== closedSession && it.isSocketAlive() } == true
                    },
                    queryDaemonInfo = {
                        runCatching {
                            RootDaemonManager.listSessions(sockPath).firstOrNull { it.id == id }
                        }.getOrNull()
                    },
                    tryAttach = { info ->
                        sessionAttachMutex.withLock {
                            sessionMap[id]?.takeIf { it.isSocketAlive() }
                                ?: attachSessionWithRecovery(id, info.uuid, info.byteSeq)
                        }
                    },
                )
                var closeClosedSession = false
                withContext(Dispatchers.Main) {
                    when (outcome) {
                        is SessionReconnectOutcome.Reattached -> {
                            if (activeSessionId == id) {
                                terminalViewRef?.attachSession(outcome.session)
                            }
                            syncUiSessions()
                            updateForegroundNotification()
                            closeClosedSession = true
                        }
                        is SessionReconnectOutcome.AlreadyAttached -> {
                            if (activeSessionId == id) {
                                sessionMap[id]?.let { current ->
                                    if (terminalViewRef?.currentSession() !== current) {
                                        terminalViewRef?.attachSession(current)
                                    }
                                }
                            }
                            syncUiSessions()
                            updateForegroundNotification()
                            closeClosedSession = true
                        }
                        is SessionReconnectOutcome.Detached -> {
                            lifecycleManager.markDetached(id)
                            syncUiSessions()
                            updateForegroundNotification()
                            closeClosedSession = terminalViewRef?.currentSession() !== closedSession
                        }
                        is SessionReconnectOutcome.Exited -> {
                            lifecycleManager.markExited(id, outcome.exitCode, outcome.exitSig)
                            syncUiSessions()
                            updateForegroundNotification()
                            closeClosedSession = terminalViewRef?.currentSession() !== closedSession
                        }
                    }
                }
                if (closeClosedSession) {
                    runCatching { closedSession.close() }
                }
            } finally {
                reconnectingIds.remove(id)
            }
        }
    }

    private suspend fun reattachSessionIfStale(id: Int, uuid: String, byteSeq: Long): GhosttySession? {
        if (!reconnectingIds.add(id)) return null
        return try {
            var oldSession: GhosttySession? = null
            val attached = sessionAttachMutex.withLock {
                val latest = sessionMap[id]
                if (latest != null && latest.isSocketAlive()) {
                    return@withLock latest
                }
                if (latest != null && sessionMap.remove(id, latest)) {
                    oldSession = latest
                }
                attachSessionWithRecovery(id, uuid, byteSeq)
            }
            if (attached != null) {
                withContext(Dispatchers.Main) {
                    if (activeSessionId == id && terminalViewRef?.currentSession() !== attached) {
                        terminalViewRef?.attachSession(attached)
                    }
                }
                if (oldSession != null && oldSession !== attached) {
                    runCatching { oldSession?.close() }
                }
            } else if (oldSession != null) {
                sessionMap.putIfAbsent(id, oldSession!!)
            }
            attached
        } finally {
            reconnectingIds.remove(id)
        }
    }

    fun onAppResumed() {
        if (!isReady || isContainerBusy) return
        scope.launch(Dispatchers.IO) {
            if (!isReady || isContainerBusy) return@launch
            val health = runCatching { RootDaemonManager.queryHealth(sockPath) }.getOrNull()
            if (health == null) {
                withContext(Dispatchers.Main) {
                    if (isReady && !isContainerBusy) startOrReconnect(resetContainer = false)
                }
                return@launch
            }
            runCatching { lifecycleManager.refreshForegroundInfo() }
            val aliveRecords = lifecycleManager.snapshotRecords().filter { it.isAlive }
            for (rec in aliveRecords) {
                val cur = sessionMap[rec.id]
                if (cur == null || !cur.isSocketAlive()) {
                    reattachSessionIfStale(rec.id, rec.uuid, rec.byteSeq)
                }
            }
            withContext(Dispatchers.Main) {
                syncUiSessions()
                activeSessionId?.let { aid ->
                    val current = sessionMap[aid]
                    if (current != null && terminalViewRef?.currentSession() !== current) {
                        terminalViewRef?.attachSession(current)
                    }
                }
                updateForegroundNotification()
            }
        }
    }

    private fun handleProgramStatus(id: Int, state: Int, progress: Int, app: String, pTitle: String, msg: String) {
        val label = buildStatusLabel(state, progress, app, pTitle)
        scope.launch(Dispatchers.Main) {
            lifecycleManager.updateMetadata(id) {
                it.copy(programState = state, programLabel = if (state == GhosttyNative.PROGRAM_STATUS_CLEAR) "" else label)
            }
            syncUiSessions()
        }
        if (state == GhosttyNative.PROGRAM_STATUS_DONE || state == GhosttyNative.PROGRAM_STATUS_BLOCKED || state == GhosttyNative.PROGRAM_STATUS_ERROR) {
            TerminalForegroundService.postAlert(context, app.ifBlank { pTitle }.ifBlank { "MarkS" }, msg.ifBlank { label })
        }
    }

    fun selectSession(id: Int) {
        lifecycleManager.setActiveSession(id); activeSessionId = id
        val cur = sessionMap[id]
        if (cur != null && cur.isSocketAlive()) {
            terminalViewRef?.attachSession(cur)
            return
        }
        val rec = lifecycleManager.getRecord(id)
        if (rec != null && rec.isAlive) {
            if (cur != null) terminalViewRef?.attachSession(cur)
            scope.launch(Dispatchers.IO) {
                val info = runCatching {
                    RootDaemonManager.listSessions(sockPath).firstOrNull { it.id == id }
                }.getOrNull()
                val byteSeq = info?.byteSeq ?: rec.byteSeq
                val uuid = info?.uuid?.ifBlank { rec.uuid } ?: rec.uuid
                if (info == null || info.alive) {
                    reattachSessionIfStale(id, uuid, byteSeq)
                } else {
                    withContext(Dispatchers.Main) {
                        lifecycleManager.markExited(id, info.exitCode, info.exitSig)
                    }
                }
                withContext(Dispatchers.Main) {
                    syncUiSessions()
                    if (activeSessionId == id) {
                        sessionMap[id]?.let { fresh ->
                            if (terminalViewRef?.currentSession() !== fresh) {
                                terminalViewRef?.attachSession(fresh)
                            }
                        }
                    }
                    updateForegroundNotification()
                }
            }
        } else {
            terminalViewRef?.attachSession(cur)
        }
    }
    fun focusSessionById(id: Int) { if (!isReady || !sessionMap.containsKey(id)) { pendingFocusSessionId = id; return }; selectSession(id) }
    fun createSession() { scope.launch { createSessionAwait("bash") } }

    suspend fun createSessionAwait(title: String = "bash"): Int? = withContext(Dispatchers.IO) {
        val created = runCatching { lifecycleManager.createSession(terminalCols, terminalRows, title) }
            .getOrElse { t -> withContext(Dispatchers.Main) { showToast(t.message ?: "无法创建新会话") }; return@withContext null }
        attachSessionWithRecovery(created.id, created.uuid, 0L)
        withContext(Dispatchers.Main) { syncUiSessions(); selectSession(created.id); updateForegroundNotification() }
        created.id
    }

    fun renameSession(id: Int, newName: String) { lifecycleManager.renameSession(id, newName); syncUiSessions() }
    fun killSession(id: Int) { scope.launch { killSessionAwait(id) } }

    suspend fun killSessionAwait(id: Int): SessionLifecycleEvent {
        val evt = withContext(Dispatchers.IO) {
            snapshotIoMutex.withLock {
                val res = lifecycleManager.killSession(id)
                if (res is SessionLifecycleEvent.SessionKilled && res.uuid.isNotBlank()) scrollbackManager.deleteSnapshot(res.uuid)
                res
            }
        }
        withContext(Dispatchers.Main) {
            when (evt) {
                is SessionLifecycleEvent.LastSessionProtected -> showToast("至少保留一个会话")
                is SessionLifecycleEvent.SessionKilled -> {
                    sessionMap.remove(id)?.close()
                    sessionUuidMap.remove(id)
                    syncUiSessions()
                    activeSessionId?.let { terminalViewRef?.attachSession(sessionMap[it]) }
                    updateForegroundNotification()
                }
                else -> Unit
            }
        }
        return evt
    }

    fun refreshSessionForegroundInfo() { scope.launch(Dispatchers.IO) { lifecycleManager.refreshForegroundInfo(); withContext(Dispatchers.Main) { syncUiSessions() } } }

    fun onTerminalResized(c: Int, r: Int, wPx: Int, hPx: Int) {
        terminalCols = c; terminalRows = r
        val estRows = estimateGrid(context, fontSizeSp).second
        if (r >= (estRows * 0.78f).toInt()) {
            scope.launch(Dispatchers.IO) { prefs.edit().putInt("full_cols", c).putInt("full_rows", r).apply() }
        }
        val aid = activeSessionId ?: return
        desiredPtyResize.set(PtyResizeSpec(aid, c, r, wPx, hPx))
        scope.launch(Dispatchers.IO) { flushPendingPtyResize() }
    }

    private suspend fun flushPendingPtyResize() {
        ptyResizeMutex.withLock {
            while (true) {
                val spec = desiredPtyResize.getAndSet(null) ?: break
                var ok = RootDaemonManager.resizeSession(
                    sockPath, spec.sessionId, spec.cols, spec.rows,
                    spec.cols * spec.wPx, spec.rows * spec.hPx,
                )
                if (!ok && desiredPtyResize.get() == null) {
                    delay(80L)
                    ok = RootDaemonManager.resizeSession(
                        sockPath, spec.sessionId, spec.cols, spec.rows,
                        spec.cols * spec.wPx, spec.rows * spec.hPx,
                    )
                }
                if (ok && desiredPtyResize.get() == null) {
                    lifecycleManager.updateMetadata(spec.sessionId) { it.copy(cols = spec.cols, rows = spec.rows) }
                    withContext(Dispatchers.Main) {
                        terminalViewRef?.markPtySizeSynced(spec.sessionId, spec.cols, spec.rows)
                    }
                }
            }
        }
    }

    fun handleExtraKey(action: ExtraKeyAction) {
        when (action) {
            ExtraKeyAction.ToggleCtrl -> updateStickyModifiers(!ctrlActive, altActive)
            ExtraKeyAction.ToggleAlt -> updateStickyModifiers(ctrlActive, !altActive)
            else -> {
                onViewportScrollChanged(offBottom = false)
                terminalViewRef?.handleExtraKeyAction(action, ctrlActive, altActive)
            }
        }
    }

    fun onViewportScrollChanged(offBottom: Boolean, isAltScreen: Boolean = false, scrollOffsetFromBottom: Int = if (offBottom) 1 else 0) {
        viewportState = scrollbackManager.evaluateViewport(viewportState, isAltScreen, scrollOffsetFromBottom)
        isScrolledOffBottom = !viewportState.viewportAtBottom
    }
    fun scrollToBottom() {
        terminalViewRef?.scrollToBottom()
        viewportState = scrollbackManager.onUserTypedOrJumpToBottom(viewportState)
        isScrolledOffBottom = false
    }

    fun updateStickyModifiers(ctrl: Boolean, alt: Boolean) { ctrlActive = ctrl; altActive = alt; terminalViewRef?.setStickyModifiers(ctrl, alt) }
    fun updateFontSize(sp: Float) {
        val clamped = sp.coerceIn(GhosttyTerminalView.MIN_FONT_SIZE_SP, GhosttyTerminalView.MAX_FONT_SIZE_SP)
        fontSizeSp = clamped
        scope.launch(Dispatchers.IO) { prefs.edit().putFloat("font_size_sp", clamped).apply() }
    }
    fun adjustFontSize(delta: Float) {
        val next = (fontSizeSp + delta).coerceIn(GhosttyTerminalView.MIN_FONT_SIZE_SP, GhosttyTerminalView.MAX_FONT_SIZE_SP)
        updateFontSize(next)
        terminalViewRef?.setFontSizeSp(next)
    }
    fun resetFontSizeToDefault() {
        val target = initialAdaptiveFontSizeSp.coerceIn(
            GhosttyTerminalView.MIN_FONT_SIZE_SP,
            GhosttyTerminalView.MAX_FONT_SIZE_SP,
        )
        updateFontSize(target)
        terminalViewRef?.setFontSizeSp(target)
    }
    private fun applyAppearance(next: ThemeAppearance, refreshVtColors: Boolean) {
        themeAppearance = next
        terminalViewRef?.setThemeAppearance(next)
        if (refreshVtColors) {
            sessionMap.values.forEach { runCatching { it.setColors(next) } }
            terminalViewRef?.refreshColors()
        }
    }

    fun selectTheme(theme: TerminalTheme) {
        val next = themeAppearance.copy(
            theme = theme,
            cursorShape = theme.defaultCursorShape,
            cursorEffect = theme.defaultCursorEffect,
        )
        if (next == themeAppearance) return
        applyAppearance(next, refreshVtColors = true)
        scope.launch(Dispatchers.IO) {
            prefs.edit()
                .putString(KEY_SELECTED_THEME, theme.id)
                .putString(KEY_CURSOR_SHAPE, next.cursorShape.id)
                .putString(KEY_CURSOR_EFFECT, next.cursorEffect.id)
                .apply()
        }
    }

    fun selectCursorShape(shape: CursorShape) {
        if (shape == themeAppearance.cursorShape) return
        val next = themeAppearance.copy(cursorShape = shape)
        applyAppearance(next, refreshVtColors = true)
        scope.launch(Dispatchers.IO) {
            prefs.edit().putString(KEY_CURSOR_SHAPE, shape.id).apply()
        }
    }

    fun selectCursorEffect(effect: CursorEffect) {
        if (effect == themeAppearance.cursorEffect) return
        val next = themeAppearance.copy(cursorEffect = effect)
        applyAppearance(next, refreshVtColors = false)
        scope.launch(Dispatchers.IO) {
            prefs.edit().putString(KEY_CURSOR_EFFECT, effect.id).apply()
        }
    }

    fun setPureBlackOled(enabled: Boolean) {
        if (enabled == themeAppearance.pureBlackOled) return
        val next = themeAppearance.copy(pureBlackOled = enabled)
        applyAppearance(next, refreshVtColors = true)
        scope.launch(Dispatchers.IO) {
            prefs.edit().putBoolean(KEY_PURE_BLACK_OLED, enabled).apply()
        }
    }
    fun updateVibrationEnabled(enabled: Boolean) {
        vibrationEnabled = enabled
        scope.launch(Dispatchers.IO) {
            BridgeClipboardAndInfo.setVibrateEnabled(context, enabled)
        }
    }
    fun updateRawPtyRecording(enabled: Boolean) {
        rawPtyRecording = enabled
        MarksDiagnostics.setRawPtyRecordingEnabled(context, enabled)
        refreshSettingsDiagnostics()
    }
    fun toggleSoftKeyboard() = terminalViewRef?.toggleSoftKeyboard()
    fun updateSelectionAnchor(anchor: SelectionAnchorRect) { selectionAnchor = anchor }
    fun copySelection() { terminalViewRef?.getSelectedText()?.takeIf { it.isNotEmpty() }?.let { copyTextToClipboard(it); showToast("已复制") }; terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection() }
    fun cutSelection() { if (terminalViewRef?.cutSelection() == true) showToast("已剪切") else copySelection() }
    fun deleteSelection() { terminalViewRef?.deleteSelection() }
    fun copyTextDirect(text: String) { if (text.isNotEmpty()) { copyTextToClipboard(text); showToast("已复制") } }
    fun pasteClipboard() {
        activeSessionId?.let { sessionMap[it]?.let { gs -> scope.launch(Dispatchers.IO) { BridgeClipboardAndInfo.pasteClipboardToSession(context, gs) } } }
        terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection()
    }
    fun selectAllVisible() = terminalViewRef?.selectAllVisible()
    fun clearSelection() { terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection() }
    fun resetTerminal() { terminalViewRef?.clearSelection(); activeSessionId?.let { sessionMap[it]?.writeBytes("\u001bc".toByteArray()) } }
    fun openSettings() {
        terminalViewRef?.hideSoftKeyboard()
        showSettings = true
        refreshSettingsDiagnostics()
    }
    fun closeOverlays() { showSettings = false; initialOpenThemeSettings = false; debugBootPreview = null }
    fun refreshSettingsDiagnostics() {
        scope.launch(Dispatchers.IO) {
            val summary = MarksDiagnostics.buildLogsSummary()
            val rootdOk = RootDaemonManager.ping(sockPath)
            val bridgeOk = TerminalForegroundService.isBridgeListening
            val rawEnabled = MarksDiagnostics.isRawPtyRecordingEnabled()
            val vibrateOn = BridgeClipboardAndInfo.isVibrateEnabled(context)
            withContext(Dispatchers.Main) {
                logsSummary = summary
                isRootdHealthy = rootdOk
                isBridgeListeningUi = bridgeOk
                rawPtyRecording = rawEnabled
                vibrationEnabled = vibrateOn
            }
        }
    }
    fun clearDiagnosticLogs() {
        scope.launch(Dispatchers.IO) {
            val dir = MarksDiagnostics.logsDir() ?: File(resolvedFilesDir, "logs")
            val handler = LogsBridgeHandler(
                logsDirProvider = { dir },
                isRawIoEnabled = { MarksDiagnostics.isRawPtyRecordingEnabled() },
                setRawIoEnabled = { MarksDiagnostics.setRawPtyRecordingEnabled(context, it) },
                ptyStatsProvider = { MarksDiagnostics.collectPtyStats() },
                flushLogs = { MarksDiagnostics.flushSync(500L) },
            )
            val ok = runCatching { handler.handleCli(listOf("clear", "all")) }.isSuccess
            val summary = MarksDiagnostics.buildLogsSummary()
            withContext(Dispatchers.Main) {
                logsSummary = summary
                showToast(if (ok) "已清理诊断日志" else "清理诊断日志失败")
            }
        }
    }
    fun resetUbuntuContainer() { closeOverlays(); startOrReconnect(resetContainer = true) }

    fun saveAllSnapshotsForStop(waitTimeoutMs: Long = 450L) {
        val job = snapshotSaveScope.launch { saveAllSnapshotsNow() }
        runBlocking {
            withTimeoutOrNull(waitTimeoutMs) { job.join() }
        }
    }

    suspend fun saveAllSnapshotsNow(): Int = withContext(Dispatchers.IO) {
        snapshotIoMutex.withLock {
            val daemonList = runCatching { RootDaemonManager.listSessions(sockPath).filter { it.alive } }.getOrElse { emptyList() }
            val seqById = daemonList.associate { it.id to it.byteSeq }
            var count = 0
            lifecycleManager.snapshotRecords().filter { it.isAlive }.forEach { rec ->
                val gs = sessionMap[rec.id] ?: return@forEach
                if (!gs.isSocketAlive()) return@forEach
                scrollbackManager.maybeCompressIncremental(GhosttyVtRecoverySession(gs))
                val payload = gs.encodeSnapshot() ?: return@forEach
                if (lifecycleManager.getRecord(rec.id)?.isAlive != true) return@forEach
                val seq = seqById[rec.id] ?: rec.byteSeq
                val (snapCols, snapRows) = resolveSnapshotDims(
                    sessionCols = gs.currentCols,
                    sessionRows = gs.currentRows,
                    recordCols = rec.cols,
                    recordRows = rec.rows,
                    fallbackCols = terminalCols,
                    fallbackRows = terminalRows,
                )
                if (scrollbackManager.saveSnapshot(rec.uuid, snapCols, snapRows, seq, payload)) count++
            }
            if (daemonList.isNotEmpty()) {
                val liveUuids = daemonList
                    .filter { info -> lifecycleManager.getRecord(info.id)?.isAlive != false }
                    .map { it.uuid }
                    .toSet()
                scrollbackManager.pruneSnapshots(liveUuids)
            }
            count
        }
    }

    fun applyDebugView(view: String?) {
        if (!BuildConfig.DEBUG || view.isNullOrBlank()) return
        if (!isReady) { pendingDebugView = view; return }
        when (view) {
            "main" -> { debugBootPreview = null; closeOverlays(); terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection() }
            "settings" -> { debugBootPreview = null; initialOpenThemeSettings = false; terminalViewRef?.setDebugSelectionPreview(false); openSettings() }
            "theme_settings" -> { debugBootPreview = null; terminalViewRef?.setDebugSelectionPreview(false); initialOpenThemeSettings = true; openSettings() }
            "theme_midnight" -> { debugBootPreview = null; closeOverlays(); terminalViewRef?.setDebugSelectionPreview(false); setPureBlackOled(false); selectTheme(TerminalTheme.MIDNIGHT) }
            "theme_tokyo" -> { debugBootPreview = null; closeOverlays(); terminalViewRef?.setDebugSelectionPreview(false); setPureBlackOled(false); selectTheme(TerminalTheme.TOKYO_NIGHT) }
            "theme_tokyo_oled" -> { debugBootPreview = null; closeOverlays(); terminalViewRef?.setDebugSelectionPreview(false); selectTheme(TerminalTheme.TOKYO_NIGHT); setPureBlackOled(true) }
            "theme_paper" -> { debugBootPreview = null; closeOverlays(); terminalViewRef?.setDebugSelectionPreview(false); setPureBlackOled(false); selectTheme(TerminalTheme.PAPER) }
            "select" -> { debugBootPreview = null; closeOverlays(); terminalViewRef?.setDebugSelectionPreview(true) }
            "boot" -> { closeOverlays(); debugBootPreview = "loading" }
            "boot_error" -> { closeOverlays(); debugBootPreview = "error" }
        }
    }

    fun queueDebugAction(action: String?) {
        if (!BuildConfig.DEBUG || action.isNullOrBlank()) return
        if (!isReady) { pendingDebugAction = action; return }
        scope.launch(Dispatchers.IO) { DebugSelfTestRunner.run(context, this@TerminalAppState, action) }
    }

    fun showToast(msg: String) { toastMessage = msg; toastJob?.cancel(); toastJob = scope.launch { delay(1400L); toastMessage = null } }
    fun dispose() {
        unregisterRawIoListener()
        MarksDiagnostics.registerPtyStatsProvider { emptyList() }
        closeAllLocalSessions()
    }

    private fun applyRawIoRecordingToActiveSessions(enabled: Boolean) {
        sessionMap.forEach { (sid, gs) ->
            val path = if (enabled) MarksDiagnostics.ptyIoLogFile(sid)?.absolutePath else null
            runCatching { gs.setRawIoLogPath(path) }
        }
    }

    private fun syncUiSessions() { sessionItems.clear(); sessionItems.addAll(lifecycleManager.toUiItems()); activeSessionId = lifecycleManager.activeSessionId }
    private fun closeAllLocalSessions() { sessionMap.values.forEach { it.close() }; sessionMap.clear(); sessionUuidMap.clear() }
    private fun updateBootStatus(msg: String) { scope.launch(Dispatchers.Main) { bootStatus = msg } }
    private fun updateForegroundNotification() = TerminalForegroundService.updateStatus(context, sessionItems.count { it.alive }, "Ubuntu 26.04 LTS 运行中")
    private fun copyTextToClipboard(text: String) { (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("MarkS", text)) }
    private fun buildStatusLabel(state: Int, progress: Int, app: String, pTitle: String): String = buildString {
        if (app.isNotBlank()) append(app) else if (pTitle.isNotBlank()) append(pTitle)
        val tag = when (state) {
            GhosttyNative.PROGRAM_STATUS_WORKING -> if (progress >= 0) "运行中 $progress%" else "运行中"
            GhosttyNative.PROGRAM_STATUS_DONE -> "已完成"
            GhosttyNative.PROGRAM_STATUS_BLOCKED -> "等待输入"
            GhosttyNative.PROGRAM_STATUS_ERROR -> "错误"
            else -> ""
        }
        if (tag.isNotBlank()) { if (isNotEmpty()) append(" · "); append(tag) }
    }
    private fun parseOscPwd(raw: String): String = if (raw.isBlank()) "/root" else if (raw.startsWith("file://")) runCatching { URI(raw).path }.getOrNull()?.ifBlank { "/root" } ?: raw else raw

    companion object {
        private const val KEY_SELECTED_THEME = "terminal_theme_id"
        private const val KEY_CURSOR_SHAPE = "terminal_cursor_shape"
        private const val KEY_CURSOR_EFFECT = "terminal_cursor_effect"
        private const val KEY_PURE_BLACK_OLED = "terminal_pure_black_oled"
        @Suppress("DEPRECATION")
        private fun computeAdaptiveDefaultFontSize(ctx: Context): Float {
            val dm = ctx.resources.displayMetrics
            return GhosttyTerminalView.computeAdaptiveDefaultFontSizeSp(
                widthPx = dm.widthPixels,
                density = dm.density,
                scaledDensity = dm.scaledDensity,
            )
        }

        @Suppress("DEPRECATION")
        private fun initAndResolveFontSize(ctx: Context, prefs: android.content.SharedPreferences): Float {
            val adaptiveDefault = computeAdaptiveDefaultFontSize(ctx)
            val savedSp = if (prefs.contains("font_size_sp")) prefs.getFloat("font_size_sp", adaptiveDefault) else null
            val migratedV3 = prefs.getBoolean("font_size_migrated_v3", false)
            val (resolvedSp, didMigrate) = resolveInitialFontSizeSp(savedSp, migratedV3, adaptiveDefault)
            if (!migratedV3) {
                val ed = prefs.edit().putBoolean("font_size_migrated_v3", true)
                if (didMigrate) {
                    ed.putFloat("font_size_sp", resolvedSp)
                        .remove("full_cols")
                        .remove("full_rows")
                }
                ed.apply()
            }
            return resolvedSp
        }

        internal fun resolveInitialFontSizeSp(
            savedSp: Float?,
            migratedV3: Boolean,
            adaptiveDefaultSp: Float,
        ): Pair<Float, Boolean> {
            val minSp = GhosttyTerminalView.MIN_FONT_SIZE_SP
            val maxSp = GhosttyTerminalView.MAX_FONT_SIZE_SP
            if (!migratedV3 && (
                    savedSp == null ||
                        kotlin.math.abs(savedSp - 13.0f) < 0.05f ||
                        kotlin.math.abs(savedSp - 10.0f) < 0.05f ||
                        kotlin.math.abs(savedSp - 8.0f) < 0.05f
                    )
            ) {
                return adaptiveDefaultSp.coerceIn(minSp, maxSp) to true
            }
            return (savedSp ?: adaptiveDefaultSp).coerceIn(minSp, maxSp) to false
        }

        fun estimateGrid(ctx: Context, sp: Float): Pair<Int, Int> {
            val dm = ctx.resources.displayMetrics
            val spPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, dm).coerceAtLeast(8f)
            val padPx = GhosttyTerminalView.TERMINAL_HORIZONTAL_PADDING_DP * 2f * dm.density
            val cols = ((dm.widthPixels - padPx) / (spPx * 0.62f)).toInt().coerceIn(20, 240)
            val rows = ((dm.heightPixels - 170f * dm.density) / (spPx * 1.20f)).toInt().coerceIn(16, 120)
            return cols to rows
        }
    }
}
