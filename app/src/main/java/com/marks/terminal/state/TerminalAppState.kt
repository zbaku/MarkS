package com.marks.terminal.state

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.marks.terminal.service.RootDaemonManager
import com.marks.terminal.service.RootdSessionInfo
import com.marks.terminal.service.RootfsInstaller
import com.marks.terminal.service.TerminalForegroundService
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

enum class ContainerResetKind { REBUILD_BASE, RESTORE_DEFAULT, CLEAR_ALL }

@Stable
class TerminalAppState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onDrawerToggle: (Boolean) -> Unit,
) {
    private val prefs = context.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE)
    private val sockPath = RootDaemonManager.socketPath(context)
    private val sessionMap = HashMap<Int, GhosttySession>()
    private var terminalViewRef: GhosttyTerminalView? = null
    private var toastJob: Job? = null
    private var searchStepJob: Job? = null
    private var pendingDebugView: String? = null
    private var pendingFocusSessionId: Int? = null

    var bootStatus by mutableStateOf("正在初始化 MarkS...")
    var bootError by mutableStateOf<String?>(null)
    var isReady by mutableStateOf(false)
    val sessionItems = mutableStateListOf<SessionUiItem>()
    var activeSessionId by mutableStateOf<Int?>(null)
    var ctrlActive by mutableStateOf(false)
    var altActive by mutableStateOf(false)
    var fontSizeSp by mutableFloatStateOf(prefs.getFloat("font_size_sp", 13.0f).coerceIn(10f, 20f))
    var terminalCols by mutableStateOf(80)
    var terminalRows by mutableStateOf(24)

    var showSettings by mutableStateOf(false)
    var showContainerManage by mutableStateOf(false)
    var searchActive by mutableStateOf(false)
    var searchQuery by mutableStateOf("")
    var searchCaseSensitive by mutableStateOf(false)
    var searchCurrent by mutableStateOf(0)
    var searchTotal by mutableStateOf(0)
    var selectionAnchor by mutableStateOf(SelectionAnchorRect())
    var isScrolledOffBottom by mutableStateOf(false)
    var toastMessage by mutableStateOf<String?>(null)

    fun bindTerminalView(view: GhosttyTerminalView) {
        terminalViewRef = view
        activeSessionId?.let { id -> view.attachSession(sessionMap[id]) }
    }

    fun startOrReconnect(resetKind: ContainerResetKind?) {
        isReady = false; bootError = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (resetKind != null) performResetOnIo(resetKind) else RootfsInstaller.ensureInstalled(context) { updateBootStatus(it) }
                    updateBootStatus("正在启动 marks-rootd 守护进程...")
                    check(RootDaemonManager.ensureDaemonRunning(context)) { "marks-rootd 未能在 rootd.sock 上正常响应" }
                    val existing = RootDaemonManager.listSessions(sockPath).filter { it.alive }
                    if (existing.isNotEmpty()) {
                        val fgMap = existing.associate { it.id to RootDaemonManager.queryForegroundInfo(sockPath, it.id) }
                        withContext(Dispatchers.Main) {
                            existing.forEach { info ->
                                val fg = fgMap[info.id]
                                attachOrOpenSession(info, fg?.cwd ?: "/root", fg?.processName ?: "bash")
                            }
                            val target = pendingFocusSessionId?.takeIf { sessionMap.containsKey(it) } ?: existing.first().id
                            pendingFocusSessionId = null
                            selectSession(target)
                        }
                    } else {
                        val res = RootDaemonManager.createSessionV2(sockPath, terminalCols, terminalRows, "bash")
                        val info = RootdSessionInfo(res.id, res.uuid, 0, terminalCols, terminalRows, true, 0, 0, 0L, "bash")
                        withContext(Dispatchers.Main) { attachOrOpenSession(info, "/root", "bash") }
                    }
                }
                updateForegroundNotification()
                isReady = true
                pendingDebugView?.let { v -> pendingDebugView = null; applyDebugView(v) }
            } catch (t: Throwable) {
                bootError = t.message ?: t.javaClass.simpleName
            }
        }
    }

    private suspend fun performResetOnIo(resetKind: ContainerResetKind) {
        closeAllLocalSessions()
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

    private fun attachOrOpenSession(info: RootdSessionInfo, cwd: String, fgProc: String) {
        sessionMap[info.id]?.let { existing ->
            activeSessionId = info.id; terminalViewRef?.attachSession(existing); return
        }
        val gs = GhosttySession(info.id, terminalCols, terminalRows).apply {
            onTitleChanged = { t -> scope.launch(Dispatchers.Main) { updateItem(info.id) { it.copy(oscTitle = t) } } }
            onPwdChanged = { p -> val c = parseOscPwd(p); scope.launch(Dispatchers.Main) { updateItem(info.id) { it.copy(cwd = c) } } }
            onClipboardWrite = { txt -> scope.launch(Dispatchers.Main) { copyTextToClipboard(txt) } }
            onClipboardRead = { readTextFromClipboard() }
            onNotification = { nt, nb -> TerminalForegroundService.postAlert(context, nt.ifBlank { "MarkS" }, nb) }
            onProgramStatus = { st, _, prog, _, app, pt, msg -> handleProgramStatus(info.id, st, prog, app, pt, msg) }
            onClosed = { scope.launch(Dispatchers.Main) { updateItem(info.id) { it.copy(alive = false) } } }
        }
        if (gs.attachToRootd(sockPath, terminalCols, terminalRows)) {
            sessionMap[info.id] = gs
            val savedCustom = if (info.uuid.isNotBlank()) prefs.getString("rename_${info.uuid}", "").orEmpty() else ""
            if (sessionItems.none { it.id == info.id }) {
                sessionItems.add(SessionUiItem(info.id, info.uuid, info.pid, savedCustom, "", cwd, fgProc, info.alive, info.exitCode, info.exitSig))
            }
            if (activeSessionId == null || activeSessionId == info.id) {
                activeSessionId = info.id; terminalViewRef?.attachSession(gs)
            }
        } else {
            gs.close()
        }
    }

    private fun handleProgramStatus(id: Int, state: Int, progress: Int, app: String, pTitle: String, msg: String) {
        val label = buildStatusLabel(state, progress, app, pTitle)
        scope.launch(Dispatchers.Main) {
            updateItem(id) { it.copy(programState = state, programLabel = if (state == GhosttyNative.PROGRAM_STATUS_CLEAR) "" else label) }
        }
        if (state == GhosttyNative.PROGRAM_STATUS_DONE || state == GhosttyNative.PROGRAM_STATUS_BLOCKED || state == GhosttyNative.PROGRAM_STATUS_ERROR) {
            TerminalForegroundService.postAlert(context, app.ifBlank { pTitle }.ifBlank { "MarkS" }, msg.ifBlank { label })
        }
    }

    fun selectSession(id: Int) {
        activeSessionId = id
        terminalViewRef?.attachSession(sessionMap[id])
        refreshSearchHighlights()
    }

    fun focusSessionById(id: Int) {
        if (!isReady || !sessionMap.containsKey(id)) { pendingFocusSessionId = id; return }
        selectSession(id)
    }

    fun createSession() {
        scope.launch(Dispatchers.IO) {
            val res = RootDaemonManager.createSessionV2(sockPath, terminalCols, terminalRows, "bash")
            val info = RootdSessionInfo(res.id, res.uuid, 0, terminalCols, terminalRows, true, 0, 0, 0L, "bash")
            withContext(Dispatchers.Main) { activeSessionId = res.id; attachOrOpenSession(info, "/root", "bash"); updateForegroundNotification() }
        }
    }

    fun renameSession(id: Int, newName: String) {
        val item = sessionItems.firstOrNull { it.id == id } ?: return
        if (item.uuid.isNotBlank()) prefs.edit().putString("rename_${item.uuid}", newName).apply()
        updateItem(id) { it.copy(customName = newName) }
    }

    fun killSession(id: Int) {
        if (sessionItems.size <= 1) { showToast("至少保留一个会话"); return }
        sessionMap.remove(id)?.close(); sessionItems.removeAll { it.id == id }
        scope.launch(Dispatchers.IO) {
            RootDaemonManager.killSession(sockPath, id)
            withContext(Dispatchers.Main) {
                if (activeSessionId == id && sessionItems.isNotEmpty()) selectSession(sessionItems.first().id)
                updateForegroundNotification()
            }
        }
    }

    fun refreshDrawerForegroundInfo() {
        val ids = sessionItems.filter { it.alive }.map { it.id }
        scope.launch(Dispatchers.IO) {
            val updates = ids.mapNotNull { id -> RootDaemonManager.queryForegroundInfo(sockPath, id)?.let { id to it } }
            withContext(Dispatchers.Main) {
                updates.forEach { (id, fg) -> updateItem(id) { it.copy(cwd = fg.cwd, fgProcess = fg.processName) } }
            }
        }
    }

    fun onTerminalResized(c: Int, r: Int, wPx: Int, hPx: Int) {
        terminalCols = c; terminalRows = r
        val aid = activeSessionId ?: return
        scope.launch(Dispatchers.IO) { RootDaemonManager.resizeSession(sockPath, aid, c, r, c * wPx, r * hPx) }
    }

    fun handleExtraKey(action: ExtraKeyAction) {
        when (action) {
            ExtraKeyAction.ToggleCtrl -> updateStickyModifiers(!ctrlActive, altActive)
            ExtraKeyAction.ToggleAlt -> updateStickyModifiers(ctrlActive, !altActive)
            else -> terminalViewRef?.handleExtraKeyAction(action, ctrlActive, altActive)
        }
    }

    fun updateStickyModifiers(ctrl: Boolean, alt: Boolean) { ctrlActive = ctrl; altActive = alt; terminalViewRef?.setStickyModifiers(ctrl, alt) }
    fun updateFontSize(sp: Float) { fontSizeSp = sp.coerceIn(10f, 20f); prefs.edit().putFloat("font_size_sp", fontSizeSp).apply() }
    fun adjustFontSize(delta: Float) { val next = (fontSizeSp + delta).coerceIn(10f, 20f); updateFontSize(next); terminalViewRef?.setFontSizeSp(next) }
    fun toggleSoftKeyboard() = terminalViewRef?.toggleSoftKeyboard()
    fun updateSelectionAnchor(anchor: SelectionAnchorRect) { selectionAnchor = anchor }
    fun scrollToBottom() { terminalViewRef?.scrollToBottom(); isScrolledOffBottom = false }

    fun copySelection() {
        terminalViewRef?.getSelectedText()?.takeIf { it.isNotEmpty() }?.let { copyTextToClipboard(it); showToast("已复制") }
        terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection()
    }

    fun pasteClipboard() {
        readTextFromClipboard()?.takeIf { it.isNotEmpty() }?.let { clip -> activeSessionId?.let { sessionMap[it]?.pasteText(clip, isClipboard = true) } }
        terminalViewRef?.setDebugSelectionPreview(false); terminalViewRef?.clearSelection()
    }

    fun selectAllVisible() = terminalViewRef?.selectAllVisible()
    fun clearTerminal() { terminalViewRef?.clearSelection(); activeSessionId?.let { sessionMap[it]?.writeBytes("\u001b[2J\u001b[H".toByteArray()) } }
    fun resetTerminal() { terminalViewRef?.clearSelection(); activeSessionId?.let { sessionMap[it]?.writeBytes("\u001bc".toByteArray()) } }

    fun openSettings() { showContainerManage = false; showSettings = true }
    fun openContainerManage() { showSettings = false; showContainerManage = true }
    fun closeOverlays() { showSettings = false; showContainerManage = false }
    fun rebuildBaseSystem() { closeOverlays(); startOrReconnect(ContainerResetKind.REBUILD_BASE) }
    fun restoreDefaultEnv() { closeOverlays(); startOrReconnect(ContainerResetKind.RESTORE_DEFAULT) }
    fun clearUserData() { closeOverlays(); startOrReconnect(ContainerResetKind.CLEAR_ALL) }

    fun openSearch() { searchActive = true; refreshSearchHighlights() }
    fun updateSearchQuery(q: String) { searchQuery = q; runSearch() }
    fun toggleSearchCaseSensitive() { searchCaseSensitive = !searchCaseSensitive; runSearch() }

    private fun runSearch() {
        searchStepJob?.cancel()
        val gs = activeSessionId?.let { sessionMap[it] } ?: return
        gs.searchStart(searchQuery.ifEmpty { null }, searchCaseSensitive)
        if (searchQuery.isEmpty()) { searchCurrent = 0; searchTotal = 0; terminalViewRef?.setSearchHighlights(null); return }
        searchStepJob = scope.launch {
            repeat(30) {
                val res = gs.searchStep() ?: return@launch
                searchTotal = res[1]; searchCurrent = if (res[2] >= 0) res[2] else 0
                refreshSearchHighlights()
                if (res[0] == GhosttyNative.SEARCH_STATUS_COMPLETE) return@launch
                delay(16L)
            }
        }
    }

    fun stepSearchMatch(nextOlder: Boolean) {
        val gs = activeSessionId?.let { sessionMap[it] } ?: return
        val res = gs.searchSelect(nextOlder) ?: return
        searchTotal = res[0]; searchCurrent = if (res[1] >= 0) res[1] else 0
        refreshSearchHighlights(); terminalViewRef?.refreshFrame(forceFull = true)
    }

    fun closeSearch() {
        searchStepJob?.cancel(); searchActive = false; searchQuery = ""; searchCurrent = 0; searchTotal = 0
        activeSessionId?.let { sessionMap[it]?.searchClear() }
        terminalViewRef?.setSearchHighlights(null)
    }

    private fun refreshSearchHighlights() {
        val gs = activeSessionId?.let { sessionMap[it] }
        terminalViewRef?.setSearchHighlights(if (searchActive && gs != null) gs.searchViewportMatches() else null)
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

    fun copySharedText(text: String) { copyTextToClipboard(text); showToast("已复制分享内容到剪贴板") }
    fun showToast(msg: String) { toastMessage = msg; toastJob?.cancel(); toastJob = scope.launch { delay(1400L); toastMessage = null } }
    fun dispose() = closeAllLocalSessions()

    private fun closeAllLocalSessions() { sessionMap.values.forEach { it.close() }; sessionMap.clear() }
    private fun updateBootStatus(msg: String) { scope.launch(Dispatchers.Main) { bootStatus = msg } }
    private fun updateForegroundNotification() = TerminalForegroundService.updateStatus(context, sessionItems.size.coerceAtLeast(1), "Ubuntu 26.04.1 LTS 运行中")
    private fun copyTextToClipboard(text: String) { (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("MarkS", text)) }
    private fun readTextFromClipboard(): String? = (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
    private inline fun updateItem(id: Int, transform: (SessionUiItem) -> SessionUiItem) { val idx = sessionItems.indexOfFirst { it.id == id }; if (idx >= 0) sessionItems[idx] = transform(sessionItems[idx]) }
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
    private fun parseOscPwd(raw: String): String {
        if (raw.isBlank()) return "/root"
        return if (raw.startsWith("file://")) runCatching { URI(raw).path }.getOrNull()?.ifBlank { "/root" } ?: raw else raw
    }
}
