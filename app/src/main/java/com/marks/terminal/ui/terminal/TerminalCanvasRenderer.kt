package com.marks.terminal.ui.terminal

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import com.marks.terminal.vt.CursorEffect
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.ResolvedThemeTokens
import com.marks.terminal.vt.TerminalSnapshot
import com.marks.terminal.vt.TerminalTheme
import com.marks.terminal.vt.ThemeAppearance
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class CursorVisualState(
    val colorArgb: Int,
    val alpha: Float,
    val glowRadiusDp: Float,
)

/**
 * Pure time-based evaluator for the 5 cursor effects from docs/MarkS 终端主题.html.
 */
object CursorEffectEvaluator {
    fun evaluate(
        effect: CursorEffect,
        elapsedMs: Long,
        accentArgb: Int,
        palette16: List<Int>,
    ): CursorVisualState {
        return when (effect) {
            CursorEffect.NONE -> CursorVisualState(accentArgb, 1f, 0f)
            CursorEffect.BLINK -> {
                val mod = ((elapsedMs % 1100L) + 1100L) % 1100L
                CursorVisualState(accentArgb, if (mod < 550L) 1f else 0f, 0f)
            }
            CursorEffect.BREATHE -> {
                val mod = ((elapsedMs % 2400L) + 2400L) % 2400L
                val wave = (0.5 * (1.0 + cos(2.0 * PI * (mod / 2400.0)))).toFloat()
                CursorVisualState(accentArgb, 0.2f + 0.8f * wave, 0f)
            }
            CursorEffect.GLOW -> {
                val mod = ((elapsedMs % 3600L) + 3600L) % 3600L
                val wave = (0.5 * (1.0 - cos(2.0 * PI * (mod / 3600.0)))).toFloat()
                CursorVisualState(accentArgb, 1f, 1f + 13f * wave)
            }
            CursorEffect.RAINBOW -> {
                if (palette16.size < 16) return CursorVisualState(accentArgb, 1f, 10f)
                val stops = intArrayOf(
                    palette16[9],
                    palette16[11],
                    palette16[10],
                    palette16[14],
                    palette16[12],
                    palette16[13],
                    palette16[9],
                )
                val mod = ((elapsedMs % 7000L) + 7000L) % 7000L
                val pos = (mod / 7000.0f) * 6f
                val idx = pos.toInt().coerceIn(0, 5)
                val frac = (pos - idx).coerceIn(0f, 1f)
                val col = TerminalTheme.mixArgb(stops[idx], stops[idx + 1], frac)
                CursorVisualState(col, 1f, 10f)
            }
        }
    }
}

/**
 * Open-addressed primitive cache for BMP wide glyph advances keyed by `(codepoint shl 2) or styleBits`.
 * Zero per-lookup heap allocation; resets automatically on textSize change or 75% load.
 */
internal class WideGlyphWidthCache(private val capacityPow2: Int = 1024) {
    init {
        require(capacityPow2 > 0 && (capacityPow2 and (capacityPow2 - 1)) == 0) {
            "capacityPow2 must be a positive power of 2"
        }
    }

    @PublishedApi internal val keys = IntArray(capacityPow2)
    @PublishedApi internal val values = FloatArray(capacityPow2)
    @PublishedApi internal val mask = capacityPow2 - 1
    @PublishedApi internal val shift = 32 - Integer.numberOfTrailingZeros(capacityPow2)
    @PublishedApi internal var count = 0
    private var cachedTextSize = Float.NaN

    fun clear() {
        keys.fill(0)
        count = 0
    }

    fun ensureTextSize(textSize: Float) {
        if (textSize != cachedTextSize) {
            cachedTextSize = textSize
            clear()
        }
    }

    inline fun getOrMeasure(cp: Int, styleBits: Int, measure: () -> Float): Float {
        val key = (cp shl 2) or (styleBits and 3)
        if (key == 0) return measure()
        var slot = ((key * -1640531527) ushr shift) and mask
        while (true) {
            val k = keys[slot]
            if (k == key) return values[slot]
            if (k == 0) break
            slot = (slot + 1) and mask
        }
        val w = measure()
        if (count >= (capacityPow2 * 3) / 4) {
            clear()
            slot = ((key * -1640531527) ushr shift) and mask
            while (keys[slot] != 0) {
                slot = (slot + 1) and mask
            }
        }
        keys[slot] = key
        values[slot] = w
        count++
        return w
    }
}

/**
 * Tracks per-row RenderNode invalidation across snapshot versions without clearing off-screen dirty rows.
 */
