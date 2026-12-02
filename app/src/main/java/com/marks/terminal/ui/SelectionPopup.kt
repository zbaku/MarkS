package com.marks.terminal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.ui.terminal.SelectionAnchorRect
import kotlin.math.max
import kotlin.math.roundToInt

data class SelectionPopupPlacement(
    val x: Float,
    val y: Float,
    val arrowX: Float,
    val placeBelow: Boolean,
)

fun computeSelectionPopupLayout(
    anchor: SelectionAnchorRect,
    containerW: Float,
    containerH: Float,
    popupW: Float,
    popupH: Float,
    marginPx: Float,
    gapAbovePx: Float,
    gapBelowPx: Float,
): SelectionPopupPlacement {
    val cx = (anchor.startX + anchor.endX) * 0.5f
    val maxX = max(marginPx, containerW - popupW - marginPx)
    val left = (cx - popupW * 0.5f).coerceIn(marginPx, maxX)
    var top = anchor.startY - gapAbovePx - popupH
    var placeBelow = false
    if (top < marginPx) {
        top = (anchor.endY + anchor.lineHeight + gapBelowPx)
            .coerceAtMost(max(marginPx, containerH - popupH - marginPx))
        placeBelow = true
    }
    val arrowPad = minOf(popupW * 0.5f, max(14f, gapAbovePx * 1.4f))
    val arrowX = (cx - left).coerceIn(arrowPad, max(arrowPad, popupW - arrowPad))
    return SelectionPopupPlacement(x = left, y = top, arrowX = arrowX, placeBelow = placeBelow)
}

/**
 * Floating selection bar (复制 | 粘贴 | 全选)
 * styled with pure-black OLED surfaceOverlay, 0.5dp hairline border, and vector icons.
 */
@Composable
fun SelectionPopup(
    anchor: SelectionAnchorRect,
    containerW: Int,
    containerH: Int,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onSelectAll: () -> Unit,
    onCut: () -> Unit = {},
    onDelete: () -> Unit = {},
) {
    if (!anchor.hasSelection || anchor.isDragging || containerW <= 0 || containerH <= 0) return

    val density = LocalDensity.current
    var popupW by remember { mutableIntStateOf(with(density) { 210.dp.roundToPx() }) }
    var popupH by remember { mutableIntStateOf(with(density) { 38.dp.roundToPx() }) }

    val layout = with(density) {
        val bottomFlipped = anchor.endY + anchor.lineHeight + 14.dp.toPx() > containerH
        computeSelectionPopupLayout(
            anchor = anchor,
            containerW = containerW.toFloat(),
            containerH = containerH.toFloat(),
            popupW = popupW.toFloat(),
            popupH = popupH.toFloat(),
            marginPx = 8.dp.toPx(),
            gapAbovePx = if (bottomFlipped) 24.dp.toPx() else 12.dp.toPx(),
            gapBelowPx = 24.dp.toPx(),
        )
    }

    val colors = MarksTheme.colors
    val pillShape = colors.shape
    val popBg = colors.surfaceOverlay
    val popBorder = colors.borderStrong

    Box(
        modifier = Modifier
            .offset { IntOffset(layout.x.roundToInt(), layout.y.roundToInt()) },
    ) {
        Box(
            modifier = Modifier
                .onSizeChanged {
                    popupW = it.width
                    popupH = it.height
                },
        ) {
            Row(
                modifier = Modifier
                    .height(38.dp)
                    .clip(pillShape)
                    .background(popBg)
                    .border(0.5.dp, popBorder, pillShape)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PopupActionButton(
                    icon = MarksIconKind.Copy,
                    label = "复制",
                    primary = true,
                ) { onCopy() }

                if (anchor.canEditSelection) {
                    PopupDivider()
                    PopupActionButton(
                        icon = MarksIconKind.Cut,
                        label = "剪切",
                        primary = false,
                    ) { onCut() }
                    PopupDivider()
                    PopupActionButton(
                        icon = MarksIconKind.Delete,
                        label = "删除",
                        primary = false,
                    ) { onDelete() }
                }

                PopupDivider()
                PopupActionButton(
                    icon = MarksIconKind.Paste,
                    label = "粘贴",
                    primary = false,
                ) { onPaste() }

                PopupDivider()
                PopupActionButton(
                    icon = MarksIconKind.SelectAll,
                    label = "全选",
                    primary = false,
                ) { onSelectAll() }
            }

            // Seamless 0.5dp pointer caret bridging over the hairline border
            val arrowHalfW = with(density) { 5.5.dp.roundToPx() }
            val arrowYOffset = if (layout.placeBelow) with(density) { (-5).dp.roundToPx() } else popupH - with(density) { 1.dp.roundToPx() }
            Canvas(
                modifier = Modifier
                    .offset { IntOffset(layout.arrowX.roundToInt() - arrowHalfW, arrowYOffset) }
                    .size(11.dp, 6.dp),
            ) {
                val w = size.width
                val h = size.height
                val fillPath = Path().apply {
                    if (layout.placeBelow) {
                        moveTo(0f, h)
                        lineTo(w * 0.5f, 0f)
                        lineTo(w, h)
                    } else {
                        moveTo(0f, 0f)
                        lineTo(w, 0f)
                        lineTo(w * 0.5f, h)
                    }
                    close()
                }
                drawPath(fillPath, popBg)
                val stroke = Stroke(width = 0.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val edgePath = Path().apply {
                    if (layout.placeBelow) {
                        moveTo(0f, h)
                        lineTo(w * 0.5f, 0f)
                        lineTo(w, h)
                    } else {
                        moveTo(0f, 0f)
                        lineTo(w * 0.5f, h)
                        lineTo(w, 0f)
                    }
                }
                drawPath(edgePath, popBorder, style = stroke)
                val seamY = if (layout.placeBelow) h else 0f
                drawLine(popBg, Offset(0.5.dp.toPx(), seamY), Offset(w - 0.5.dp.toPx(), seamY), strokeWidth = 1.2.dp.toPx())
            }
        }
    }
}

@Composable
private fun PopupActionButton(
    icon: MarksIconKind?,
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val colors = MarksTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .height(30.dp)
            .clip(colors.shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
    ) {
        if (icon != null) {
            MarksVectorIcon(
                kind = icon,
                tint = if (primary) colors.accent else colors.icon,
                size = 13.dp,
            )
        }
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            color = if (primary) colors.text else colors.keyLabel,
            maxLines = 1,
        )
    }
}

@Composable
private fun PopupDivider() {
    Box(
        modifier = Modifier
            .width(0.5.dp)
            .fillMaxHeight(0.36f)
            .background(MarksTheme.colors.borderStrong),
    )
}
