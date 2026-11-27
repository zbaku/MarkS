package com.marks.terminal.ui

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import com.marks.terminal.ui.terminal.HardwareKeyboardController
import com.marks.terminal.ui.terminal.SelectionHandleHit
import com.marks.terminal.ui.terminal.TerminalGestureController
import com.marks.terminal.ui.terminal.TerminalImeBridge
import com.marks.terminal.ui.terminal.TerminalSelectionController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TerminalInteractionRobolectricTest {

    @Test
    fun deleteSurroundingText_clearsComposingWithoutSendingBackspaceToPty() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val hw = HardwareKeyboardController(
            sendKey = { _, _, _, _, _ -> true },
            sendText = {},
            onOpenSearch = {},
            onJumpToBottom = {},
            getStickyMods = { 0 },
            clearStickyMods = {},
        )
        var invalidateCount = 0
        val bridge = TerminalImeBridge(
            view = view,
            getSession = { null },
            hardwareKeyboard = hw,
            onInvalidate = { invalidateCount++ },
            onStickyChanged = { _, _ -> },
        )
        val ic = bridge.createInputConnection(EditorInfo())

        // Arm sticky Ctrl so we can directly observe whether translator.handleDeleteSurroundingText ran.
        bridge.translator.stickyCtrl = true
        assertTrue(ic.setComposingText("ni", 1))
        assertEquals("ni", bridge.composingText)

        // Backspace while Chinese composing buffer is active MUST only clear composingText, NOT emit PTY backspace.
        assertTrue(ic.deleteSurroundingText(1, 0))
        assertEquals("", bridge.composingText)
        assertTrue("Sticky modifier must stay unconsumed when composing absorbs delete", bridge.translator.stickyCtrl)
        assertTrue(invalidateCount > 0)

        // Next backspace when composing buffer is empty MUST forward to translator.
        assertTrue(ic.deleteSurroundingText(1, 0))
        assertFalse("Sticky modifier must be consumed once composing is empty", bridge.translator.stickyCtrl)
    }

    @Test
    fun handleDrag_ignoresSecondFingerLiftSoSelectionDoesNotJump() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        view.layout(0, 0, 1000, 1000)

        val selection = TerminalSelectionController {}
        selection.setDebugPreview(snapshot = null, cols = 100, rows = 50, cellW = 10f, cellH = 20f, enabled = true)
        assertEquals(19, selection.anchor.endCol)

        val gesture = TerminalGestureController(
            context = ctx,
            view = view,
            selection = selection,
            getSession = { null },
            getSnapshot = { null },
            getGridSize = { 100 to 50 },
            getCellSize = { 10f to 20f },
            getFontSizeSp = { GhosttyTerminalView.DEFAULT_FONT_SIZE_SP },
            setFontSizeSp = { _, _ -> },
            onScaleEnded = {},
            getStickyMods = { 0 },
            onShowKeyboard = {},
            onOpenDrawer = {},
            onRefreshFrame = {},
            onScrolledOffChanged = {},
        )

        fun pointerProps(id: Int) = MotionEvent.PointerProperties().apply {
            this.id = id
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }

        fun pointerCoords(x: Float, y: Float) = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        }

        val t0 = 1000L
        // Finger 0 presses right teardrop belly around end=(200 + 13, 60 + 13) -> col 19 row 2
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 210f, 68f, 0)
        assertTrue(gesture.onTouchEvent(down) { false })
        down.recycle()
        assertEquals(SelectionHandleHit.END, selection.activeHandle)

        // Finger 0 drags END handle horizontally to x=305 (~col 29), keeping y=68 on row 2
        val move = MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_MOVE, 305f, 68f, 0)
        assertTrue(gesture.onTouchEvent(move) { false })
        move.recycle()
        assertTrue("Expected endCol in 28..33, got ${selection.anchor.endCol}", selection.anchor.endCol in 28..33)

        // Finger 1 touches down far to the right/bottom (905, 905)
        val pDown = MotionEvent.obtain(
            t0, t0 + 40,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2,
            arrayOf(pointerProps(0), pointerProps(1)),
            arrayOf(pointerCoords(305f, 68f), pointerCoords(905f, 905f)),
            0, 0, 1f, 1f, 0, 0, 0, 0,
        )
        assertTrue(gesture.onTouchEvent(pDown) { false })
        pDown.recycle()
        assertEquals(SelectionHandleHit.END, selection.activeHandle)

        // Finger 0 lifts FIRST (POINTER_UP at index 0) -> drag ends at finger 0's (305, 68), NOT finger 1's (905, 905)
        val pUp0 = MotionEvent.obtain(
            t0, t0 + 60,
            MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2,
            arrayOf(pointerProps(0), pointerProps(1)),
            arrayOf(pointerCoords(305f, 68f), pointerCoords(905f, 905f)),
            0, 0, 1f, 1f, 0, 0, 0, 0,
        )
        assertTrue(gesture.onTouchEvent(pUp0) { false })
        pUp0.recycle()
        assertEquals(SelectionHandleHit.NONE, selection.activeHandle)
        assertFalse(selection.anchor.isDragging)
        val colAfterFinger0Up = selection.anchor.endCol
        assertTrue("Expected endCol near 30, got $colAfterFinger0Up", colAfterFinger0Up in 28..33)

        // Finger 1 finally lifts at (905, 905) -> MUST NOT jump selection endpoint to col 90!
        val up1 = MotionEvent.obtain(
            t0, t0 + 80,
            MotionEvent.ACTION_UP,
            1,
            arrayOf(pointerProps(1)),
            arrayOf(pointerCoords(905f, 905f)),
            0, 0, 1f, 1f, 0, 0, 0, 0,
        )
        gesture.onTouchEvent(up1) { false }
        up1.recycle()
        assertEquals(colAfterFinger0Up, selection.anchor.endCol)
        assertEquals(2, selection.anchor.endRow)
    }
}
