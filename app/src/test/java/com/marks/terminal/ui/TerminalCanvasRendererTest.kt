package com.marks.terminal.ui

import com.marks.terminal.ui.terminal.CursorEffectEvaluator
import com.marks.terminal.ui.terminal.RowDirtyTracker
import com.marks.terminal.ui.terminal.TerminalCanvasRenderer
import com.marks.terminal.ui.terminal.WideGlyphWidthCache
import com.marks.terminal.vt.CursorEffect
import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.TerminalTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalCanvasRendererTest {
    @Test
    fun shouldDrawCellDecorations_suppressesInvisibleCellsEvenWithUnderlineAndStrike() {
        val visibleUl = (1 shl GhosttyNative.SNAP_FLAG_UL_SHIFT) or GhosttyNative.SNAP_FLAG_OVERLINE
        assertTrue(TerminalCanvasRenderer.shouldDrawCellDecorations(visibleUl))

        val concealedOnly = GhosttyNative.SNAP_FLAG_INVISIBLE
        assertFalse(TerminalCanvasRenderer.shouldDrawCellDecorations(concealedOnly))

        val concealedWithDecors = GhosttyNative.SNAP_FLAG_INVISIBLE or
            (1 shl GhosttyNative.SNAP_FLAG_UL_SHIFT) or
            GhosttyNative.SNAP_FLAG_STRIKETHROUGH or
            GhosttyNative.SNAP_FLAG_OVERLINE
        assertFalse(TerminalCanvasRenderer.shouldDrawCellDecorations(concealedWithDecors))
    }

    @Test
    fun wideGlyphWidthCache_cachesHitsSeparatesStylesResetsOnTextSizeAndEvictsAtLoad() {
        val cache = WideGlyphWidthCache(capacityPow2 = 16)
        cache.ensureTextSize(34f)
        var measureCalls = 0

        // Miss -> measure once, then hit
        val w1 = cache.getOrMeasure('你'.code, styleBits = 0) {
            measureCalls++
            40.5f
        }
        val w1Hit = cache.getOrMeasure('你'.code, styleBits = 0) {
            measureCalls++
            999f
        }
        assertEquals(40.5f, w1, 0.001f)
        assertEquals(40.5f, w1Hit, 0.001f)
        assertEquals(1, measureCalls)

        // Bold / italic / bold-italic entries for the same codepoint remain separate
        val wBold = cache.getOrMeasure('你'.code, styleBits = 1) { measureCalls++; 42.0f }
        val wItalic = cache.getOrMeasure('你'.code, styleBits = 2) { measureCalls++; 41.0f }
        val wBoldItalic = cache.getOrMeasure('你'.code, styleBits = 3) { measureCalls++; 43.0f }
        assertEquals(42.0f, wBold, 0.001f)
        assertEquals(41.0f, wItalic, 0.001f)
        assertEquals(43.0f, wBoldItalic, 0.001f)
        assertEquals(4, measureCalls)

        // Changing textSize clears previous cached advances
        cache.ensureTextSize(36f)
        val wNewSize = cache.getOrMeasure('你'.code, styleBits = 0) { measureCalls++; 44.0f }
        assertEquals(44.0f, wNewSize, 0.001f)
        assertEquals(5, measureCalls)

        // Filling past 75% of 16 slots (12 entries) clears cleanly without probe loops or stale hits
        for (i in 0 until 20) {
            val cp = 0x4E00 + i
            val measured = cache.getOrMeasure(cp, styleBits = 0) { measureCalls++; 30f + i }
            assertEquals(30f + i, measured, 0.001f)
        }
        val afterEvict = cache.getOrMeasure('你'.code, styleBits = 0) { measureCalls++; 45.0f }
        assertEquals(45.0f, afterEvict, 0.001f)
    }

    @Test
    fun computeNonAsciiGlyphFit_centersWideGlyphsAndScalesOversizedSymbolsWithoutDistortion() {
        // Normal narrow non-ASCII glyph fits without scaling or offset
        val normalNarrow = TerminalCanvasRenderer.computeNonAsciiGlyphFit(spanW = 15f, glyphW = 15f, isWide = false)
        assertEquals(0f, normalNarrow.drawOffsetX, 0.001f)
        assertEquals(1f, normalNarrow.uniformScale, 0.001f)

        // Slight tolerance up to 1.08x avoids unnecessary scaling
        val slightNarrow = TerminalCanvasRenderer.computeNonAsciiGlyphFit(spanW = 15f, glyphW = 16.0f, isWide = false)
        assertEquals(1f, slightNarrow.uniformScale, 0.001f)

        // Oversized narrow symbol (e.g. '●' 22.5px in 15px cell) scales uniformly (~0.667x) and centers at negative left offset
        val oversizedBullet = TerminalCanvasRenderer.computeNonAsciiGlyphFit(spanW = 15f, glyphW = 22.5f, isWide = false)
        assertEquals(15f / 22.5f, oversizedBullet.uniformScale, 0.001f)
        assertEquals(-3.75f, oversizedBullet.drawOffsetX, 0.001f)

        // Normal wide CJK glyph within 2x span centers inside 2 cells without scaling
        val normalWide = TerminalCanvasRenderer.computeNonAsciiGlyphFit(spanW = 30f, glyphW = 25f, isWide = true)
        assertEquals(2.5f, normalWide.drawOffsetX, 0.001f)
        assertEquals(1f, normalWide.uniformScale, 0.001f)

        // Oversized wide glyph scales uniformly
        val oversizedWide = TerminalCanvasRenderer.computeNonAsciiGlyphFit(spanW = 30f, glyphW = 45f, isWide = true)
        assertEquals(30f / 45f, oversizedWide.uniformScale, 0.001f)
        assertEquals(-7.5f, oversizedWide.drawOffsetX, 0.001f)

        // Zero-width guard never divides by zero
        val zeroSpan = TerminalCanvasRenderer.computeNonAsciiGlyphFit(spanW = 0f, glyphW = 10f, isWide = false)
        assertEquals(0f, zeroSpan.drawOffsetX, 0.001f)
        assertEquals(1f, zeroSpan.uniformScale, 0.001f)
    }

    @Test
    fun rowDirtyTracker_tracksPartialUpdatesPreservesOffscreenDirtyAndInvalidatesOnChange() {
        val tracker = RowDirtyTracker()

        fun sync(
            cols: Int = 40,
            rows: Int = 5,
            cellW: Float = 18f,
            cellH: Float = 36f,
            textSize: Float = 34f,
            defBg: Int = 0xFF000000.toInt(),
            defFg: Int = 0xFFE2E6ED.toInt(),
            scrollOffset: Int = 0,
            scrollTotal: Int = 5,
            isAltScreen: Boolean = false,
            version: Long,
            dirty: Int,
            dirtyRows: Set<Int> = emptySet(),
        ): Boolean = tracker.syncForCachedDraw(
            cols = cols,
            rows = rows,
            cellW = cellW,
            cellH = cellH,
            textSize = textSize,
            defBg = defBg,
            defFg = defFg,
            scrollOffset = scrollOffset,
            scrollTotal = scrollTotal,
            isAltScreen = isAltScreen,
            snapshotVersion = version,
            snapDirty = dirty,
        ) { r -> r in dirtyRows }

        // Initial draw -> rowsChanged=true, all rows dirty
        assertTrue(sync(version = 1L, dirty = 2))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        // Mark rows 0..3 clean, leave row 4 dirty (simulating off-screen row)
        for (r in 0..3) tracker.markClean(r)

        // Same version -> no new dirty rows, off-screen row 4 remains dirty
        assertFalse(sync(version = 1L, dirty = 0))
        for (r in 0..3) assertFalse(tracker.isDirty(r))
        assertTrue(tracker.isDirty(4))

        // Partial update (version + 1, dirty=1) -> marks only row 1, keeps row 4 dirty
        assertFalse(sync(version = 2L, dirty = 1, dirtyRows = setOf(1)))
        assertFalse(tracker.isDirty(0))
        assertTrue(tracker.isDirty(1))
        assertFalse(tracker.isDirty(2))
        assertFalse(tracker.isDirty(3))
        assertTrue(tracker.isDirty(4))
        tracker.markClean(1)
        tracker.markClean(4)

        // Full dirty (dirty=2) -> marks all rows dirty
        assertFalse(sync(version = 3L, dirty = 2))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        for (r in 0 until 5) tracker.markClean(r)

        // Skipped version (3 -> 5) -> marks all rows dirty
        assertFalse(sync(version = 5L, dirty = 1, dirtyRows = setOf(2)))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        for (r in 0 until 5) tracker.markClean(r)

        // Scroll offset change -> marks all rows dirty
        assertFalse(sync(version = 5L, dirty = 0, scrollOffset = 1))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        for (r in 0 until 5) tracker.markClean(r)

        // Scroll total change -> marks all rows dirty
        assertFalse(sync(version = 5L, dirty = 0, scrollOffset = 1, scrollTotal = 6))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        for (r in 0 until 5) tracker.markClean(r)

        // Alt-screen change -> marks all rows dirty
        assertFalse(sync(version = 5L, dirty = 0, scrollOffset = 1, scrollTotal = 6, isAltScreen = true))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        for (r in 0 until 5) tracker.markClean(r)

        // Explicit invalidate -> marks all rows dirty
        tracker.invalidate()
        assertFalse(sync(version = 5L, dirty = 0, scrollOffset = 1, scrollTotal = 6, isAltScreen = true))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))
        for (r in 0 until 5) tracker.markClean(r)

        // Non-cached selection draw -> marks all rows dirty when returning to cached draw
        tracker.markNonCachedDraw(hasSelection = true)
        assertFalse(sync(version = 5L, dirty = 0, scrollOffset = 1, scrollTotal = 6, isAltScreen = true))
        for (r in 0 until 5) assertTrue(tracker.isDirty(r))

        // Dimension change (rows 5 -> 6) -> rowsChanged=true and all rows dirty
        assertTrue(sync(rows = 6, version = 5L, dirty = 0, scrollOffset = 1, scrollTotal = 6, isAltScreen = true))
        assertEquals(6, tracker.rowDirty.size)
        for (r in 0 until 6) assertTrue(tracker.isDirty(r))
    }

    @Test
    fun cursorEffectEvaluator_producesExpectedAlphaColorAndGlowAcrossAllEffects() {
        val accent = TerminalTheme.MIDNIGHT.accent
        val palette = TerminalTheme.MIDNIGHT.palette

        val staticState = CursorEffectEvaluator.evaluate(CursorEffect.NONE, 1234L, accent, palette)
        assertEquals(accent, staticState.colorArgb)
        assertEquals(1f, staticState.alpha, 0.001f)
        assertEquals(0f, staticState.glowRadiusDp, 0.001f)

        val blinkOn = CursorEffectEvaluator.evaluate(CursorEffect.BLINK, 100L, accent, palette)
        val blinkOff = CursorEffectEvaluator.evaluate(CursorEffect.BLINK, 700L, accent, palette)
        assertEquals(1f, blinkOn.alpha, 0.001f)
        assertEquals(0f, blinkOff.alpha, 0.001f)

        val breathePeak = CursorEffectEvaluator.evaluate(CursorEffect.BREATHE, 0L, accent, palette)
        val breatheTrough = CursorEffectEvaluator.evaluate(CursorEffect.BREATHE, 1200L, accent, palette)
        assertEquals(1f, breathePeak.alpha, 0.001f)
        assertEquals(0.2f, breatheTrough.alpha, 0.001f)

        val glowMin = CursorEffectEvaluator.evaluate(CursorEffect.GLOW, 0L, accent, palette)
        val glowMax = CursorEffectEvaluator.evaluate(CursorEffect.GLOW, 1800L, accent, palette)
        assertEquals(1f, glowMin.glowRadiusDp, 0.001f)
        assertEquals(14f, glowMax.glowRadiusDp, 0.001f)

        val rainbow0 = CursorEffectEvaluator.evaluate(CursorEffect.RAINBOW, 0L, accent, palette)
        val rainbowMid = CursorEffectEvaluator.evaluate(CursorEffect.RAINBOW, 3500L, accent, palette)
        assertEquals(palette[9], rainbow0.colorArgb)
        assertEquals(palette[14], rainbowMid.colorArgb)
        assertNotEquals(rainbow0.colorArgb, rainbowMid.colorArgb)
        assertEquals(10f, rainbow0.glowRadiusDp, 0.001f)
    }
}
