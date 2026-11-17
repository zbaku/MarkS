package com.marks.terminal

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.marks.terminal.service.RootDaemonManager
import com.marks.terminal.service.RootfsInstaller
import com.marks.terminal.service.TerminalForegroundService
import com.marks.terminal.ui.ExtraKeyAction
import com.marks.terminal.ui.ExtraKeysBar
import com.marks.terminal.ui.GhosttyTerminalView
import com.marks.terminal.ui.SessionDrawerContent
import com.marks.terminal.ui.SessionUiItem
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

class MainActivity : ComponentActivity() {
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* optional notification permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF0D1117.toInt()),
            navigationBarStyle = SystemBarStyle.dark(0xFF161B22.toInt()),
        )
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            MarkSTerminalApp()
        }
    }
}

@Composable
private fun MarkSTerminalApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    var bootStatus by remember { mutableStateOf("正在初始化 MarkS...") }
    var bootError by remember { mutableStateOf<String?>(null) }
    var isReady by remember { mutableStateOf(false) }

    val sessionItems = remember { mutableStateListOf<SessionUiItem>() }
    val sessionMap = remember { HashMap<Int, GhosttySession>() }
    var activeSessionId by remember { mutableStateOf<Int?>(null) }

    var ctrlActive by remember { mutableStateOf(false) }
    var altActive by remember { mutableStateOf(false) }
    var fontSizeSp by remember { mutableFloatStateOf(13.5f) }
    var terminalCols by remember { mutableStateOf(80) }
    var terminalRows by remember { mutableStateOf(24) }
    var terminalViewRef by remember { mutableStateOf<GhosttyTerminalView?>(null) }

    val sockPath = remember { RootDaemonManager.socketPath(context) }

    fun attachOrOpenSession(id: Int, pid: Int, title: String, cols: Int, rows: Int) {
        val existing = sessionMap[id]
        if (existing != null) {
            activeSessionId = id
            terminalViewRef?.attachSession(existing)
            return
        }
        val gs = GhosttySession(id, cols, rows)
        gs.onTitleChanged = { newTitle ->
            scope.launch(Dispatchers.Main) {
                val idx = sessionItems.indexOfFirst { it.id == id }
                if (idx >= 0) sessionItems[idx] = sessionItems[idx].copy(title = newTitle)
            }
        }
        gs.onPwdChanged = { rawPwd ->
            val cleaned = parseOscPwd(rawPwd)
            scope.launch(Dispatchers.Main) {
                val idx = sessionItems.indexOfFirst { it.id == id }
                if (idx >= 0) sessionItems[idx] = sessionItems[idx].copy(cwd = cleaned)
            }
        }
        gs.onClipboardWrite = { text ->
            scope.launch(Dispatchers.Main) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("MarkS", text))
            }
            scope.launch(Dispatchers.IO) {
                RootDaemonManager.syncClipboardToDaemon(sockPath, text)
            }
        }
        gs.onClipboardRead = {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        }
        gs.onNotification = { nTitle, nBody ->
            TerminalForegroundService.postAlert(context, nTitle.ifBlank { title }, nBody)
        }
        gs.onProgramStatus = { state, _, progress, _, app, pTitle, msg ->
            val label = buildString {
                if (app.isNotBlank()) append(app) else if (pTitle.isNotBlank()) append(pTitle)
                val stateTag = when (state) {
                    GhosttyNative.PROGRAM_STATUS_WORKING -> if (progress >= 0) "运行中 $progress%" else "运行中"
                    GhosttyNative.PROGRAM_STATUS_DONE -> "已完成"
                    GhosttyNative.PROGRAM_STATUS_BLOCKED -> "等待输入"
                    GhosttyNative.PROGRAM_STATUS_ERROR -> "错误"
                    GhosttyNative.PROGRAM_STATUS_IDLE -> "空闲"
                    else -> ""
                }
                if (stateTag.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(stateTag)
                }
            }
            scope.launch(Dispatchers.Main) {
                val idx = sessionItems.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    sessionItems[idx] = sessionItems[idx].copy(
                        programState = state,
                        programLabel = if (state == GhosttyNative.PROGRAM_STATUS_CLEAR) "" else label,
                    )
                }
            }
            if (state == GhosttyNative.PROGRAM_STATUS_DONE ||
                state == GhosttyNative.PROGRAM_STATUS_BLOCKED ||
                state == GhosttyNative.PROGRAM_STATUS_ERROR
            ) {
                val alertTitle = app.ifBlank { pTitle }.ifBlank { "MarkS #$id" }
                val alertBody = msg.ifBlank { label }
                TerminalForegroundService.postAlert(context, alertTitle, alertBody)
                TerminalForegroundService.updateStatus(context, sessionItems.size.coerceAtLeast(1), "$alertTitle: $alertBody")
            }
        }
        gs.onClosed = {
            scope.launch(Dispatchers.Main) {
                val idx = sessionItems.indexOfFirst { it.id == id }
                if (idx >= 0) sessionItems[idx] = sessionItems[idx].copy(alive = false)
            }
        }

        if (gs.attachToRootd(sockPath, cols, rows)) {
            sessionMap[id] = gs
            if (sessionItems.none { it.id == id }) {
                sessionItems.add(SessionUiItem(id = id, pid = pid, title = title, cwd = "/root", alive = true))
            }
            if (activeSessionId == null || activeSessionId == id) {
                activeSessionId = id
                terminalViewRef?.attachSession(gs)
            }
        } else {
            gs.close()
        }
    }

    fun startOrReconnect(resetFirst: Boolean = false) {
        isReady = false
        bootError = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (resetFirst) {
                        sessionMap.values.forEach { it.close() }
                        sessionMap.clear()
                        withContext(Dispatchers.Main) {
                            sessionItems.clear()
                            activeSessionId = null
                        }
                        RootfsInstaller.resetContainer(context) { msg ->
                            scope.launch(Dispatchers.Main) { bootStatus = msg }
                        }
                    } else {
                        RootfsInstaller.ensureInstalled(context) { msg ->
                            scope.launch(Dispatchers.Main) { bootStatus = msg }
                        }
                    }

                    scope.launch(Dispatchers.Main) { bootStatus = "正在启动 marks-rootd 守护进程..." }
                    check(RootDaemonManager.ensureDaemonRunning(context)) {
                        "marks-rootd 未能在 rootd.sock 上正常响应"
                    }

                    val existing = RootDaemonManager.listSessions(sockPath).filter { it.alive }
                    if (existing.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            existing.forEach { info ->
                                attachOrOpenSession(info.id, info.pid, info.title, terminalCols, terminalRows)
                            }
                            activeSessionId = existing.first().id
                            terminalViewRef?.attachSession(sessionMap[activeSessionId])
                        }
                    } else {
                        val newId = RootDaemonManager.createSession(sockPath, terminalCols, terminalRows, "bash")
                        withContext(Dispatchers.Main) {
                            attachOrOpenSession(newId, 0, "bash", terminalCols, terminalRows)
                        }
                    }
                }
                TerminalForegroundService.updateStatus(
                    context,
                    sessionItems.size.coerceAtLeast(1),
                    "Ubuntu 26.04.1 LTS 运行中",
                )
                isReady = true
            } catch (t: Throwable) {
                bootError = t.message ?: t.javaClass.simpleName
            }
        }
    }

    DisposableEffect(Unit) {
        startOrReconnect(resetFirst = false)
        onDispose {
            sessionMap.values.forEach { it.close() }
            sessionMap.clear()
        }
    }

    if (!isReady) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0D1117))
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                Text(
                    text = "MarkS Terminal",
                    color = Color(0xFFE6EDF3),
                    fontSize = 22.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (bootError == null) {
                    CircularProgressIndicator(color = Color(0xFF58A6FF))
                    Text(
                        text = bootStatus,
                        color = Color(0xFF8B949E),
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                } else {
                    Text(
                        text = "初始化失败：$bootError",
                        color = Color(0xFFF85149),
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Button(onClick = { startOrReconnect(resetFirst = false) }) {
                        Text("重试")
                    }
                }
            }
        }
        return
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen,
        drawerContent = {
            SessionDrawerContent(
                sessions = sessionItems,
                activeSessionId = activeSessionId,
                fontSizeSp = fontSizeSp,
                onSelectSession = { id ->
                    activeSessionId = id
                    terminalViewRef?.attachSession(sessionMap[id])
                    scope.launch { drawerState.close() }
                },
                onNewSession = {
                    scope.launch(Dispatchers.IO) {
                        val newId = RootDaemonManager.createSession(sockPath, terminalCols, terminalRows, "bash")
                        withContext(Dispatchers.Main) {
                            activeSessionId = newId
                            attachOrOpenSession(newId, 0, "bash", terminalCols, terminalRows)
                            TerminalForegroundService.updateStatus(
                                context,
                                sessionItems.size.coerceAtLeast(1),
                                "Ubuntu 26.04.1 LTS 运行中",
                            )
                            drawerState.close()
                        }
                    }
                },
                onRenameSession = { id, newTitle ->
                    val idx = sessionItems.indexOfFirst { it.id == id }
                    if (idx >= 0) sessionItems[idx] = sessionItems[idx].copy(title = newTitle)
                },
                onKillSession = { id ->
                    sessionMap.remove(id)?.close()
                    sessionItems.removeAll { it.id == id }
                    scope.launch(Dispatchers.IO) {
                        RootDaemonManager.killSession(sockPath, id)
                        if (sessionItems.isEmpty()) {
                            val newId = RootDaemonManager.createSession(sockPath, terminalCols, terminalRows, "bash")
                            withContext(Dispatchers.Main) {
                                activeSessionId = newId
                                attachOrOpenSession(newId, 0, "bash", terminalCols, terminalRows)
                            }
                        } else if (activeSessionId == id) {
                            withContext(Dispatchers.Main) {
                                val nextId = sessionItems.first().id
                                activeSessionId = nextId
                                terminalViewRef?.attachSession(sessionMap[nextId])
                            }
                        }
                        TerminalForegroundService.updateStatus(
                            context,
                            sessionItems.size.coerceAtLeast(1),
                            "Ubuntu 26.04.1 LTS 运行中",
                        )
                    }
                },
                onAdjustFontSize = { delta ->
                    fontSizeSp = (fontSizeSp + delta).coerceIn(8f, 32f)
                    terminalViewRef?.setFontSizeSp(fontSizeSp)
                },
                onResetContainer = {
                    scope.launch { drawerState.close() }
                    startOrReconnect(resetFirst = true)
                },
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0D1117))
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    GhosttyTerminalView(ctx).apply {
                        terminalViewRef = this
                        onRequestOpenDrawer = {
                            scope.launch { drawerState.open() }
                        }
                        onFontSizeChanged = { newSp ->
                            fontSizeSp = newSp
                        }
                        onStickyModifiersChanged = { c, a ->
                            ctrlActive = c
                            altActive = a
                        }
                        onTerminalResize = { c, r, wPx, hPx ->
                            terminalCols = c
                            terminalRows = r
                            val aid = activeSessionId
                            if (aid != null) {
                                scope.launch(Dispatchers.IO) {
                                    RootDaemonManager.resizeSession(sockPath, aid, c, r, c * wPx, r * hPx)
                                }
                            }
                        }
                        activeSessionId?.let { aid -> attachSession(sessionMap[aid]) }
                    }
                },
            )

            ExtraKeysBar(
                ctrlActive = ctrlActive,
                altActive = altActive,
                onAction = { action ->
                    val view = terminalViewRef
                    when (action) {
                        is ExtraKeyAction.Key -> view?.sendSpecialKey(action.ghosttyKey)
                        is ExtraKeyAction.Text -> view?.sendTextOrKey(action.value)
                        ExtraKeyAction.ToggleCtrl -> {
                            ctrlActive = !ctrlActive
                            view?.setStickyModifiers(ctrlActive, altActive)
                        }
                        ExtraKeyAction.ToggleAlt -> {
                            altActive = !altActive
                            view?.setStickyModifiers(ctrlActive, altActive)
                        }
                        ExtraKeyAction.ToggleIme -> view?.toggleSoftKeyboard()
                        ExtraKeyAction.OpenDrawer -> scope.launch { drawerState.open() }
                        ExtraKeyAction.Paste -> {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!clip.isNullOrEmpty()) {
                                activeSessionId?.let { aid -> sessionMap[aid]?.pasteText(clip, isClipboard = true) }
                            }
                        }
                    }
                },
            )
        }
    }
}

private fun parseOscPwd(raw: String): String {
    if (raw.isBlank()) return "/root"
    if (raw.startsWith("file://")) {
        return runCatching { URI(raw).path }.getOrNull()?.ifBlank { "/root" } ?: raw
    }
    return raw
}
