package com.marks.terminal.state

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

enum class ContainerResetKind { REBUILD_BASE, RESTORE_DEFAULT, CLEAR_ALL }

@Stable
class TerminalAppState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onDrawerToggle: (Boolean) -> Unit,
) {
    private val prefs = context.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE)
    private val sockPath = RootDaemonManager.socketPath(context)
    private val sessionMap = ConcurrentHashMap<Int, GhosttySession>()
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
    val sessionItems = mutableStateListOf<SessionUiItem>()
    var activeSessionId by mutableStateOf<Int?>(null)
    var ctrlActive by mutableStateOf(false)
    var altActive by mutableStateOf(false)
    var fontSizeSp by mutableFloatStateOf(prefs.getFloat("font_size_sp", 13.0f).coerceIn(10f, 20f))
    var terminalCols by mutableIntStateOf(80)
    var terminalRows by mutableIntStateOf(24)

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
        isReady = false; bootError = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (resetKind != null) performResetOnIo(resetKind) else RootfsInstaller.ensureInstalled(context) { updateBootStatus(it) }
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
                pendingDebugView?.let { v -> pendingDebugView = null; applyDebugView(v) }
                pendingDebugAction?.let { a -> pendingDebugAction = null; scope.launch(Dispatchers.IO) { DebugSelfTestRunner.run(context, this@TerminalAppState, a) } }
            } catch (t: Throwable) {
                bootError = t.message ?: t.javaClass.simpleName
            }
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
        return null
    }

    private fun buildGhosttySession(id: Int): GhosttySession = GhosttySession(id, terminalCols, terminalRows).apply {
        onTitleChanged = { t -> scope.launch(Dispatchers.Main) { lifecycleManager.updateMetadata(id) { it.copy(oscTitle = t) }; syncUiSessions() } }
        onPwdChanged = { p -> val c = parseOscPwd(p); scope.launch(Dispatchers.Main) { lifecycleManager.updateMetadata(id) { it.copy(cwd = c) }; syncUiSessions() } }
        onClipboardWrite = { txt -> scope.launch(Dispatchers.Main) { copyTextToClipboard(txt) } }
        onClipboardRead = { readTextFromClipboard() }
        onClipboardWriteMime = { mime, data -> scope.launch(Dispatchers.IO) { BridgeClipboardAndInfo.writeClipboard(context, mime, data) } }
        onClipboardReadMime = { req ->
            val (mime, bytes) = BridgeClipboardAndInfo.readClipboard(context, req.any { it.startsWith("image/") })
            if (bytes.isNotEmpty() && req.any { it == mime || it == "*/*" || (mime.startsWith("text/") && it.startsWith("text/")) }) bytes else null
        }
        onBell = { BridgeClipboardAndInfo.vibrateIfEnabled(context) }
        onNotification = { nt, nb -> TerminalForegroundService.postAlert(context, nt.ifBlank { "MarkS" }, nb, sessionId = id) }
        onProgramStatus = { st, _, prog, _, app, pt, msg -> handleProgramStatus(id, st, prog, app, pt, msg) }
        onClosed = { scope.launch(Dispatchers.Main) { lifecycleManager.markExited(id, 0, 0); syncUiSessions() } }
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
        terminalViewRef?.attachSession(sessionMap[id]); searchController.refreshHighlights(activeSearchBackend())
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
            val res = lifecycleManager.killSession(id)
            if (res is SessionLifecycleEvent.SessionKilled && res.uuid.isNotBlank()) scrollbackManager.deleteSnapshot(res.uuid)
            res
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
        val aid = activeSessionId ?: return
        scope.launch(Dispatchers.IO) { RootDaemonManager.resizeSession(sockPath, aid, c, r, c * wPx, r * hPx) }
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
    fun updateFontSize(sp: Float) { fontSizeSp = sp.coerceIn(10f, 20f); prefs.edit().putFloat("font_size_sp", fontSizeSp).apply() }
    fun adjustFontSize(delta: Float) { val next = (fontSizeSp + delta).coerceIn(10f, 20f); updateFontSize(next); terminalViewRef?.setFontSizeSp(next) }
    fun toggleSoftKeyboard() = terminalViewRef?.toggleSoftKeyboard()
    fun updateSelectionAnchor(anchor: SelectionAnchorRect) { selectionAnchor = anchor }
    fun copySelection() { terminalViewRef?.getSelectedText()?.takeIf { it.isNotEmpty() }?.let { copyTextToClipboard(it); showToast("已复制") }; terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection() }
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
    fun createBackup(fullPersist: Boolean) { scope.launch(Dispatchers.IO) { val res = runCatching { backupManager.createBackup(if (fullPersist) BackupScope.FULL_PERSIST else BackupScope.CONFIG_ONLY) }; withContext(Dispatchers.Main) { refreshBackups(); showToast(res.fold({ "已创建备份 ${it.id}" }, { "备份失败: ${it.message}" })) } } }
    fun verifyBackup(id: String) { scope.launch(Dispatchers.IO) { val r = backupManager.verifyBackup(id); withContext(Dispatchers.Main) { showToast(r.reason) } } }
    fun restoreBackup(id: String) {
        closeOverlays(); isReady = false; updateBootStatus("正在校验并恢复备份 $id...")
        scope.launch(Dispatchers.IO) {
            val r = backupManager.restoreBackup(id)
            withContext(Dispatchers.Main) { showToast(r.message); refreshBackups() }
            startOrReconnect(null)
        }
    }
    fun openSearch() = searchController.open(activeSearchBackend())
    fun updateSearchQuery(q: String) { searchController.updateQuery(q, activeSearchBackend()) }
    fun toggleSearchCaseSensitive() { searchController.toggleCaseSensitive(activeSearchBackend()) }
    fun stepSearchMatch(nextOlder: Boolean) { searchController.stepMatch(nextOlder, activeSearchBackend()); terminalViewRef?.refreshFrame(forceFull = true) }
    fun closeSearch() = searchController.close(activeSearchBackend())
    fun saveAllSnapshotsAsync() { scope.launch(Dispatchers.IO) { saveAllSnapshotsNow() } }

    suspend fun saveAllSnapshotsNow(): Int = withContext(Dispatchers.IO) {
        val daemonList = runCatching { RootDaemonManager.listSessions(sockPath).filter { it.alive } }.getOrElse { emptyList() }
        val seqById = daemonList.associate { it.id to it.byteSeq }
        var count = 0
        lifecycleManager.snapshotRecords().filter { it.isAlive }.forEach { rec ->
            val gs = sessionMap[rec.id] ?: return@forEach
            scrollbackManager.maybeCompressIncremental(GhosttyVtRecoverySession(gs))
            val payload = gs.encodeSnapshot() ?: return@forEach
            val seq = seqById[rec.id] ?: rec.byteSeq
            if (scrollbackManager.saveSnapshot(rec.uuid, terminalCols, terminalRows, seq, payload)) count++
        }
        if (daemonList.isNotEmpty()) scrollbackManager.pruneSnapshots(daemonList.map { it.uuid }.toSet())
        count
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
    private fun updateForegroundNotification() = TerminalForegroundService.updateStatus(context, sessionItems.size.coerceAtLeast(1), "Ubuntu 26.04.1 LTS 运行中")
    private fun copyTextToClipboard(text: String) { (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("MarkS", text)) }
    private fun readTextFromClipboard(): String? = (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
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
}
