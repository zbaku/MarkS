package com.marks.terminal.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import kotlinx.coroutines.delay

/**
 * Terminal Compose shell assembling top SessionTabBar, terminal canvas,
 * scroll-to-bottom keycap, selection popup, ExtraKeysBar, and standalone SettingsScreen.
 */
@Composable
fun TerminalScreen(
    state: TerminalAppState,
) {
    MarksMaterialTheme(appearance = state.themeAppearance) {
        val colors = MarksTheme.colors
        val bootPreview = state.debugBootPreview
        if (!state.isReady || bootPreview != null) {
            var bootDelayElapsed by remember(state.isReady) { mutableStateOf(false) }
            LaunchedEffect(state.isReady, state.isHeavyBootWork, state.bootError, bootPreview) {
                if (!state.isReady && !state.isHeavyBootWork && state.bootError == null && bootPreview == null) {
                    bootDelayElapsed = false
                    delay(850L)
                    bootDelayElapsed = true
                }
            }
            val showBootUi = bootPreview != null || state.bootError != null || state.isHeavyBootWork || bootDelayElapsed
            if (showBootUi) {
                val status = when (bootPreview) {
                    "loading" -> "正在解压 Ubuntu 26.04 LTS 根文件系统..."
                    else -> state.bootStatus
                }
                val error = when (bootPreview) {
                    "loading" -> null
                    "error" -> "marks-rootd 未能在 rootd.sock 上正常响应"
                    else -> state.bootError
                }
                BootScreen(
                    status = status,
                    error = error,
                    onRetry = {
                        if (bootPreview != null) {
                            state.closeOverlays()
                        } else {
                            state.startOrReconnect(resetContainer = false)
                        }
                    },
                )
            } else {
                Box(modifier = Modifier.fillMaxSize().background(colors.terminal))
            }
            return@MarksMaterialTheme
        }

        LaunchedEffect(state.activeSessionId, state.sessionItems.size) {
            state.refreshSessionForegroundInfo()
        }

        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(lifecycleOwner, state.isReady) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(2_000L)
                    state.refreshSessionForegroundInfo()
                }
            }
        }

        BackHandler(
            enabled = state.showSettings || state.selectionAnchor.hasSelection,
        ) {
            when {
                state.showSettings -> state.closeOverlays()
                state.selectionAnchor.hasSelection -> state.clearSelection()
            }
        }

        val animationsEnabled = rememberAnimationsEnabled()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.terminal),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    var termW by remember { mutableIntStateOf(0) }
                    var termH by remember { mutableIntStateOf(0) }

                    SessionTabBar(
                        sessions = state.sessionItems,
                        activeSessionId = state.activeSessionId,
                        onSelectSession = { id -> state.selectSession(id) },
                        onNewSession = { state.createSession() },
                        onRenameSession = { id, name -> state.renameSession(id, name) },
                        onKillSession = { id -> state.killSession(id) },
                        onOpenSettings = { state.openSettings() },
                        onToggleKeyboard = { state.toggleSoftKeyboard() },
                    )

                    Box(modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 2.dp, vertical = 2.dp)
                                .onSizeChanged { termW = it.width; termH = it.height },
                        ) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize().clipToBounds(),
                                factory = { ctx ->
                                    GhosttyTerminalView(ctx).apply {
                                        setFontSizeSp(state.fontSizeSp)
                                        setThemeAppearance(state.themeAppearance)
                                        onFontSizeChanged = { sp -> state.updateFontSize(sp) }
                                        onStickyModifiersChanged = { c, a -> state.updateStickyModifiers(c, a) }
                                        onSelectionChanged = { anchor -> state.updateSelectionAnchor(anchor) }
                                        onScrolledOffBottomChanged = { off -> state.onViewportScrollChanged(offBottom = off) }
                                        onJumpToBottomShortcut = { state.onViewportScrollChanged(offBottom = false) }
                                        onTerminalResize = { c, r, wPx, hPx -> state.onTerminalResized(c, r, wPx, hPx) }
                                        onCopyText = { state.copyTextDirect(it) }
                                        onPasteClipboard = { state.pasteClipboard() }
                                        onWriteError = { state.showToast(it) }
                                        state.bindTerminalView(this)
                                    }
                                },
                                update = { view ->
                                    view.setThemeAppearance(state.themeAppearance)
                                },
                            )

                            if (state.selectionAnchor.hasSelection && !state.selectionAnchor.isDragging) {
                                SelectionPopup(
                                    anchor = state.selectionAnchor,
                                    containerW = termW,
                                    containerH = termH,
                                    onCopy = { state.copySelection() },
                                    onPaste = { state.pasteClipboard() },
                                    onSelectAll = { state.selectAllVisible() },
                                    onCut = { state.cutSelection() },
                                    onDelete = { state.deleteSelection() },
                                )
                            }
                        }

                        if (state.isScrolledOffBottom) {
                            MarksIconButton(
                                icon = MarksIconKind.ArrowDown,
                                contentDescription = "回到底部",
                                onClick = { state.scrollToBottom() },
                                size = 36.dp,
                                iconSize = 16.dp,
                                tint = colors.text,
                                background = colors.surface,
                                borderColor = colors.borderStrong,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(14.dp),
                            )
                        }
                    }

                    ExtraKeysBar(
                        ctrlActive = state.ctrlActive,
                        altActive = state.altActive,
                        vibrationEnabled = state.vibrationEnabled,
                        onAction = { action -> state.handleExtraKey(action) },
                    )
                }
            }

            AnimatedVisibility(
                visible = state.showSettings,
                enter = if (animationsEnabled) {
                    fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 16 }
                } else {
                    fadeIn(snap()) + slideInVertically(snap()) { 0 }
                },
                exit = if (animationsEnabled) {
                    fadeOut(tween(150)) + slideOutVertically(tween(180)) { it / 16 }
                } else {
                    fadeOut(snap()) + slideOutVertically(snap()) { 0 }
                },
            ) {
                SettingsScreen(
                    vibrationEnabled = state.vibrationEnabled,
                    rawPtyRecording = state.rawPtyRecording,
                    appearance = state.themeAppearance,
                    initialOpenThemeSettings = state.initialOpenThemeSettings,
                    isRootdHealthy = state.isRootdHealthy,
                    isBridgeListening = state.isBridgeListeningUi,
                    activeSessionCount = state.sessionItems.count { it.alive },
                    logsSummary = state.logsSummary,
                    isBusy = state.isContainerBusy,
                    onBack = { state.closeOverlays() },
                    onSelectTheme = { state.selectTheme(it) },
                    onSelectCursorShape = { state.selectCursorShape(it) },
                    onSelectCursorEffect = { state.selectCursorEffect(it) },
                    onTogglePureBlackOled = { state.setPureBlackOled(it) },
                    onToggleVibration = { enabled -> state.updateVibrationEnabled(enabled) },
                    onToggleKeyboard = {
                        state.closeOverlays()
                        state.toggleSoftKeyboard()
                    },
                    onToggleRawPtyRecording = { enabled -> state.updateRawPtyRecording(enabled) },
                    onClearLogs = { state.clearDiagnosticLogs() },
                    onResetUbuntu = { state.resetUbuntuContainer() },
                )
            }

            state.toastMessage?.let { msg ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(bottom = 108.dp)
                        .clip(colors.shape)
                        .background(colors.surfaceElevated)
                        .border(0.5.dp, colors.borderStrong, colors.shape)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    MarksVectorIcon(kind = MarksIconKind.Check, tint = colors.success, size = 14.dp)
                    Text(msg, fontSize = 12.sp, color = colors.text)
                }
            }
        }
    }
}

