package com.marks.terminal.ui.terminal

import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class SelectionAnchorRect(
    val startX: Float = 0f,
    val startY: Float = 0f,
    val endX: Float = 0f,
    val endY: Float = 0f,
    val lineHeight: Float = 0f,
    val isDragging: Boolean = false,
    val hasSelection: Boolean = false,
    val startCol: Int = 0,
    val startRow: Int = 0,
    val endCol: Int = 0,
    val endRow: Int = 0,
    val activeHandle: SelectionHandleHit = SelectionHandleHit.NONE,
    val canEditSelection: Boolean = false,
)

enum class SelectionHandleHit {
    NONE,
    START,
    END,
}

internal interface SelectionSessionOps {
    fun selectWordAt(col: Int, row: Int): Boolean
    fun moveSelectionHandle(moveStart: Boolean, col: Int, row: Int): Int
    fun selectionGesture(eventType: Int, col: Int, row: Int, xPx: Float, yPx: Float, screenH: Int): Boolean
}

private class GhosttySelectionSessionOps(
    private val session: GhosttySession,
) : SelectionSessionOps {
    override fun selectWordAt(col: Int, row: Int): Boolean = session.selectWordAt(col, row)
    override fun moveSelectionHandle(moveStart: Boolean, col: Int, row: Int): Int =
        session.moveSelectionHandle(moveStart, col, row)
    override fun selectionGesture(
        eventType: Int,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        screenH: Int,
    ): Boolean = session.selectionGesture(eventType, col, row, xPx, yPx, screenH)
}

