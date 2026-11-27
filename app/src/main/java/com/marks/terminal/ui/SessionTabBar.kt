package com.marks.terminal.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.vt.GhosttyNative

data class SessionUiItem(
    val id: Int,
    val uuid: String = "",
    val pid: Int = 0,
    val customName: String = "",
    val oscTitle: String = "",
    val cwd: String = "/root",
    val fgProcess: String = "bash",
    val alive: Boolean = true,
    val exitCode: Int = 0,
    val exitSig: Int = 0,
    val programState: Int = -1,
    val programLabel: String = "",
)

private val IDLE_SHELL_PROCESSES = setOf("bash", "sh", "zsh", "ash", "dash", "fish", "login", "su")

internal fun isIdleShellProcess(processName: String): Boolean {
    val clean = processName.trim().lowercase()
    return clean.isEmpty() || clean in IDLE_SHELL_PROCESSES
}

internal data class ChargingSweepState(
    val centerFraction: Float,
    val bandWidthFraction: Float,
    val alphaMultiplier: Float,
)

internal fun SessionUiItem.isForegroundTaskRunning(): Boolean {
    if (!alive) return false
    if (programState == GhosttyNative.PROGRAM_STATUS_WORKING) return true
    if (
        programState == GhosttyNative.PROGRAM_STATUS_DONE ||
        programState == GhosttyNative.PROGRAM_STATUS_BLOCKED ||
        programState == GhosttyNative.PROGRAM_STATUS_ERROR
    ) {
        return false
    }
    return !isIdleShellProcess(fgProcess)
}

internal fun computeChargingSweepState(phase: Float): ChargingSweepState {
    val clamped = phase.coerceIn(0f, 1f)
    val bandWidth = 0.55f
    val activeWindow = 0.75f
    if (clamped >= activeWindow) {
        return ChargingSweepState(
            centerFraction = 1f + bandWidth * 0.5f,
            bandWidthFraction = bandWidth,
            alphaMultiplier = 0f,
        )
    }
    val rawProgress = (clamped / activeWindow).coerceIn(0f, 1f)
    val eased = EaseInOut.transform(rawProgress).coerceIn(0f, 1f)
    val startCenter = -bandWidth * 0.5f
    val endCenter = 1f + bandWidth * 0.5f
    val center = startCenter + (endCenter - startCenter) * eased
    val fadeEdge = 0.12f
    val envelope = when {
        rawProgress < fadeEdge -> (rawProgress / fadeEdge).coerceIn(0f, 1f)
        rawProgress > 1f - fadeEdge -> ((1f - rawProgress) / fadeEdge).coerceIn(0f, 1f)
        else -> 1f
    }
    return ChargingSweepState(
        centerFraction = center,
        bandWidthFraction = bandWidth,
        alphaMultiplier = envelope,
    )
}

internal fun displayProcessName(fgProcess: String): String =
    fgProcess.trim().trimStart('-').substringAfterLast('/')

/**
 * Tab title: custom name wins; otherwise the running command name, else the default "MarkS".
 */
fun formatSessionDisplayTitle(item: SessionUiItem): String {
    val custom = item.customName.trim()
    if (custom.isNotEmpty()) return custom
    if (!item.alive) return "MarkS · 已退出"
    val proc = displayProcessName(item.fgProcess)
    return if (isIdleShellProcess(proc)) "MarkS" else proc
}