internal class RowDirtyTracker {
    var rowDirty = BooleanArray(0)
        private set
    private var cols = -1
    private var rows = -1
    private var cellW = Float.NaN
    private var cellH = Float.NaN
    private var textSize = Float.NaN
    private var defBg = 0
    private var defFg = 0
    private var scrollOffset = -1
    private var scrollTotal = -1
    private var isAltScreen = false
    private var version = -1L
    private var hadSelection = false
    private var invalidated = true

    fun invalidate() {
        invalidated = true
    }

    fun reset() {
        rowDirty = BooleanArray(0)
        cols = -1
        rows = -1
        version = -1L
        hadSelection = false
        invalidated = true
    }

    fun markNonCachedDraw(hasSelection: Boolean) {
        hadSelection = hasSelection
    }

    fun syncForCachedDraw(
        cols: Int,
        rows: Int,
        cellW: Float,
        cellH: Float,
        textSize: Float,
        defBg: Int,
        defFg: Int,
        scrollOffset: Int,
        scrollTotal: Int,
        isAltScreen: Boolean,
        snapshotVersion: Long,
        snapDirty: Int,
        isRowDirty: (Int) -> Boolean,
    ): Boolean {
        val rowsChanged = rows != rowDirty.size
        val dimsOrStyleChanged = invalidated || rowsChanged ||
            this.cols != cols || this.rows != rows ||
            this.cellW != cellW || this.cellH != cellH ||
            this.textSize != textSize || this.defBg != defBg || this.defFg != defFg ||
            this.scrollOffset != scrollOffset || this.scrollTotal != scrollTotal ||
            this.isAltScreen != isAltScreen || hadSelection
        if (rowsChanged) {
            rowDirty = BooleanArray(rows.coerceAtLeast(0)) { true }
        }
        if (dimsOrStyleChanged) {
            rowDirty.fill(true)
            this.cols = cols
            this.rows = rows
            this.cellW = cellW
            this.cellH = cellH
            this.textSize = textSize
            this.defBg = defBg
            this.defFg = defFg
            this.scrollOffset = scrollOffset
            this.scrollTotal = scrollTotal
            this.isAltScreen = isAltScreen
            invalidated = false
        } else if (snapshotVersion != version) {
            if (snapshotVersion == version + 1L && snapDirty == 1) {
                for (r in 0 until rows) {
                    if (isRowDirty(r)) rowDirty[r] = true
                }
            } else {
                rowDirty.fill(true)
            }
        }
        version = snapshotVersion
        hadSelection = false
        return rowsChanged
    }

    fun isDirty(row: Int): Boolean = row in rowDirty.indices && rowDirty[row]

