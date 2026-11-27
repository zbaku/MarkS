package com.marks.terminal.ui.terminal

import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.max
import kotlin.math.min

data class InputCellSpan(
    val row: Int,
    val startCol: Int,
    val endCol: Int,
)

data class PromptInputLine(
    val startRow: Int,
    val promptEndCol: Int,
    val endRow: Int,
    val endCol: Int,
    val text: String,
    val cursorOffset: Int,
    val charSpans: List<InputCellSpan>,
    val isBoxedTui: Boolean = false,
) {
    fun charRangeToViewportCoords(selStart: Int, selEnd: Int): IntArray? {
        if (text.isEmpty() || charSpans.isEmpty()) return null
        val s = selStart.coerceIn(0, text.length - 1)
        val e = (selEnd - 1).coerceIn(s, text.length - 1)
        val first = charSpans[s]
        val last = charSpans[e]
        return intArrayOf(first.startCol, first.row, last.endCol, last.row)
    }

    fun viewportRangeToCharRange(startRow: Int, startCol: Int, endRow: Int, endCol: Int): Pair<Int, Int>? {
        if (text.isEmpty() || charSpans.isEmpty()) return null
        var firstIdx = -1
        var lastIdx = -1
        for (i in charSpans.indices) {
            val sp = charSpans[i]
            val afterStart = sp.row > startRow || (sp.row == startRow && sp.endCol >= startCol)
            val beforeEnd = sp.row < endRow || (sp.row == endRow && sp.startCol <= endCol)
            if (afterStart && beforeEnd) {
                if (firstIdx < 0) firstIdx = i
                lastIdx = i
            }
        }
        return if (firstIdx >= 0 && lastIdx >= firstIdx) firstIdx to (lastIdx + 1) else null
    }

    fun viewportCellToCursorOffset(row: Int, col: Int): Int? {
        if (row < startRow || row > endRow) return null
        if (row == startRow && col < promptEndCol) return null
        if (text.isEmpty() || charSpans.isEmpty()) return 0
        for (i in charSpans.indices) {
            val sp = charSpans[i]
            if (sp.row > row || (sp.row == row && sp.endCol >= col)) {
                return i
            }
        }
        return text.length
    }
}

/**
 * Extracts the editable shell command input after a prompt (e.g. `root@localhost:~# `)
 * across soft-wrapped rows, maps IME/touch selection coordinates, and builds clean
 * readline deletion byte sequences.
 */
object TerminalPromptInputEditor {
    private val promptRegex = Regex("""^(?:(?:\([^)\n]+\)\s+)?[^\s@]+@[^\s:]+:(?:[^\s\n][^\n]*?)?[#$%]|>>>|[#$%❯>!])\s""")
    private val tuiPromptRegex = Regex("""^[❯>!]\s""")
    private const val MAX_BOX_ROWS = 12
    private const val CODEBUDDY_PLACEHOLDER_FG_ARGB = 0xFF767676.toInt()
    private val SEND_HINT_CODEPOINTS = intArrayOf(0x21B5, 0x20, 's'.code, 'e'.code, 'n'.code, 'd'.code)

    private data class BoxTopRightTrim(
        val exclusiveRightCol: Int,
        val strippedSendHint: Boolean,
    )

    private data class BoxRowData(
        val row: Int,
        val text: String,
        val spans: List<InputCellSpan>,
        val lastNonSpaceLen: Int,
        val cursorIdx: Int,
    )

