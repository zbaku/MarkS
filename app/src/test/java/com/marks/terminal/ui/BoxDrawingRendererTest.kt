package com.marks.terminal.ui

import com.marks.terminal.ui.terminal.BoxDrawingRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoxDrawingRendererTest {
    @Test
    fun isProcedural_matchesBoxDrawingBlocksAndBrailleOnly() {
        assertTrue(BoxDrawingRenderer.isProcedural(0x2500)) // ─
        assertTrue(BoxDrawingRenderer.isProcedural(0x256D)) // ╭
        assertTrue(BoxDrawingRenderer.isProcedural(0x2588)) // █
        assertTrue(BoxDrawingRenderer.isProcedural(0x259F)) // ▟
        assertTrue(BoxDrawingRenderer.isProcedural(0x2800)) // ⠀
        assertTrue(BoxDrawingRenderer.isProcedural(0x28FF)) // ⣿
        assertFalse(BoxDrawingRenderer.isProcedural('A'.code))
        assertFalse(BoxDrawingRenderer.isProcedural(0x4E2D)) // 中
    }

    @Test
    fun boxMask_encodesLightHeavyDoubleArmsAccurately() {
        val cross = BoxDrawingRenderer.boxMask(0x253C) // ┼
        assertEquals(BoxDrawingRenderer.ARM_LIGHT, cross and 3)
        assertEquals(BoxDrawingRenderer.ARM_LIGHT, (cross ushr 2) and 3)
        assertEquals(BoxDrawingRenderer.ARM_LIGHT, (cross ushr 4) and 3)
        assertEquals(BoxDrawingRenderer.ARM_LIGHT, (cross ushr 6) and 3)

        val dblCorner = BoxDrawingRenderer.boxMask(0x2554) // ╔
        assertEquals(BoxDrawingRenderer.ARM_NONE, dblCorner and 3)
        assertEquals(BoxDrawingRenderer.ARM_DOUBLE, (dblCorner ushr 2) and 3)
        assertEquals(BoxDrawingRenderer.ARM_NONE, (dblCorner ushr 4) and 3)
        assertEquals(BoxDrawingRenderer.ARM_DOUBLE, (dblCorner ushr 6) and 3)
    }

    @Test
    fun brailleDotActive_mapsAll8BitsTo2x4Grid() {
        // U+280B = bits 0, 1, 3 (dots 1, 2, 4) -> ⠋
        val cp = 0x280B
        assertTrue(BoxDrawingRenderer.brailleDotActive(cp, 0, 0))
        assertTrue(BoxDrawingRenderer.brailleDotActive(cp, 0, 1))
        assertFalse(BoxDrawingRenderer.brailleDotActive(cp, 0, 2))
        assertTrue(BoxDrawingRenderer.brailleDotActive(cp, 1, 0))
        assertFalse(BoxDrawingRenderer.brailleDotActive(cp, 1, 1))
        assertFalse(BoxDrawingRenderer.brailleDotActive(cp, 0, 3))
        assertFalse(BoxDrawingRenderer.brailleDotActive(cp, 1, 3))
    }
}
