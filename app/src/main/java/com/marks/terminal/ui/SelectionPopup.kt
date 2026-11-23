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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
    val arrowPad = minOf(popupW * 0.5f, max(12f, gapAbovePx * 1.5f))
    val arrowX = (cx - left).coerceIn(arrowPad, max(arrowPad, popupW - arrowPad))
    return SelectionPopupPlacement(x = left, y = top, arrowX = arrowX, placeBelow = placeBelow)
}

/**
 * Floating selection bar (复制 | 粘贴 | 更多 -> 全选 / 清屏 / 重置终端 / 搜索)
 * that tracks SelectionAnchorRect, flips above/below near top, and hides during handle drag.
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
) {
    if (!anchor.hasSelection || anchor.isDragging || containerW <= 0 || containerH <= 0) return

    val density = LocalDensity.current
    var showMore by remember(anchor.startX, anchor.startY) { mutableStateOf(false) }
    var popupW by remember { mutableIntStateOf(with(density) { 186.dp.roundToPx() }) }
    var popupH by remember { mutableIntStateOf(with(density) { 36.dp.roundToPx() }) }

    val layout = with(density) {
        computeSelectionPopupLayout(
            anchor = anchor,
            containerW = containerW.toFloat(),
            containerH = containerH.toFloat(),
            popupW = popupW.toFloat(),
            popupH = popupH.toFloat(),
            marginPx = 8.dp.toPx(),
            gapAbovePx = 10.dp.toPx(),
            gapBelowPx = 20.dp.toPx(),
        )
    }

    val pillShape = RoundedCornerShape(10.dp)
    val popBg = Color(0xFF20232B)
    val popBorder = Color(0x1CFFFFFF)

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
                    .height(36.dp)
                    .clip(pillShape)
                    .background(popBg)
                    .border(1.dp, popBorder, pillShape)
                    .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PopupActionButton("复制", primary = true) { showMore = false; onCopy() }
                PopupDivider()
                PopupActionButton("粘贴", primary = false) { showMore = false; onPaste() }
                PopupDivider()
                PopupActionButton("更多", primary = false) { showMore = !showMore }
            }

            // Pointer arrow centered at layout.arrowX
            val arrowHalfW = with(density) { 5.dp.roundToPx() }
            val arrowYOffset = if (layout.placeBelow) with(density) { (-5).dp.roundToPx() } else popupH
            Canvas(
                modifier = Modifier
                    .offset { IntOffset(layout.arrowX.roundToInt() - arrowHalfW, arrowYOffset) }
                    .size(10.dp, 5.dp),
            ) {
                val path = Path().apply {
                    if (layout.placeBelow) {
                        moveTo(size.width * 0.5f, 0f)
                        lineTo(size.width, size.height)
                        lineTo(0f, size.height)
                    } else {
                        moveTo(0f, 0f)
                        lineTo(size.width, 0f)
                        lineTo(size.width * 0.5f, size.height)
                    }
                    close()
                }
                drawPath(path, popBg)
            }
        }

        if (showMore) {
            val menuY = popupH + with(density) { 6.dp.roundToPx() }
            val menuX = max(0, popupW - with(density) { 112.dp.roundToPx() })
            Column(
                modifier = Modifier
                    .offset { IntOffset(menuX, menuY) }
                    .widthIn(min = 112.dp)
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
            .height(28.dp)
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
            .background(Color(0x1CFFFFFF)),
    )
}

@Composable
private fun MoreItem(label: String, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 104.dp)
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp),
    ) {
        Text(label, fontSize = 12.5.sp, color = Color(0xFFE2E8F0))
    }
}