/**
 * Top horizontal session tab bar (animated tabs, close button, and soft shimmer sweep).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SessionTabBar(
    sessions: List<SessionUiItem>,
    activeSessionId: Int?,
    onSelectSession: (Int) -> Unit,
    onNewSession: () -> Unit,
    onRenameSession: (Int, String) -> Unit,
    onKillSession: (Int) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animationsEnabled = rememberAnimationsEnabled()
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val sessionSnapshots = sessions.toList()

    var menuSessionId by remember { mutableStateOf<Int?>(null) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<SessionUiItem?>(null) }
    var renameText by remember { mutableStateOf("") }

    LaunchedEffect(activeSessionId, sessionSnapshots.size, animationsEnabled) {
        val targetIndex = sessionSnapshots.indexOfFirst { it.id == activeSessionId }
        if (targetIndex < 0) return@LaunchedEffect

        suspend fun scrollTargetIntoSafeBounds(expectedWidthPx: Int) {
            val layoutInfo = listState.layoutInfo
            val fadePx = with(density) { MarksTheme.tabFadeWidth.roundToPx() }
            val safeEnd = (layoutInfo.viewportEndOffset - fadePx).coerceAtLeast(layoutInfo.viewportStartOffset)
            val visible = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }
            if (visible == null) {
                if (animationsEnabled) {
                    listState.animateScrollToItem(targetIndex)
                } else {
                    listState.scrollToItem(targetIndex)
                }
            } else if (visible.offset < layoutInfo.viewportStartOffset) {
                val delta = (visible.offset - layoutInfo.viewportStartOffset).toFloat()
                if (animationsEnabled) listState.animateScrollBy(delta) else listState.scrollBy(delta)
            } else {
                val projectedSize = maxOf(visible.size, expectedWidthPx)
                if (visible.offset + projectedSize > safeEnd) {
                    val delta = (visible.offset + projectedSize - safeEnd).toFloat()
                    if (animationsEnabled) listState.animateScrollBy(delta) else listState.scrollBy(delta)
                }
            }
        }

        val activeWidthPx = with(density) { MarksTheme.tabActiveWidth.roundToPx() }
        scrollTargetIntoSafeBounds(activeWidthPx)
        if (animationsEnabled) {
            kotlinx.coroutines.delay(MarksTheme.tabWidthAnimDurationMs.toLong())
            scrollTargetIntoSafeBounds(activeWidthPx)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MarksTheme.chrome)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(MarksTheme.tabBarHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LazyRow(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                    .drawWithContent {
                        drawContent()
                        if (listState.canScrollForward) {
                            val fadePx = MarksTheme.tabFadeWidth.toPx().coerceAtMost(size.width)
                            val startX = size.width - fadePx
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(Color.Black, Color.Transparent),
                                    startX = startX,
                                    endX = size.width,
                                ),
                                topLeft = Offset(startX, 0f),
                                size = Size(fadePx, size.height),
                                blendMode = BlendMode.DstIn,
                            )
                        }
                    },
                contentPadding = PaddingValues(
                    start = MarksTheme.tabBarStartPadding,
                    end = MarksTheme.tabFadeWidth,
                ),
                horizontalArrangement = Arrangement.spacedBy(MarksTheme.tabSpacing),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(sessionSnapshots, key = { _, item -> item.id }) { _, item ->
                    val selected = item.id == activeSessionId
                    val isRunning = item.isForegroundTaskRunning()

                    Box {
                        SessionTabItem(
                            title = formatSessionDisplayTitle(item),
                            selected = selected,
                            isRunning = isRunning,
                            animationsEnabled = animationsEnabled,
                            onSelect = { onSelectSession(item.id) },
                            onLongClick = { menuSessionId = item.id },
                            onClose = { onKillSession(item.id) },
                        )

                        DropdownMenu(
                            expanded = menuSessionId == item.id,
                            onDismissRequest = { menuSessionId = null },
                            shape = MarksTheme.shape,
                            containerColor = MarksTheme.tabActive,
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                        ) {
                            DropdownMenuItem(
                                text = { Text("重命名", color = MarksTheme.text) },
                                onClick = {
                                    menuSessionId = null
                                    renameTarget = item
                                    renameText = item.customName.ifBlank { formatSessionDisplayTitle(item) }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("关闭", color = MarksTheme.text) },
                                onClick = {
                                    menuSessionId = null
                                    onKillSession(item.id)
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "关闭其他",
                                        color = if (sessionSnapshots.size > 1) MarksTheme.text else MarksTheme.textDim,
                                    )
                                },
                                enabled = sessionSnapshots.size > 1,
                                onClick = {
                                    menuSessionId = null
                                    val others = sessionSnapshots.filter { it.id != item.id }
                                    for (other in others) {
                                        onKillSession(other.id)
                                    }
                                },
                            )
                        }
                    }
                }
            }

            TabBarActionButton(
                animationsEnabled = animationsEnabled,
                rotateOnPress = true,
                onClick = onNewSession,
            ) {
                PlusIcon(MarksTheme.icon)
            }

            Box(modifier = Modifier.padding(end = 4.dp)) {
                TabBarActionButton(
                    animationsEnabled = animationsEnabled,
                    rotateOnPress = false,
                    onClick = { moreMenuOpen = true },
                ) {
                    MoreVertIcon(MarksTheme.icon)
                }

                DropdownMenu(
                    expanded = moreMenuOpen,
                    onDismissRequest = { moreMenuOpen = false },
                    shape = MarksTheme.shape,
                    containerColor = MarksTheme.tabActive,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    DropdownMenuItem(
                        text = { Text("设置", color = MarksTheme.text) },
                        onClick = {
                            moreMenuOpen = false
                            onOpenSettings()
                        },
                    )
                }
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            shape = MarksTheme.shape,
            containerColor = MarksTheme.tabActive,
            titleContentColor = MarksTheme.text,
            textContentColor = MarksTheme.text,
            tonalElevation = 0.dp,
            title = { Text("重命名会话") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("会话名称（留空恢复动态标题）") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = MarksTheme.text,
                        unfocusedTextColor = MarksTheme.text,
                        focusedBorderColor = MarksTheme.accent,
                        unfocusedBorderColor = MarksTheme.divider,
                        focusedLabelColor = MarksTheme.accent,
                        unfocusedLabelColor = MarksTheme.textDim,
                        cursorColor = MarksTheme.accent,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRenameSession(target.id, renameText.trim())
                    renameTarget = null
                }) { Text("保存", color = MarksTheme.accent) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("取消", color = MarksTheme.textDim)
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionTabItem(
    title: String,
    selected: Boolean,
    isRunning: Boolean,
    animationsEnabled: Boolean,
    onSelect: () -> Unit,
    onLongClick: () -> Unit,
    onClose: () -> Unit,
) {
    val tabWidth by animateDpAsState(
        targetValue = if (selected) MarksTheme.tabActiveWidth else MarksTheme.tabInactiveWidth,
        animationSpec = if (animationsEnabled) {
            tween(MarksTheme.tabWidthAnimDurationMs, easing = MarksTheme.tabWidthEasing)
        } else {
            snap()
        },
        label = "tabWidth",
    )

    val colorSpecDp = if (animationsEnabled) tween<Color>(MarksTheme.tabColorAnimDurationMs) else snap()
    val bgColorState = animateColorAsState(
        targetValue = if (selected) MarksTheme.tabActiveBg else MarksTheme.tabInactiveBg,
        animationSpec = colorSpecDp,
        label = "tabBg",
    )
    val borderColorState = animateColorAsState(
        targetValue = if (selected) MarksTheme.tabActiveBorder else MarksTheme.tabInactiveBorder,
        animationSpec = colorSpecDp,
        label = "tabBorder",
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) MarksTheme.text else MarksTheme.textDim,
        animationSpec = colorSpecDp,
        label = "tabText",
    )

    val tabInteractionSource = remember { MutableInteractionSource() }
    val tabPressed by tabInteractionSource.collectIsPressedAsState()
    val pressScaleState = animateFloatAsState(
        targetValue = if (tabPressed) MarksTheme.tabPressScale else 1f,
        animationSpec = if (animationsEnabled) tween(MarksTheme.tabPressDurationMs) else snap(),
        label = "tabPressScale",
    )

    val closeTransition = updateTransition(targetState = selected, label = "tabClose")
    val closeWidth by closeTransition.animateDp(
        transitionSpec = {
            if (animationsEnabled) tween(MarksTheme.tabCloseAnimDurationMs) else snap()
        },
        label = "closeWidth",
    ) { active ->
        if (active) MarksTheme.tabCloseButtonSize else 0.dp
    }
    val closeAlpha by closeTransition.animateFloat(
        transitionSpec = {
            if (animationsEnabled) tween(MarksTheme.tabCloseAnimDurationMs) else snap()
        },
        label = "closeAlpha",
    ) { active ->
        if (active) 1f else 0f
    }

    val closeInteractionSource = remember { MutableInteractionSource() }
    val closePressed by closeInteractionSource.collectIsPressedAsState()

    val chargingPhaseState: State<Float>? = if (isRunning && animationsEnabled) {
        val infiniteTransition = rememberInfiniteTransition(label = "tabCharging")
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = MarksTheme.chargingCycleDurationMs,
                    easing = LinearEasing,
                ),
                repeatMode = RepeatMode.Restart,
            ),
            label = "tabChargingPhase",
        )
    } else {
        null
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(tabWidth)
            .fillMaxHeight()
            .combinedClickable(
                interactionSource = tabInteractionSource,
                indication = null,
                onClick = onSelect,
                onLongClick = onLongClick,
            ),
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .fillMaxWidth()
                .height(MarksTheme.tabHeight)
                .graphicsLayer {
                    val s = pressScaleState.value
                    scaleX = s
                    scaleY = s
                }
                .clip(MarksTheme.shape)
                .drawBehind {
                    val radiusPx = MarksTheme.cornerRadius.toPx()
                    val strokePx = MarksTheme.tabBorderThickness.toPx()
                    val halfStroke = strokePx * 0.5f
                    drawRoundRect(
                        color = bgColorState.value,
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                    )
                    val phase = chargingPhaseState?.value
                    if (phase != null) {
                        val sweep = computeChargingSweepState(phase)
                        val peakAlpha = MarksTheme.chargingFill.alpha * sweep.alphaMultiplier
                        if (peakAlpha > 0.0005f && size.width > 0f) {
                            val halfBandPx = sweep.bandWidthFraction * 0.5f * size.width
                            val centerPx = sweep.centerFraction * size.width
                            val startX = centerPx - halfBandPx
                            val endX = centerPx + halfBandPx
                            val peakColor = MarksTheme.chargingFill.copy(alpha = peakAlpha)
                            val midColor = MarksTheme.chargingFill.copy(alpha = peakAlpha * 0.35f)
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    0.0f to Color.Transparent,
                                    0.25f to midColor,
                                    0.50f to peakColor,
                                    0.75f to midColor,
                                    1.0f to Color.Transparent,
                                    startX = startX,
                                    endX = endX,
                                ),
                                topLeft = Offset.Zero,
                                size = size,
                            )
                        }
                    }
                    drawRoundRect(
                        color = borderColorState.value,
                        topLeft = Offset(halfStroke, halfStroke),
                        size = Size(
                            (size.width - strokePx).coerceAtLeast(0f),
                            (size.height - strokePx).coerceAtLeast(0f),
                        ),
                        cornerRadius = CornerRadius(
                            (radiusPx - halfStroke).coerceAtLeast(0f),
                            (radiusPx - halfStroke).coerceAtLeast(0f),
                        ),
                        style = Stroke(width = strokePx),
                    )
                },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = MarksTheme.tabStartPadding,
                        end = MarksTheme.tabCloseEndMargin,
                    ),
            ) {
                Spacer(modifier = Modifier.width((closeWidth - 5.dp).coerceAtLeast(0.dp)))
                Text(
                    text = title,
                    textAlign = TextAlign.Center,
                    color = textColor,
                    fontSize = MarksTheme.tabTextSize,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        lineHeight = 16.sp,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.Both,
                        ),
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = if (selected) 4.dp else 9.dp),
                )

                if (closeWidth > 0.dp || closeAlpha > 0f) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .width(closeWidth)
                            .height(MarksTheme.tabCloseButtonSize)
                            .clipToBounds()
                            .graphicsLayer { alpha = closeAlpha },
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .requiredSize(MarksTheme.tabCloseButtonSize)
                                .clip(CircleShape)
                                .drawBehind {
                                    if (closePressed) {
                                        drawCircle(MarksTheme.closeButtonPress)
                                    }
                                }
                                .clickable(
                                    enabled = selected,
                                    interactionSource = closeInteractionSource,
                                    indication = null,
                                    onClick = onClose,
                                ),
                        ) {
                            CloseIcon(MarksTheme.icon)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabBarActionButton(
    animationsEnabled: Boolean,
    rotateOnPress: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    var spinCount by remember { mutableIntStateOf(0) }
    val scaleState = animateFloatAsState(
        targetValue = if (pressed) MarksTheme.tabActionPressScale else 1f,
        animationSpec = if (animationsEnabled) tween(MarksTheme.tabActionPressDurationMs) else snap(),
        label = "tabActionScale",
    )
    val bgColorState = animateColorAsState(
        targetValue = if (pressed) MarksTheme.key else Color.Transparent,
        animationSpec = if (animationsEnabled) tween(MarksTheme.tabActionPressDurationMs) else snap(),
        label = "tabActionBg",
    )
    val rotationState = animateFloatAsState(
        targetValue = if (rotateOnPress && animationsEnabled) {
            (if (pressed) spinCount + 1 else spinCount) * MarksTheme.tabAddRotateDeg
        } else {
            0f
        },
        animationSpec = if (animationsEnabled) tween(MarksTheme.tabAddRotateDurationMs) else snap(),
        label = "tabActionRotate",
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(MarksTheme.tabActionButtonSize)
            .fillMaxHeight()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    if (rotateOnPress) spinCount += 1
                    onClick()
                },
            ),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(width = 34.dp, height = MarksTheme.tabHeight)
                .graphicsLayer {
                    val s = scaleState.value
                    scaleX = s
                    scaleY = s
                }
                .clip(MarksTheme.shape)
                .drawBehind { drawRect(bgColorState.value) },
        ) {
            Box(
                modifier = Modifier.graphicsLayer {
                    if (rotateOnPress) rotationZ = rotationState.value
                },
            ) {
                content()
            }
        }
    }
}

@Composable
private fun CloseIcon(color: Color) {
    Canvas(modifier = Modifier.size(MarksTheme.tabCloseIconSize)) {
        val strokePx = MarksTheme.tabCloseIconStrokeDp.dp.toPx()
        val pad = size.minDimension * 0.16f
        drawLine(color, Offset(pad, pad), Offset(size.width - pad, size.height - pad), strokePx, StrokeCap.Round)
        drawLine(color, Offset(size.width - pad, pad), Offset(pad, size.height - pad), strokePx, StrokeCap.Round)
    }
}

@Composable
private fun PlusIcon(color: Color) {
    Canvas(modifier = Modifier.size(MarksTheme.tabActionIconSize)) {
        val strokePx = MarksTheme.tabActionIconStrokeDp.dp.toPx()
        val pad = size.minDimension * 0.14f
        val midX = size.width * 0.5f
        val midY = size.height * 0.5f
        drawLine(color, Offset(midX, pad), Offset(midX, size.height - pad), strokePx, StrokeCap.Round)
        drawLine(color, Offset(pad, midY), Offset(size.width - pad, midY), strokePx, StrokeCap.Round)
    }
}

@Composable
private fun MoreVertIcon(color: Color) {
    Canvas(modifier = Modifier.size(MarksTheme.tabActionIconSize)) {
        val r = MarksTheme.tabActionIconStrokeDp.dp.toPx() * 0.65f
        val cx = size.width * 0.5f
        drawCircle(color, radius = r, center = Offset(cx, size.height * 0.22f))
        drawCircle(color, radius = r, center = Offset(cx, size.height * 0.50f))
        drawCircle(color, radius = r, center = Offset(cx, size.height * 0.78f))
    }
}
