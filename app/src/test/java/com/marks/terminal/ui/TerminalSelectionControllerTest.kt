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

        // Bottom-row upward flip & right-edge inward flip (viewW=250, viewH=230, rowTop=200, lh=20)
        // Start flips up and left: (100 - 13 = 87, 200 - 13 = 187)
        assertEquals(
            SelectionHandleHit.START,
            TerminalSelectionController.hitTestHandle(87f, 187f, anchor, hitRadius, dpScale, viewW = 250, viewH = 230),
        )
        // End at 240 flips up and inward left (since 240 + 26 > 250): (240 - 13 = 227, 200 - 13 = 187)
        assertEquals(
            SelectionHandleHit.END,
            TerminalSelectionController.hitTestHandle(227f, 187f, anchor, hitRadius, dpScale, viewW = 250, viewH = 230),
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

    @Test
    fun maxSelectableRow_clampsToCursorAndLastWrittenContentRow() {
        fun makeSnap(cols: Int, rows: Int, cursorY: Int, isAlt: Boolean, scrolledOff: Boolean, nonBlankRows: Set<Int>): TerminalSnapshot {
            val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
            buf.putInt(0, cols)
            buf.putInt(4, rows)
            buf.putInt(24, cursorY)
            var cFlags = 0
            if (isAlt) cFlags = cFlags or (1 shl 12)
            buf.putInt(28, cFlags)
            buf.putInt(36, if (scrolledOff) rows + 10 else rows)
            buf.putInt(40, if (scrolledOff) 0 else 0)
            buf.putInt(44, rows)
            for (r in nonBlankRows) {
                val rowOff = TerminalSnapshot.HEADER_BYTES + r * (4 + cols * TerminalSnapshot.CELL_BYTES)
                val cellOff = rowOff + 4
                buf.putInt(cellOff, 'x'.code)
            }
            return TerminalSnapshot(buf)
        }

        // Only row 0 has prompt text and cursorY=0 out of 30 rows -> maxSelectableRow is 0
        assertEquals(0, TerminalSelectionController.maxSelectableRow(makeSnap(20, 30, 0, false, false, setOf(0)), 30))
        // Content up to row 3, cursor on row 4 -> maxSelectableRow is 4
        assertEquals(4, TerminalSelectionController.maxSelectableRow(makeSnap(20, 30, 4, false, false, setOf(0, 3)), 30))
        // Alt screen allows full viewport rows
        assertEquals(29, TerminalSelectionController.maxSelectableRow(makeSnap(20, 30, 0, true, false, setOf(0)), 30))
        // Scrolled off bottom allows full viewport rows
        assertEquals(29, TerminalSelectionController.maxSelectableRow(makeSnap(20, 30, 0, false, true, setOf(0)), 30))
    }

    @Test
    fun endDrag_emitsSelReleaseOnlyWhenNativeGestureFallbackWasUsed() {
        class FakeOps(
            var wordResult: Boolean,
            var handleMoveResult: Int,
        ) : com.marks.terminal.ui.terminal.SelectionSessionOps {
            val gestureEvents = mutableListOf<Int>()
            override fun selectWordAt(col: Int, row: Int): Boolean = wordResult
            override fun moveSelectionHandle(moveStart: Boolean, col: Int, row: Int): Int = handleMoveResult
            override fun selectionGesture(
                eventType: Int,
                col: Int,
                row: Int,
                xPx: Float,
                yPx: Float,
                screenH: Int,
            ): Boolean {
                gestureEvents.add(eventType)
                return true
            }
        }

        // Case 1: selectWordAt + moveSelectionHandle succeeded -> no SEL_DRAG, so endDrag must NOT send SEL_RELEASE
        val ctrl1 = TerminalSelectionController {}
        val ops1 = FakeOps(wordResult = true, handleMoveResult = 2)
        assertTrue(ctrl1.startLongPressOps(ops1, 2, 1, 20f, 20f, 400))
        ctrl1.beginHandleDrag(SelectionHandleHit.END)
        ctrl1.updateDragOps(ops1, 5, 1, 50f, 20f, 400)
        ctrl1.endDragOps(ops1, 5, 1, 50f, 20f, 400)
        assertTrue("Handle move should not emit SEL_RELEASE: ${ops1.gestureEvents}", ops1.gestureEvents.isEmpty())

        // Case 2: moveSelectionHandle fell back to SEL_DRAG -> endDrag must emit SEL_RELEASE once
        val ctrl2 = TerminalSelectionController {}
        val ops2 = FakeOps(wordResult = true, handleMoveResult = 0)
        assertTrue(ctrl2.startLongPressOps(ops2, 2, 1, 20f, 20f, 400))
        ctrl2.beginHandleDrag(SelectionHandleHit.END)
        ctrl2.updateDragOps(ops2, 6, 1, 60f, 20f, 400)
        ctrl2.endDragOps(ops2, 6, 1, 60f, 20f, 400)
        ctrl2.endDragOps(ops2, 6, 1, 60f, 20f, 400)
        assertEquals(listOf(GhosttyNative.SEL_DRAG, GhosttyNative.SEL_RELEASE), ops2.gestureEvents)

        // Case 3: startLongPress fell back to SEL_PRESS -> endDrag must emit SEL_RELEASE
        val ctrl3 = TerminalSelectionController {}
        val ops3 = FakeOps(wordResult = false, handleMoveResult = 2)
        assertTrue(ctrl3.startLongPressOps(ops3, 2, 1, 20f, 20f, 400))
        ctrl3.endDragOps(ops3, 2, 1, 20f, 20f, 400)
        assertEquals(listOf(GhosttyNative.SEL_PRESS, GhosttyNative.SEL_RELEASE), ops3.gestureEvents)
    }
}
