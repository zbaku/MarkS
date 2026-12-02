package com.marks.terminal.ui.terminal

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.ResolvedThemeTokens
import com.marks.terminal.vt.TerminalSnapshot
import com.marks.terminal.vt.TerminalTheme
import kotlin.math.max
import kotlin.math.min

/**
 * Hardware-accelerated precision magnifier loupe ("拖动带精确小窗") rendered above
 * the active selection handle during drag at 1.52x native vector resolution.
 */
class SelectionLoupeRenderer(
    private val baseTextPaint: Paint,
) {
    private val loupeRect = RectF()
    private val clipPath = Path()
    private val caretPath = Path()
    private val singleChar = CharArray(1)

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF0B0B0B.toInt()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x785B9DFF
    }
    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x1EFFFFFF
    }
    private val cellBgPaint = Paint()
    private val selFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x525B9DFF
    }
    private val cursorGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x455B9DFF
    }
    private val cursorCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF5B9DFF.toInt()
    }
    private val vignettePaint = Paint()
    private val boldTf = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicTf = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicTf = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)

    fun applyThemeTokens(tokens: ResolvedThemeTokens) {
        val accent = tokens.accent
        borderPaint.color = (accent and 0x00FFFFFF) or (0x78 shl 24)
        selFillPaint.color = tokens.selection
        cursorGlowPaint.color = (accent and 0x00FFFFFF) or (0x45 shl 24)
        cursorCorePaint.color = accent
    }

    fun draw(
        canvas: Canvas,
        snap: TerminalSnapshot,
        viewWidth: Int,
        viewHeight: Int,
        cellW: Float,
        cellH: Float,
        baselineOffset: Float,
        dp: Float,
        anchor: SelectionAnchorRect,
        previewHighlightOnly: Boolean,
        gridOriginY: Float = 0f,
    ) {
        if (!anchor.hasSelection || !anchor.isDragging || viewWidth <= 0 || viewHeight <= 0) return

        val defBg = if (snap.defaultBgArgb != 0) snap.defaultBgArgb else 0xFF000000.toInt()
        val lightBg = TerminalTheme.isLight(defBg)
        val selFg = if (lightBg) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        bodyPaint.color = defBg
        innerGlowPaint.color = if (lightBg) 0x1E000000 else 0x1EFFFFFF

        val isStart = anchor.activeHandle == SelectionHandleHit.START
        val focusX = if (isStart) anchor.startX else anchor.endX
        val focusRowTop = if (isStart) anchor.startY else anchor.endY
        val focusRow = if (isStart) anchor.startRow else anchor.endRow
        val focusCenterY = focusRowTop + cellH * 0.5f

        val loupeW = 166f * dp
        val loupeH = 52f * dp
        val cornerR = 14f * dp
        val margin = 8f * dp

        val left = (focusX - loupeW * 0.5f).coerceIn(margin, max(margin, viewWidth - loupeW - margin))
        val right = left + loupeW
        var top = focusRowTop - 18f * dp - loupeH
        var placedBelow = false
        if (top < margin) {
            top = (focusRowTop + cellH + 26f * dp).coerceAtMost(max(margin, viewHeight - loupeH - margin))
            placedBelow = true
        }
        val bottom = top + loupeH
        loupeRect.set(left, top, right, bottom)

        bodyPaint.setShadowLayer(12f * dp, 0f, 4f * dp, 0xE0000000.toInt())
        canvas.drawRoundRect(loupeRect, cornerR, cornerR, bodyPaint)

        // Render 1.52x crisp vector terminal slice inside rounded lens
        val zoom = 1.52f
        val loupeCx = (left + right) * 0.5f
        val loupeCy = (top + bottom) * 0.5f

        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(loupeRect, cornerR, cornerR, Path.Direction.CW)
        canvas.clipPath(clipPath)
        canvas.drawColor(defBg)

        canvas.translate(loupeCx, loupeCy)
        canvas.scale(zoom, zoom)
        canvas.translate(-focusX, -focusCenterY)

        val r = focusRow.coerceIn(0, snap.rows - 1)
        val halfSpanCols = ((loupeW / zoom) / max(1f, cellW)).toInt() + 3
        val centerCol = (focusX / max(1f, cellW)).toInt()
        val minCol = (centerCol - halfSpanCols).coerceAtLeast(0)
        val maxCol = (centerCol + halfSpanCols).coerceAtMost(snap.cols - 1)

        val rTop = gridOriginY + r * cellH
        val rBase = rTop + baselineOffset
        for (c in minCol..maxCol) {
            val flags = snap.cellFlags(r, c)
            val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
            val effCol = if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL && c > 0) c - 1 else c
            val effFlags = if (effCol != c) snap.cellFlags(r, effCol) else flags
            val cellBg = if ((effFlags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) {
                snap.cellFgArgb(r, effCol)
            } else {
                snap.cellBgArgb(r, effCol)
            }
            val cellLeft = c * cellW
            if (cellBg != 0 && cellBg != defBg) {
                cellBgPaint.color = cellBg
                canvas.drawRect(cellLeft, rTop, cellLeft + cellW, rTop + cellH, cellBgPaint)
            }
            val isSelected = if (previewHighlightOnly) {
                r in anchor.startRow..anchor.endRow && cellLeft + cellW * 0.5f in anchor.startX..anchor.endX
            } else {
                (effFlags and GhosttyNative.SNAP_FLAG_SELECTED) != 0
            }
            if (isSelected) {
                canvas.drawRect(cellLeft, rTop, cellLeft + cellW, rTop + cellH, selFillPaint)
            }
            if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL || wide == GhosttyNative.CELL_WIDE_SPACER_HEAD) continue
            val cp = snap.cellCodepointOrPool(r, c)
            if (cp == 0 || cp == 0x20 || (flags and GhosttyNative.SNAP_FLAG_INVISIBLE) != 0) continue
            val fg = if (isSelected) selFg
            else if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) snap.cellBgArgb(r, c)
            else snap.cellFgArgb(r, c)
            val bold = (flags and GhosttyNative.SNAP_FLAG_BOLD) != 0
            val italic = (flags and GhosttyNative.SNAP_FLAG_ITALIC) != 0
            baseTextPaint.typeface = when {
                bold && italic -> boldItalicTf; bold -> boldTf; italic -> italicTf; else -> Typeface.MONOSPACE
            }
            baseTextPaint.color = fg
            val spanW = if (wide == GhosttyNative.CELL_WIDE_WIDE) cellW * 2f else cellW
            if (cp in 1..0xFFFF && !Character.isSurrogate(cp.toChar())) {
                singleChar[0] = cp.toChar()
                val dx = if (wide == GhosttyNative.CELL_WIDE_WIDE) {
                    cellLeft + max(0f, (spanW - baseTextPaint.measureText(singleChar, 0, 1)) * 0.5f)
                } else cellLeft
                canvas.drawText(singleChar, 0, 1, dx, rBase, baseTextPaint)
            } else {
                val str = if (cp > 0) String(Character.toChars(cp)) else snap.readGraphemeFromPool(cp)
                if (str.isNotEmpty()) canvas.drawText(str, cellLeft, rBase, baseTextPaint)
            }
        }

        // Precision boundary cursor line + top/bottom tick caps at exact focusX
        val glowHalfW = (2.2f * dp) / zoom
        val coreHalfW = (0.95f * dp) / zoom
        val tickHalfW = (2.6f * dp) / zoom
        val tickH = (1.6f * dp) / zoom
        canvas.drawRect(focusX - glowHalfW, focusRowTop - tickH, focusX + glowHalfW, focusRowTop + cellH + tickH, cursorGlowPaint)
        canvas.drawRect(focusX - coreHalfW, focusRowTop, focusX + coreHalfW, focusRowTop + cellH, cursorCorePaint)
        canvas.drawRect(focusX - tickHalfW, focusRowTop - tickH, focusX + tickHalfW, focusRowTop, cursorCorePaint)
        canvas.drawRect(focusX - tickHalfW, focusRowTop + cellH, focusX + tickHalfW, focusRowTop + cellH + tickH, cursorCorePaint)
        canvas.restore()

        // Optical edge vignette fade + crisp border + pointer caret
        canvas.save()
        canvas.clipPath(clipPath)
        val fadeW = 16f * dp
        val vignetteSolid = (defBg and 0x00FFFFFF) or 0xCC000000.toInt()
        val vignetteClear = defBg and 0x00FFFFFF
        vignettePaint.shader = LinearGradient(left, top, left + fadeW, top, vignetteSolid, vignetteClear, Shader.TileMode.CLAMP)
        canvas.drawRect(left, top, left + fadeW, bottom, vignettePaint)
        vignettePaint.shader = LinearGradient(right - fadeW, top, right, top, vignetteClear, vignetteSolid, Shader.TileMode.CLAMP)
        canvas.drawRect(right - fadeW, top, right, bottom, vignettePaint)
        canvas.restore()

        innerGlowPaint.strokeWidth = 0.8f * dp
        canvas.drawRoundRect(
            loupeRect.left + 0.8f * dp,
            loupeRect.top + 0.8f * dp,
            loupeRect.right - 0.8f * dp,
            loupeRect.bottom - 0.8f * dp,
            cornerR - 0.5f * dp,
            cornerR - 0.5f * dp,
            innerGlowPaint,
        )
        borderPaint.strokeWidth = 1.15f * dp
        canvas.drawRoundRect(loupeRect, cornerR, cornerR, borderPaint)

        val caretX = focusX.coerceIn(left + 18f * dp, right - 18f * dp)
        val cw = 5.5f * dp
        val ch = 5f * dp
        caretPath.reset()
        if (placedBelow) {
            caretPath.moveTo(caretX - cw, top + 0.5f * dp)
            caretPath.lineTo(caretX, top - ch)
            caretPath.lineTo(caretX + cw, top + 0.5f * dp)
        } else {
            caretPath.moveTo(caretX - cw, bottom - 0.5f * dp)
            caretPath.lineTo(caretX, bottom + ch)
            caretPath.lineTo(caretX + cw, bottom - 0.5f * dp)
        }
        caretPath.close()
        bodyPaint.clearShadowLayer()
        canvas.drawPath(caretPath, bodyPaint)
        canvas.drawPath(caretPath, borderPaint)
    }
}
