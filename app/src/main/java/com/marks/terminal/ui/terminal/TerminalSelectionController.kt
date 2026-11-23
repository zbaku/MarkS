package com.marks.terminal.ui.terminal

import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.hypot
import kotlin.math.max

data class SelectionAnchorRect(
    val startX: Float = 0f,
    val startY: Float = 0f,
    val endX: Float = 0f,
    val endY: Float = 0f,
    val lineHeight: Float = 0f,
    val isDragging: Boolean = false,
    val hasSelection: Boolean = false,
)

enum class SelectionHandleHit {
    NONE,
    START,
    END,
}

object TerminalUrlDetector {
    private val urlRegex = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""")

    fun findFirstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = urlRegex.find(text) ?: return null
        return m.value.trimEnd('.', ',', ';', ')', ']')
    }
}

/**
 * Coordinates terminal selection state, waterdrop handle hit-testing (36dp radius),
 * and SelectionAnchorRect computation for floating popup placement.
 */
class TerminalSelectionController(
    private val onAnchorChanged: (SelectionAnchorRect) -> Unit = {},
) {
    var anchor: SelectionAnchorRect = SelectionAnchorRect()
        private set

    var activeHandle: SelectionHandleHit = SelectionHandleHit.NONE
        private set

    var debugPreviewAnchor: SelectionAnchorRect? = null
        private set

    val isActive: Boolean
        get() = anchor.hasSelection || debugPreviewAnchor != null

    fun setDebugPreview(
        snapshot: TerminalSnapshot?,
        cols: Int,
        rows: Int,
        cellW: Float,
        cellH: Float,
        enabled: Boolean,
    ) {
        if (!enabled) {
            debugPreviewAnchor = null
            refreshAnchor(snapshot, cellW, cellH)
            return
        }
        val targetRow = findPreviewRow(snapshot, rows)
        val c0 = 2.coerceAtMost(max(0, cols - 2))
        val c1 = (c0 + 18).coerceAtMost(max(c0 + 1, cols - 1))
        val preview = SelectionAnchorRect(
            startX = c0 * cellW,
            startY = targetRow * cellH,
            endX = c1 * cellW,
            endY = targetRow * cellH,
            lineHeight = cellH,
            isDragging = false,
            hasSelection = true,
        )
        debugPreviewAnchor = preview
        anchor = preview
        onAnchorChanged(anchor)
    }

    fun startLongPress(
        session: GhosttySession?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
    ): Boolean {
        val s = session ?: return false
        debugPreviewAnchor = null
        val ok = s.selectionGesture(GhosttyNative.SEL_PRESS, col, row, xPx, yPx, viewH) ||
            s.selectionGesture(GhosttyNative.SEL_DEEP_PRESS, col, row, xPx, yPx, viewH)
        s.selectionGesture(GhosttyNative.SEL_DEEP_PRESS, col, row, xPx, yPx, viewH)
        return ok
    }

    fun beginHandleDrag(hit: SelectionHandleHit) {
        activeHandle = hit
        if (hit != SelectionHandleHit.NONE && anchor.hasSelection) {
            anchor = anchor.copy(isDragging = true)
            onAnchorChanged(anchor)
        }
    }

    fun updateDrag(
        session: GhosttySession?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
    ) {
        val s = session ?: return
        if (!anchor.isDragging) {
            anchor = anchor.copy(isDragging = true)
            onAnchorChanged(anchor)
        }
        s.selectionGesture(GhosttyNative.SEL_DRAG, col, row, xPx, yPx, viewH)
    }

    fun endDrag(
        session: GhosttySession?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
    ) {
        activeHandle = SelectionHandleHit.NONE
        session?.selectionGesture(GhosttyNative.SEL_RELEASE, col, row, xPx, yPx, viewH)
        if (anchor.isDragging) {
            anchor = anchor.copy(isDragging = false)
            onAnchorChanged(anchor)
        }
    }

    fun refreshAnchor(snapshot: TerminalSnapshot?, cellW: Float, cellH: Float) {
        val preview = debugPreviewAnchor
        if (preview != null) {
            anchor = preview
            onAnchorChanged(anchor)
            return
        }
        val computed = computeSelectionBounds(snapshot, cellW, cellH)
            .copy(isDragging = activeHandle != SelectionHandleHit.NONE)
        if (computed != anchor) {
            anchor = computed
            onAnchorChanged(anchor)
        }
    }

    fun selectAll(
        session: GhosttySession?,
        cols: Int,
        rows: Int,
        cellW: Float,
        cellH: Float,
        viewH: Int,
    ) {
        val s = session ?: return
        debugPreviewAnchor = null
        val maxCol = max(0, cols - 1)
        val maxRow = max(0, rows - 1)
        s.selectionGesture(GhosttyNative.SEL_PRESS, 0, 0, 0f, 0f, viewH)
        s.selectionGesture(GhosttyNative.SEL_DRAG, maxCol, maxRow, (maxCol + 1) * cellW, (maxRow + 1) * cellH, viewH)
        s.selectionGesture(GhosttyNative.SEL_RELEASE, maxCol, maxRow, (maxCol + 1) * cellW, (maxRow + 1) * cellH, viewH)
    }

    fun getSelectedText(session: GhosttySession?): String? = session?.getSelectedText()

    fun clear(session: GhosttySession?) {
        debugPreviewAnchor = null
        activeHandle = SelectionHandleHit.NONE
        session?.clearSelection()
        if (anchor.hasSelection) {
            anchor = SelectionAnchorRect()
            onAnchorChanged(anchor)
        }
    }

    private fun findPreviewRow(snapshot: TerminalSnapshot?, rows: Int): Int {
        if (snapshot != null) {
            for (r in minOf(4, snapshot.rows - 1) downTo 0) {
                for (c in 0 until snapshot.cols) {
                    if (snapshot.cellCodepointOrPool(r, c) > 0x20) return r
                }
            }
        }
        return minOf(2, max(0, rows - 1))
    }

    companion object {
        fun computeSelectionBounds(
            snapshot: TerminalSnapshot?,
            cellW: Float,
            cellH: Float,
        ): SelectionAnchorRect {
            if (snapshot == null || cellW <= 0f || cellH <= 0f) return SelectionAnchorRect()
            var found = false
            var firstRow = 0
            var firstCol = 0
            var lastRow = 0
            var lastEndX = 0f

            for (r in 0 until snapshot.rows) {
                for (c in 0 until snapshot.cols) {
                    val flags = snapshot.cellFlags(r, c)
                    if ((flags and GhosttyNative.SNAP_FLAG_SELECTED) == 0) continue
                    val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                    val spanCols = if (wide == GhosttyNative.CELL_WIDE_WIDE) 2 else 1
                    val cellRightX = (c + spanCols) * cellW
                    val newRow = !found || r != lastRow
                    if (!found) {
                        found = true
                        firstRow = r
                        firstCol = c
                    }
                    lastRow = r
                    lastEndX = if (newRow) cellRightX else max(lastEndX, cellRightX)
                }
            }
            if (!found) return SelectionAnchorRect()
            return SelectionAnchorRect(
                startX = firstCol * cellW,
                startY = firstRow * cellH,
                endX = lastEndX,
                endY = lastRow * cellH,
                lineHeight = cellH,
                isDragging = false,
                hasSelection = true,
            )
        }

        fun hitTestHandle(
            touchX: Float,
            touchY: Float,
            anchor: SelectionAnchorRect,
            hitRadiusPx: Float,
            dpScale: Float = hitRadiusPx / 36f,
        ): SelectionHandleHit {
            if (!anchor.hasSelection) return SelectionHandleHit.NONE
            val startCenterX = anchor.startX - 5f * dpScale
            val startCenterY = anchor.startY + anchor.lineHeight + 8f * dpScale
            val endCenterX = anchor.endX + 5f * dpScale
            val endCenterY = anchor.endY + anchor.lineHeight + 8f * dpScale
            val distStart = hypot(touchX - startCenterX, touchY - startCenterY)
            val distEnd = hypot(touchX - endCenterX, touchY - endCenterY)
            return when {
                distStart <= hitRadiusPx && distStart <= distEnd -> SelectionHandleHit.START
                distEnd <= hitRadiusPx -> SelectionHandleHit.END
                else -> SelectionHandleHit.NONE
            }
        }
    }
}