/**
 * Coordinates terminal selection state, Style B geometric teardrop hit-testing,
 * independent dual-handle dragging with endpoint crossing, and SelectionAnchorRect computation.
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

    private var gestureInProgress: Boolean = false

    val isActive: Boolean
        get() = anchor.hasSelection || debugPreviewAnchor != null

    fun setDebugPreview(
        snapshot: TerminalSnapshot?,
        cols: Int,
        rows: Int,
        cellW: Float,
        cellH: Float,
        enabled: Boolean,
        gridOriginY: Float = 0f,
    ) {
        if (!enabled) {
            debugPreviewAnchor = null
            refreshAnchor(snapshot, cellW, cellH, gridOriginY)
            return
        }
        val targetRow = findPreviewRow(snapshot, rows)
        val c0 = 2.coerceAtMost(max(0, cols - 2))
        val c1 = (c0 + 18).coerceAtMost(max(c0 + 1, cols - 1))
        val preview = SelectionAnchorRect(
            startX = c0 * cellW,
            startY = gridOriginY + targetRow * cellH,
            endX = c1 * cellW,
            endY = gridOriginY + targetRow * cellH,
            lineHeight = cellH,
            isDragging = false,
            hasSelection = true,
            startCol = c0,
            startRow = targetRow,
            endCol = max(c0, c1 - 1),
            endRow = targetRow,
            activeHandle = SelectionHandleHit.NONE,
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
        snapshot: TerminalSnapshot? = null,
    ): Boolean = startLongPressOps(
        ops = session?.let(::GhosttySelectionSessionOps),
        col = col,
        row = row,
        xPx = xPx,
        yPx = yPx,
        viewH = viewH,
        snapshot = snapshot,
    )

    internal fun startLongPressOps(
        ops: SelectionSessionOps?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
        snapshot: TerminalSnapshot? = null,
    ): Boolean {
        val target = ops ?: return false
        debugPreviewAnchor = null
        activeHandle = SelectionHandleHit.NONE
        gestureInProgress = false
        var effCol = col
        var effRow = row
        if (snapshot != null && !snapshot.isAltScreen && !snapshot.isScrolledOffBottom) {
            val maxRow = maxSelectableRow(snapshot, snapshot.rows)
            val maxCol = max(0, snapshot.cols - 1)
            val cy = snapshot.cursorY.coerceIn(0, max(0, snapshot.rows - 1))
            val cx = snapshot.cursorX.coerceIn(0, maxCol)
            if (effRow > maxRow || (effRow == cy && effCol > lastNonBlankColOnRow(snapshot, effRow) && effCol >= cx)) {
                effCol = cx
                effRow = cy
            }
        }
        if (target.selectWordAt(effCol, effRow)) {
            gestureInProgress = false
            return true
        }
        val started = target.selectionGesture(GhosttyNative.SEL_PRESS, effCol, effRow, xPx, yPx, viewH) ||
            target.selectionGesture(GhosttyNative.SEL_DEEP_PRESS, effCol, effRow, xPx, yPx, viewH)
        if (started) {
            gestureInProgress = true
        }
        return started
    }

    fun beginHandleDrag(hit: SelectionHandleHit) {
        activeHandle = hit
        if (hit != SelectionHandleHit.NONE && anchor.hasSelection) {
            anchor = anchor.copy(isDragging = true, activeHandle = hit)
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
        snapshot: TerminalSnapshot? = null,
    ) = updateDragOps(
        ops = session?.let(::GhosttySelectionSessionOps),
        col = col,
        row = row,
        xPx = xPx,
        yPx = yPx,
        viewH = viewH,
        snapshot = snapshot,
    )

    internal fun updateDragOps(
        ops: SelectionSessionOps?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
        snapshot: TerminalSnapshot? = null,
    ) {
        if (activeHandle == SelectionHandleHit.NONE) {
            activeHandle = SelectionHandleHit.END
        }
        val preview = debugPreviewAnchor
        if (preview != null || ops == null) {
            updateLocalPreviewDrag(col, row)
            return
        }
        val effRow = if (snapshot != null && !snapshot.isAltScreen && !snapshot.isScrolledOffBottom) {
            row.coerceIn(0, maxSelectableRow(snapshot, snapshot.rows))
        } else {
            row
        }
        val moveStart = activeHandle == SelectionHandleHit.START
        when (ops.moveSelectionHandle(moveStart, col, effRow)) {
            1 -> activeHandle = SelectionHandleHit.START
            2 -> activeHandle = SelectionHandleHit.END
            else -> {
                gestureInProgress = true
                ops.selectionGesture(GhosttyNative.SEL_DRAG, col, effRow, xPx, yPx, viewH)
            }
        }
        if (!anchor.isDragging || anchor.activeHandle != activeHandle) {
            anchor = anchor.copy(isDragging = true, activeHandle = activeHandle)
            onAnchorChanged(anchor)
        }
    }

    private fun updateLocalPreviewDrag(col: Int, row: Int) {
        if (!anchor.hasSelection) return
        val cw = if (anchor.endCol >= anchor.startCol && anchor.endX > anchor.startX && anchor.startRow == anchor.endRow) {
            (anchor.endX - anchor.startX) / max(1, anchor.endCol - anchor.startCol + 1)
        } else 10f
        val ch = max(1f, anchor.lineHeight)
        var sRow = anchor.startRow
        var sCol = anchor.startCol
        var eRow = anchor.endRow
        var eCol = anchor.endCol
        if (activeHandle == SelectionHandleHit.START) {
            sRow = row; sCol = col
        } else {
            eRow = row; eCol = col
        }
        if (sRow > eRow || (sRow == eRow && sCol > eCol)) {
            val tr = sRow; val tc = sCol
            sRow = eRow; sCol = eCol
            eRow = tr; eCol = tc
            activeHandle = if (activeHandle == SelectionHandleHit.START) SelectionHandleHit.END else SelectionHandleHit.START
        }
        val updated = anchor.copy(
            startX = sCol * cw,
            startY = sRow * ch,
            endX = (eCol + 1) * cw,
            endY = eRow * ch,
            startCol = sCol,
            startRow = sRow,
            endCol = eCol,
            endRow = eRow,
            isDragging = true,
            activeHandle = activeHandle,
        )
        if (debugPreviewAnchor != null) debugPreviewAnchor = updated
        anchor = updated
        onAnchorChanged(anchor)
    }

    fun endDrag(
        session: GhosttySession?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
    ) = endDragOps(session?.let(::GhosttySelectionSessionOps), col, row, xPx, yPx, viewH)

    internal fun endDragOps(
        ops: SelectionSessionOps?,
        col: Int,
        row: Int,
        xPx: Float,
        yPx: Float,
        viewH: Int,
    ) {
        val shouldReleaseGesture = gestureInProgress
        gestureInProgress = false
        val wasDragging = anchor.isDragging || activeHandle != SelectionHandleHit.NONE
        activeHandle = SelectionHandleHit.NONE
        if (shouldReleaseGesture && debugPreviewAnchor == null) {
            ops?.selectionGesture(GhosttyNative.SEL_RELEASE, col, row, xPx, yPx, viewH)
        }
        if (wasDragging) {
            val updated = anchor.copy(isDragging = false, activeHandle = SelectionHandleHit.NONE)
            if (debugPreviewAnchor != null) debugPreviewAnchor = updated
            anchor = updated
            onAnchorChanged(anchor)
        }
    }

    fun refreshAnchor(snapshot: TerminalSnapshot?, cellW: Float, cellH: Float, gridOriginY: Float = 0f) {
        val dragging = activeHandle != SelectionHandleHit.NONE
        val preview = debugPreviewAnchor
        if (preview != null) {
            val next = preview.copy(isDragging = dragging, activeHandle = activeHandle)
            if (next != anchor) {
                anchor = next
                onAnchorChanged(anchor)
            }
            return
        }
        if (snapshot == null || (!snapshot.hasSelection && !anchor.hasSelection)) {
            if (anchor.hasSelection || anchor.isDragging) {
                anchor = SelectionAnchorRect()
                onAnchorChanged(anchor)
            }
            return
        }
        val computed = computeSelectionBounds(snapshot, cellW, cellH, gridOriginY)
        val editable = TerminalPromptInputEditor.editableSelection(snapshot, computed) != null
        val finalAnchor = computed.copy(
            isDragging = dragging,
            activeHandle = if (dragging) activeHandle else SelectionHandleHit.NONE,
            canEditSelection = editable,
        )
        if (finalAnchor != anchor) {
            anchor = finalAnchor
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
        snapshot: TerminalSnapshot? = null,
    ) {
        val s = session ?: return
        debugPreviewAnchor = null
        activeHandle = SelectionHandleHit.NONE
        val line = TerminalPromptInputEditor.extract(snapshot)
        if (line != null && line.text.isNotEmpty()) {
            val promptFullCoords = line.charRangeToViewportCoords(0, line.text.length)
            val inPromptInput = !anchor.hasSelection ||
                ((anchor.startRow > line.startRow || (anchor.startRow == line.startRow && anchor.startCol >= line.promptEndCol)) &&
                    (anchor.endRow < line.endRow || (anchor.endRow == line.endRow && anchor.endCol <= max(line.endCol, cols - 1))))
            val alreadyPromptAll = promptFullCoords != null && anchor.hasSelection &&
                anchor.startRow == promptFullCoords[1] && anchor.startCol == promptFullCoords[0] &&
                anchor.endRow == promptFullCoords[3] && anchor.endCol == promptFullCoords[2]
            if (promptFullCoords != null && inPromptInput && !alreadyPromptAll) {
                if (s.selectRange(promptFullCoords[0], promptFullCoords[1], promptFullCoords[2], promptFullCoords[3])) return
            }
        }
        val visibleBounds = TerminalPromptInputEditor.findVisibleNonBlankBounds(snapshot)
        if (visibleBounds != null &&
            s.selectRange(visibleBounds[0], visibleBounds[1], visibleBounds[2], visibleBounds[3])
        ) {
            return
        }
        if (s.selectAll()) return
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
        gestureInProgress = false
        session?.clearSelection()
        if (anchor.hasSelection || anchor.isDragging) {
            anchor = SelectionAnchorRect()
            onAnchorChanged(anchor)
        }
    }

    private fun findPreviewRow(snapshot: TerminalSnapshot?, rows: Int): Int {
        if (snapshot != null) {
            for (r in min(4, snapshot.rows - 1) downTo 0) {
                for (c in 0 until snapshot.cols) {
                    if (snapshot.cellCodepointOrPool(r, c) > 0x20) return r
                }
            }
        }
        return min(2, max(0, rows - 1))
    }

    companion object {
        private const val TEARDROP_RADIUS_DP = 6.5f

        fun maxSelectableRow(snapshot: TerminalSnapshot?, defaultRows: Int): Int {
            if (snapshot == null) return max(0, defaultRows - 1)
            val lastRow = max(0, snapshot.rows - 1)
            if (snapshot.isAltScreen || snapshot.isScrolledOffBottom) return lastRow
            var lastNonBlankRow = 0
            for (r in snapshot.rows - 1 downTo 0) {
                if (lastNonBlankColOnRow(snapshot, r) >= 0) {
                    lastNonBlankRow = r
                    break
                }
            }
            return max(snapshot.cursorY.coerceAtLeast(0), lastNonBlankRow).coerceIn(0, lastRow)
        }

        private fun lastNonBlankColOnRow(snapshot: TerminalSnapshot, row: Int): Int {
            if (row !in 0 until snapshot.rows) return -1
            for (c in snapshot.cols - 1 downTo 0) {
                val flags = snapshot.cellFlags(row, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
                val cp = snapshot.cellCodepointOrPool(row, c)
                if (cp != 0 && cp != 0x20) {
                    return if (wide == GhosttyNative.CELL_WIDE_WIDE) min(snapshot.cols - 1, c + 1) else c
                }
            }
            return -1
        }

        fun computeSelectionBounds(
            snapshot: TerminalSnapshot?,
            cellW: Float,
            cellH: Float,
            gridOriginY: Float = 0f,
        ): SelectionAnchorRect {
            if (snapshot == null || cellW <= 0f || cellH <= 0f) return SelectionAnchorRect()
            var found = false
            var firstRow = 0
            var firstCol = 0
            var lastRow = 0
            var lastCol = 0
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
                    lastCol = (c + spanCols - 1).coerceAtMost(max(0, snapshot.cols - 1))
                    lastEndX = if (newRow) cellRightX else max(lastEndX, cellRightX)
                }
            }
            if (!found) return SelectionAnchorRect()
            return SelectionAnchorRect(
                startX = firstCol * cellW,
                startY = gridOriginY + firstRow * cellH,
                endX = lastEndX,
                endY = gridOriginY + lastRow * cellH,
                lineHeight = cellH,
                isDragging = false,
                hasSelection = true,
                startCol = firstCol,
                startRow = firstRow,
                endCol = lastCol,
                endRow = lastRow,
                activeHandle = SelectionHandleHit.NONE,
            )
        }

        fun hitTestHandle(
            touchX: Float,
            touchY: Float,
            anchor: SelectionAnchorRect,
            hitRadiusPx: Float,
            dpScale: Float = hitRadiusPx / 36f,
            viewW: Int = Int.MAX_VALUE,
            viewH: Int = Int.MAX_VALUE,
        ): SelectionHandleHit {
            if (!anchor.hasSelection) return SelectionHandleHit.NONE
            val r = TEARDROP_RADIUS_DP * dpScale
            val halfStem = 0.9f * dpScale
            val maxW = if (viewW == Int.MAX_VALUE) Float.MAX_VALUE else max(halfStem, viewW.toFloat() - halfStem)
            val vWf = if (viewW == Int.MAX_VALUE) Float.MAX_VALUE else viewW.toFloat()
            val vHf = if (viewH == Int.MAX_VALUE) Float.MAX_VALUE else viewH.toFloat()

            fun handleCenter(x: Float, rowTop: Float, isStart: Boolean): Pair<Float, Float> {
                val stemX = x.coerceIn(halfStem, maxW)
                val flipUp = rowTop + anchor.lineHeight + 2f * r > vHf && rowTop >= 2f * r
                val drawLeft = if (isStart) stemX >= 2f * r else stemX + 2f * r > vWf
                val cx = if (drawLeft) stemX - r else stemX + r
                val cy = if (flipUp) rowTop - r else rowTop + anchor.lineHeight + r
                return cx to cy
            }

            val (startCenterX, startCenterY) = handleCenter(anchor.startX, anchor.startY, isStart = true)
            val (endCenterX, endCenterY) = handleCenter(anchor.endX, anchor.endY, isStart = false)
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