@Composable
private fun BootScreen(status: String, error: String?, onRetry: () -> Unit) {
    val colors = MarksTheme.colors
    val isError = error != null
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.terminal)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(60.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.borderStrong, RoundedCornerShape(14.dp)),
            ) {
                MarksVectorIcon(
                    kind = MarksIconKind.TerminalPrompt,
                    tint = colors.text,
                    accentTint = if (isError) colors.danger else colors.accent,
                    size = 30.dp,
                    strokeWidthDp = 2.2f,
                )
            }

            Text(
                text = "MarkS",
                color = colors.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
            )

            Column(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .fillMaxWidth()
                    .clip(colors.shape)
                    .background(colors.surface)
                    .border(
                        0.5.dp,
                        if (isError) colors.dangerBorder else colors.borderStrong,
                        colors.shape,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!isError) {
                    Text(
                        text = status,
                        color = colors.keyLabel,
                        fontSize = 12.5.sp,
                    )
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape),
                        color = colors.accent,
                        trackColor = colors.surfaceElevated,
                    )
                    Text(
                        text = "Ubuntu 26.04 LTS · native namespace",
                        color = colors.textDim,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        MarksVectorIcon(
                            kind = MarksIconKind.Warning,
                            tint = colors.danger,
                            size = 16.dp,
                        )
                        Text(
                            text = "初始化失败",
                            color = colors.danger,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = error.orEmpty(),
                        color = colors.icon,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    MarksButton(
                        label = "重试",
                        icon = MarksIconKind.Restore,
                        tone = MarksButtonTone.PRIMARY,
                        onClick = onRetry,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
