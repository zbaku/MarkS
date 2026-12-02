package com.marks.terminal.ui

import android.view.KeyEvent
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.ui.terminal.DirectionalImeSelection
import com.marks.terminal.ui.terminal.GhosttyTerminalView
import com.marks.terminal.ui.terminal.ImeInputTranslator
import com.marks.terminal.ui.terminal.PtySyncTracker
import com.marks.terminal.ui.terminal.TerminalCanvasRenderer
import com.marks.terminal.ui.terminal.TerminalPromptInputEditor
import com.marks.terminal.ui.terminal.computeTextAfterCursor
import com.marks.terminal.ui.terminal.computeTextBeforeCursor
import com.marks.terminal.ui.terminal.stepSelectionFocusByKeyCode
import com.marks.terminal.ui.terminal.writeBytesChunkedWithRetry
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.TerminalSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalViewInputTest {
    @Test
    fun imeInputTranslator_emitsBackspaceOnDeleteSurroundingTextWhenNotComposing() {
        val backspaces = mutableListOf<Int>()
        val committed = mutableListOf<String>()
        val keyPoints = mutableListOf<Triple<Int, Int, String>>()

        val translator = ImeInputTranslator(
            sendBackspace = { mods -> backspaces.add(mods) },
            sendKeyCodePoint = { cp, mods, txt -> keyPoints.add(Triple(cp, mods, txt)) },
            commitPlainText = { txt -> committed.add(txt) },
        )

        // When composing is empty (Sogou/Gboard press Backspace on empty buffer), emit Backspace
        assertTrue(translator.handleDeleteSurroundingText(beforeLength = 1, composingEmpty = true))
        assertEquals(listOf(0), backspaces)

        // When composing text is active, let BaseInputConnection delete composing chars instead
        assertFalse(translator.handleDeleteSurroundingText(beforeLength = 1, composingEmpty = false))
        assertEquals(1, backspaces.size)

        // Multi-character Chinese IME commit goes through commitPlainText (GHOSTTY_PASTE_SOURCE_TEXT)
        translator.handleCommitText("你好世界")
        assertEquals(listOf("你好世界"), committed)

        // Sticky Ctrl + 'c' maps to key event with MOD_CTRL and clears sticky state
        var consumedCalled = false
        translator.onModifiersConsumed = { consumedCalled = true }
        translator.stickyCtrl = true
        translator.handleCommitText("c")
        assertEquals(listOf(Triple('c'.code, GhosttyNative.MOD_CTRL, "c")), keyPoints)
        assertTrue(consumedCalled)
        assertFalse(translator.stickyCtrl)
    }

    @Test
    fun cursorAnchorShiftY_keepsBottomPromptAboveShrinkingImeViewport() {
        // Prompt on row 45 (bottom = 46 * 50 = 2300px) while IME shrinks view to 1250px -> shift up by -1050px
        assertEquals(
            -1050f,
            TerminalCanvasRenderer.computeCursorAnchorShiftY(
                snapRows = 46,
                cursorY = 45,
                isAltScreen = false,
                isScrolledOffBottom = false,
                hasSelection = false,
                viewHeight = 1250,
                cellH = 50f,
            ),
            0.01f,
        )
        // Already fits inside viewport -> 0f
        assertEquals(
            0f,
            TerminalCanvasRenderer.computeCursorAnchorShiftY(24, 23, false, false, false, 1250, 50f),
            0.01f,
        )
        // Scrolled off bottom / alt screen / selection active -> do not shift
        assertEquals(0f, TerminalCanvasRenderer.computeCursorAnchorShiftY(46, 45, false, true, false, 1250, 50f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeCursorAnchorShiftY(46, 45, true, false, false, 1250, 50f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeCursorAnchorShiftY(46, 45, false, false, true, 1250, 50f), 0.01f)
    }

    @Test
    fun computeGridOriginY_alwaysTopAlignedWithoutSawtoothJump() {
        fun makeSnap(rows: Int, cursorY: Int, scrollTotal: Int): TerminalSnapshot {
            val buf = TerminalSnapshot.allocateDirect(cols = 20, rows = rows)
            buf.putInt(0, 20)
            buf.putInt(4, rows)
            buf.putInt(24, cursorY)
            buf.putInt(36, scrollTotal)
            buf.putInt(40, (scrollTotal - rows).coerceAtLeast(0))
            buf.putInt(44, rows)
            return TerminalSnapshot(buf)
        }
        assertEquals(0f, TerminalCanvasRenderer.computeGridOriginY(makeSnap(19, 18, 120), 1197, 63f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeGridOriginY(makeSnap(18, 17, 120), 1196, 63f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeGridOriginY(makeSnap(18, 17, 120), 1166, 63f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeGridOriginY(makeSnap(20, 19, 21), 1322, 63f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeGridOriginY(makeSnap(21, 20, 21), 1323, 63f), 0.01f)
        assertEquals(0f, TerminalCanvasRenderer.computeGridOriginY(makeSnap(35, 0, 35), 2214, 63f), 0.01f)
    }

    @Test
    fun promptInputEditor_extractsSoftWrappedPromptAndBuildsEditSequences() {
        fun buildSnap(
            cols: Int,
            rows: Int,
            cursorX: Int,
            cursorY: Int,
            lines: List<String>,
            wrappedRows: Set<Int> = emptySet(),
            contRows: Set<Int> = emptySet(),
        ): TerminalSnapshot {
            val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
            buf.putInt(0, cols)
            buf.putInt(4, rows)
            buf.putInt(20, cursorX)
            buf.putInt(24, cursorY)
            buf.putInt(36, rows)
            buf.putInt(44, rows)
            lines.forEachIndexed { r, text ->
                if (r >= rows) return@forEachIndexed
                val rowOff = TerminalSnapshot.HEADER_BYTES + r * (4 + cols * TerminalSnapshot.CELL_BYTES)
                var meta = (r shl 1)
                if (r in wrappedRows) meta = meta or (1 shl 16)
                if (r in contRows) meta = meta or (1 shl 17)
                buf.putInt(rowOff, meta)
                var c = 0
                for (cp in text.codePoints().toArray()) {
                    if (c >= cols) break
                    val isWide = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                    val cellOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                    val wideFlag = if (isWide) (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT) else 0
                    buf.putInt(cellOff, cp)
                    buf.putInt(cellOff + 12, wideFlag)
                    c++
                    if (isWide && c < cols) {
                        val tailOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                        buf.putInt(tailOff + 12, GhosttyNative.CELL_WIDE_SPACER_TAIL shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT)
                        c++
                    }
                }
            }
            return TerminalSnapshot(buf)
        }

        // 1. Soft-wrapped prompt with CJK + ASCII (23 cols: "root@localhost:~# echo " fills row 1)
        val snap = buildSnap(
            cols = 23,
            rows = 4,
            cursorX = 4,
            cursorY = 2,
            lines = listOf(
                "previous output",
                "root@localhost:~# echo ",
                "你好ab",
                "",
            ),
            wrappedRows = setOf(1),
            contRows = setOf(2),
        )
        val line = TerminalPromptInputEditor.extract(snap)
        assertNotNull(line)
        assertEquals("echo 你好ab", line!!.text)
        assertEquals(7, line.cursorOffset) // "echo "(5) + "你好"(2) before "ab" -> cursorX=4 is after '好'
        assertEquals(1, line.startRow)
        assertEquals(18, line.promptEndCol)

        // Full delete -> Ctrl+E (0x05) + Ctrl+U (0x15)
        assertArrayEquals(
            byteArrayOf(0x05, 0x15),
            TerminalPromptInputEditor.buildDeleteSelectionBytes(line, 0, line.text.length),
        )

        // Partial delete of "你好" (indices 5..7) when cursor is at 7 -> 2 DELs (0x7F, 0x7F)
        assertArrayEquals(
            byteArrayOf(0x7F, 0x7F),
            TerminalPromptInputEditor.buildDeleteSelectionBytes(line, 5, 7),
        )

        // Move cursor from 7 back to 5 -> 2x ESC [ D
        assertArrayEquals(
            byteArrayOf(0x1B, '['.code.toByte(), 'D'.code.toByte(), 0x1B, '['.code.toByte(), 'D'.code.toByte()),
            TerminalPromptInputEditor.buildMoveCursorBytes(line, 5),
        )

        // 2. Empty prompt -> empty text
        val emptyPromptSnap = buildSnap(30, 3, cursorX = 18, cursorY = 1, lines = listOf("out", "root@localhost:~# ", ""))
        val emptyLine = TerminalPromptInputEditor.extract(emptyPromptSnap)
        assertNotNull(emptyLine)
        assertEquals("", emptyLine!!.text)

        // 3. Non-prompt plain text -> null
        val nonPromptSnap = buildSnap(30, 3, cursorX = 5, cursorY = 1, lines = listOf("out", "hello world", ""))
        assertNull(TerminalPromptInputEditor.extract(nonPromptSnap))

        // 4. Visible non-blank bounds excludes trailing blank row
        assertArrayEquals(intArrayOf(0, 0, 10, 1), TerminalPromptInputEditor.findVisibleNonBlankBounds(nonPromptSnap))
    }

    @Test
    fun imeInputTranslator_routesCommitTextNewlinesToSendEnterInsteadOfPaste() {
        val committed = mutableListOf<String>()
        val enters = mutableListOf<Int>()
        val keyPoints = mutableListOf<Triple<Int, Int, String>>()

        val translator = ImeInputTranslator(
            sendBackspace = {},
            sendKeyCodePoint = { cp, mods, txt -> keyPoints.add(Triple(cp, mods, txt)) },
            commitPlainText = { txt -> committed.add(txt) },
            sendEnter = { mods -> enters.add(mods) },
        )

        translator.handleCommitText("\n")
        assertTrue(committed.isEmpty())
        assertEquals(listOf(0), enters)

        translator.handleCommitText("apt update\n")
        assertEquals(listOf("apt update"), committed)
        assertEquals(listOf(0, 0), enters)

        committed.clear()
        enters.clear()
        translator.stickyCtrl = true
        translator.handleCommitText("a\r\nb")
        assertEquals(listOf(Triple('a'.code, GhosttyNative.MOD_CTRL, "a")), keyPoints)
        assertEquals(listOf("b"), committed)
        assertEquals(listOf(0), enters)
        assertFalse(translator.stickyCtrl)
    }

    @Test
    fun promptInputEditor_mapsTappedViewportCellToCursorOffset() {
        val buf = TerminalSnapshot.allocateDirect(cols = 23, rows = 4)
        buf.putInt(0, 23)
        buf.putInt(4, 4)
        buf.putInt(20, 4)
        buf.putInt(24, 2)
        buf.putInt(36, 4)
        buf.putInt(44, 4)
        val lines = listOf("previous output", "root@localhost:~# echo ", "你好ab", "")
        lines.forEachIndexed { r, text ->
            val rowOff = TerminalSnapshot.HEADER_BYTES + r * (4 + 23 * TerminalSnapshot.CELL_BYTES)
            var meta = (r shl 1)
            if (r == 1) meta = meta or (1 shl 16)
            if (r == 2) meta = meta or (1 shl 17)
            buf.putInt(rowOff, meta)
            var c = 0
            for (cp in text.codePoints().toArray()) {
                if (c >= 23) break
                val isWide = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                val cellOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                val wideFlag = if (isWide) (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT) else 0
                buf.putInt(cellOff, cp)
                buf.putInt(cellOff + 12, wideFlag)
                c++
                if (isWide && c < 23) {
                    val tailOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                    buf.putInt(tailOff + 12, GhosttyNative.CELL_WIDE_SPACER_TAIL shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT)
                    c++
                }
            }
        }
        val line = TerminalPromptInputEditor.extract(TerminalSnapshot(buf))!!
        // Tap inside prompt prefix -> null
        assertNull(line.viewportCellToCursorOffset(1, 5))
        // Tap on 'e' of "echo " -> 0
        assertEquals(0, line.viewportCellToCursorOffset(1, 18))
        // Tap on second cell of wide '你' (cols 0..1 on row 2) -> index 5 ("echo ")
        assertEquals(5, line.viewportCellToCursorOffset(2, 1))
        // Tap past end of input on row 2 -> text.length (9)
        assertEquals(9, line.viewportCellToCursorOffset(2, 15))
        // Tap below command line -> null
        assertNull(line.viewportCellToCursorOffset(3, 0))
    }

    @Test
    fun promptInputEditor_extractsSingleLineAndVenvPromptAndMapsClickMoveBytes() {
        fun buildSingleLineSnap(lineStr: String, cursorX: Int): TerminalSnapshot {
            val cols = 50
            val rows = 20
            val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
            buf.putInt(0, cols)
            buf.putInt(4, rows)
            buf.putInt(20, cursorX)
            buf.putInt(24, 13)
            buf.putInt(36, 40)
            buf.putInt(40, 20)
            buf.putInt(44, rows)
            val rowOff = TerminalSnapshot.HEADER_BYTES + 13 * (4 + cols * TerminalSnapshot.CELL_BYTES)
            buf.putInt(rowOff, 13 shl 1)
            lineStr.codePoints().toArray().forEachIndexed { c, cp ->
                if (c < cols) {
                    val cellOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                    buf.putInt(cellOff, cp)
                }
            }
            return TerminalSnapshot(buf)
        }

        val plainLine = TerminalPromptInputEditor.extract(
            buildSingleLineSnap("root@localhost:~# echo 123456789", cursorX = 32),
        )!!
        assertEquals("echo 123456789", plainLine.text)
        assertEquals(18, plainLine.promptEndCol)
        assertEquals(14, plainLine.cursorOffset)
        val oOffset = plainLine.viewportCellToCursorOffset(13, 21)!!
        assertEquals(3, oOffset)
        assertEquals(11 * 3, TerminalPromptInputEditor.buildMoveCursorBytes(plainLine, oOffset).size)
        val fiveOffset = plainLine.viewportCellToCursorOffset(13, 27)!!
        assertEquals(9, fiveOffset)
        assertEquals(5 * 3, TerminalPromptInputEditor.buildMoveCursorBytes(plainLine, fiveOffset).size)

        val venvLine = TerminalPromptInputEditor.extract(
            buildSingleLineSnap("(default) root@localhost:~# echo 123456789", cursorX = 42),
        )!!
        assertEquals("echo 123456789", venvLine.text)
        assertEquals(28, venvLine.promptEndCol)
        assertEquals(14, venvLine.cursorOffset)
    }

    @Test
    fun ptySyncTracker_tracksConfirmedSizeSeparatelyFromLocalAndResetsOnSwitch() {
        val tracker = PtySyncTracker()
        // Never synced -> always out of sync for valid session
        assertTrue(tracker.isOutOfSync(sessionId = 1, wantCols = 49, wantRows = 45))
        assertFalse(tracker.isOutOfSync(sessionId = null, wantCols = 49, wantRows = 45))

        // PTY only confirmed 49x23 (keyboard open) -> 49x45 remains out-of-sync even after local rows=45
        tracker.markSynced(sessionId = 1, cols = 49, rows = 23)
        assertFalse(tracker.isOutOfSync(sessionId = 1, wantCols = 49, wantRows = 23))
        assertTrue(tracker.isOutOfSync(sessionId = 1, wantCols = 49, wantRows = 45))

        // PTY ACKs 49x45 -> synced
        tracker.markSynced(sessionId = 1, cols = 49, rows = 45)
        assertFalse(tracker.isOutOfSync(sessionId = 1, wantCols = 49, wantRows = 45))

        // Session switch or explicit invalidate requires fresh sync
        assertTrue(tracker.isOutOfSync(sessionId = 2, wantCols = 49, wantRows = 45))
        tracker.invalidate()
        assertTrue(tracker.isOutOfSync(sessionId = 1, wantCols = 49, wantRows = 45))
    }

    @Test
    fun promptInputEditor_extractsCodeBuddyMultiLineBoxedTuiAndBuildsArrowDeleteBytes() {
        fun buildBoxSnap(
            cols: Int,
            rows: Int,
            cursorX: Int,
            cursorY: Int,
            cursorVisible: Boolean,
            lines: List<String>,
            inverseCell: Pair<Int, Int>? = null,
            faintAfterColOnRow: Triple<Int, Int, Int>? = null,
        ): TerminalSnapshot {
            val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
            buf.putInt(0, cols)
            buf.putInt(4, rows)
            buf.putInt(20, cursorX)
            buf.putInt(24, cursorY)
            buf.putInt(28, if (cursorVisible) 1 else 0)
            buf.putInt(36, rows)
            buf.putInt(44, rows)
            lines.forEachIndexed { r, text ->
                if (r >= rows) return@forEachIndexed
                val rowOff = TerminalSnapshot.HEADER_BYTES + r * (4 + cols * TerminalSnapshot.CELL_BYTES)
                buf.putInt(rowOff, r shl 1)
                var c = 0
                for (cp in text.codePoints().toArray()) {
                    if (c >= cols) break
                    val isWide = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                    var flags = if (isWide) (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT) else 0
                    if (inverseCell != null && inverseCell.first == r && inverseCell.second == c) {
                        flags = flags or GhosttyNative.SNAP_FLAG_INVERSE
                    }
                    if (faintAfterColOnRow != null && faintAfterColOnRow.first == r && c in faintAfterColOnRow.second..faintAfterColOnRow.third) {
                        flags = flags or GhosttyNative.SNAP_FLAG_FAINT
                    }
                    val cellOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                    buf.putInt(cellOff, cp)
                    buf.putInt(cellOff + 12, flags)
                    c++
                    if (isWide && c < cols) {
                        val tailOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                        buf.putInt(tailOff + 12, GhosttyNative.CELL_WIDE_SPACER_TAIL shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT)
                        c++
                    }
                }
            }
            if (inverseCell != null) {
                val (ir, ic) = inverseCell
                val rowOff = TerminalSnapshot.HEADER_BYTES + ir * (4 + cols * TerminalSnapshot.CELL_BYTES)
                val cellOff = rowOff + 4 + ic * TerminalSnapshot.CELL_BYTES
                buf.putInt(cellOff + 12, buf.getInt(cellOff + 12) or GhosttyNative.SNAP_FLAG_INVERSE)
            }
            return TerminalSnapshot(buf)
        }

        val rule = "\u2500".repeat(30)
        // 1. Hardware cursor parked at bottom help bar while cursorVisible=false and SGR 7 caret sits on continuation row 3 col 6 (after "  你好")
        val snapFallback = buildBoxSnap(
            cols = 30,
            rows = 6,
            cursorX = 0,
            cursorY = 5,
            cursorVisible = false,
            lines = listOf(
                "assistant output",
                rule,
                "> first line",
                "  你好世界",
                rule,
                "? for shortcuts",
            ),
            inverseCell = 3 to 6, // '世' starts at col 6 ("  "(2) + "你"(2) + "好"(2))
        )
        val line1 = TerminalPromptInputEditor.extract(snapFallback)
        assertNotNull(line1)
        assertTrue(line1!!.isBoxedTui)
        assertEquals("first line你好世界", line1.text)
        assertEquals(12, line1.cursorOffset) // "first line"(10) + "你好"(2)
        assertEquals(2, line1.startRow)
        assertEquals(2, line1.promptEndCol)

        // Selection spanning row 2 & row 3 ("line你好" -> indices 6..12)
        val range = line1.viewportRangeToCharRange(2, 8, 3, 5)
        assertEquals(6 to 12, range)

        fun repeatEsc(seq: ByteArray, count: Int): ByteArray {
            val out = ByteArray(seq.size * count)
            for (i in 0 until count) System.arraycopy(seq, 0, out, i * seq.size, seq.size)
            return out
        }
        val arrowRight = byteArrayOf(0x1B, '['.code.toByte(), 'C'.code.toByte())
        val arrowLeft = byteArrayOf(0x1B, '['.code.toByte(), 'D'.code.toByte())
        val forwardDel = byteArrayOf(0x1B, '['.code.toByte(), '3'.code.toByte(), '~'.code.toByte())

        // Full delete on boxed TUI with cursor at 12 must NOT use Ctrl+E/Ctrl+U/raw 0x7F;
        // must move to start (12x ESC[D) + emit 14x ESC[3~
        val fullDel = TerminalPromptInputEditor.buildDeleteSelectionBytes(line1, 0, line1.text.length)
        assertFalse(fullDel.contains(0x05.toByte()))
        assertFalse(fullDel.contains(0x15.toByte()))
        assertFalse(fullDel.contains(0x7F.toByte()))
        assertArrayEquals(
            repeatEsc(arrowLeft, 12) + repeatEsc(forwardDel, line1.text.codePointCount(0, line1.text.length)),
            fullDel,
        )

        // Mid-string delete ("line你好" -> 6..12) from cursor 12 -> 6x ESC[D + 6x ESC[3~
        assertArrayEquals(
            repeatEsc(arrowLeft, 6) + repeatEsc(forwardDel, 6),
            TerminalPromptInputEditor.buildDeleteSelectionBytes(line1, 6, 12),
        )

        // Forward delete ("世界" -> 12..14) from cursor 12 -> 0 arrows + 2x ESC[3~
        assertArrayEquals(
            repeatEsc(forwardDel, 2),
            TerminalPromptInputEditor.buildDeleteSelectionBytes(line1, 12, 14),
        )

        // Tail delete (13..14) from cursor 12 -> 1x ESC[C + 1x ESC[3~
        assertArrayEquals(
            repeatEsc(arrowRight, 1) + repeatEsc(forwardDel, 1),
            TerminalPromptInputEditor.buildDeleteSelectionBytes(line1, 13, 14),
        )

        // Move cursor to start on boxed TUI must NOT use Ctrl+A (0x01); must use 12x ESC[D
        val moveStart = TerminalPromptInputEditor.buildMoveCursorBytes(line1, 0)
        assertFalse(moveStart.contains(0x01.toByte()))
        assertEquals(12 * 3, moveStart.size)

        // 2. Empty faint placeholder inside boxed TUI extracts "" instead of placeholder text
        val placeholderSnap = buildBoxSnap(
            cols = 30,
            rows = 4,
            cursorX = 2,
            cursorY = 1,
            cursorVisible = false,
            lines = listOf(rule, "> send a prompt", rule, "? for shortcuts"),
            inverseCell = 1 to 2,
            faintAfterColOnRow = Triple(1, 3, 14),
        )
        val placeholderLine = TerminalPromptInputEditor.extract(placeholderSnap)
        assertNotNull(placeholderLine)
        assertTrue(placeholderLine!!.isBoxedTui)
        assertEquals("", placeholderLine.text)
        assertEquals(0, placeholderLine.cursorOffset)
    }

    @Test
    fun promptInputEditor_stripsCodeBuddyRightAlignedBadgesAndMutedPlaceholder() {
        fun buildStyledBoxSnap(
            cols: Int,
            rows: Int,
            cursorX: Int,
            cursorY: Int,
            cursorVisible: Boolean,
            lines: List<String>,
            defaultFgArgb: Int = 0xFFE2E6ED.toInt(),
            cellStyler: (row: Int, col: Int, cp: Int) -> Pair<Int, Int>,
        ): TerminalSnapshot {
            val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
            buf.putInt(0, cols)
            buf.putInt(4, rows)
            buf.putInt(16, defaultFgArgb)
            buf.putInt(20, cursorX)
            buf.putInt(24, cursorY)
            buf.putInt(28, if (cursorVisible) 1 else 0)
            buf.putInt(36, rows)
            buf.putInt(44, rows)
            lines.forEachIndexed { r, text ->
                if (r >= rows) return@forEachIndexed
                val rowOff = TerminalSnapshot.HEADER_BYTES + r * (4 + cols * TerminalSnapshot.CELL_BYTES)
                buf.putInt(rowOff, r shl 1)
                var c = 0
                for (cp in text.codePoints().toArray()) {
                    if (c >= cols) break
                    val isWide = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                    val (fg, extraFlags) = cellStyler(r, c, cp)
                    val wideFlag = if (isWide) (GhosttyNative.CELL_WIDE_WIDE shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT) else 0
                    val cellOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                    buf.putInt(cellOff, cp)
                    buf.putInt(cellOff + 4, fg)
                    buf.putInt(cellOff + 12, wideFlag or extraFlags)
                    c++
                    if (isWide && c < cols) {
                        val tailOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
                        buf.putInt(tailOff + 12, GhosttyNative.CELL_WIDE_SPACER_TAIL shl GhosttyNative.SNAP_FLAG_WIDE_SHIFT)
                        c++
                    }
                }
            }
            return TerminalSnapshot(buf)
        }

        val cols = 60
        val rule = "\u2500".repeat(cols)

        // 1. Live screenshot case: dimmed xterm-256 gray (243 = #767676) placeholder + faint `↵ send`, no inverse caret
        val suggestionText = "设计 is_destructive_command 逐 argv 校验"
        val sendBadge = "\u21B5 send"
        fun displayCols(s: String): Int {
            var w = 0
            for (cp in s.codePoints().toArray()) {
                w += if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) 2 else 1
            }
            return w
        }
        val sugGap = cols - 1 - displayCols(sendBadge) - displayCols("> $suggestionText")
        val topSug = "> " + suggestionText + " ".repeat(sugGap) + sendBadge + " "
        val badgeStartCol = displayCols("> $suggestionText") + sugGap
        val sugSnap = buildStyledBoxSnap(
            cols = cols,
            rows = 4,
            cursorX = 2,
            cursorY = 1,
            cursorVisible = false,
            lines = listOf(rule, topSug, rule, "? for shortcuts"),
        ) { r, c, _ ->
            when {
                r == 1 && c >= badgeStartCol && c < badgeStartCol + sendBadge.length ->
                    0xFFE2E6ED.toInt() to GhosttyNative.SNAP_FLAG_FAINT
                r == 1 && c >= 2 -> 0xFF767676.toInt() to 0
                else -> 0xFFE2E6ED.toInt() to 0
            }
        }
        val sugLine = TerminalPromptInputEditor.extract(sugSnap)!!
        assertTrue(sugLine.isBoxedTui)
        assertEquals("", sugLine.text)
        assertEquals(0, sugLine.cursorOffset)

        // 2. Typed single-line input with inverse caret at col 10 + bold `@coder` right badge
        val topTyped = "> 你好世界" + " ".repeat(43) + "@coder "
        val exactAtCol = displayCols("> 你好世界") + 43
        val typedSnap = buildStyledBoxSnap(
            cols = cols,
            rows = 4,
            cursorX = 10,
            cursorY = 1,
            cursorVisible = false,
            lines = listOf(rule, topTyped, rule, "? for shortcuts"),
        ) { r, c, _ ->
            when {
                r == 1 && c == 10 -> 0xFFE2E6ED.toInt() to GhosttyNative.SNAP_FLAG_INVERSE
                r == 1 && c >= exactAtCol && c < exactAtCol + 6 -> 0xFF66B2FF.toInt() to GhosttyNative.SNAP_FLAG_BOLD
                else -> 0xFFE2E6ED.toInt() to 0
            }
        }
        val typedLine = TerminalPromptInputEditor.extract(typedSnap)!!
        assertEquals("你好世界", typedLine.text)
        assertEquals(4, typedLine.cursorOffset)

        // 3. Multi-line wrapped box with bold `@coder` on boxTop and continuation line `  继续编辑`
        val topWrap = "> first" + " ".repeat(46) + "@coder "
        val wrapAtCol = 7 + 46
        val wrapSnap = buildStyledBoxSnap(
            cols = cols,
            rows = 5,
            cursorX = 0,
            cursorY = 4,
            cursorVisible = false,
            lines = listOf(rule, topWrap, "  继续编辑", rule, "? for shortcuts"),
        ) { r, c, _ ->
            when {
                r == 1 && c >= wrapAtCol && c < wrapAtCol + 6 -> 0xFF66B2FF.toInt() to GhosttyNative.SNAP_FLAG_BOLD
                r == 2 && c == 6 -> 0xFFE2E6ED.toInt() to GhosttyNative.SNAP_FLAG_INVERSE // '编' after "  "(2)+"继续"(4)
                else -> 0xFFE2E6ED.toInt() to 0
            }
        }
        val wrapLine = TerminalPromptInputEditor.extract(wrapSnap)!!
        assertEquals("first继续编辑", wrapLine.text)
        assertEquals(7, wrapLine.cursorOffset) // "first"(5) + "继续"(2)

        // 4. Typed literal `> ping @alice` (single space, not bold) must NOT strip `@alice`
        val litSnap = buildStyledBoxSnap(
            cols = cols,
            rows = 4,
            cursorX = 13,
            cursorY = 1,
            cursorVisible = false,
            lines = listOf(rule, "> ping @alice ", rule, "? for shortcuts"),
        ) { r, c, _ ->
            if (r == 1 && c == 13) 0xFFE2E6ED.toInt() to GhosttyNative.SNAP_FLAG_INVERSE
            else 0xFFE2E6ED.toInt() to 0
        }
        val litLine = TerminalPromptInputEditor.extract(litSnap)!!
        assertEquals("ping @alice", litLine.text)
        assertEquals(11, litLine.cursorOffset)
    }

    @Test
    fun stepSelectionFocusByKeyCode_stepsByCodePointAndHandlesBoundaries() {
        val sample = "hi好😀z" // codepoints at offsets: 0('h'),1('i'),2('好'),3..4('😀'),5('z'),len=6
        assertEquals(5, stepSelectionFocusByKeyCode(sample, 6, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(3, stepSelectionFocusByKeyCode(sample, 5, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(2, stepSelectionFocusByKeyCode(sample, 3, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(0, stepSelectionFocusByKeyCode(sample, 0, KeyEvent.KEYCODE_DPAD_LEFT))

        assertEquals(5, stepSelectionFocusByKeyCode(sample, 3, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(6, stepSelectionFocusByKeyCode(sample, 6, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(0, stepSelectionFocusByKeyCode(sample, 5, KeyEvent.KEYCODE_MOVE_HOME))
        assertEquals(6, stepSelectionFocusByKeyCode(sample, 2, KeyEvent.KEYCODE_MOVE_END))
        assertNull(stepSelectionFocusByKeyCode(sample, 2, KeyEvent.KEYCODE_SPACE))
    }

    @Test
    fun directionalImeSelection_preservesBackwardsAnchorAndFocus() {
        val sel = DirectionalImeSelection()
        assertFalse(sel.isActive)

        // First leftward step: setSelection(10, 9)
        assertEquals(9 to 10, sel.set(10, 9, textLen = 12))
        assertTrue(sel.isActive)
        assertEquals(10, sel.anchor)
        assertEquals(9, sel.focus)
        assertEquals(9 to 10, sel.orderedRange(12))

        // Continuing leftward: setSelection(10, 7) must retain anchor=10, focus=7
        assertEquals(7 to 10, sel.set(10, 7, textLen = 12))
        assertEquals(10, sel.anchor)
        assertEquals(7, sel.focus)
        assertEquals(7 to 10, sel.orderedRange(12))

        // Collapsing selection clears directional state
        assertNull(sel.set(7, 7, textLen = 12))
        assertFalse(sel.isActive)
        assertEquals(-1, sel.anchor)
    }

    @Test
    fun adaptiveDefaultFontSize_targets80ColumnsAndMigratesLegacyDefaultsCleanly() {
        // 1280px @ 3.25 density (520dpi) -> 7.5sp (gives ~84 cols at 2dp horizontal padding, clearing 80-col TUI gates)
        assertEquals(
            7.5f,
            GhosttyTerminalView.computeAdaptiveDefaultFontSizeSp(widthPx = 1280, density = 3.25f, scaledDensity = 3.25f),
            0.001f,
        )
        // 1080px @ 2.75 density -> 7.5sp
        assertEquals(
            7.5f,
            GhosttyTerminalView.computeAdaptiveDefaultFontSizeSp(widthPx = 1080, density = 2.75f, scaledDensity = 2.75f),
            0.001f,
        )
        // Narrow display clamps to >= 7.0sp floor for adaptive default; large tablet caps at <= 11.5sp
        assertEquals(
            7.0f,
            GhosttyTerminalView.computeAdaptiveDefaultFontSizeSp(widthPx = 720, density = 2.5f, scaledDensity = 2.5f),
            0.001f,
        )
        assertEquals(
            11.5f,
            GhosttyTerminalView.computeAdaptiveDefaultFontSizeSp(widthPx = 2560, density = 2.0f, scaledDensity = 2.0f),
            0.001f,
        )

        // Fresh install, old 13.0sp default, old 10.0sp floor, and v2 8.0sp (79-col) migrate once to 7.5sp (~84 cols)
        assertEquals(7.5f to true, TerminalAppState.resolveInitialFontSizeSp(null, false, 7.5f))
        assertEquals(7.5f to true, TerminalAppState.resolveInitialFontSizeSp(13.0f, false, 7.5f))
        assertEquals(7.5f to true, TerminalAppState.resolveInitialFontSizeSp(10.0f, false, 7.5f))
        assertEquals(7.5f to true, TerminalAppState.resolveInitialFontSizeSp(8.0f, false, 7.5f))

        // Deliberate custom user font size (e.g. 15.5sp) is preserved even on first migration
        assertEquals(15.5f to false, TerminalAppState.resolveInitialFontSizeSp(15.5f, false, 7.5f))

        // After migration flag is set, explicit 6.0sp, 8.0sp, 10.0sp, or 13.0sp user choices are preserved within 6..20sp
        assertEquals(6.0f to false, TerminalAppState.resolveInitialFontSizeSp(6.0f, true, 7.5f))
        assertEquals(8.0f to false, TerminalAppState.resolveInitialFontSizeSp(8.0f, true, 7.5f))
        assertEquals(10.0f to false, TerminalAppState.resolveInitialFontSizeSp(10.0f, true, 7.5f))
        assertEquals(13.0f to false, TerminalAppState.resolveInitialFontSizeSp(13.0f, true, 7.5f))
    }

    @Test
    fun promptInputEditor_handlesSpecialSymbolsInPathPromptWithoutSwallowingCommand() {
        fun buildSingleLineSnap(cols: Int, lineStr: String, cursorX: Int): TerminalSnapshot {
            val rows = 4
            val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
            buf.putInt(0, cols)
            buf.putInt(4, rows)
            buf.putInt(20, cursorX)
            buf.putInt(24, 1)
            buf.putInt(36, rows)
            buf.putInt(44, rows)
            val rowOff = TerminalSnapshot.HEADER_BYTES + 1 * (4 + cols * TerminalSnapshot.CELL_BYTES)
            buf.putInt(rowOff, 1 shl 1)
            lineStr.codePoints().toArray().forEachIndexed { c, cp ->
                if (c < cols) {
                    buf.putInt(rowOff + 4 + c * TerminalSnapshot.CELL_BYTES, cp)
                }
            }
            return TerminalSnapshot(buf)
        }

        val cases = listOf(
            "root@localhost:~/foo#bar# ls" to "ls",
            "root@localhost:/tmp/100%done# echo hi" to "echo hi",
            "user@host:~/dir\$name$ pwd" to "pwd",
            "user@host:/a#b/c# ls" to "ls",
            "root@localhost:/tmp/foo## ls" to "ls",
            "(default) root@localhost:/tmp/my dir/100%done# echo \$HOME" to "echo \$HOME",
            "root@localhost:~# echo 100% # comment" to "echo 100% # comment",
        )
        for ((full, expectedCmd) in cases) {
            val snap = buildSingleLineSnap(cols = 80, lineStr = full, cursorX = full.length)
            val extracted = TerminalPromptInputEditor.extract(snap)
            assertNotNull("Expected prompt match for: $full", extracted)
            assertEquals("Wrong command extracted for: $full", expectedCmd, extracted!!.text)
        }

        val plainLine = "alice@example.com: discount 50% off"
        assertNull(TerminalPromptInputEditor.extract(buildSingleLineSnap(80, plainLine, plainLine.length)))
    }

    @Test
    fun imeInputTranslator_clearsStickyModsOnMultiCharAndMultiLineCommits() {
        val committed = mutableListOf<String>()
        val enters = mutableListOf<Int>()
        val keyPoints = mutableListOf<Triple<Int, Int, String>>()

        val translator = ImeInputTranslator(
            sendBackspace = {},
            sendKeyCodePoint = { cp, mods, txt -> keyPoints.add(Triple(cp, mods, txt)) },
            commitPlainText = { txt -> committed.add(txt) },
            sendEnter = { mods -> enters.add(mods) },
        )

        translator.stickyCtrl = true
        translator.handleCommitText("abc\nxyz")
        assertEquals(listOf("abc", "xyz"), committed)
        assertEquals(listOf(0), enters)
        assertTrue(keyPoints.isEmpty())
        assertFalse(translator.stickyCtrl)

        committed.clear()
        enters.clear()
        translator.stickyCtrl = true
        translator.handleCommitText("你好\nworld")
        assertEquals(listOf("你好", "world"), committed)
        assertEquals(listOf(0), enters)
        assertFalse(translator.stickyCtrl)

        committed.clear()
        enters.clear()
        translator.stickyCtrl = true
        translator.handleCommitText("abc\n")
        assertEquals(listOf("abc"), committed)
        assertEquals(listOf(0), enters)
        assertFalse(translator.stickyCtrl)

        committed.clear()
        enters.clear()
        translator.stickyAlt = true
        translator.handleCommitText("\n")
        assertTrue(committed.isEmpty())
        assertEquals(listOf(GhosttyNative.MOD_ALT), enters)
        assertFalse(translator.stickyAlt)
    }

    @Test
    fun imeTextBeforeAndAfterCursor_returnsEmptyInsteadOfGhostSpace() {
        assertEquals("", computeTextBeforeCursor(line = null, selectionStartOverride = null, n = 10))
        assertEquals("", computeTextAfterCursor(line = null, selectionEndOverride = null, n = 10))

        val buf = TerminalSnapshot.allocateDirect(cols = 40, rows = 3)
        buf.putInt(0, 40)
        buf.putInt(4, 3)
        buf.putInt(20, 21) // right after "root@localhost:~# abc" (18 + 3) -> offset 3
        buf.putInt(24, 1)
        buf.putInt(36, 3)
        buf.putInt(44, 3)
        val rowOff = TerminalSnapshot.HEADER_BYTES + 1 * (4 + 40 * TerminalSnapshot.CELL_BYTES)
        buf.putInt(rowOff, 1 shl 1)
        "root@localhost:~# abcdef".codePoints().toArray().forEachIndexed { c, cp ->
            buf.putInt(rowOff + 4 + c * TerminalSnapshot.CELL_BYTES, cp)
        }
        val line = TerminalPromptInputEditor.extract(TerminalSnapshot(buf))!!

        assertEquals("abc", computeTextBeforeCursor(line, selectionStartOverride = null, n = 10))
        assertEquals("bc", computeTextBeforeCursor(line, selectionStartOverride = null, n = 2))
        assertEquals("def", computeTextAfterCursor(line, selectionEndOverride = null, n = 10))
        assertEquals("de", computeTextAfterCursor(line, selectionEndOverride = null, n = 2))

        assertEquals("", computeTextBeforeCursor(line, selectionStartOverride = 0, n = 10))
        assertEquals("ab", computeTextBeforeCursor(line, selectionStartOverride = 2, n = 10))
        assertEquals("ef", computeTextAfterCursor(line, selectionEndOverride = 4, n = 10))
        assertEquals("", computeTextBeforeCursor(line, selectionStartOverride = null, n = 0))
        assertEquals("", computeTextAfterCursor(line, selectionEndOverride = null, n = 0))
    }

    @Test
    fun writeBytesChunkedWithRetry_splitsLargePayloadsRetriesAndFailsOnExhaustion() {
        val payload = ByteArray(102_400) { idx -> (idx % 251).toByte() }
        val sentChunks = mutableListOf<ByteArray>()
        var attempts = 0
        val ok = writeBytesChunkedWithRetry(
            bytes = payload,
            chunkSize = 16_384,
            maxRetriesPerChunk = 3,
            retryDelayMs = 0L,
        ) { chunk ->
            attempts++
            // Simulate transient write backpressure twice on chunk 2.
            if (sentChunks.size == 1 && attempts <= 3) {
                false
            } else {
                sentChunks += chunk
                true
            }
        }
        assertTrue(ok)
        assertEquals(7, sentChunks.size)
        assertEquals(16_384, sentChunks[0].size)
        assertEquals(4_096, sentChunks.last().size)
        val reassembled = ByteArray(payload.size)
        var off = 0
        for (c in sentChunks) {
            System.arraycopy(c, 0, reassembled, off, c.size)
            off += c.size
        }
        assertArrayEquals(payload, reassembled)

        // Persistent write failure exhausts retries and returns false without losing notification.
        var failCalls = 0
        val failOk = writeBytesChunkedWithRetry(
            bytes = payload,
            chunkSize = 16_384,
            maxRetriesPerChunk = 2,
            retryDelayMs = 0L,
        ) {
            failCalls++
            false
        }
        assertFalse(failOk)
        assertEquals(3, failCalls)
    }

    @Test
    fun liveExpandRowsDuringIme_tracksVerticalGrowthWithoutCorruptingAltOrScroll() {
        assertEquals(
            36,
            GhosttyTerminalView.computeLiveExpandRowsDuringIme(
                currentCols = 60,
                currentRows = 24,
                viewWidth = 1200,
                viewHeight = 1800,
                cellWidth = 20f,
                cellHeight = 50f,
                isAltScreen = false,
                isScrolledOffBottom = false,
                hasSelection = false,
            ),
        )
        assertEquals(
            null,
            GhosttyTerminalView.computeLiveExpandRowsDuringIme(
                currentCols = 60,
                currentRows = 24,
                viewWidth = 1200,
                viewHeight = 900,
                cellWidth = 20f,
                cellHeight = 50f,
                isAltScreen = false,
                isScrolledOffBottom = false,
                hasSelection = false,
            ),
        )
        assertEquals(
            null,
            GhosttyTerminalView.computeLiveExpandRowsDuringIme(
                currentCols = 60,
                currentRows = 24,
                viewWidth = 1000,
                viewHeight = 1800,
                cellWidth = 20f,
                cellHeight = 50f,
                isAltScreen = false,
                isScrolledOffBottom = false,
                hasSelection = false,
            ),
        )
        assertEquals(
            null,
            GhosttyTerminalView.computeLiveExpandRowsDuringIme(
                currentCols = 60,
                currentRows = 24,
                viewWidth = 1200,
                viewHeight = 1800,
                cellWidth = 20f,
                cellHeight = 50f,
                isAltScreen = true,
                isScrolledOffBottom = false,
                hasSelection = false,
            ),
        )
        assertEquals(
            null,
            GhosttyTerminalView.computeLiveExpandRowsDuringIme(
                currentCols = 60,
                currentRows = 24,
                viewWidth = 1200,
                viewHeight = 1800,
                cellWidth = 20f,
                cellHeight = 50f,
                isAltScreen = false,
                isScrolledOffBottom = true,
                hasSelection = false,
            ),
        )
        assertEquals(
            null,
            GhosttyTerminalView.computeLiveExpandRowsDuringIme(
                currentCols = 60,
                currentRows = 24,
                viewWidth = 1200,
                viewHeight = 1800,
                cellWidth = 20f,
                cellHeight = 50f,
                isAltScreen = false,
                isScrolledOffBottom = false,
                hasSelection = true,
            ),
        )
    }

    @Test
    fun directionalImeSelection_clampedDirectionalRangeClampsBoundsAndPreservesBackwardOrder() {
        val sel = DirectionalImeSelection()
        assertEquals(4 to 10, sel.set(10, 4, 12))
        assertEquals(10 to 4, sel.clampedDirectionalRange(12))
        assertEquals(6 to 4, sel.clampedDirectionalRange(6))
        assertNull(sel.clampedDirectionalRange(3))
        assertNull(sel.clampedDirectionalRange(0))
    }

    @Test
    fun promptInputEditor_partialTailDeleteAndCursorMoveUseCsiInsteadOfCtrlAEWhileKeepingFullLineDelete() {
        val cols = 40
        val rows = 3
        val buf = TerminalSnapshot.allocateDirect(cols = cols, rows = rows)
        buf.putInt(0, cols)
        buf.putInt(4, rows)
        buf.putInt(20, 21) // cursor inside "abcd" at 'd' (prompt "root@localhost:~# " = 18, "abc" = 3)
        buf.putInt(24, 0)
        buf.putInt(36, rows)
        buf.putInt(44, rows)
        val text = "root@localhost:~# abcd"
        val rowOff = TerminalSnapshot.HEADER_BYTES
        for (c in text.indices) {
            val cellOff = rowOff + 4 + c * TerminalSnapshot.CELL_BYTES
            buf.putInt(cellOff, text[c].code)
        }
        val line = TerminalPromptInputEditor.extract(TerminalSnapshot(buf))!!
        assertEquals("abcd", line.text)
        assertEquals(3, line.cursorOffset)

        // Partial tail delete (2..4 while cursor at 3): move right 1x ESC[C + 2x 0x7F (NO Ctrl+E 0x05)
        val partialTail = TerminalPromptInputEditor.buildDeleteSelectionBytes(line, 2, 4)
        assertArrayEquals(
            byteArrayOf(0x1B, '['.code.toByte(), 'C'.code.toByte(), 0x7F, 0x7F),
            partialTail,
        )
        assertFalse(partialTail.contains(0x05.toByte()))

        // Move to start (0) and end (4) must use CSI D/C (NO 0x01 or 0x05)
        val moveHome = TerminalPromptInputEditor.buildMoveCursorBytes(line, 0)
        assertEquals(3 * 3, moveHome.size)
        assertFalse(moveHome.contains(0x01.toByte()))
        val moveEnd = TerminalPromptInputEditor.buildMoveCursorBytes(line, 4)
        assertArrayEquals(byteArrayOf(0x1B, '['.code.toByte(), 'C'.code.toByte()), moveEnd)
        assertFalse(moveEnd.contains(0x05.toByte()))

        // Full-line delete preserves Ctrl+E + Ctrl+U (0x05, 0x15)
        assertArrayEquals(
            byteArrayOf(0x05, 0x15),
            TerminalPromptInputEditor.buildDeleteSelectionBytes(line, 0, line.text.length),
        )
    }
}
