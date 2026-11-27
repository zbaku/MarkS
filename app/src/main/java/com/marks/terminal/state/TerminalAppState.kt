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
import com.marks.terminal.service.BackupScope
import com.marks.terminal.service.BridgeClipboardAndInfo
import com.marks.terminal.service.ContainerBackupManager
import com.marks.terminal.service.DebugSelfTestRunner
import com.marks.terminal.service.RootDaemonManager
import com.marks.terminal.service.RootdSessionInfo
import com.marks.terminal.service.RootfsInstaller
import com.marks.terminal.service.TerminalForegroundService
import com.marks.terminal.ui.ContainerBackupItemUi
import com.marks.terminal.ui.ExtraKeyAction
import com.marks.terminal.ui.SessionUiItem
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import com.marks.terminal.ui.terminal.SelectionAnchorRect
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

enum class ContainerResetKind { REBUILD_BASE, RESTORE_DEFAULT, CLEAR_ALL }
enum class AppBootState { IDLE, INSTALLING, RESETTING, RESTORING, CONNECTING, READY, ERROR }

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

@Stable
class TerminalAppState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onDrawerToggle: (Boolean) -> Unit,
) {
    private val prefs = context.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE)
    private val sockPath = RootDaemonManager.socketPath(context)
    private val sessionMap = ConcurrentHashMap<Int, GhosttySession>()
    private data class PtyResizeSpec(val sessionId: Int, val cols: Int, val rows: Int, val wPx: Int, val hPx: Int)
    private val ptyResizeMutex = Mutex()
    private val bootOpMutex = Mutex()
    private val snapshotIoMutex = Mutex()
    private val sessionAttachMutex = Mutex()
    private val reconnectingIds = ConcurrentHashMap.newKeySet<Int>()
    private val desiredPtyResize = AtomicReference<PtyResizeSpec?>(null)
    private var terminalViewRef: GhosttyTerminalView? = null
    private var toastJob: Job? = null
    private var pendingDebugView: String? = null
    private var pendingDebugAction: String? = null
    private var pendingFocusSessionId: Int? = null
    private var viewportState by mutableStateOf(ScrollViewportState())

    val scrollbackManager = TerminalScrollbackManager(context)
    val backupManager = ContainerBackupManager(context)
    val backupItems = mutableStateListOf<ContainerBackupItemUi>()
    val lifecycleManager = SessionLifecycleManager(RootdDaemonSessionBackend(sockPath), SharedPreferencesSessionMetaStore(prefs))
    val searchController = TerminalSearchController(scope) { snap ->
        searchActive = snap.active; searchQuery = snap.query; searchCaseSensitive = snap.caseSensitive
        searchCurrent = snap.current; searchTotal = snap.total; terminalViewRef?.setSearchHighlights(snap.highlights)
    }

    var bootStatus by mutableStateOf("正在初始化 MarkS...")
    var bootError by mutableStateOf<String?>(null)
    var isReady by mutableStateOf(false)
    var bootState by mutableStateOf(AppBootState.IDLE)
    var isContainerBusy by mutableStateOf(false)
    val sessionItems = mutableStateListOf<SessionUiItem>()
    var activeSessionId by mutableStateOf<Int?>(null)
    var ctrlActive by mutableStateOf(false)
    var altActive by mutableStateOf(false)
    private val initialFontSizeSp = initAndResolveFontSize(context, prefs)
    var fontSizeSp by mutableFloatStateOf(initialFontSizeSp)
    var terminalCols by mutableIntStateOf(prefs.getInt("full_cols", estimateGrid(context, fontSizeSp).first))
    var terminalRows by mutableIntStateOf(prefs.getInt("full_rows", estimateGrid(context, fontSizeSp).second))

    var showSettings by mutableStateOf(false)
    var showContainerManage by mutableStateOf(false)
    var searchActive by mutableStateOf(false)
    var searchQuery by mutableStateOf("")
    var searchCaseSensitive by mutableStateOf(false)
    var searchCurrent by mutableIntStateOf(0)
    var searchTotal by mutableIntStateOf(0)
    var selectionAnchor by mutableStateOf(SelectionAnchorRect())
    var isScrolledOffBottom by mutableStateOf(false)
    var unreadScrollLines by mutableIntStateOf(0)
    var toastMessage by mutableStateOf<String?>(null)

    fun socketPathValue(): String = sockPath
    fun ghosttySession(id: Int): GhosttySession? = sessionMap[id]
    fun bindTerminalView(view: GhosttyTerminalView) { terminalViewRef = view; activeSessionId?.let { view.attachSession(sessionMap[it]) } }

    fun startOrReconnect(resetKind: ContainerResetKind?) {
        launchExclusiveContainerOp {
            startOrReconnectLocked(resetKind)
        }
    }

    private fun launchExclusiveContainerOp(block: suspend () -> Unit) {
        if (!scope.coroutineContext.isActive) return
        if (!bootOpMutex.tryLock()) {
            showToast("操作正在进行中")
            return
        }
        isContainerBusy = true
        val job = scope.launch {
            try {
                block()
            } finally {
                isContainerBusy = false
                bootOpMutex.unlock()
            }
        }
        if (job.isCancelled) {
            isContainerBusy = false
            runCatching { bootOpMutex.unlock() }
        }
    }

    private suspend fun startOrReconnectLocked(resetKind: ContainerResetKind?) {
        isReady = false
        bootError = null
        bootState = if (resetKind != null) AppBootState.RESETTING else AppBootState.INSTALLING
        try {
            withContext(Dispatchers.IO) {
                if (resetKind != null) performResetOnIo(resetKind) else RootfsInstaller.ensureInstalled(context) { updateBootStatus(it) }
                withContext(Dispatchers.Main) { bootState = AppBootState.CONNECTING }
                updateBootStatus("正在启动 marks-rootd 守护进程...")
                check(RootDaemonManager.ensureDaemonRunning(context)) { "marks-rootd 未能在 rootd.sock 上正常响应" }
                lifecycleManager.ensureInitialSession(terminalCols, terminalRows, pendingFocusSessionId)
                pendingFocusSessionId = null
                val records = lifecycleManager.snapshotRecords()
                records.forEach { rec -> attachSessionWithRecovery(rec.id, rec.uuid, rec.byteSeq) }
            }
            syncUiSessions()
            activeSessionId?.let { terminalViewRef?.attachSession(sessionMap[it]) }
            updateForegroundNotification()
            isReady = true
            bootState = AppBootState.READY
            pendingDebugView?.let { v -> pendingDebugView = null; applyDebugView(v) }
            pendingDebugAction?.let { a -> pendingDebugAction = null; scope.launch(Dispatchers.IO) { DebugSelfTestRunner.run(context, this@TerminalAppState, a) } }
        } catch (t: Throwable) {
            bootState = AppBootState.ERROR
            bootError = t.message ?: t.javaClass.simpleName
        }
    }

    private suspend fun performResetOnIo(resetKind: ContainerResetKind) {
        closeAllLocalSessions(); lifecycleManager.clearAllLocal()
        withContext(Dispatchers.Main) { sessionItems.clear(); activeSessionId = null }
        when (resetKind) {
            ContainerResetKind.REBUILD_BASE -> RootfsInstaller.resetContainer(context, false) { updateBootStatus(it) }
            ContainerResetKind.CLEAR_ALL -> RootfsInstaller.resetContainer(context, true) { updateBootStatus(it) }
            ContainerResetKind.RESTORE_DEFAULT -> {
                RootfsInstaller.gracefulStopDaemon(context, killSessions = true)
                File(context.filesDir, ".marks-installed-version").writeText("0")
                RootfsInstaller.ensureInstalled(context) { updateBootStatus(it) }
            }
        }
    }

    private fun attachSessionWithRecovery(id: Int, uuid: String, daemonByteSeq: Long): GhosttySession? {
        sessionMap[id]?.let { return it }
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
            sessionMap[id] = current
            lifecycleManager.markAttached(id)
            return current
        }
        current.close()
        lifecycleManager.markDetached(id)
        return null
    }

    private fun buildGhosttySession(id: Int): GhosttySession {
        val session = GhosttySession(id, terminalCols, terminalRows)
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
                    if (isReady && !isContainerBusy) startOrReconnect(null)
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
            searchController.refreshHighlights(activeSearchBackend())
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
                        searchController.refreshHighlights(activeSearchBackend())
                    }
                    updateForegroundNotification()
                }
            }
        } else {
            terminalViewRef?.attachSession(cur)
            searchController.refreshHighlights(activeSearchBackend())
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
                    syncUiSessions()
                    activeSessionId?.let { terminalViewRef?.attachSession(sessionMap[it]) }
                    updateForegroundNotification()
                }
                else -> Unit
            }
        }
        return evt
    }

    fun refreshDrawerForegroundInfo() { scope.launch(Dispatchers.IO) { lifecycleManager.refreshForegroundInfo(); withContext(Dispatchers.Main) { syncUiSessions() } } }

    fun onTerminalResized(c: Int, r: Int, wPx: Int, hPx: Int) {
        terminalCols = c; terminalRows = r
        val estRows = estimateGrid(context, fontSizeSp).second
        if (r >= (estRows * 0.78f).toInt()) prefs.edit().putInt("full_cols", c).putInt("full_rows", r).apply()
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
        unreadScrollLines = viewportState.unreadLinesWhileScrolledUp
    }
    fun scrollToBottom() {
        terminalViewRef?.scrollToBottom()
        viewportState = scrollbackManager.onUserTypedOrJumpToBottom(viewportState)
        isScrolledOffBottom = false; unreadScrollLines = 0
    }

    fun updateStickyModifiers(ctrl: Boolean, alt: Boolean) { ctrlActive = ctrl; altActive = alt; terminalViewRef?.setStickyModifiers(ctrl, alt) }
    fun updateFontSize(sp: Float) {
        fontSizeSp = sp.coerceIn(GhosttyTerminalView.MIN_FONT_SIZE_SP, GhosttyTerminalView.MAX_FONT_SIZE_SP)
        prefs.edit().putFloat("font_size_sp", fontSizeSp).apply()
    }
    fun adjustFontSize(delta: Float) {
        val next = (fontSizeSp + delta).coerceIn(GhosttyTerminalView.MIN_FONT_SIZE_SP, GhosttyTerminalView.MAX_FONT_SIZE_SP)
        updateFontSize(next)
        terminalViewRef?.setFontSizeSp(next)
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
    fun clearTerminal() { terminalViewRef?.clearSelection(); activeSessionId?.let { sessionMap[it]?.writeBytes("\u001b[2J\u001b[H".toByteArray()) } }
    fun resetTerminal() { terminalViewRef?.clearSelection(); activeSessionId?.let { sessionMap[it]?.writeBytes("\u001bc".toByteArray()) } }
    fun openSettings() { showContainerManage = false; showSettings = true }
    fun openContainerManage() { showSettings = false; refreshBackups(); showContainerManage = true }
    fun closeOverlays() { showSettings = false; showContainerManage = false }
    fun rebuildBaseSystem() { closeOverlays(); startOrReconnect(ContainerResetKind.REBUILD_BASE) }
    fun restoreDefaultEnv() { closeOverlays(); startOrReconnect(ContainerResetKind.RESTORE_DEFAULT) }
    fun clearUserData() { closeOverlays(); startOrReconnect(ContainerResetKind.CLEAR_ALL) }
    fun refreshBackups() { scope.launch(Dispatchers.IO) { val items = ContainerBackupManager.toUiItems(backupManager.listBackups()); withContext(Dispatchers.Main) { backupItems.clear(); backupItems.addAll(items) } } }
    fun createBackup(fullPersist: Boolean) {
        launchExclusiveContainerOp {
            val res = withContext(Dispatchers.IO) {
                runCatching { backupManager.createBackup(if (fullPersist) BackupScope.FULL_PERSIST else BackupScope.CONFIG_ONLY) }
            }
            refreshBackups()
            showToast(res.fold({ "已创建备份 ${it.id}" }, { "备份失败: ${it.message}" }))
        }
    }
    fun verifyBackup(id: String) { scope.launch(Dispatchers.IO) { val r = backupManager.verifyBackup(id); withContext(Dispatchers.Main) { showToast(r.reason) } } }
    fun restoreBackup(id: String) {
        closeOverlays()
        launchExclusiveContainerOp {
            isReady = false
            bootError = null
            bootState = AppBootState.RESTORING
            updateBootStatus("正在校验并恢复备份 $id...")
            val r = withContext(Dispatchers.IO) { backupManager.restoreBackup(id) }
            showToast(r.message)
            refreshBackups()
            startOrReconnectLocked(null)
        }
    }
    fun openSearch() = searchController.open(activeSearchBackend())
    fun updateSearchQuery(q: String) { searchController.updateQuery(q, activeSearchBackend()) }
    fun toggleSearchCaseSensitive() { searchController.toggleCaseSensitive(activeSearchBackend()) }
    fun stepSearchMatch(nextOlder: Boolean) { searchController.stepMatch(nextOlder, activeSearchBackend()); terminalViewRef?.refreshFrame(forceFull = true) }
    fun closeSearch() = searchController.close(activeSearchBackend())
    fun saveAllSnapshotsAsync() { scope.launch(Dispatchers.IO) { saveAllSnapshotsNow() } }

    suspend fun saveAllSnapshotsNow(): Int = withContext(Dispatchers.IO) {
        snapshotIoMutex.withLock {
            val daemonList = runCatching { RootDaemonManager.listSessions(sockPath).filter { it.alive } }.getOrElse { emptyList() }
            val seqById = daemonList.associate { it.id to it.byteSeq }
            var count = 0
            lifecycleManager.snapshotRecords().filter { it.isAlive }.forEach { rec ->
                val gs = sessionMap[rec.id] ?: return@forEach
                scrollbackManager.maybeCompressIncremental(GhosttyVtRecoverySession(gs))
                val payload = gs.encodeSnapshot() ?: return@forEach
                if (lifecycleManager.getRecord(rec.id)?.isAlive != true) return@forEach
                val seq = seqById[rec.id] ?: rec.byteSeq
                if (scrollbackManager.saveSnapshot(rec.uuid, terminalCols, terminalRows, seq, payload)) count++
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
        if (view.isNullOrBlank()) return
        if (!isReady) { pendingDebugView = view; return }
        when (view) {
            "main" -> { onDrawerToggle(false); closeOverlays(); closeSearch(); terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection() }
            "drawer" -> { closeOverlays(); terminalViewRef?.setDebugSelectionPreview(false); refreshDrawerForegroundInfo(); onDrawerToggle(true) }
            "settings" -> { onDrawerToggle(false); terminalViewRef?.setDebugSelectionPreview(false); openSettings() }
            "container" -> { onDrawerToggle(false); terminalViewRef?.setDebugSelectionPreview(false); openContainerManage() }
            "select" -> { onDrawerToggle(false); closeOverlays(); terminalViewRef?.setDebugSelectionPreview(true) }
            "search" -> { onDrawerToggle(false); closeOverlays(); openSearch() }
        }
    }

    fun queueDebugAction(action: String?) {
        if (action.isNullOrBlank()) return
        if (!isReady) { pendingDebugAction = action; return }
        scope.launch(Dispatchers.IO) { DebugSelfTestRunner.run(context, this@TerminalAppState, action) }
    }

    fun copySharedText(text: String) { copyTextToClipboard(text); showToast("已复制分享内容到剪贴板") }
    fun showToast(msg: String) { toastMessage = msg; toastJob?.cancel(); toastJob = scope.launch { delay(1400L); toastMessage = null } }
    fun dispose() = closeAllLocalSessions()

    private fun activeSearchBackend(): GhosttySearchBackend? = activeSessionId?.let { sessionMap[it] }?.let(::GhosttySearchBackend)
    private fun syncUiSessions() { sessionItems.clear(); sessionItems.addAll(lifecycleManager.toUiItems()); activeSessionId = lifecycleManager.activeSessionId }
    private fun closeAllLocalSessions() { sessionMap.values.forEach { it.close() }; sessionMap.clear() }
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
        @Suppress("DEPRECATION")
        private fun initAndResolveFontSize(ctx: Context, prefs: android.content.SharedPreferences): Float {
            val dm = ctx.resources.displayMetrics
            val adaptiveDefault = GhosttyTerminalView.computeAdaptiveDefaultFontSizeSp(
                widthPx = dm.widthPixels,
                density = dm.density,
                scaledDensity = dm.scaledDensity,
            )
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