    fun extract(snap: TerminalSnapshot?): PromptInputLine? {
        if (snap == null || snap.isAltScreen || snap.isScrolledOffBottom) return null
        extractBoxedTuiInput(snap)?.let { return it }

        val cy = snap.cursorY
        val cx = snap.cursorX
        if (cy !in 0 until snap.rows || cx !in 0 until snap.cols) return null

        var startRow = cy
        while (startRow > 0 && (snap.isRowWrapContinuation(startRow) || snap.isRowWrapped(startRow - 1))) {
            startRow--
        }
        var endRow = cy
        while (endRow + 1 < snap.rows && (snap.isRowWrapped(endRow) || snap.isRowWrapContinuation(endRow + 1))) {
            endRow++
        }

        val fullText = StringBuilder()
        val spans = ArrayList<InputCellSpan>()
        var cursorTextIdx = -1
        var lastNonSpaceIdx = -1

        for (r in startRow..endRow) {
            var c = 0
            while (c < snap.cols) {
                if (r == cy && c == cx && cursorTextIdx < 0) {
                    cursorTextIdx = fullText.length
                }
                val flags = snap.cellFlags(r, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) {
                    c++
                    continue
                }
                val cpOrPool = snap.cellCodepointOrPool(r, c)
                val cellEndCol = if (wide == GhosttyNative.CELL_WIDE_WIDE) min(snap.cols - 1, c + 1) else c
                val cellText = decodeCellText(snap, cpOrPool)
                val span = InputCellSpan(r, c, cellEndCol)
                val isSpace = cellText == " "
                for (ch in cellText) {
                    fullText.append(ch)
                    spans.add(span)
                }
                if (!isSpace) lastNonSpaceIdx = fullText.length
                c++
            }
            if (r == cy && cursorTextIdx < 0) cursorTextIdx = fullText.length
        }

        val lineStr = fullText.toString()
        val promptMatch = promptRegex.find(lineStr) ?: return null
        val promptLen = promptMatch.range.last + 1
        if (cursorTextIdx < promptLen) return null

        val effectiveEnd = max(lastNonSpaceIdx, cursorTextIdx).coerceIn(promptLen, lineStr.length)
        val inputText = lineStr.substring(promptLen, effectiveEnd)
        val inputSpans = if (effectiveEnd > promptLen) spans.subList(promptLen, effectiveEnd).toList() else emptyList()
        val promptEndCol = if (promptLen < spans.size && spans[promptLen].row == startRow) {
            spans[promptLen].startCol
        } else {
            val prev = spans[promptLen - 1]
            min(snap.cols - 1, prev.endCol + 1)
        }
        val lastSpan = inputSpans.lastOrNull() ?: InputCellSpan(startRow, promptEndCol, promptEndCol)
        return PromptInputLine(
            startRow = startRow,
            promptEndCol = promptEndCol,
            endRow = lastSpan.row,
            endCol = lastSpan.endCol,
            text = inputText,
            cursorOffset = (cursorTextIdx - promptLen).coerceIn(0, inputText.length),
            charSpans = inputSpans,
        )
    }

