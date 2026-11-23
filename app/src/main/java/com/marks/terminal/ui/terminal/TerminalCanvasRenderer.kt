package com.marks.terminal.ui.terminal

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.TerminalSnapshot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Canvas renderer for GhosttyTerminalView: #000000 bg, #E2E6ED fg/cursor,
 * wide graphemes, BoxDrawing, search highlights, inline IME overlay, Style B geometric
 * teardrop selection handles, and Precision Magnifier Loupe during handle drag.
 */
class TerminalCanvasRenderer(
    private val textPaint: Paint,
    private val composingTextPaint: Paint,
) {
    private var rowBatchChars = CharArray(512)
    private val singleCharBuf = CharArray(1)
    private val bgPaint = Paint()
    private val selSpanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x455BA8FF }
    private val boldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)
    private val decorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val searchPaint = Paint()
    private val scrollBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF }
    private val composingUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xFF5BA8FF.toInt()
    }
    private val handleStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFF5BA8FF.toInt() }
    private val handleDropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x365BA8FF }
    private val handlePath = Path()
    private val handleArcRect = RectF()
    private val selSpanRect = RectF()
    private val curlyPath = Path()
    private val dashEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
    private val loupeRenderer = SelectionLoupeRenderer(textPaint)

    fun draw(
        canvas: Canvas, snap: TerminalSnapshot?, viewWidth: Int, viewHeight: Int,
        cellW: Float, cellH: Float, baselineOffset: Float, density: Float,
        composingText: String, searchHighlights: IntArray?, selectionAnchor: SelectionAnchorRect,
        previewHighlightOnly: Boolean,
    ) {
        if (snap == null) { canvas.drawColor(0xFF000000.toInt()); return }
        val defBg = if (snap.defaultBgArgb != 0) snap.defaultBgArgb else 0xFF000000.toInt()
        canvas.drawColor(defBg)

        drawBackgroundSpans(canvas, snap, cellW, cellH, defBg, density)
        drawSearchHighlights(canvas, searchHighlights, snap.rows, snap.cols, cellW, cellH)
        if (previewHighlightOnly && selectionAnchor.hasSelection) {
            val r = 2.5f * density
            selSpanRect.set(selectionAnchor.startX, selectionAnchor.startY, selectionAnchor.endX, selectionAnchor.endY + cellH)
            canvas.drawRoundRect(selSpanRect, r, r, selSpanPaint)
        }
        drawForegroundAndDecor(canvas, snap, cellW, cellH, baselineOffset)
        drawCursorAndComposing(canvas, snap, viewWidth, cellW, cellH, baselineOffset, composingText)
        drawScrollbar(canvas, snap, viewWidth, viewHeight)
        if (selectionAnchor.hasSelection) {
            drawGeometricTeardropHandles(canvas, selectionAnchor, density)
            if (selectionAnchor.isDragging) {
                loupeRenderer.draw(canvas, snap, viewWidth, viewHeight, cellW, cellH, baselineOffset, density, selectionAnchor, previewHighlightOnly)
            }
        }
    }

    private fun drawBackgroundSpans(canvas: Canvas, snap: TerminalSnapshot, cw: Float, ch: Float, defBg: Int, dp: Float) {
        val cornerR = 2.5f * dp
        for (r in 0 until snap.rows) {
            val rowTop = r * ch
            var c = 0
            while (c < snap.cols) {
                val bg = resolveBaseCellBg(snap, r, c, snap.cellFlags(r, c))
                var end = c + 1
                while (end < snap.cols && resolveBaseCellBg(snap, r, end, snap.cellFlags(r, end)) == bg) end++
                if (bg != defBg) {
                    bgPaint.color = bg
                    canvas.drawRect(c * cw, rowTop, end * cw, rowTop + ch, bgPaint)
                }
                c = end
            }
            var sc = 0
            while (sc < snap.cols) {
                if (!isCellSelected(snap, r, sc)) { sc++; continue }
                var send = sc + 1
                while (send < snap.cols && isCellSelected(snap, r, send)) send++
                selSpanRect.set(sc * cw, rowTop + 0.5f, send * cw, rowTop + ch - 0.5f)
                canvas.drawRoundRect(selSpanRect, cornerR, cornerR, selSpanPaint)
                sc = send
            }
        }
    }

    private fun isCellSelected(snap: TerminalSnapshot, r: Int, c: Int): Boolean {
        val flags = snap.cellFlags(r, c)
        val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        val effCol = if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL && c > 0) c - 1 else c
        val effFlags = if (effCol != c) snap.cellFlags(r, effCol) else flags
        return (effFlags and GhosttyNative.SNAP_FLAG_SELECTED) != 0
    }

    private fun drawSearchHighlights(canvas: Canvas, highlights: IntArray?, snapRows: Int, snapCols: Int, cw: Float, ch: Float) {
        if (highlights == null || highlights.size < 5) return
        var i = 0
        while (i + 4 < highlights.size) {
            val x0 = highlights[i].coerceIn(0, snapCols - 1)
            val y0 = highlights[i + 1].coerceIn(0, snapRows - 1)
            val x1 = highlights[i + 2].coerceIn(0, snapCols - 1)
            val y1 = highlights[i + 3].coerceIn(0, snapRows - 1)
            searchPaint.color = if (highlights[i + 4] != 0) 0x88FBBF24.toInt() else 0x445BA8FF
            for (r in y0..y1) {
                val cs = if (r == y0) x0 else 0
                val ce = if (r == y1) x1 + 1 else snapCols
                if (ce > cs) canvas.drawRect(cs * cw, r * ch, ce * cw, (r + 1) * ch, searchPaint)
            }
            i += 5
        }
    }

    private fun drawForegroundAndDecor(canvas: Canvas, snap: TerminalSnapshot, cw: Float, ch: Float, baselineOffset: Float) {
        val snapCols = snap.cols
        if (rowBatchChars.size < snapCols) rowBatchChars = CharArray(snapCols)
        for (r in 0 until snap.rows) {
            val rowTop = r * ch
            val rowBaseline = rowTop + baselineOffset
            var batchLen = 0; var batchStartCol = 0; var batchFg = 0; var batchBold = false; var batchItalic = false

            fun flushBatch() {
                while (batchLen > 0 && rowBatchChars[batchLen - 1] == ' ') batchLen--
                if (batchLen > 0) {
                    applyTextTypeface(batchBold, batchItalic)
                    textPaint.color = batchFg
                    canvas.drawText(rowBatchChars, 0, batchLen, batchStartCol * cw, rowBaseline, textPaint)
                }
                batchLen = 0
            }

            for (c in 0 until snapCols) {
                val flags = snap.cellFlags(r, c)
                val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
                if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) {
                    flushBatch(); continue
                }
                var fg = if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) snap.cellBgArgb(r, c) else snap.cellFgArgb(r, c)
                if ((flags and GhosttyNative.SNAP_FLAG_FAINT) != 0) fg = (fg and 0x00FFFFFF) or 0x99000000.toInt()
                if (isCellSelected(snap, r, c)) fg = 0xFFFFFFFF.toInt()

                val cellX = c * cw
                val spanW = if (wide == GhosttyNative.CELL_WIDE_WIDE) cw * 2f else cw
                val cpOrPool = snap.cellCodepointOrPool(r, c)
                val isBold = (flags and GhosttyNative.SNAP_FLAG_BOLD) != 0
                val isItalic = (flags and GhosttyNative.SNAP_FLAG_ITALIC) != 0

                if ((flags and GhosttyNative.SNAP_FLAG_INVISIBLE) == 0 && cpOrPool != 0) {
                    if (wide == GhosttyNative.CELL_WIDE_NARROW && cpOrPool in 0x20..0x7E) {
                        if (batchLen > 0 && fg == batchFg && isBold == batchBold && isItalic == batchItalic) {
                            rowBatchChars[batchLen++] = cpOrPool.toChar()
                        } else {
                            flushBatch()
                            if (cpOrPool != 0x20) {
                                batchStartCol = c; batchFg = fg; batchBold = isBold; batchItalic = isItalic
                                rowBatchChars[0] = cpOrPool.toChar(); batchLen = 1
                            }
                        }
                    } else {
                        flushBatch()
                        drawNonAsciiCell(canvas, snap, cpOrPool, wide, cellX, rowTop, rowBaseline, spanW, ch, fg, isBold, isItalic)
                    }
                } else {
                    flushBatch()
                }
                drawCellDecorations(canvas, snap, r, c, flags, fg, cellX, rowTop, rowBaseline, spanW, ch)
            }
            flushBatch()
        }
    }

    private fun drawNonAsciiCell(
        canvas: Canvas, snap: TerminalSnapshot, cpOrPool: Int, wide: Int,
        cellX: Float, rowTop: Float, rowBaseline: Float, spanW: Float, ch: Float, fg: Int, bold: Boolean, italic: Boolean,
    ) {
        if (cpOrPool > 0 && BoxDrawingRenderer.isProcedural(cpOrPool)) {
            BoxDrawingRenderer.draw(canvas, cpOrPool, cellX, rowTop, spanW, ch, fg, decorPaint)
            return
        }
        if (cpOrPool == 0x20) return
        applyTextTypeface(bold, italic)
        textPaint.color = fg
        if (cpOrPool in 1..0xFFFF && !Character.isSurrogate(cpOrPool.toChar())) {
            singleCharBuf[0] = cpOrPool.toChar()
            val dx = if (wide == GhosttyNative.CELL_WIDE_WIDE) cellX + max(0f, (spanW - textPaint.measureText(singleCharBuf, 0, 1)) * 0.5f) else cellX
            canvas.drawText(singleCharBuf, 0, 1, dx, rowBaseline, textPaint)
        } else {
            val textStr = if (cpOrPool > 0) String(Character.toChars(cpOrPool)) else snap.readGraphemeFromPool(cpOrPool)
            if (textStr.isNotEmpty() && textStr != " ") {
                val dx = if (wide == GhosttyNative.CELL_WIDE_WIDE) cellX + max(0f, (spanW - textPaint.measureText(textStr)) * 0.5f) else cellX
                canvas.drawText(textStr, dx, rowBaseline, textPaint)
            }
        }
    }

    private fun drawCellDecorations(
        canvas: Canvas, snap: TerminalSnapshot, r: Int, c: Int, flags: Int, fg: Int,
        cellX: Float, rowTop: Float, rowBaseline: Float, spanW: Float, ch: Float,
    ) {
        val ulStyle = (flags ushr GhosttyNative.SNAP_FLAG_UL_SHIFT) and 0x7
        if (ulStyle != 0) {
            val ulRaw = snap.cellUnderlineArgb(r, c)
            decorPaint.color = if (ulRaw != 0) ulRaw else fg
            decorPaint.style = Paint.Style.STROKE; decorPaint.strokeWidth = max(1.5f, ch * 0.06f)
            drawUnderline(canvas, ulStyle, cellX, rowBaseline + max(2f, ch * 0.08f), spanW)
        }
        if ((flags and GhosttyNative.SNAP_FLAG_STRIKETHROUGH) != 0) {
            decorPaint.color = fg; decorPaint.style = Paint.Style.STROKE
            decorPaint.strokeWidth = max(1.5f, ch * 0.06f); decorPaint.pathEffect = null
            canvas.drawLine(cellX, rowTop + ch * 0.52f, cellX + spanW, rowTop + ch * 0.52f, decorPaint)
        }
        if ((flags and GhosttyNative.SNAP_FLAG_OVERLINE) != 0) {
            decorPaint.color = fg; decorPaint.style = Paint.Style.STROKE
            decorPaint.strokeWidth = max(1.5f, ch * 0.06f); decorPaint.pathEffect = null
            canvas.drawLine(cellX, rowTop + 1f, cellX + spanW, rowTop + 1f, decorPaint)
        }
    }

    private fun drawCursorAndComposing(
        canvas: Canvas, snap: TerminalSnapshot, viewWidth: Int, cw: Float, ch: Float, baselineOffset: Float, composingText: String,
    ) {
        val cx = snap.cursorX; val cy = snap.cursorY
        if (!snap.cursorVisible || cx !in 0 until snap.cols || cy !in 0 until snap.rows) return
        val cLeft = cx * cw; val cTop = cy * ch
        val cellWide = (snap.cellFlags(cy, cx) ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        val cWidth = if (cellWide == GhosttyNative.CELL_WIDE_WIDE || snap.cursorWideTail) cw * 2f else cw
        cursorPaint.color = if (snap.cursorColorArgb != 0) snap.cursorColorArgb else 0xFFE2E6ED.toInt()
        when (snap.cursorStyle) {
            GhosttyNative.CURSOR_BAR -> { cursorPaint.style = Paint.Style.FILL; canvas.drawRect(cLeft, cTop, cLeft + max(3f, cw * 0.14f), cTop + ch, cursorPaint) }
            GhosttyNative.CURSOR_UNDERLINE -> { cursorPaint.style = Paint.Style.FILL; canvas.drawRect(cLeft, cTop + ch - max(3f, ch * 0.12f), cLeft + cWidth, cTop + ch, cursorPaint) }
            GhosttyNative.CURSOR_BLOCK_HOLLOW -> { cursorPaint.style = Paint.Style.STROKE; cursorPaint.strokeWidth = 2f; canvas.drawRect(cLeft + 1f, cTop + 1f, cLeft + cWidth - 1f, cTop + ch - 1f, cursorPaint) }
            else -> { cursorPaint.style = Paint.Style.FILL; cursorPaint.alpha = 180; canvas.drawRect(cLeft, cTop, cLeft + cWidth, cTop + ch, cursorPaint); cursorPaint.alpha = 255 }
        }
        if (composingText.isNotEmpty()) {
            val textW = composingTextPaint.measureText(composingText)
            val bx = cLeft.coerceIn(0f, max(0f, viewWidth - textW))
            bgPaint.color = resolveBaseCellBg(snap, cy, cx, snap.cellFlags(cy, cx))
            canvas.drawRect(bx, cTop, bx + textW, cTop + ch, bgPaint)
            composingTextPaint.color = snap.defaultFgArgb
            canvas.drawText(composingText, bx, cTop + baselineOffset, composingTextPaint)
            composingUnderlinePaint.strokeWidth = max(2f, ch * 0.07f)
            canvas.drawLine(bx, cTop + ch - max(1.5f, ch * 0.06f), bx + textW, cTop + ch - max(1.5f, ch * 0.06f), composingUnderlinePaint)
        }
    }

    private fun drawScrollbar(canvas: Canvas, snap: TerminalSnapshot, viewWidth: Int, viewHeight: Int) {
        if (snap.scrollTotal <= snap.scrollLen || snap.scrollTotal <= 0) return
        val viewH = viewHeight.toFloat()
        val thumbH = max(24f, viewH * (snap.scrollLen.toFloat() / snap.scrollTotal))
        val thumbY = (snap.scrollOffset.toFloat() / max(1, snap.scrollTotal - snap.scrollLen)) * (viewH - thumbH)
        canvas.drawRoundRect(RectF(viewWidth - 6f, thumbY, viewWidth - 1.5f, thumbY + thumbH), 2.5f, 2.5f, scrollBarPaint)
    }

    private fun drawGeometricTeardropHandles(canvas: Canvas, anchor: SelectionAnchorRect, dp: Float) {
        val lh = anchor.lineHeight
        val halfStem = 0.9f * dp
        val baseR = 6.5f * dp
        handleDropPaint.setShadowLayer(4f * dp, 0f, 1.5f * dp, 0xCC000000.toInt())

        drawSingleTeardrop(
            canvas = canvas, x = anchor.startX, rowTop = anchor.startY, lh = lh,
            halfStem = halfStem, r = if (anchor.isDragging && anchor.activeHandle == SelectionHandleHit.START) baseR * 1.12f else baseR,
            isStart = true, active = anchor.isDragging && anchor.activeHandle == SelectionHandleHit.START, dp = dp,
        )
        drawSingleTeardrop(
            canvas = canvas, x = anchor.endX, rowTop = anchor.endY, lh = lh,
            halfStem = halfStem, r = if (anchor.isDragging && anchor.activeHandle == SelectionHandleHit.END) baseR * 1.12f else baseR,
            isStart = false, active = anchor.isDragging && anchor.activeHandle == SelectionHandleHit.END, dp = dp,
        )
    }

    private fun drawSingleTeardrop(
        canvas: Canvas, x: Float, rowTop: Float, lh: Float, halfStem: Float,
        r: Float, isStart: Boolean, active: Boolean, dp: Float,
    ) {
        val y = rowTop + lh
        val cx = if (isStart) x - r else x + r
        if (active) canvas.drawCircle(cx, y + r, 13.5f * dp, handleHaloPaint)
        canvas.drawRoundRect(x - halfStem, rowTop, x + halfStem, y, halfStem, halfStem, handleStemPaint)
        handlePath.reset()
        handlePath.moveTo(x, y)
        if (isStart) {
            handlePath.lineTo(x, y + r)
            handleArcRect.set(x - 2f * r, y, x, y + 2f * r)
            handlePath.arcTo(handleArcRect, 0f, 270f, false)
        } else {
            handlePath.lineTo(x + r, y)
            handleArcRect.set(x, y, x + 2f * r, y + 2f * r)
            handlePath.arcTo(handleArcRect, 270f, 270f, false)
        }
        handlePath.close()
        handleDropPaint.shader = LinearGradient(0f, y, 0f, y + 2f * r, 0xFF79C1FF.toInt(), 0xFF3C8DF2.toInt(), Shader.TileMode.CLAMP)
        canvas.drawPath(handlePath, handleDropPaint)
    }

    private fun applyTextTypeface(isBold: Boolean, isItalic: Boolean) {
        textPaint.typeface = when {
            isBold && isItalic -> boldItalicTypeface; isBold -> boldTypeface; isItalic -> italicTypeface; else -> Typeface.MONOSPACE
        }
    }

    private fun resolveBaseCellBg(snap: TerminalSnapshot, r: Int, c: Int, flags: Int): Int {
        val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        val effCol = if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL && c > 0) c - 1 else c
        val effFlags = if (effCol != c) snap.cellFlags(r, effCol) else flags
        return if ((effFlags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) snap.cellFgArgb(r, effCol) else snap.cellBgArgb(r, effCol)
    }

    private fun drawUnderline(canvas: Canvas, style: Int, x: Float, y: Float, w: Float) {
        decorPaint.pathEffect = if (style == 4 || style == 5) dashEffect else null
        when (style) {
            2 -> { canvas.drawLine(x, y - 1.5f, x + w, y - 1.5f, decorPaint); canvas.drawLine(x, y + 2f, x + w, y + 2f, decorPaint) }
            3 -> {
                curlyPath.reset(); val step = max(4f, w * 0.25f); curlyPath.moveTo(x, y)
                var px = x; var up = true
                while (px < x + w) { val nx = min(x + w, px + step); curlyPath.quadTo((px + nx) * 0.5f, if (up) y - 3f else y + 3f, nx, y); up = !up; px = nx }
                canvas.drawPath(curlyPath, decorPaint)
            }
            else -> canvas.drawLine(x, y, x + w, y, decorPaint)
        }
        decorPaint.pathEffect = null
    }
}
