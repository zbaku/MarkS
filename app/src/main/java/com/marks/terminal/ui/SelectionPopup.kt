package com.marks.terminal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
 * Floating selection bar (复制 | 粘贴 | 更多 -> 全选 / 清屏 / 重置终端 / 搜索)
 * with seamless border caret, generous teardrop clearance, and automatic hide during drag.
 */
@Composable
fun SelectionPopup(
    anchor: SelectionAnchorRect,
    containerW: Int,
    containerH: Int,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onResetTerminal: () -> Unit,
    onSearch: () -> Unit,
    onCut: () -> Unit = {},
    onDelete: () -> Unit = {},
) {
    if (!anchor.hasSelection || anchor.isDragging || containerW <= 0 || containerH <= 0) return

    val density = LocalDensity.current
    var showMore by remember(anchor.startX, anchor.startY) { mutableStateOf(false) }
    var popupW by remember { mutableIntStateOf(with(density) { 190.dp.roundToPx() }) }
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

    val pillShape = RoundedCornerShape(11.dp)
    val popBg = Color(0xFF1C1F27)
    val popBorder = Color(0x24FFFFFF)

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
                    .shadow(14.dp, pillShape, clip = false)
                    .clip(pillShape)
                    .background(popBg)
                    .border(1.dp, popBorder, pillShape)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PopupActionButton("复制", primary = true) { showMore = false; onCopy() }
                if (anchor.canEditSelection) {
                    PopupDivider()
                    PopupActionButton("剪切", primary = false) { showMore = false; onCut() }
                    PopupDivider()
                    PopupActionButton("删除", primary = false) { showMore = false; onDelete() }
                }
                PopupDivider()
                PopupActionButton("粘贴", primary = false) { showMore = false; onPaste() }
                PopupDivider()
                PopupActionButton("更多", primary = false) { showMore = !showMore }
            }

            // Seamless pointer caret bridging over the 1dp pill border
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
                val stroke = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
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
                drawLine(popBg, Offset(1.dp.toPx(), seamY), Offset(w - 1.dp.toPx(), seamY), strokeWidth = 1.6.dp.toPx())
            }
        }

        if (showMore) {
            var moreMenuH by remember { mutableIntStateOf(with(density) { 144.dp.roundToPx() }) }
            val gapPx = with(density) { 6.dp.roundToPx() }
            val openBelowY = layout.y.roundToInt() + popupH + gapPx
            val menuY = if (openBelowY + moreMenuH > containerH) -(moreMenuH + gapPx) else popupH + gapPx
            val menuX = max(0, popupW - with(density) { 114.dp.roundToPx() })
            Column(
                modifier = Modifier
                    .offset { IntOffset(menuX, menuY) }
                    .onSizeChanged { moreMenuH = it.height }
                    .widthIn(min = 114.dp)
                    .shadow(16.dp, pillShape, clip = false)
                    .clip(pillShape)
                    .background(popBg)
                    .border(1.dp, popBorder, pillShape)
                    .padding(4.dp),
            ) {
                MoreItem("全选") { showMore = false; onSelectAll() }
                MoreItem("清屏") { showMore = false; onClear() }
                MoreItem("重置终端") { showMore = false; onResetTerminal() }
                MoreItem("搜索") { showMore = false; onSearch() }
            }
        }
    }
}

@Composable
private fun PopupActionButton(label: String, primary: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            color = if (primary) Color.White else Color(0xFFE2E8F0),
            maxLines = 1,
        )
    }
}

@Composable
private fun PopupDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight(0.36f)
            .background(Color(0x20FFFFFF)),
    )
}

@Composable
private fun MoreItem(label: String, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 106.dp)
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp),
    ) {
        Text(label, fontSize = 12.5.sp, color = Color(0xFFE2E8F0))
    }
}