    private fun extractBoxedTuiInput(snap: TerminalSnapshot): PromptInputLine? {
        if (snap.rows < 3 || snap.cols < 8) return null
        val boxBounds = findRuleBoundedBox(snap) ?: return null
        val boxTop = boxBounds.first
        val boxBottom = boxBounds.second
        val promptPrefixCols = hasTuiPromptPrefix(snap, boxTop) ?: return null

        val hwValid = snap.cursorY in boxTop..boxBottom &&
            snap.cursorX in 0 until snap.cols &&
            (snap.cursorY > boxTop || snap.cursorX >= promptPrefixCols)
        val inverseCaret = findInverseCaretInBox(snap, boxTop, boxBottom, promptPrefixCols)
        val caret = when {
            !snap.cursorVisible -> inverseCaret
                ?: if (hwValid) snap.cursorY to snap.cursorX else null
            hwValid -> snap.cursorY to snap.cursorX
            else -> inverseCaret
        } ?: return null

        val (effRow, effCol) = caret
        val topTrim = computeBoxTopRightTrim(snap, boxTop, promptPrefixCols, effRow, effCol)
        if (boxTop == boxBottom && effRow == boxTop && effCol == promptPrefixCols &&
            isPlaceholderBoxTopRow(
                snap = snap,
                row = boxTop,
                caretCol = effCol,
                exclusiveRightCol = topTrim.exclusiveRightCol,
                hasInverseCaret = inverseCaret != null,
                strippedSendHint = topTrim.strippedSendHint,
            )
        ) {
            return PromptInputLine(
                startRow = boxTop,
                promptEndCol = promptPrefixCols,
                endRow = boxTop,
                endCol = promptPrefixCols,
                text = "",
                cursorOffset = 0,
                charSpans = emptyList(),
                isBoxedTui = true,
            )
        }

        val rowsData = ArrayList<BoxRowData>(boxBottom - boxTop + 1)
        for (r in boxTop..boxBottom) {
            val rowMaxCol = if (r == boxTop) topTrim.exclusiveRightCol else snap.cols
            val startCol = if (r == boxTop) {
                promptPrefixCols
            } else {
                var skip = 0
                val maxSkip = if (r == effRow) min(promptPrefixCols, effCol) else promptPrefixCols
                while (skip < maxSkip && isBlankCell(snap, r, skip)) skip++
                skip
            }
            val rText = StringBuilder()
            val rSpans = ArrayList<InputCellSpan>()
            var lastNonSpaceLen = 0
            var cursorIdx = -1
            var c = startCol
            while (c < rowMaxCol) {
                if (r == effRow && c >= effCol && cursorIdx < 0) cursorIdx = rText.length
                val flags = snap.cellFlags(r, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) {
                    c++
                    continue
                }
                val cellEndCol = if (wide == GhosttyNative.CELL_WIDE_WIDE) min(snap.cols - 1, c + 1) else c
                val cellText = decodeCellText(snap, snap.cellCodepointOrPool(r, c))
                val span = InputCellSpan(r, c, cellEndCol)
                for (ch in cellText) {
                    rText.append(ch)
                    rSpans.add(span)
                }
                if (cellText != " ") lastNonSpaceLen = rText.length
                c++
            }
            if (r == effRow && cursorIdx < 0) cursorIdx = rText.length
            rowsData.add(BoxRowData(r, rText.toString(), rSpans, lastNonSpaceLen, cursorIdx))
        }

        val lastContentIdx = rowsData.indexOfLast { it.lastNonSpaceLen > 0 || it.row == effRow }.coerceAtLeast(0)
        val combinedText = StringBuilder()
        val combinedSpans = ArrayList<InputCellSpan>()
        var totalCursorOffset = 0
        for (idx in 0..lastContentIdx) {
            val rd = rowsData[idx]
            val trimLen = (if (rd.row == effRow) max(rd.lastNonSpaceLen, rd.cursorIdx) else rd.lastNonSpaceLen)
                .coerceIn(0, rd.text.length)
            if (rd.row == effRow) {
                totalCursorOffset = combinedText.length + rd.cursorIdx.coerceIn(0, trimLen)
            }
            if (trimLen > 0) {
                combinedText.append(rd.text, 0, trimLen)
                combinedSpans.addAll(rd.spans.subList(0, trimLen))
            }
        }
        val finalText = combinedText.toString()
        val lastSpan = combinedSpans.lastOrNull() ?: InputCellSpan(boxTop, promptPrefixCols, promptPrefixCols)
        return PromptInputLine(
            startRow = boxTop,
            promptEndCol = promptPrefixCols,
            endRow = lastSpan.row,
            endCol = lastSpan.endCol,
            text = finalText,
            cursorOffset = totalCursorOffset.coerceIn(0, finalText.length),
            charSpans = combinedSpans,
            isBoxedTui = true,
        )
    }

    private fun findRuleBoundedBox(snap: TerminalSnapshot): Pair<Int, Int>? {
        val cy = snap.cursorY
        if (cy in 1 until snap.rows - 1) {
            var topRule = -1
            for (r in (cy - 1) downTo max(0, cy - MAX_BOX_ROWS)) {
                if (isHorizontalRuleRow(snap, r)) { topRule = r; break }
            }
            var botRule = -1
            if (topRule >= 0) {
                for (r in (cy + 1)..min(snap.rows - 1, cy + MAX_BOX_ROWS)) {
                    if (isHorizontalRuleRow(snap, r)) { botRule = r; break }
                }
            }
            if (topRule >= 0 && botRule > topRule + 1 && botRule - topRule - 1 <= MAX_BOX_ROWS) {
                val top = topRule + 1
                val bot = botRule - 1
                if (hasTuiPromptPrefix(snap, top) != null) return top to bot
            }
        }
        for (botRule in (snap.rows - 1) downTo 2) {
            if (!isHorizontalRuleRow(snap, botRule)) continue
            for (topRule in (botRule - 2) downTo max(0, botRule - MAX_BOX_ROWS - 1)) {
                if (!isHorizontalRuleRow(snap, topRule)) continue
                val top = topRule + 1
                val bot = botRule - 1
                val prefixCols = hasTuiPromptPrefix(snap, top)
                if (prefixCols != null && findInverseCaretInBox(snap, top, bot, prefixCols) != null) {
                    return top to bot
                }
                break
            }
        }
        return null
    }

