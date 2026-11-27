package com.marks.terminal.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure zero-top-bar terminal Compose shell assembling real-time finger-following session drawer,
 * canvas, transient search bar, scroll-to-bottom FAB, selection popup, ExtraKeysBar, and sheets.
 */
@Composable
fun TerminalScreen(
    state: TerminalAppState,
    drawerOpen: Boolean,
    onDrawerOpenChange: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val drawerAnim = remember { Animatable(if (drawerOpen) 1f else 0f) }

    LaunchedEffect(drawerOpen) {
        val target = if (drawerOpen) 1f else 0f
        if (drawerOpen) state.refreshDrawerForegroundInfo()
        if (drawerAnim.targetValue != target || (!drawerAnim.isRunning && drawerAnim.value != target)) {
            drawerAnim.animateTo(target, spring(dampingRatio = 0.86f, stiffness = 480f))
        }
    }

    fun setDrawerOpen(open: Boolean) {
        if (open) state.refreshDrawerForegroundInfo()
        onDrawerOpenChange(open)
        val target = if (open) 1f else 0f
        scope.launch {
            if (drawerAnim.targetValue != target || (!drawerAnim.isRunning && drawerAnim.value != target)) {
                drawerAnim.animateTo(target, spring(dampingRatio = 0.86f, stiffness = 480f))
            }
        }
    }

    if (!state.isReady) {
        BootScreen(
            status = state.bootStatus,
            error = state.bootError,
            onRetry = { state.startOrReconnect(resetKind = null) },
        )
        return
    }

    val drawerOpenOrDragging = drawerAnim.value > 0.01f
    BackHandler(
        enabled = drawerOpenOrDragging || state.showSettings || state.showContainerManage ||
            state.searchActive || state.selectionAnchor.hasSelection,
    ) {
        when {
            state.showContainerManage || state.showSettings -> state.closeOverlays()
            drawerOpenOrDragging -> setDrawerOpen(false)
            state.searchActive -> state.closeSearch()
            state.selectionAnchor.hasSelection -> state.clearSelection()
        }
    }

    var rootW by remember { mutableIntStateOf(with(density) { 394.dp.roundToPx() }) }
    val drawerWidthPx = min(rootW * 0.74f, with(density) { 284.dp.toPx() }).coerceAtLeast(1f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF000000))
            .onSizeChanged { rootW = it.width },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.ime)),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                var termW by remember { mutableIntStateOf(0) }
                var termH by remember { mutableIntStateOf(0) }

                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 2.dp, vertical = 2.dp)
                            .onSizeChanged { termW = it.width; termH = it.height },
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                GhosttyTerminalView(ctx).apply {
                                    setFontSizeSp(state.fontSizeSp)
                                    onRequestOpenDrawer = { setDrawerOpen(true) }
                                    onDrawerDragDelta = { dx ->
                                        scope.launch { drawerAnim.snapTo((dx / drawerWidthPx).coerceIn(0f, 1f)) }
                                    }
                                    onDrawerDragFinished = { shouldOpen ->
                                        setDrawerOpen(shouldOpen || drawerAnim.value > 0.28f)
                                    }
                                    onFontSizeChanged = { sp -> state.updateFontSize(sp) }
                                    onStickyModifiersChanged = { c, a -> state.updateStickyModifiers(c, a) }
                                    onSelectionChanged = { anchor -> state.updateSelectionAnchor(anchor) }
                                    onScrolledOffBottomChanged = { off -> state.isScrolledOffBottom = off }
                                    onSearchShortcut = { state.openSearch() }
                                    onJumpToBottomShortcut = { state.isScrolledOffBottom = false }
                                    onTerminalResize = { c, r, wPx, hPx -> state.onTerminalResized(c, r, wPx, hPx) }
                                    onCopyText = { state.copyTextDirect(it) }
                                    onPasteClipboard = { state.pasteClipboard() }
                                    onWriteError = { state.showToast(it) }
                                    state.bindTerminalView(this)
                                }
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
                                onClear = { state.clearTerminal() },
                                onResetTerminal = { state.resetTerminal() },
                                onSearch = { state.openSearch() },
                                onCut = { state.cutSelection() },
                                onDelete = { state.deleteSelection() },
                            )
                        }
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
                    onToggleKeyboard = { state.closeOverlays(); state.toggleSoftKeyboard() },
                    onOpenContainerManage = { state.openContainerManage() },
                    onDismiss = { state.closeOverlays() },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            if (state.showContainerManage) {
                ContainerManageSheet(
                    backups = state.backupItems,
                    onRebuildBaseSystem = { state.rebuildBaseSystem() },
                    onRestoreDefaultEnv = { state.restoreDefaultEnv() },
                    onClearUserData = { state.clearUserData() },
                    onCreateBackup = { full -> state.createBackup(full) },
                    onVerifyBackup = { id -> state.verifyBackup(id) },
                    onRestoreBackup = { id -> state.restoreBackup(id) },
                    onDismiss = { state.closeOverlays() },
                    modifier = Modifier.align(Alignment.BottomCenter),
                    isBusy = state.isContainerBusy,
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

        val closeDragState = rememberDraggableState { deltaPx ->
            scope.launch { drawerAnim.snapTo((drawerAnim.value + deltaPx / drawerWidthPx).coerceIn(0f, 1f)) }
        }

        if (drawerAnim.value > 0.005f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.60f * drawerAnim.value))
                    .draggable(
                        state = closeDragState,
                        orientation = Orientation.Horizontal,
                        onDragStopped = { vel -> setDrawerOpen(drawerAnim.value > 0.65f && vel > -600f) },
                    )
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { setDrawerOpen(false) },
            )
        }

        if (drawerAnim.value > 0.001f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .offset { IntOffset(((drawerAnim.value - 1f) * drawerWidthPx).roundToInt(), 0) }
                    .draggable(
                        state = closeDragState,
                        orientation = Orientation.Horizontal,
                        onDragStopped = { vel -> setDrawerOpen(drawerAnim.value > 0.65f && vel > -600f) },
                    ),
            ) {
                SessionDrawerContent(
                    sessions = state.sessionItems,
                    activeSessionId = state.activeSessionId,
                    onSelectSession = { id -> state.selectSession(id); setDrawerOpen(false) },
                    onNewSession = { state.createSession(); setDrawerOpen(false) },
                    onRenameSession = { id, name -> state.renameSession(id, name) },
                    onKillSession = { id -> state.killSession(id) },
                    onOpenSettings = { setDrawerOpen(false); state.openSettings() },
                )
            }
        }
    }
}

@Composable
private fun BootScreen(status: String, error: String?, onRetry: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().background(Color(0xFF000000)).statusBarsPadding().navigationBarsPadding(),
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
