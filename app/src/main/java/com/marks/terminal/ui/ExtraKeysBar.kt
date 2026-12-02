package com.marks.terminal.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.marks.terminal.vt.GhosttyNative
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed class ExtraKeyAction {
    data class Key(val ghosttyKey: Int) : ExtraKeyAction()
    data class Text(val value: String) : ExtraKeyAction()
    data object ToggleCtrl : ExtraKeyAction()
    data object ToggleAlt : ExtraKeyAction()
}

enum class KeyCapKind { NORMAL, SUB, SYMBOL, NAV, SWAP }

data class ExtraKeySpec(
    val label: String,
    val action: ExtraKeyAction,
    val kind: KeyCapKind = KeyCapKind.NORMAL,
    val repeatable: Boolean = false,
)

object LockedExtraKeysSpec {
    val row1: List<ExtraKeySpec> = listOf(
        ExtraKeySpec("ESC", ExtraKeyAction.Key(GhosttyNative.KEY_ESCAPE)),
        ExtraKeySpec("/", ExtraKeyAction.Text("/"), KeyCapKind.SYMBOL),
        ExtraKeySpec("-", ExtraKeyAction.Text("-"), KeyCapKind.SYMBOL),
        ExtraKeySpec("HOME", ExtraKeyAction.Key(GhosttyNative.KEY_HOME), KeyCapKind.SUB),
        ExtraKeySpec("↑", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_UP), KeyCapKind.NAV, repeatable = true),
        ExtraKeySpec("END", ExtraKeyAction.Key(GhosttyNative.KEY_END), KeyCapKind.SUB),
        ExtraKeySpec("PGUP", ExtraKeyAction.Key(GhosttyNative.KEY_PAGE_UP), KeyCapKind.SUB),
    )

    val row2: List<ExtraKeySpec> = listOf(
        ExtraKeySpec("⇆", ExtraKeyAction.Key(GhosttyNative.KEY_TAB), KeyCapKind.SWAP),
        ExtraKeySpec("CTRL", ExtraKeyAction.ToggleCtrl),
        ExtraKeySpec("ALT", ExtraKeyAction.ToggleAlt),
        ExtraKeySpec("←", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_LEFT), KeyCapKind.NAV, repeatable = true),
        ExtraKeySpec("↓", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_DOWN), KeyCapKind.NAV, repeatable = true),
        ExtraKeySpec("→", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_RIGHT), KeyCapKind.NAV, repeatable = true),
        ExtraKeySpec("PGDN", ExtraKeyAction.Key(GhosttyNative.KEY_PAGE_DOWN), KeyCapKind.SUB),
    )

    val allKeys: List<ExtraKeySpec> = row1 + row2
}

/**
 * Fixed 2x7 (14-key) ExtraKeysBar styled strictly with MarksTheme tokens.
 */
@Composable
fun ExtraKeysBar(
    ctrlActive: Boolean,
    altActive: Boolean,
    vibrationEnabled: Boolean = false,
    onAction: (ExtraKeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val animationsEnabled = rememberAnimationsEnabled()
    val colors = MarksTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.chrome),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = MarksTheme.extraKeysHorizontalPadding,
                    end = MarksTheme.extraKeysHorizontalPadding,
                    top = MarksTheme.extraKeysTopPadding,
                    bottom = MarksTheme.extraKeysTopPadding,
                ),
            verticalArrangement = Arrangement.spacedBy(MarksTheme.extraKeysGap),
        ) {
            ExtraKeysRow(
                specs = LockedExtraKeysSpec.row1,
                ctrlActive = ctrlActive,
                altActive = altActive,
                vibrationEnabled = vibrationEnabled,
                animationsEnabled = animationsEnabled,
                onAction = onAction,
            )
            ExtraKeysRow(
                specs = LockedExtraKeysSpec.row2,
                ctrlActive = ctrlActive,
                altActive = altActive,
                vibrationEnabled = vibrationEnabled,
                animationsEnabled = animationsEnabled,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun ExtraKeysRow(
    specs: List<ExtraKeySpec>,
    ctrlActive: Boolean,
    altActive: Boolean,
    vibrationEnabled: Boolean,
    animationsEnabled: Boolean,
    onAction: (ExtraKeyAction) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MarksTheme.extraKeysGap),
    ) {
        for (spec in specs) {
            val active = (spec.action is ExtraKeyAction.ToggleCtrl && ctrlActive) ||
                (spec.action is ExtraKeyAction.ToggleAlt && altActive)
            ExtraKeyCap(
                spec = spec,
                active = active,
                vibrationEnabled = vibrationEnabled,
                animationsEnabled = animationsEnabled,
                onAction = onAction,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ExtraKeyCap(
    spec: ExtraKeySpec,
    active: Boolean,
    vibrationEnabled: Boolean,
    animationsEnabled: Boolean,
    onAction: (ExtraKeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) MarksTheme.extraKeyPressScale else 1f,
        animationSpec = if (animationsEnabled) tween(MarksTheme.extraKeyPressDurationMs) else snap(),
        label = "extraKeyScale",
    )
    val colors = MarksTheme.colors
    val bg = when {
        active -> colors.accent
        pressed -> colors.keyPress
        else -> colors.key
    }
    val fg = if (active) colors.onAccent else colors.keyLabel

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(MarksTheme.extraKeyHeight)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(colors.shape)
            .background(bg)
            .pointerInput(spec, vibrationEnabled) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        if (vibrationEnabled) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onAction(spec.action)
                        var repeatJob: Job? = null
                        if (spec.repeatable) {
                            repeatJob = scope.launch {
                                delay(320L)
                                while (isActive) {
                                    onAction(spec.action)
                                    delay(55L)
                                }
                            }
                        }
                        try {
                            tryAwaitRelease()
                        } finally {
                            repeatJob?.cancel()
                            pressed = false
                        }
                    },
                )
            },
    ) {
        when (spec.label) {
            "↑" -> MarksVectorIcon(MarksIconKind.ArrowUp, tint = fg, size = 15.dp, strokeWidthDp = 1.9f)
            "↓" -> MarksVectorIcon(MarksIconKind.ArrowDown, tint = fg, size = 15.dp, strokeWidthDp = 1.9f)
            "←" -> MarksVectorIcon(MarksIconKind.ArrowLeft, tint = fg, size = 15.dp, strokeWidthDp = 1.9f)
            "→" -> MarksVectorIcon(MarksIconKind.ArrowRight, tint = fg, size = 15.dp, strokeWidthDp = 1.9f)
            "⇆" -> MarksVectorIcon(MarksIconKind.TabSwap, tint = fg, size = 15.dp, strokeWidthDp = 1.9f)
            else -> Text(
                text = spec.label,
                color = fg,
                fontSize = MarksTheme.extraKeyTextSize,
                fontFamily = if (spec.kind == KeyCapKind.SYMBOL) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