    private fun isHorizontalRuleRow(snap: TerminalSnapshot, row: Int): Boolean {
        if (row !in 0 until snap.rows) return false
        var ruleCount = 0
        for (c in 0 until snap.cols) {
            val flags = snap.cellFlags(row, c)
            val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
            val cp = snap.cellCodepointOrPool(row, c)
            if (cp in 0x2500..0x2501 || cp == 0x2550 || cp in 0x2504..0x2509 || cp in 0x254C..0x254D) {
                ruleCount++
            }
        }
        return ruleCount >= max(8, (snap.cols * 2) / 3)
    }

    private fun hasTuiPromptPrefix(snap: TerminalSnapshot, row: Int): Int? {
        if (row !in 0 until snap.rows || snap.cols < 2) return null
        val sb = StringBuilder()
        var col = 0
        var chars = 0
        while (col < snap.cols && chars < 2) {
            val flags = snap.cellFlags(row, col)
            val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) {
                col++
                continue
            }
            sb.append(decodeCellText(snap, snap.cellCodepointOrPool(row, col)))
            chars++
            col += if (wide == GhosttyNative.CELL_WIDE_WIDE) 2 else 1
        }
        return if (tuiPromptRegex.containsMatchIn(sb.toString())) col else null
    }

    private fun findInverseCaretInBox(
        snap: TerminalSnapshot,
        boxTop: Int,
        boxBottom: Int,
        promptPrefixCols: Int,
    ): Pair<Int, Int>? {
        for (r in boxTop..boxBottom) {
            val minCol = if (r == boxTop) promptPrefixCols else 0
            for (c in minCol until snap.cols) {
                val flags = snap.cellFlags(r, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
                if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) return r to c
            }
        }
        return null
    }

    private fun computeBoxTopRightTrim(
        snap: TerminalSnapshot,
        row: Int,
        promptPrefixCols: Int,
        effRow: Int,
        effCol: Int,
    ): BoxTopRightTrim {
        val caretAdvance = if (effRow == row && effCol in 0 until snap.cols) {
            val caretWide = (snap.cellFlags(effRow, effCol) ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            effCol + if (caretWide == GhosttyNative.CELL_WIDE_WIDE) 2 else 1
        } else {
            0
        }
        val safeMinCol = max(promptPrefixCols, caretAdvance).coerceAtMost(snap.cols)
        var end = snap.cols
        while (end > safeMinCol && isActualBlankCell(snap, row, end - 1)) {
            end--
        }
        if (end <= safeMinCol) return BoxTopRightTrim(snap.cols, strippedSendHint = false)

        var limit = snap.cols
        var strippedSendHint = false

        // Pass 1: strip optional right-aligned bold `@agent` badge (`tF && tO`).
        var tokStart = end
        while (tokStart > safeMinCol && !isActualBlankCell(snap, row, tokStart - 1)) {
            tokStart--
        }
        if (end - tokStart >= 2 &&
            tokStart > safeMinCol &&
            isActualBlankCell(snap, row, tokStart - 1) &&
            snap.cellCodepointOrPool(row, tokStart) == '@'.code
        ) {
            var allBoldNoInverse = true
            for (c in tokStart until end) {
                val flags = snap.cellFlags(row, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
                if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0 || (flags and GhosttyNative.SNAP_FLAG_BOLD) == 0) {
                    allBoldNoInverse = false
                    break
                }
            }
            if (allBoldNoInverse) {
                val precededByGapOrSendHint =
                    (tokStart >= safeMinCol + 2 && isActualBlankCell(snap, row, tokStart - 2)) ||
                        matchTrailingSendHint(snap, row, tokStart - 1, safeMinCol) != null
                if (precededByGapOrSendHint) {
                    limit = tokStart
                    end = tokStart - 1
                    while (end > safeMinCol && isActualBlankCell(snap, row, end - 1)) {
                        end--
                    }
                }
            }
        }

        // Pass 2: strip optional right-aligned faint `\u21B5 send` badge (`ra`).
        val sendHintStart = matchTrailingSendHint(snap, row, end, safeMinCol)
        if (sendHintStart != null) {
            limit = sendHintStart
            strippedSendHint = true
        }
        return BoxTopRightTrim(limit, strippedSendHint)
    }

    private fun matchTrailingSendHint(
        snap: TerminalSnapshot,
        row: Int,
        exclusiveEnd: Int,
        safeMinCol: Int,
    ): Int? {
        val len = SEND_HINT_CODEPOINTS.size
        val start = exclusiveEnd - len
        if (start < safeMinCol) return null
        var allFaint = true
        for (i in 0 until len) {
            val c = start + i
            val flags = snap.cellFlags(row, c)
            val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            if (wide != GhosttyNative.CELL_WIDE_NARROW) return null
            if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) return null
            val cp = snap.cellCodepointOrPool(row, c)
            if (i == 1) {
                if (cp != 0 && cp != 0x20) return null
            } else {
                if (cp != SEND_HINT_CODEPOINTS[i]) return null
                if ((flags and GhosttyNative.SNAP_FLAG_FAINT) == 0) allFaint = false
            }
        }
        val faintBadge = allFaint && start >= safeMinCol + 1 && isActualBlankCell(snap, row, start - 1)
        val paddedBadge = start >= safeMinCol + 2 &&
            isActualBlankCell(snap, row, start - 1) &&
            isActualBlankCell(snap, row, start - 2)
        return if (faintBadge || paddedBadge) start else null
    }

    private fun isPlaceholderBoxTopRow(
        snap: TerminalSnapshot,
        row: Int,
        caretCol: Int,
        exclusiveRightCol: Int,
        hasInverseCaret: Boolean,
        strippedSendHint: Boolean,
    ): Boolean {
        if (!hasInverseCaret && strippedSendHint) return true
        var hasNonBlank = false
        var allFaint = true
        var allMutedGray243 = !hasInverseCaret
        for (c in caretCol until exclusiveRightCol) {
            val flags = snap.cellFlags(row, c)
            val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
            val cp = snap.cellCodepointOrPool(row, c)
            if (cp == 0 || cp == 0x20) continue
            hasNonBlank = true
            val isFaintCell = (flags and GhosttyNative.SNAP_FLAG_FAINT) != 0 ||
                (c == caretCol && (flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0)
            if (!isFaintCell) allFaint = false
            val fg = snap.cellFgArgb(row, c)
            val isMutedCell = fg == CODEBUDDY_PLACEHOLDER_FG_ARGB && fg != snap.defaultFgArgb
            if (!isMutedCell) allMutedGray243 = false
            if (!allFaint && !allMutedGray243) return false
        }
        return hasNonBlank && (allFaint || allMutedGray243)
    }

    private fun isActualBlankCell(snap: TerminalSnapshot, row: Int, col: Int): Boolean {
        val flags = snap.cellFlags(row, col)
        val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) return false
        val cp = snap.cellCodepointOrPool(row, col)
        return cp == 0 || cp == 0x20
    }

    private fun isBlankCell(snap: TerminalSnapshot, row: Int, col: Int): Boolean {
        val flags = snap.cellFlags(row, col)
        val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) return true
        val cp = snap.cellCodepointOrPool(row, col)
        return cp == 0 || cp == 0x20
    }

    fun editableSelection(snap: TerminalSnapshot?, anchor: SelectionAnchorRect): Triple<PromptInputLine, Int, Int>? {
        if (!anchor.hasSelection) return null
        val line = extract(snap) ?: return null
        if (line.text.isEmpty()) return null
        val startsInInput = anchor.startRow > line.startRow ||
            (anchor.startRow == line.startRow && anchor.startCol >= line.promptEndCol)
        val endsInInput = anchor.endRow < line.endRow ||
            (anchor.endRow == line.endRow && anchor.endCol <= max(line.endCol, snap!!.cols - 1))
        if (!startsInInput || !endsInInput) return null
        val (s, e) = line.viewportRangeToCharRange(anchor.startRow, anchor.startCol, anchor.endRow, anchor.endCol) ?: return null
        return Triple(line, s, e)
    }

    fun buildDeleteSelectionBytes(line: PromptInputLine, selStart: Int, selEnd: Int): ByteArray {
        val s = selStart.coerceIn(0, line.text.length)
        val e = selEnd.coerceIn(s, line.text.length)
        if (e <= s) return ByteArray(0)
        val out = ArrayList<Byte>()
        val cur = line.cursorOffset.coerceIn(0, line.text.length)
        if (line.isBoxedTui) {
            // CodeBuddy groups raw 0x7F bursts into a single normal input and drops them;
            // move to selStart and emit CSI 3~ (forward delete) so every step splits cleanly.
            if (s > cur) {
                repeat(line.text.codePointCount(cur, s)) { out.add(0x1B); out.add('['.code.toByte()); out.add('C'.code.toByte()) }
            } else if (s < cur) {
                repeat(line.text.codePointCount(s, cur)) { out.add(0x1B); out.add('['.code.toByte()); out.add('D'.code.toByte()) }
            }
            repeat(line.text.codePointCount(s, e)) {
                out.add(0x1B); out.add('['.code.toByte()); out.add('3'.code.toByte()); out.add('~'.code.toByte())
            }
            return out.toByteArray()
        }
        // Full command-line delete in bash uses Ctrl+E + Ctrl+U; partial uses cursor movement + 0x7F.
        if (s == 0 && e >= line.text.length) {
            return byteArrayOf(0x05, 0x15)
        }
        if (e == line.text.length && e > cur) {
            out.add(0x05) // Ctrl+E
        } else if (e > cur) {
            val steps = line.text.codePointCount(cur, e)
            repeat(steps) { out.add(0x1B); out.add('['.code.toByte()); out.add('C'.code.toByte()) }
        } else if (e < cur) {
            val steps = line.text.codePointCount(e, cur)
            repeat(steps) { out.add(0x1B); out.add('['.code.toByte()); out.add('D'.code.toByte()) }
        }
        val delCount = line.text.codePointCount(s, e)
        repeat(delCount) { out.add(0x7F) }
        return out.toByteArray()
    }

    fun buildMoveCursorBytes(line: PromptInputLine, targetOffset: Int): ByteArray {
        val target = targetOffset.coerceIn(0, line.text.length)
        val cur = line.cursorOffset.coerceIn(0, line.text.length)
        if (target == cur) return ByteArray(0)
        if (!line.isBoxedTui && target == 0) return byteArrayOf(0x01) // Ctrl+A
        if (!line.isBoxedTui && target == line.text.length) return byteArrayOf(0x05) // Ctrl+E
        val out = ArrayList<Byte>()
        if (target > cur) {
            repeat(line.text.codePointCount(cur, target)) {
                out.add(0x1B); out.add('['.code.toByte()); out.add('C'.code.toByte())
            }
        } else {
            repeat(line.text.codePointCount(target, cur)) {
                out.add(0x1B); out.add('['.code.toByte()); out.add('D'.code.toByte())
            }
        }
        return out.toByteArray()
    }

    fun findVisibleNonBlankBounds(snap: TerminalSnapshot?): IntArray? {
        if (snap == null || snap.rows <= 0 || snap.cols <= 0) return null
        var found = false
        var startRow = 0; var startCol = 0; var endRow = 0; var endCol = 0
        for (r in 0 until snap.rows) {
            for (c in 0 until snap.cols) {
                val flags = snap.cellFlags(r, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
                val cp = snap.cellCodepointOrPool(r, c)
                if (cp == 0 || cp == 0x20) continue
                val spanEnd = if (wide == GhosttyNative.CELL_WIDE_WIDE) min(snap.cols - 1, c + 1) else c
                if (!found) {
                    found = true
                    startRow = r; startCol = c
                }
                endRow = r; endCol = spanEnd
            }
        }
        return if (found) intArrayOf(startCol, startRow, endCol, endRow) else null
    }

    private fun decodeCellText(snap: TerminalSnapshot, cpOrPool: Int): String = when {
        cpOrPool == 0 || cpOrPool == 0x20 -> " "
        cpOrPool in 1..0xFFFF && !Character.isSurrogate(cpOrPool.toChar()) -> cpOrPool.toChar().toString()
        cpOrPool > 0 -> String(Character.toChars(cpOrPool))
        else -> snap.readGraphemeFromPool(cpOrPool).ifEmpty { " " }
    }
}
