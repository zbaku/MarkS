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
import com.marks.terminal.vt.GhosttySession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean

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

    @Test
    fun finishComposingText_commitsPendingCjkAndDeduplicatesImmediateFollowupCommit() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val commits = mutableListOf<String>()
        val fakeSession = allocateStubSessionForImeTest()
        var nowMs = 1_000L

        val hw = HardwareKeyboardController(
            sendKey = { _, _, _, _, _ -> true },
            sendText = {},
            onJumpToBottom = {},
            getStickyMods = { 0 },
            clearStickyMods = {},
        )
        val bridge = TerminalImeBridge(
            view = view,
            getSession = { fakeSession },
            hardwareKeyboard = hw,
            onInvalidate = {},
            onStickyChanged = { _, _ -> },
            runAsyncWrite = { task -> task() },
            clockMs = { nowMs },
        )
        val translatorField: Field = TerminalImeBridge::class.java.getDeclaredField("translator")
        translatorField.isAccessible = true
        val origTranslator = translatorField.get(bridge)
        val commitField = origTranslator.javaClass.getDeclaredField("commitPlainText")
        commitField.isAccessible = true
        commitField.set(origTranslator, { txt: String -> commits.add(txt) })

        val ic = bridge.createInputConnection(EditorInfo())

        // 1. IME commits CJK candidate solely via finishComposingText -> MUST be committed, not dropped.
        assertTrue(ic.setComposingText("你好", 1))
        assertTrue(ic.finishComposingText())
        assertEquals("", bridge.composingText)
        assertEquals(listOf("你好"), commits)

        // 2. Immediate follow-up commitText("你好") within 80ms window MUST be deduplicated.
        nowMs += 30L
        assertTrue(ic.commitText("你好", 1))
        assertEquals(listOf("你好"), commits)

        // 3. Normal flow commitText -> finishComposingText only commits once.
        nowMs += 200L
        assertTrue(ic.setComposingText("世界", 1))
        assertTrue(ic.commitText("世界", 1))
        assertTrue(ic.finishComposingText())
        assertEquals(listOf("你好", "世界"), commits)

        // 4. Separate commit after >80ms window with identical text commits normally.
        nowMs += 200L
        assertTrue(ic.setComposingText("你好", 1))
        assertTrue(ic.finishComposingText())
        nowMs += 200L
        assertTrue(ic.commitText("你好", 1))
        assertEquals(listOf("你好", "世界", "你好", "你好"), commits)
    }

    @Test
    fun mouseWheelScroll_inMouseTrackingModeEmitsPressOnlyNeverRelease() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        view.layout(0, 0, 1000, 1000)
        val snapBuf = com.marks.terminal.vt.TerminalSnapshot.allocateDirect(80, 24)
        snapBuf.putInt(0, 80)
        snapBuf.putInt(4, 24)
        snapBuf.putInt(28, 1 shl 13) // isMouseTracking = true
        val snap = com.marks.terminal.vt.TerminalSnapshot(snapBuf)
        val stubSession = allocateStubSessionForImeTest()
        val recorded = mutableListOf<Pair<Int, Int>>()

        val gesture = TerminalGestureController(
            context = ctx,
            view = view,
            selection = TerminalSelectionController {},
            getSession = { stubSession },
            getSnapshot = { snap },
            getGridSize = { 80 to 24 },
            getCellSize = { 10f to 20f },
            getFontSizeSp = { GhosttyTerminalView.DEFAULT_FONT_SIZE_SP },
            setFontSizeSp = { _, _ -> },
            onScaleEnded = {},
            getStickyMods = { 0 },
            onShowKeyboard = {},
            onRefreshFrame = {},
            onScrolledOffChanged = {},
            dispatchMouseEvent = { _, act, btn, _, _, _, _, _ ->
                recorded.add(act to btn)
                true
            },
        )

        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            x = 120f
            y = 140f
            setAxisValue(MotionEvent.AXIS_VSCROLL, -1f)
        })
        val wheelDown = MotionEvent.obtain(
            1000L, 1000L, MotionEvent.ACTION_SCROLL,
            1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0,
        )
        assertTrue(gesture.onGenericMotionEvent(wheelDown))
        wheelDown.recycle()

        assertTrue(recorded.isNotEmpty())
        assertTrue(recorded.all { it.first == com.marks.terminal.vt.GhosttyNative.MOUSE_ACTION_PRESS })
        assertTrue(recorded.all { it.second == com.marks.terminal.vt.GhosttyNative.MOUSE_BUTTON_FIVE })
        assertFalse(recorded.any { it.first == com.marks.terminal.vt.GhosttyNative.MOUSE_ACTION_RELEASE })
    }

    @Test
    fun finishComposingText_deduplicatesWithinBatchEditAt500msAnd150msOutsideBatchAndResetsOnNewIcOrKeyDown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val commits = mutableListOf<String>()
        val fakeSession = allocateStubSessionForImeTest()
        var nowMs = 5_000L

        val hw = HardwareKeyboardController(
            sendKey = { _, _, _, _, _ -> true },
            sendText = {},
            onJumpToBottom = {},
            getStickyMods = { 0 },
            clearStickyMods = {},
        )
        val bridge = TerminalImeBridge(
            view = view,
            getSession = { fakeSession },
            hardwareKeyboard = hw,
            onInvalidate = {},
            onStickyChanged = { _, _ -> },
            runAsyncWrite = { task -> task() },
            clockMs = { nowMs },
        )
        val translatorField: Field = TerminalImeBridge::class.java.getDeclaredField("translator")
        translatorField.isAccessible = true
        val origTranslator = translatorField.get(bridge)
        val commitField = origTranslator.javaClass.getDeclaredField("commitPlainText")
        commitField.isAccessible = true
        commitField.set(origTranslator, { txt: String -> commits.add(txt) })

        val ic = bridge.createInputConnection(EditorInfo())

        // Inside batch edit, even 500ms lag between finishComposingText and duplicate commitText deduplicates.
        assertTrue(ic.beginBatchEdit())
        assertTrue(ic.setComposingText("中文", 1))
        assertTrue(ic.finishComposingText())
        nowMs += 500L
        assertTrue(ic.commitText("中文", 1))
        assertTrue(ic.endBatchEdit())
        assertEquals(listOf("中文"), commits)

        // Outside batch edit, 120ms lag deduplicates (window 150ms < 200ms).
        nowMs += 300L
        assertTrue(ic.setComposingText("测试", 1))
        assertTrue(ic.finishComposingText())
        nowMs += 120L
        assertTrue(ic.commitText("测试", 1))
        assertEquals(listOf("中文", "测试"), commits)

        // createInputConnection resets dedup state so immediate commitText commits normally.
        nowMs += 300L
        assertTrue(ic.setComposingText("重置", 1))
        assertTrue(ic.finishComposingText())
        val ic2 = bridge.createInputConnection(EditorInfo())
        nowMs += 10L
        assertTrue(ic2.commitText("重置", 1))
        assertEquals(listOf("中文", "测试", "重置", "重置"), commits)

        // sendKeyEvent ACTION_DOWN resets dedup state as well.
        nowMs += 300L
        assertTrue(ic2.setComposingText("按键", 1))
        assertTrue(ic2.finishComposingText())
        ic2.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_A))
        nowMs += 10L
        assertTrue(ic2.commitText("按键", 1))
        assertEquals(listOf("中文", "测试", "重置", "重置", "按键", "按键"), commits)
    }

    @Test
    fun createInputConnection_andGetExtractedText_clampOutOfBoundsSelectionWhilePreservingDirection() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        var currentSnap = buildPromptSnapForImeTest("root@localhost:~# abcdefghijkl", cursorAtEnd = true)
        val fakeSession = allocateStubSessionForImeTest()
        val hw = HardwareKeyboardController(
            sendKey = { _, _, _, _, _ -> true },
            sendText = {},
            onJumpToBottom = {},
            getStickyMods = { 0 },
            clearStickyMods = {},
        )
        val bridge = TerminalImeBridge(
            view = view,
            getSession = { fakeSession },
            hardwareKeyboard = hw,
            onInvalidate = {},
            onStickyChanged = { _, _ -> },
            getSnapshot = { currentSnap },
        )
        val ic = bridge.createInputConnection(EditorInfo())
        // Backward directional selection (start=10 > end=4) on 12-char prompt text.
        assertTrue(ic.setSelection(10, 4))

        // Shrink text to 6 chars (stale anchor=10 would otherwise be out-of-bounds).
        currentSnap = buildPromptSnapForImeTest("root@localhost:~# abcdef", cursorAtEnd = true)
        val attrs = EditorInfo()
        val ic2 = bridge.createInputConnection(attrs)
        assertEquals(6, attrs.initialSelStart)
        assertEquals(4, attrs.initialSelEnd)
        val ext = ic2.getExtractedText(null, 0)!!
        assertEquals(6, ext.selectionStart)
        assertEquals(4, ext.selectionEnd)

        // Shrink text to 3 chars -> both clamp to 3 (collapsed), falls back to cursor.
        currentSnap = buildPromptSnapForImeTest("root@localhost:~# abc", cursorAtEnd = false, customCursorX = 19)
        val attrs2 = EditorInfo()
        bridge.createInputConnection(attrs2)
        assertEquals(1, attrs2.initialSelStart)
        assertEquals(1, attrs2.initialSelEnd)
    }

    @Test
    fun queuedAsyncWrites_stayBoundToOriginSessionWhenActiveSessionSwitches() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val sessionA = allocateStubSessionForImeTest()
        val sessionB = allocateStubSessionForImeTest()
        var currentSession: GhosttySession = sessionA
        val queue = ArrayDeque<() -> Unit>()
        val calls = mutableListOf<Pair<String, GhosttySession>>()

        val hw = HardwareKeyboardController(
            sendKey = { _, _, _, _, _ -> true },
            sendText = {},
            onJumpToBottom = {},
            getStickyMods = { 0 },
            clearStickyMods = {},
        )
        val bridge = TerminalImeBridge(
            view = view,
            getSession = { currentSession },
            hardwareKeyboard = hw,
            onInvalidate = {},
            onStickyChanged = { _, _ -> },
            runAsyncWrite = { task -> queue.addLast(task) },
            sendKeyToSession = { s, _, key, _, _, _ -> calls.add("key:$key" to s); true },
            pasteTextToSession = { s, txt, _ -> calls.add("paste:${txt.length}" to s); true },
            writeBytesToSession = { s, b -> calls.add("bytes:${b.size}" to s); true },
            scrollSessionToBottom = { s -> calls.add("scroll" to s) },
        )

        val largeLine = "x".repeat(5000)
        bridge.translator.handleCommitText("$largeLine\n")
        bridge.translator.handleDeleteSurroundingText(1, composingEmpty = true)

        assertTrue("Expected queued tasks, got ${queue.size}", queue.size >= 2)
        // User switches active tab from sessionA to sessionB before async queue drains.
        currentSession = sessionB
        while (queue.isNotEmpty()) {
            queue.removeFirst().invoke()
        }

        assertTrue(calls.isNotEmpty())
        assertTrue("Every write after tab switch must stay on sessionA", calls.all { it.second === sessionA })
        assertFalse("Zero writes may leak into sessionB", calls.any { it.second === sessionB })
    }

    @Test
    fun boxDrawingRenderer_preservesCallerPaintStrokeJoinAfterDrawingRoundedCorner() {
        val bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint().apply {
            strokeJoin = android.graphics.Paint.Join.MITER
        }
        com.marks.terminal.ui.terminal.BoxDrawingRenderer.draw(
            canvas = canvas,
            cp = 0x256D,
            x = 0f,
            y = 0f,
            cellW = 20f,
            cellH = 40f,
            color = 0xFFFFFFFF.toInt(),
            paint = paint,
        )
        assertEquals(android.graphics.Paint.Join.MITER, paint.strokeJoin)
        bmp.recycle()
    }

    private fun buildPromptSnapForImeTest(
        lineText: String,
        cursorAtEnd: Boolean,
        customCursorX: Int = lineText.length,
    ): com.marks.terminal.vt.TerminalSnapshot {
        val cols = 40
        val rows = 3
        val buf = com.marks.terminal.vt.TerminalSnapshot.allocateDirect(cols, rows)
        buf.putInt(0, cols)
        buf.putInt(4, rows)
        buf.putInt(20, if (cursorAtEnd) lineText.length else customCursorX)
        buf.putInt(24, 0)
        val rowOff = com.marks.terminal.vt.TerminalSnapshot.HEADER_BYTES
        for (c in lineText.indices) {
            val cellOff = rowOff + 4 + c * com.marks.terminal.vt.TerminalSnapshot.CELL_BYTES
            buf.putInt(cellOff, lineText[c].code)
        }
        return com.marks.terminal.vt.TerminalSnapshot(buf)
    }

    private fun allocateStubSessionForImeTest(): GhosttySession {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null)
        val inst = unsafeCls.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, GhosttySession::class.java) as GhosttySession
        val closedField = GhosttySession::class.java.getDeclaredField("closed")
        closedField.isAccessible = true
        closedField.set(inst, AtomicBoolean(true))
        return inst
    }
}
