package com.marks.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import kotlinx.coroutines.launch

/**
 * Pure zero-top-bar terminal Compose shell assembling drawer, canvas, transient search bar,
 * transient scroll-to-bottom FAB, selection popup, ExtraKeysBar, Settings & Container sheets.
 */
@Composable
fun TerminalScreen(
    state: TerminalAppState,
    drawerState: DrawerState,
) {
    val scope = rememberCoroutineScope()

    if (!state.isReady) {
        BootScreen(
            status = state.bootStatus,
            error = state.bootError,
            onRetry = { state.startOrReconnect(resetKind = null) },
        )
        return
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen,
        scrimColor = Color(0x99000000),
        drawerContent = {
            SessionDrawerContent(
                sessions = state.sessionItems,
                activeSessionId = state.activeSessionId,
                onSelectSession = { id ->
                    state.selectSession(id)
                    scope.launch { drawerState.close() }
                },
                onNewSession = {
                    state.createSession()
                    scope.launch { drawerState.close() }
                },
                onRenameSession = { id, name -> state.renameSession(id, name) },
                onKillSession = { id -> state.killSession(id) },
                onOpenSettings = {
                    scope.launch { drawerState.close() }
                    state.openSettings()
                },
            )
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF000000))
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                var termW by remember { mutableIntStateOf(0) }
                var termH by remember { mutableIntStateOf(0) }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .onSizeChanged {
                                termW = it.width
                                termH = it.height
                            },
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                GhosttyTerminalView(ctx).apply {
                                    state.bindTerminalView(this)
                                    setFontSizeSp(state.fontSizeSp)
                                    onRequestOpenDrawer = {
                                        state.refreshDrawerForegroundInfo()
                                        scope.launch { drawerState.open() }
                                    }
                                    onFontSizeChanged = { sp -> state.updateFontSize(sp) }
                                    onStickyModifiersChanged = { c, a -> state.updateStickyModifiers(c, a) }
                                    onSelectionChanged = { anchor -> state.updateSelectionAnchor(anchor) }
                                    onScrolledOffBottomChanged = { off -> state.isScrolledOffBottom = off }
                                    onSearchShortcut = { state.openSearch() }
                                    onJumpToBottomShortcut = { state.isScrolledOffBottom = false }
                                    onTerminalResize = { c, r, wPx, hPx -> state.onTerminalResized(c, r, wPx, hPx) }
                                }
                            },
                        )

                        SelectionPopup(
                            anchor = state.selectionAnchor,
                            containerW = termW,
                            containerH = termH,
                            onCopy = { state.copySelection() },
                            onPaste = { state.pasteClipboard() },
                            onSelectAll = { state.selectAllVisible() },
                            onClear = { state.clearTerminal() },
                            onResetTerminal = { state.resetTerminal() },
                            onSearch = { state.openSearch() },
                        )
                    }

                    SearchOverlayBar(
                        visible = state.searchActive,
                        query = state.searchQuery,
                        caseSensitive = state.searchCaseSensitive,
                        currentMatch = state.searchCurrent,
                        totalMatches = state.searchTotal,
                        onQueryChange = { state.updateSearchQuery(it) },
                        onToggleCaseSensitive = { state.toggleSearchCaseSensitive() },
                        onPrev = { state.stepSearchMatch(nextOlder = true) },
                        onNext = { state.stepSearchMatch(nextOlder = false) },
                        onClose = { state.closeSearch() },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )

                    if (state.isScrolledOffBottom) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(14.dp)
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(Color(0xB820232B))
                                .border(1.dp, Color(0x26FFFFFF), CircleShape)
                                .clickable { state.scrollToBottom() },
                        ) {
                            Text("↓", fontSize = 16.sp, color = Color(0xFFE8ECF2))
                        }
                    }
                }

                ExtraKeysBar(
                    ctrlActive = state.ctrlActive,
                    altActive = state.altActive,
                    onAction = { action -> state.handleExtraKey(action) },
                )
            }

            if (state.showSettings || state.showContainerManage) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x99000000))
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                        ) { state.closeOverlays() },
                )
            }

            if (state.showSettings) {
                SettingsSheet(
                    fontSizeSp = state.fontSizeSp,
                    onAdjustFontSize = { delta -> state.adjustFontSize(delta) },
                    onToggleKeyboard = {
                        state.closeOverlays()
                        state.toggleSoftKeyboard()
                    },
                    onOpenContainerManage = { state.openContainerManage() },
                    onDismiss = { state.closeOverlays() },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            if (state.showContainerManage) {
                ContainerManageSheet(
                    backups = emptyList(),
                    onRebuildBaseSystem = { state.rebuildBaseSystem() },
                    onRestoreDefaultEnv = { state.restoreDefaultEnv() },
                    onClearUserData = { state.clearUserData() },
                    onCreateBackup = { state.showToast("备份功能将在 Stage 5 接入") },
                    onVerifyBackup = { state.showToast("备份校验将在 Stage 5 接入") },
                    onRestoreBackup = { state.showToast("备份恢复将在 Stage 5 接入") },
                    onDismiss = { state.closeOverlays() },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            state.toastMessage?.let { msg ->
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 108.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF22252E))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(msg, fontSize = 12.sp, color = Color(0xFFF1F5F9))
                }
            }
        }
    }
}

@Composable
private fun BootScreen(
    status: String,
    error: String?,
    onRetry: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF000000))
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Text("MarkS", color = Color(0xFFE8ECF2), fontSize = 22.sp, fontFamily = FontFamily.Monospace)
            if (error == null) {
                CircularProgressIndicator(color = Color(0xFF5BA8FF))
                Text(status, color = Color(0xFF8B93A3), fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            } else {
                Text("初始化失败：$error", color = Color(0xFFF87171), fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                Button(onClick = onRetry) { Text("重试") }
            }
        }
    }
}
