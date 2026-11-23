package com.marks.terminal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
 * Fixed 2x7 (14-key) ExtraKeysBar matching the locked prototype:
 * #0E0F12 dock, 41dp keys, 5dp gaps, 7dp radius, vector arrows/swap, 320->55ms repeat.
 */
@Composable
fun ExtraKeysBar(
    ctrlActive: Boolean,
    altActive: Boolean,
    vibrationEnabled: Boolean = false,
    onAction: (ExtraKeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF0E0F12)),
    ) {
        HorizontalDivider(thickness = 1.dp, color = Color(0x14FFFFFF))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 5.dp, end = 5.dp, top = 6.dp, bottom = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            ExtraKeysRow(LockedExtraKeysSpec.row1, ctrlActive, altActive, vibrationEnabled, onAction)
            ExtraKeysRow(LockedExtraKeysSpec.row2, ctrlActive, altActive, vibrationEnabled, onAction)
        }
    }
}

@Composable
private fun ExtraKeysRow(
    specs: List<ExtraKeySpec>,
    ctrlActive: Boolean,
    altActive: Boolean,
    vibrationEnabled: Boolean,
    onAction: (ExtraKeyAction) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        for (spec in specs) {
            val active = (spec.action is ExtraKeyAction.ToggleCtrl && ctrlActive) ||
                (spec.action is ExtraKeyAction.ToggleAlt && altActive)
            ExtraKeyCap(
                spec = spec,
                active = active,
                vibrationEnabled = vibrationEnabled,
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
    onAction: (ExtraKeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(7.dp)
    val bg = when {
        active -> Color(0xFF2F6FEB)
        pressed -> Color(0xFF2C303D)
        spec.kind == KeyCapKind.NAV -> Color(0xFF22252D)
        else -> Color(0xFF1B1D23)
    }
    val fg = when {
        active -> Color.White
        spec.kind == KeyCapKind.SUB -> Color(0xFFC2CAD6)
        else -> Color(0xFFE4E8F0)
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(41.dp)
            .clip(shape)
            .background(bg)
            .border(0.5.dp, Color(0x17FFFFFF), shape)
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
            "↑", "↓", "←", "→", "⇆" -> KeyVectorIcon(spec.label, fg)
            else -> Text(
                text = spec.label,
                color = fg,
                fontSize = when (spec.kind) {
                    KeyCapKind.SYMBOL -> 15.sp
                    KeyCapKind.SUB -> 10.5.sp
                    else -> 11.sp
                },
                fontFamily = if (spec.kind == KeyCapKind.SYMBOL) FontFamily.Monospace else FontFamily.Default,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun KeyVectorIcon(symbol: String, color: Color) {
    Canvas(modifier = Modifier.size(15.dp)) {
        val u = size.width / 24f
        val v = size.height / 24f
        val stroke = Stroke(width = 1.9f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val p = Path()
        when (symbol) {
            "↑" -> {
                p.moveTo(12f * u, 19f * v); p.lineTo(12f * u, 5f * v)
                p.moveTo(6f * u, 11f * v); p.lineTo(12f * u, 5f * v); p.lineTo(18f * u, 11f * v)
            }
            "↓" -> {
                p.moveTo(12f * u, 5f * v); p.lineTo(12f * u, 19f * v)
                p.moveTo(18f * u, 13f * v); p.lineTo(12f * u, 19f * v); p.lineTo(6f * u, 13f * v)
            }
            "←" -> {
                p.moveTo(19f * u, 12f * v); p.lineTo(5f * u, 12f * v)
                p.moveTo(11f * u, 6f * v); p.lineTo(5f * u, 12f * v); p.lineTo(11f * u, 18f * v)
            }
            "→" -> {
                p.moveTo(5f * u, 12f * v); p.lineTo(19f * u, 12f * v)
                p.moveTo(13f * u, 6f * v); p.lineTo(19f * u, 12f * v); p.lineTo(13f * u, 18f * v)
            }
            "⇆" -> {
                p.moveTo(4f * u, 8f * v); p.lineTo(19f * u, 8f * v)
                p.moveTo(15f * u, 4f * v); p.lineTo(19f * u, 8f * v); p.lineTo(15f * u, 12f * v)
                p.moveTo(20f * u, 16f * v); p.lineTo(5f * u, 16f * v)
                p.moveTo(9f * u, 12f * v); p.lineTo(5f * u, 16f * v); p.lineTo(9f * u, 20f * v)
            }
        }
        drawPath(p, color = color, style = stroke)
    }
}
