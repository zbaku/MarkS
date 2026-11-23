package com.marks.terminal.ui

import com.marks.terminal.ui.terminal.SelectionAnchorRect
import com.marks.terminal.ui.terminal.SelectionHandleHit
import com.marks.terminal.ui.terminal.TerminalSelectionController
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.TerminalSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalSelectionControllerTest {
    @Test
    fun computeSelectionBounds_handlesSingleMultiLineAndWideCells() {
        val buf = TerminalSnapshot.allocateDirect(cols = 6, rows = 3)
        buf.putInt(0, 6)
        buf.putInt(4, 3)

        fun markSelected(row: Int, col: Int, wide: Boolean = false) {
            val rowOff = TerminalSnapshot.HEADER_BYTES + row * (4 + 6 * TerminalSnapshot.CELL_BYTES)
            val cellOff = rowOff + 4 + col * TerminalSnapshot.CELL_BYTES
            val wBits = if (wide) (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT) else 0
            buf.putInt(cellOff + 12, GhosttyNative.SNAP_FLAG_SELECTED or wBits)
        }

        // Row 0 cols 1..4, Row 1 col 0..1 (wide cell at col 0 occupies 2 cols -> ends at 2*cellW)
        markSelected(0, 1)
        markSelected(0, 4)
        markSelected(1, 0, wide = true)

        val snap = TerminalSnapshot(buf)
        val anchor = TerminalSelectionController.computeSelectionBounds(snap, cellW = 10f, cellH = 20f)
        assertTrue(anchor.hasSelection)
        assertEquals(10f, anchor.startX, 0.01f)
        assertEquals(0f, anchor.startY, 0.01f)
        assertEquals(20f, anchor.endX, 0.01f)
        assertEquals(20f, anchor.endY, 0.01f)
        assertEquals(20f, anchor.lineHeight, 0.01f)
        assertEquals(1, anchor.startCol)
        assertEquals(0, anchor.startRow)
        assertEquals(1, anchor.endCol)
        assertEquals(1, anchor.endRow)
    }

    @Test
    fun hitTestHandle_respectsStyleBTeardropRadiusAndDragHidesPopupFlag() {
        val anchor = SelectionAnchorRect(
            startX = 100f,
            startY = 200f,
            endX = 240f,
            endY = 200f,
            lineHeight = 20f,
            isDragging = false,
            hasSelection = true,
        )
        val hitRadius = 72f // 36dp at density 2
        val dpScale = 2f

        // Near left teardrop belly (100 - 13, 220 + 13) = (87, 233)
        assertEquals(
            SelectionHandleHit.START,
            TerminalSelectionController.hitTestHandle(95f, 240f, anchor, hitRadius, dpScale),
        )
        // Near right teardrop belly (240 + 13, 220 + 13) = (253, 233)
        assertEquals(
            SelectionHandleHit.END,
            TerminalSelectionController.hitTestHandle(260f, 245f, anchor, hitRadius, dpScale),
        )
        // Far away -> NONE
        assertEquals(
            SelectionHandleHit.NONE,
            TerminalSelectionController.hitTestHandle(10f, 10f, anchor, hitRadius, dpScale),
        )
    }

    @Test
    fun controller_dragsBothHandlesIndependentlyAndSwapsOnCross() {
        val observed = mutableListOf<SelectionAnchorRect>()
        val ctrl = TerminalSelectionController { observed.add(it) }
        ctrl.setDebugPreview(snapshot = null, cols = 40, rows = 10, cellW = 10f, cellH = 20f, enabled = true)
        assertTrue(ctrl.anchor.hasSelection)
        assertFalse(ctrl.anchor.isDragging)
        assertEquals(2, ctrl.anchor.startCol)
        assertEquals(19, ctrl.anchor.endCol)

        // Drag END handle further right to col 25
        ctrl.beginHandleDrag(SelectionHandleHit.END)
        assertTrue(ctrl.anchor.isDragging)
        assertEquals(SelectionHandleHit.END, ctrl.anchor.activeHandle)
        ctrl.updateDrag(session = null, col = 25, row = 2, xPx = 250f, yPx = 40f, viewH = 200)
        assertEquals(2, ctrl.anchor.startCol)
        assertEquals(25, ctrl.anchor.endCol)
        assertEquals(260f, ctrl.anchor.endX, 0.01f)

        // Drag START handle past END handle (to col 30 on row 2) -> endpoints swap and activeHandle flips to END!
        ctrl.beginHandleDrag(SelectionHandleHit.START)
        ctrl.updateDrag(session = null, col = 30, row = 2, xPx = 300f, yPx = 40f, viewH = 200)
        assertEquals(SelectionHandleHit.END, ctrl.activeHandle)
        assertEquals(SelectionHandleHit.END, ctrl.anchor.activeHandle)
        assertEquals(25, ctrl.anchor.startCol)
        assertEquals(30, ctrl.anchor.endCol)

        ctrl.endDrag(session = null, col = 30, row = 2, xPx = 300f, yPx = 40f, viewH = 200)
        assertFalse(ctrl.anchor.isDragging)
        assertEquals(SelectionHandleHit.NONE, ctrl.anchor.activeHandle)

        ctrl.clear(session = null)
        assertFalse(ctrl.anchor.hasSelection)
    }
}
