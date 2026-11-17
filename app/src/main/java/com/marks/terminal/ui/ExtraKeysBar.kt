package com.marks.terminal.ui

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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
    data object ToggleIme : ExtraKeyAction()
    data object OpenDrawer : ExtraKeyAction()
    data object Paste : ExtraKeyAction()
}

data class ExtraKeySpec(
    val label: String,
    val action: ExtraKeyAction,
    val repeatable: Boolean = false,
)

private val page1Row1 = listOf(
    ExtraKeySpec("☰", ExtraKeyAction.OpenDrawer),
    ExtraKeySpec("Esc", ExtraKeyAction.Key(GhosttyNative.KEY_ESCAPE)),
    ExtraKeySpec("/", ExtraKeyAction.Text("/")),
    ExtraKeySpec("-", ExtraKeyAction.Text("-")),
    ExtraKeySpec("Home", ExtraKeyAction.Key(GhosttyNative.KEY_HOME)),
    ExtraKeySpec("↑", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_UP), repeatable = true),
    ExtraKeySpec("End", ExtraKeyAction.Key(GhosttyNative.KEY_END)),
    ExtraKeySpec("PgUp", ExtraKeyAction.Key(GhosttyNative.KEY_PAGE_UP)),
    ExtraKeySpec("⌫", ExtraKeyAction.Key(GhosttyNative.KEY_BACKSPACE), repeatable = true),
)

private val page1Row2 = listOf(
    ExtraKeySpec("Tab", ExtraKeyAction.Key(GhosttyNative.KEY_TAB)),
    ExtraKeySpec("Ctrl", ExtraKeyAction.ToggleCtrl),
    ExtraKeySpec("Alt", ExtraKeyAction.ToggleAlt),
    ExtraKeySpec("←", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_LEFT), repeatable = true),
    ExtraKeySpec("↓", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_DOWN), repeatable = true),
    ExtraKeySpec("→", ExtraKeyAction.Key(GhosttyNative.KEY_ARROW_RIGHT), repeatable = true),
    ExtraKeySpec("PgDn", ExtraKeyAction.Key(GhosttyNative.KEY_PAGE_DOWN)),
    ExtraKeySpec("粘贴", ExtraKeyAction.Paste),
    ExtraKeySpec("⌨", ExtraKeyAction.ToggleIme),
)

private val page2Row1 = listOf(
    ExtraKeySpec("☰", ExtraKeyAction.OpenDrawer),
    ExtraKeySpec("粘贴", ExtraKeyAction.Paste),
    ExtraKeySpec("|", ExtraKeyAction.Text("|")),
    ExtraKeySpec("~", ExtraKeyAction.Text("~")),
    ExtraKeySpec(":", ExtraKeyAction.Text(":")),
    ExtraKeySpec("F1", ExtraKeyAction.Key(GhosttyNative.KEY_F1)),
    ExtraKeySpec("F2", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 1)),
    ExtraKeySpec("F3", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 2)),
)

private val page2Row2 = listOf(
    ExtraKeySpec("F4", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 3)),
    ExtraKeySpec("F5", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 4)),
    ExtraKeySpec("F6", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 5)),
    ExtraKeySpec("F7", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 6)),
    ExtraKeySpec("F8", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 7)),
    ExtraKeySpec("F9", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 8)),
    ExtraKeySpec("F10", ExtraKeyAction.Key(GhosttyNative.KEY_F1 + 9)),
    ExtraKeySpec("⌨", ExtraKeyAction.ToggleIme),
)

/**
 * Termux-style 2-row swipeable extra keys bar with sticky Ctrl/Alt modifiers,
 * hold-to-repeat navigation/backspace, and dedicated IME toggle button.
 */
@Composable
fun ExtraKeysBar(
    ctrlActive: Boolean,
    altActive: Boolean,
    onAction: (ExtraKeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val pagerState = rememberPagerState(pageCount = { 2 })
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF161B22))
            .padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        HorizontalPager(state = pagerState, modifier = Modifier.fillMaxWidth()) { page ->
            val r1 = if (page == 0) page1Row1 else page2Row1
            val r2 = if (page == 0) page1Row2 else page2Row2
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ExtraKeysRow(r1, ctrlActive, altActive, onAction)
                ExtraKeysRow(r2, ctrlActive, altActive, onAction)
            }
        }
    }
}

@Composable
private fun ExtraKeysRow(
    specs: List<ExtraKeySpec>,
    ctrlActive: Boolean,
    altActive: Boolean,
    onAction: (ExtraKeyAction) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (spec in specs) {
            val active = (spec.action is ExtraKeyAction.ToggleCtrl && ctrlActive) ||
                (spec.action is ExtraKeyAction.ToggleAlt && altActive)
            ExtraKeyCap(
                spec = spec,
                active = active,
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
    onAction: (ExtraKeyAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(6.dp)
    val bg = if (active) Color(0xFF1F6FEB) else Color(0xFF21262D)
    val border = if (active) Color(0xFF58A6FF) else Color(0xFF30363D)
    val fg = if (active) Color.White else Color(0xFFE6EDF3)

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .pointerInput(spec) {
                detectTapGestures(
                    onPress = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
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
                        tryAwaitRelease()
                        repeatJob?.cancel()
                    },
                )
            },
    ) {
        Text(
            text = spec.label,
            color = fg,
            fontSize = if (spec.label.length > 3) 9.5.sp else 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}