    fun markClean(row: Int) {
        if (row in rowDirty.indices) rowDirty[row] = false
    }
}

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
    private val selSpanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x455B9DFF }
    private val boldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)
    private val decorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrollBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF }
    private val scrollBarRect = RectF()
    private val composingUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xFF5B9DFF.toInt()
    }
    private val composingPillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xEE0E0E0E.toInt() }
    private val composingPillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x36FFFFFF }
    private val composingPillRect = RectF()
    private val handleStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFF5B9DFF.toInt() }
    private val handleDropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x365B9DFF }
    private val handlePath = Path()
    private val handleArcRect = RectF()
    private val selSpanRect = RectF()
    private val curlyPath = Path()
    private val dashEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
    private val loupeRenderer = SelectionLoupeRenderer(textPaint)
    private val wideGlyphWidthCache = WideGlyphWidthCache()
    private val rowDirtyTracker = RowDirtyTracker()
    private var rowNodes: Array<RenderNode?> = emptyArray()
    private var appliedTypefaceKey = -1
    // Text/cursor color over the selection highlight; re-derived per frame from the background lightness.
    private var selectionFg = 0xFFFFFFFF.toInt()
    private var handleDropTopColor = 0xFF79C1FF.toInt()
    private var handleDropBotColor = 0xFF3C8DF2.toInt()
    private var appliedThemeTokens: ResolvedThemeTokens? = null

    fun applyThemeAppearance(appearance: ThemeAppearance) {
        val tokens = appearance.tokens
        if (appliedThemeTokens == tokens) return
        appliedThemeTokens = tokens
        selSpanPaint.color = tokens.selection
        composingUnderlinePaint.color = tokens.accent
        composingPillBgPaint.color = (tokens.tabActive and 0x00FFFFFF) or (0xEE shl 24)
        composingPillBorderPaint.color = (tokens.divider and 0x00FFFFFF) or (0xCC shl 24)
        handleStemPaint.color = tokens.accent
        handleHaloPaint.color = (tokens.accent and 0x00FFFFFF) or (0x36 shl 24)
        handleDropTopColor = TerminalTheme.mixArgb(tokens.accent, 0xFFFFFFFF.toInt(), 0.25f)
        handleDropBotColor = TerminalTheme.mixArgb(tokens.accent, 0xFF000000.toInt(), 0.15f)
        scrollBarPaint.color = (tokens.text and 0x00FFFFFF) or (0x38 shl 24)
        loupeRenderer.applyThemeTokens(tokens)
    }

    fun invalidateRenderCache() {
        rowDirtyTracker.invalidate()
    }

    fun discardRenderCache() {
        for (node in rowNodes) {
            node?.discardDisplayList()
        }
        rowNodes = emptyArray()
        rowDirtyTracker.reset()
    }

    fun draw(
        canvas: Canvas,
        snap: TerminalSnapshot?,
        snapshotVersion: Long = 0L,
        viewWidth: Int,
        viewHeight: Int,
        cellW: Float,
        cellH: Float,
        baselineOffset: Float,
        density: Float,
        composingText: String,
        selectionAnchor: SelectionAnchorRect,
        previewHighlightOnly: Boolean,
        gridOriginY: Float = 0f,
        themeAppearance: ThemeAppearance = ThemeAppearance(),
        cursorAnimElapsedMs: Long = 0L,
        animationsEnabled: Boolean = true,
    ) {
        applyThemeAppearance(themeAppearance)
        if (snap == null) {
            canvas.drawColor(themeAppearance.effectiveBackground)
            return
        }
        appliedTypefaceKey = -1
        wideGlyphWidthCache.ensureTextSize(textPaint.textSize)

        val defBg = if (snap.defaultBgArgb != 0) snap.defaultBgArgb else themeAppearance.effectiveBackground
        canvas.drawColor(defBg)
        // Chrome colors that sit on the theme background: flip to dark-on-light for light color schemes.
        val lightBg = TerminalTheme.isLight(defBg)
        selectionFg = if (lightBg) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()

        val shiftY = computeCursorAnchorShiftY(
            snapRows = snap.rows,
            cursorY = snap.cursorY,
            isAltScreen = snap.isAltScreen,
            isScrolledOffBottom = snap.isScrolledOffBottom,
            hasSelection = selectionAnchor.hasSelection,
            viewHeight = viewHeight,
            cellH = cellH,
            gridOriginY = gridOriginY,
        )
        val totalY = gridOriginY + shiftY
        if (totalY != 0f) {
            canvas.save()
            canvas.translate(0f, totalY)
        }

        if (snap.rows > 0 && snap.cols > 0 && viewHeight > 0 && cellH > 0f) {
            if (rowBatchChars.size < snap.cols) rowBatchChars = CharArray(snap.cols)
            val firstVis = max(0, floor((-totalY) / cellH).toInt())
            val lastVis = min(snap.rows - 1, ceil((viewHeight - totalY) / cellH).toInt())
            val useRowCache = canvas.isHardwareAccelerated &&
                !previewHighlightOnly &&
                !snap.hasSelection &&
                cellH == floor(cellH)

            if (useRowCache) {
                val rowsChanged = rowDirtyTracker.syncForCachedDraw(
                    cols = snap.cols,
                    rows = snap.rows,
                    cellW = cellW,
                    cellH = cellH,
                    textSize = textPaint.textSize,
                    defBg = defBg,
                    defFg = snap.defaultFgArgb,
                    scrollOffset = snap.scrollOffset,
                    scrollTotal = snap.scrollTotal,
                    isAltScreen = snap.isAltScreen,
                    snapshotVersion = snapshotVersion,
                    snapDirty = snap.dirty,
                ) { r -> snap.isRowDirty(r) }
                if (rowsChanged || rowNodes.size != snap.rows) {
                    for (node in rowNodes) {
                        node?.discardDisplayList()
                    }
                    rowNodes = Array(snap.rows) { RenderNode("term-row-$it").apply { clipToBounds = false } }
                }
                val rowW = ceil(snap.cols * cellW).toInt().coerceAtLeast(viewWidth).coerceAtLeast(1)
                val rowH = cellH.toInt().coerceAtLeast(1)
                for (r in firstVis..lastVis) {
                    val node = rowNodes[r]
                        ?: RenderNode("term-row-$r").apply { clipToBounds = false }.also { rowNodes[r] = it }
                    if (rowDirtyTracker.isDirty(r) || !node.hasDisplayList()) {
                        node.setPosition(0, r * rowH, rowW, (r + 1) * rowH)
                        val rc = node.beginRecording(rowW, rowH)
                        appliedTypefaceKey = -1
                        drawRowBackgroundSpans(rc, snap, r, cellW, cellH, defBg, density, rowTop = 0f, hasSnapSel = false)
                        drawRowForegroundAndDecor(
                            rc, snap, r, cellW, cellH, baselineOffset,
                            selectionAnchor, previewHighlightOnly = false, rowTop = 0f, hasSnapSel = false,
                        )
                        node.endRecording()
                        rowDirtyTracker.markClean(r)
                    }
                    canvas.drawRenderNode(node)
                }
            } else {
                rowDirtyTracker.markNonCachedDraw(snap.hasSelection)
                val hasSnapSel = snap.hasSelection
                for (r in firstVis..lastVis) {
                    drawRowBackgroundSpans(canvas, snap, r, cellW, cellH, defBg, density, rowTop = r * cellH, hasSnapSel = hasSnapSel)
                }
                if (previewHighlightOnly && selectionAnchor.hasSelection) {
                    val r = 2.5f * density
                    selSpanRect.set(
                        selectionAnchor.startX,
                        selectionAnchor.startY - totalY,
                        selectionAnchor.endX,
                        selectionAnchor.endY - totalY + cellH,
                    )
                    canvas.drawRoundRect(selSpanRect, r, r, selSpanPaint)
                }
                for (r in firstVis..lastVis) {
                    drawRowForegroundAndDecor(
                        canvas, snap, r, cellW, cellH, baselineOffset,
                        selectionAnchor, previewHighlightOnly, rowTop = r * cellH, hasSnapSel = hasSnapSel,
                    )
                }
            }
        }

        drawCursorAndComposing(
            canvas = canvas,
            snap = snap,
            viewWidth = viewWidth,
            cw = cellW,
            ch = cellH,
            baselineOffset = baselineOffset,
            composingText = composingText,
            dp = density,
            canvasOriginY = totalY,
            defBg = defBg,
            themeAppearance = themeAppearance,
            cursorAnimElapsedMs = cursorAnimElapsedMs,
            animationsEnabled = animationsEnabled,
        )
        if (totalY != 0f) canvas.restore()
        drawScrollbar(canvas, snap, viewWidth, viewHeight)
        if (selectionAnchor.hasSelection) {
            drawGeometricTeardropHandles(canvas, selectionAnchor, viewWidth, viewHeight, density)
            if (selectionAnchor.isDragging) {
                loupeRenderer.draw(
                    canvas, snap, viewWidth, viewHeight, cellW, cellH, baselineOffset,
                    density, selectionAnchor, previewHighlightOnly, gridOriginY,
                )
                appliedTypefaceKey = -1
            }
        }
    }

    private fun drawRowBackgroundSpans(
        canvas: Canvas,
        snap: TerminalSnapshot,
        r: Int,
        cw: Float,
        ch: Float,
        defBg: Int,
        dp: Float,
        rowTop: Float,
        hasSnapSel: Boolean,
    ) {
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
        if (!hasSnapSel) return
        val cornerR = 2.5f * dp
        var sc = 0
        var checkedAdjacent = false
        var isSingleLineSel = true
        while (sc < snap.cols) {
            if (!isCellSelected(snap, r, sc)) { sc++; continue }
            if (!checkedAdjacent) {
                checkedAdjacent = true
                val hasSelectedAbove = r > 0 && rowHasSelection(snap, r - 1)
                val hasSelectedBelow = r + 1 < snap.rows && rowHasSelection(snap, r + 1)
                isSingleLineSel = !hasSelectedAbove && !hasSelectedBelow
            }
            var send = sc + 1
            while (send < snap.cols && isCellSelected(snap, r, send)) send++
            selSpanRect.set(sc * cw, rowTop, send * cw, rowTop + ch)
            if (isSingleLineSel) {
                canvas.drawRoundRect(selSpanRect, cornerR, cornerR, selSpanPaint)
            } else {
                canvas.drawRect(selSpanRect, selSpanPaint)
            }
            sc = send
        }
    }

    private fun rowHasSelection(snap: TerminalSnapshot, r: Int): Boolean {
        for (c in 0 until snap.cols) {
            if (isCellSelected(snap, r, c)) return true
        }
        return false
    }

    private fun isCellSelected(snap: TerminalSnapshot, r: Int, c: Int): Boolean {
        val flags = snap.cellFlags(r, c)
        val wide = (flags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        val effCol = if (wide == GhosttyNative.CELL_WIDE_SPACER_TAIL && c > 0) c - 1 else c
        val effFlags = if (effCol != c) snap.cellFlags(r, effCol) else flags
        return (effFlags and GhosttyNative.SNAP_FLAG_SELECTED) != 0
    }

    private fun drawRowForegroundAndDecor(
        canvas: Canvas,
        snap: TerminalSnapshot,
        r: Int,
        cw: Float,
        ch: Float,
        baselineOffset: Float,
        selectionAnchor: SelectionAnchorRect,
        previewHighlightOnly: Boolean,
        rowTop: Float,
        hasSnapSel: Boolean,
    ) {
        val snapCols = snap.cols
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
            val cellX = c * cw
            var fg = if ((flags and GhosttyNative.SNAP_FLAG_INVERSE) != 0) snap.cellBgArgb(r, c) else snap.cellFgArgb(r, c)
            if ((flags and GhosttyNative.SNAP_FLAG_FAINT) != 0) fg = (fg and 0x00FFFFFF) or 0x99000000.toInt()
            val selected = if (previewHighlightOnly && selectionAnchor.hasSelection) {
                r in selectionAnchor.startRow..selectionAnchor.endRow &&
                    cellX + cw * 0.5f in selectionAnchor.startX..selectionAnchor.endX
            } else if (hasSnapSel) {
                isCellSelected(snap, r, c)
            } else {
                false
            }
            if (selected) fg = selectionFg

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
            if (shouldDrawCellDecorations(flags)) {
                drawCellDecorations(canvas, snap, r, c, flags, fg, cellX, rowTop, rowBaseline, spanW, ch)
            }
        }
        flushBatch()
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
        val isWide = wide == GhosttyNative.CELL_WIDE_WIDE
        val styleBits = (if (bold) 1 else 0) or (if (italic) 2 else 0)
        if (cpOrPool in 1..0xFFFF && !Character.isSurrogate(cpOrPool.toChar())) {
            singleCharBuf[0] = cpOrPool.toChar()
            val glyphW = wideGlyphWidthCache.getOrMeasure(cpOrPool, styleBits) {
                textPaint.measureText(singleCharBuf, 0, 1)
            }
            val fit = computeNonAsciiGlyphFit(spanW, glyphW, isWide)
            if (fit.uniformScale < 1f) {
                canvas.save()
                canvas.scale(fit.uniformScale, fit.uniformScale, cellX + spanW * 0.5f, rowTop + ch * 0.5f)
                canvas.drawText(singleCharBuf, 0, 1, cellX + fit.drawOffsetX, rowBaseline, textPaint)
                canvas.restore()
            } else {
                canvas.drawText(singleCharBuf, 0, 1, cellX + fit.drawOffsetX, rowBaseline, textPaint)
            }
        } else {
            val textStr = if (cpOrPool > 0) String(Character.toChars(cpOrPool)) else snap.readGraphemeFromPool(cpOrPool)
            if (textStr.isNotEmpty() && textStr != " ") {
                val glyphW = textPaint.measureText(textStr)
                val fit = computeNonAsciiGlyphFit(spanW, glyphW, isWide)
                if (fit.uniformScale < 1f) {
                    canvas.save()
                    canvas.scale(fit.uniformScale, fit.uniformScale, cellX + spanW * 0.5f, rowTop + ch * 0.5f)
                    canvas.drawText(textStr, cellX + fit.drawOffsetX, rowBaseline, textPaint)
                    canvas.restore()
                } else {
                    canvas.drawText(textStr, cellX + fit.drawOffsetX, rowBaseline, textPaint)
                }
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
        canvas: Canvas,
        snap: TerminalSnapshot,
        viewWidth: Int,
        cw: Float,
        ch: Float,
        baselineOffset: Float,
        composingText: String,
        dp: Float,
        canvasOriginY: Float,
        defBg: Int,
        themeAppearance: ThemeAppearance,
        cursorAnimElapsedMs: Long,
        animationsEnabled: Boolean,
    ) {
        val cx = snap.cursorX; val cy = snap.cursorY
        if (!snap.cursorVisible || cx !in 0 until snap.cols || cy !in 0 until snap.rows) return
        val cLeft = cx * cw; val cTop = cy * ch
        val cellFlags = snap.cellFlags(cy, cx)
        val cellWide = (cellFlags ushr GhosttyNative.SNAP_FLAG_WIDE_SHIFT) and 0x3
        val cWidth = if (cellWide == GhosttyNative.CELL_WIDE_WIDE || snap.cursorWideTail) cw * 2f else cw
        val baseCursorColor = if (snap.cursorColorArgb != 0) snap.cursorColorArgb else themeAppearance.tokens.accent
        val effectiveEffect = if (animationsEnabled) themeAppearance.cursorEffect else CursorEffect.NONE
        val visual = CursorEffectEvaluator.evaluate(
            effect = effectiveEffect,
            elapsedMs = cursorAnimElapsedMs,
            accentArgb = baseCursorColor,
            palette16 = themeAppearance.theme.palette,
        )
        val inlineComposing = composingText.isNotEmpty() && cLeft + composingTextPaint.measureText(composingText) <= viewWidth

        if (inlineComposing) {
            val textW = composingTextPaint.measureText(composingText)
            composingTextPaint.color = themeAppearance.tokens.text
            composingUnderlinePaint.strokeWidth = max(2f, ch * 0.07f)
            bgPaint.color = resolveBaseCellBg(snap, cy, cx, cellFlags)
            canvas.drawRect(cLeft, cTop, cLeft + textW, cTop + ch, bgPaint)
            canvas.drawText(composingText, cLeft, cTop + baselineOffset, composingTextPaint)
            canvas.drawLine(cLeft, cTop + ch - max(1.5f, ch * 0.06f), cLeft + textW, cTop + ch - max(1.5f, ch * 0.06f), composingUnderlinePaint)
            if (visual.alpha > 0.01f) {
                val barW = max(2f * dp, cw * 0.14f)
                val barX = (cLeft + textW).coerceAtMost(max(0f, viewWidth - barW))
                cursorPaint.color = visual.colorArgb
                cursorPaint.alpha = (visual.alpha * 255f).roundToInt().coerceIn(0, 255)
                cursorPaint.style = Paint.Style.FILL
                if (visual.glowRadiusDp > 0f) {
                    cursorPaint.setShadowLayer(visual.glowRadiusDp * dp, 0f, 0f, visual.colorArgb)
                }
                canvas.drawRect(barX, cTop, barX + barW, cTop + ch, cursorPaint)
                cursorPaint.clearShadowLayer()
                cursorPaint.alpha = 255
            }
            return
        }

        if (visual.alpha > 0.01f) {
            val cursorSelected = isCellSelected(snap, cy, cx)
            val resolvedColor = if (cursorSelected) selectionFg else visual.colorArgb
            cursorPaint.color = resolvedColor
            cursorPaint.alpha = (visual.alpha * 255f).roundToInt().coerceIn(0, 255)
            if (!cursorSelected && visual.glowRadiusDp > 0f) {
                cursorPaint.setShadowLayer(visual.glowRadiusDp * dp, 0f, 0f, resolvedColor)
            }
            when (snap.cursorStyle) {
                GhosttyNative.CURSOR_BAR -> {
                    cursorPaint.style = Paint.Style.FILL
                    canvas.drawRect(cLeft, cTop, cLeft + max(2f * dp, cw * 0.14f), cTop + ch, cursorPaint)
                }
                GhosttyNative.CURSOR_UNDERLINE -> {
                    cursorPaint.style = Paint.Style.FILL
                    val ulH = max(2f * dp, ch * 0.10f)
                    canvas.drawRect(cLeft, cTop + ch - ulH, cLeft + cWidth, cTop + ch, cursorPaint)
                }
                GhosttyNative.CURSOR_BLOCK_HOLLOW -> {
                    cursorPaint.style = Paint.Style.STROKE
                    cursorPaint.strokeWidth = 2f
                    canvas.drawRect(cLeft + 1f, cTop + 1f, cLeft + cWidth - 1f, cTop + ch - 1f, cursorPaint)
                }
                else -> if (cursorSelected) {
                    cursorPaint.style = Paint.Style.STROKE
                    cursorPaint.strokeWidth = max(2f, 1.4f * dp)
                    canvas.drawRect(cLeft + 1f, cTop + 1f, cLeft + cWidth - 1f, cTop + ch - 1f, cursorPaint)
                } else {
                    cursorPaint.style = Paint.Style.FILL
                    canvas.drawRect(cLeft, cTop, cLeft + cWidth, cTop + ch, cursorPaint)
                    if (visual.alpha >= 0.45f) {
                        val isSpacer = cellWide == GhosttyNative.CELL_WIDE_SPACER_TAIL || cellWide == GhosttyNative.CELL_WIDE_SPACER_HEAD
                        val cpOrPool = snap.cellCodepointOrPool(cy, cx)
                        if (!isSpacer && (cellFlags and GhosttyNative.SNAP_FLAG_INVISIBLE) == 0 && cpOrPool != 0 && cpOrPool != 0x20) {
                            val isBold = (cellFlags and GhosttyNative.SNAP_FLAG_BOLD) != 0
                            val isItalic = (cellFlags and GhosttyNative.SNAP_FLAG_ITALIC) != 0
                            if (cellWide == GhosttyNative.CELL_WIDE_NARROW && cpOrPool in 0x20..0x7E) {
                                applyTextTypeface(isBold, isItalic)
                                textPaint.color = defBg
                                singleCharBuf[0] = cpOrPool.toChar()
                                canvas.drawText(singleCharBuf, 0, 1, cLeft, cTop + baselineOffset, textPaint)
                            } else {
                                drawNonAsciiCell(canvas, snap, cpOrPool, cellWide, cLeft, cTop, cTop + baselineOffset, cWidth, ch, defBg, isBold, isItalic)
                            }
                        }
                    }
                }
            }
            cursorPaint.clearShadowLayer()
            cursorPaint.alpha = 255
        }
        if (composingText.isNotEmpty()) {
            val textW = composingTextPaint.measureText(composingText)
            composingTextPaint.color = themeAppearance.tokens.text
            composingUnderlinePaint.strokeWidth = max(2f, ch * 0.07f)
            // Float composing pill above the cursor row so long IME composing text never paints over the prompt.
            val padX = 8f * dp
            val padY = 4f * dp
            val pillW = min(viewWidth - 8f * dp, textW + padX * 2f).coerceAtLeast(padX * 2f)
            val pillH = ch + padY * 2f
            val px = (viewWidth - pillW - 4f * dp).coerceAtLeast(4f * dp)
            val py = if (cTop + canvasOriginY >= pillH + 4f * dp) cTop - pillH - 4f * dp else cTop + ch + 4f * dp
            val radius = 7f * dp
            composingPillRect.set(px, py, px + pillW, py + pillH)
            canvas.drawRoundRect(composingPillRect, radius, radius, composingPillBgPaint)
            composingPillBorderPaint.strokeWidth = 1f * dp
            canvas.drawRoundRect(composingPillRect, radius, radius, composingPillBorderPaint)
            canvas.save()
            canvas.clipRect(px + padX, py, px + pillW - padX, py + pillH)
            val tx = if (textW > pillW - padX * 2f) px + pillW - padX - textW else px + padX
            canvas.drawText(composingText, tx, py + padY + baselineOffset, composingTextPaint)
            canvas.drawLine(px + padX, py + pillH - padY * 0.6f, px + pillW - padX, py + pillH - padY * 0.6f, composingUnderlinePaint)
            canvas.restore()
        }
    }

    private fun drawScrollbar(canvas: Canvas, snap: TerminalSnapshot, viewWidth: Int, viewHeight: Int) {
        if (snap.scrollTotal <= snap.scrollLen || snap.scrollTotal <= 0) return
        val viewH = viewHeight.toFloat()
        val thumbH = max(24f, viewH * (snap.scrollLen.toFloat() / snap.scrollTotal))
        val thumbY = (snap.scrollOffset.toFloat() / max(1, snap.scrollTotal - snap.scrollLen)) * (viewH - thumbH)
        scrollBarRect.set(viewWidth - 6f, thumbY, viewWidth - 1.5f, thumbY + thumbH)
        canvas.drawRoundRect(scrollBarRect, 2.5f, 2.5f, scrollBarPaint)
    }

    private fun drawGeometricTeardropHandles(
        canvas: Canvas, anchor: SelectionAnchorRect, viewWidth: Int, viewHeight: Int, dp: Float,
    ) {
        val lh = anchor.lineHeight
        val halfStem = 0.9f * dp
        val baseR = 6.5f * dp
        handleDropPaint.setShadowLayer(4f * dp, 0f, 1.5f * dp, 0xCC000000.toInt())

        drawSingleTeardrop(
            canvas = canvas, x = anchor.startX, rowTop = anchor.startY, lh = lh,
            halfStem = halfStem, r = if (anchor.isDragging && anchor.activeHandle == SelectionHandleHit.START) baseR * 1.12f else baseR,
            isStart = true, active = anchor.isDragging && anchor.activeHandle == SelectionHandleHit.START,
            viewW = viewWidth.toFloat(), viewH = viewHeight.toFloat(), dp = dp,
        )
        drawSingleTeardrop(
            canvas = canvas, x = anchor.endX, rowTop = anchor.endY, lh = lh,
            halfStem = halfStem, r = if (anchor.isDragging && anchor.activeHandle == SelectionHandleHit.END) baseR * 1.12f else baseR,
            isStart = false, active = anchor.isDragging && anchor.activeHandle == SelectionHandleHit.END,
            viewW = viewWidth.toFloat(), viewH = viewHeight.toFloat(), dp = dp,
        )
    }

    private fun drawSingleTeardrop(
        canvas: Canvas, x: Float, rowTop: Float, lh: Float, halfStem: Float,
        r: Float, isStart: Boolean, active: Boolean, viewW: Float, viewH: Float, dp: Float,
    ) {
        val stemX = x.coerceIn(halfStem, max(halfStem, viewW - halfStem))
        val flipUp = rowTop + lh + 2f * r > viewH && rowTop >= 2f * r
        val drawLeft = if (isStart) stemX >= 2f * r else stemX + 2f * r > viewW
        canvas.drawRoundRect(stemX - halfStem, rowTop, stemX + halfStem, rowTop + lh, halfStem, halfStem, handleStemPaint)
        handlePath.reset()
        val gradTop: Float
        val gradBot: Float
        val cx = if (drawLeft) stemX - r else stemX + r
        val cy: Float
        if (!flipUp) {
            val y = rowTop + lh
            cy = y + r; gradTop = y; gradBot = y + 2f * r
            handlePath.moveTo(stemX, y)
            if (drawLeft) {
                handlePath.lineTo(stemX, y + r)
                handleArcRect.set(stemX - 2f * r, y, stemX, y + 2f * r)
                handlePath.arcTo(handleArcRect, 0f, 270f, false)
            } else {
                handlePath.lineTo(stemX + r, y)
                handleArcRect.set(stemX, y, stemX + 2f * r, y + 2f * r)
                handlePath.arcTo(handleArcRect, 270f, 270f, false)
            }
        } else {
            val y = rowTop
            cy = y - r; gradTop = y - 2f * r; gradBot = y
            handlePath.moveTo(stemX, y)
            if (drawLeft) {
                handlePath.lineTo(stemX - r, y)
                handleArcRect.set(stemX - 2f * r, y - 2f * r, stemX, y)
                handlePath.arcTo(handleArcRect, 90f, 270f, false)
            } else {
                handlePath.lineTo(stemX, y - r)
                handleArcRect.set(stemX, y - 2f * r, stemX + 2f * r, y)
                handlePath.arcTo(handleArcRect, 180f, 270f, false)
            }
        }
        handlePath.close()
        if (active) canvas.drawCircle(cx, cy, 13.5f * dp, handleHaloPaint)
        handleDropPaint.shader = LinearGradient(0f, gradTop, 0f, gradBot, handleDropTopColor, handleDropBotColor, Shader.TileMode.CLAMP)
        canvas.drawPath(handlePath, handleDropPaint)
    }

    private fun applyTextTypeface(isBold: Boolean, isItalic: Boolean) {
        val key = (if (isBold) 1 else 0) or (if (isItalic) 2 else 0)
        if (key == appliedTypefaceKey) return
        appliedTypefaceKey = key
        textPaint.typeface = when (key) {
            3 -> boldItalicTypeface
            1 -> boldTypeface
            2 -> italicTypeface
            else -> Typeface.MONOSPACE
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

    companion object {
        internal data class NonAsciiGlyphFit(val drawOffsetX: Float, val uniformScale: Float)

        internal fun computeNonAsciiGlyphFit(spanW: Float, glyphW: Float, isWide: Boolean): NonAsciiGlyphFit {
            if (spanW <= 0f || glyphW <= 0f) return NonAsciiGlyphFit(0f, 1f)
            if (glyphW > spanW * 1.08f) {
                val scale = (spanW / glyphW).coerceIn(0.45f, 1f)
                val drawOffsetX = (spanW - glyphW) * 0.5f
                return NonAsciiGlyphFit(drawOffsetX, scale)
            }
            if (isWide) return NonAsciiGlyphFit(max(0f, (spanW - glyphW) * 0.5f), 1f)
            return NonAsciiGlyphFit(0f, 1f)
        }

        internal fun shouldDrawCellDecorations(flags: Int): Boolean =
            (flags and GhosttyNative.SNAP_FLAG_INVISIBLE) == 0

        @Suppress("UNUSED_PARAMETER")
        fun computeGridOriginY(snap: TerminalSnapshot?, viewHeight: Int, cellH: Float): Float = 0f

        fun computeCursorAnchorShiftY(
            snapRows: Int,
            cursorY: Int,
            isAltScreen: Boolean,
            isScrolledOffBottom: Boolean,
            hasSelection: Boolean,
            viewHeight: Int,
            cellH: Float,
            gridOriginY: Float = 0f,
        ): Float {
            if (isAltScreen || isScrolledOffBottom || hasSelection || viewHeight <= 0 || cellH <= 0f) return 0f
            if (cursorY !in 0 until snapRows) return 0f
            val cursorBottomY = gridOriginY + (cursorY + 1) * cellH
            return if (cursorBottomY > viewHeight) viewHeight.toFloat() - cursorBottomY else 0f
        }
    }
}
