package com.marks.terminal.vt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalThemeTest {
    @Test
    fun builtIns_haveThreePresetsMatchingHtmlDesignSpec() {
        val presets = TerminalTheme.BUILT_INS
        assertEquals(3, presets.size)
        assertEquals(
            listOf("builtin:midnight", "builtin:tokyo-night", "builtin:paper"),
            presets.map { it.id },
        )
        assertEquals(
            listOf("Midnight", "Tokyo Night", "Paper（浅色）"),
            presets.map { it.name },
        )

        for (theme in presets) {
            assertEquals("Palette size for ${theme.id}", 16, theme.palette.size)
            assertEquals(0xFF000000.toInt(), theme.foreground and 0xFF000000.toInt())
            assertEquals(0xFF000000.toInt(), theme.background and 0xFF000000.toInt())
            assertEquals(0xFF000000.toInt(), theme.cursor and 0xFF000000.toInt())
            for (c in theme.palette) {
                assertEquals(0xFF000000.toInt(), c and 0xFF000000.toInt())
            }
        }

        val mid = TerminalTheme.MIDNIGHT
        assertEquals(TerminalTheme.DEFAULT, mid)
        assertFalse(mid.isLightBackground)
        assertEquals(8, mid.cornerRadiusDp)
        assertEquals(CursorShape.BLOCK, mid.defaultCursorShape)
        assertEquals(CursorEffect.BREATHE, mid.defaultCursorEffect)
        assertEquals(0xFF000000.toInt(), mid.background)
        assertEquals(0xFF0E0F11.toInt(), mid.key)
        assertEquals(0xFF101113.toInt(), mid.tabActive)
        assertEquals(0xFF1C1D20.toInt(), mid.divider)
        assertEquals(0xFF5B9DFF.toInt(), mid.accent)
        assertEquals(0xFFE6E8EC.toInt(), mid.text)
        assertEquals(
            listOf(
                0xFF1A1D23.toInt(), 0xFFF26D6D.toInt(), 0xFF6FD08C.toInt(), 0xFFF5C542.toInt(),
                0xFF5B9DFF.toInt(), 0xFFC58AF9.toInt(), 0xFF4FD1C5.toInt(), 0xFFC9CED6.toInt(),
                0xFF4A515C.toInt(), 0xFFFF8A8A.toInt(), 0xFF8FE3A8.toInt(), 0xFFFFD966.toInt(),
                0xFF85B8FF.toInt(), 0xFFD9A8FF.toInt(), 0xFF7DE3D8.toInt(), 0xFFFFFFFF.toInt(),
            ),
            mid.palette,
        )

        val tokyo = TerminalTheme.TOKYO_NIGHT
        assertFalse(tokyo.isLightBackground)
        assertEquals(10, tokyo.cornerRadiusDp)
        assertEquals(CursorShape.BAR, tokyo.defaultCursorShape)
        assertEquals(CursorEffect.GLOW, tokyo.defaultCursorEffect)
        assertEquals(0xFF1A1B26.toInt(), tokyo.background)
        assertEquals(0xFF24283B.toInt(), tokyo.key)
        assertEquals(0xFF292E42.toInt(), tokyo.tabActive)
        assertEquals(0xFF2F334D.toInt(), tokyo.divider)
        assertEquals(0xFF7AA2F7.toInt(), tokyo.accent)
        assertEquals(0xFFC0CAF5.toInt(), tokyo.text)

        val paper = TerminalTheme.PAPER
        assertTrue(paper.isLightBackground)
        assertEquals(8, paper.cornerRadiusDp)
        assertEquals(CursorShape.BLOCK, paper.defaultCursorShape)
        assertEquals(CursorEffect.BLINK, paper.defaultCursorEffect)
        assertEquals(0xFFFBFBFC.toInt(), paper.background)
        assertEquals(0xFFE6E8EC.toInt(), paper.key)
        assertEquals(0xFFFFFFFF.toInt(), paper.tabActive)
        assertEquals(0xFFD8DBE0.toInt(), paper.divider)
        assertEquals(0xFF0969DA.toInt(), paper.accent)
        assertEquals(0xFF1F2328.toInt(), paper.text)
    }

    @Test
    fun resolveTokens_andOledPureBlackFormulaMatchHtmlSpec() {
        val tokyoNative = TerminalTheme.TOKYO_NIGHT.resolveTokens(pureBlackOled = false)
        assertEquals(0xFF1A1B26.toInt(), tokyoNative.terminal)
        assertEquals(0xFF24283B.toInt(), tokyoNative.key)
        assertEquals(0xFF292E42.toInt(), tokyoNative.tabActive)
        assertEquals(0xFF2F334D.toInt(), tokyoNative.divider)
        assertEquals(TerminalTheme.mixArgb(0xFF24283B.toInt(), 0xFFC0CAF5.toInt(), 0.14f), tokyoNative.keyPress)
        assertEquals(TerminalTheme.mixArgb(0xFFC0CAF5.toInt(), 0xFF1A1B26.toInt(), 0.40f), tokyoNative.textDim)
        assertEquals(TerminalTheme.mixArgb(0xFFC0CAF5.toInt(), 0xFF1A1B26.toInt(), 0.10f), tokyoNative.icon)
        assertEquals(0x477AA2F7, tokyoNative.selection)

        val tokyoOled = TerminalTheme.TOKYO_NIGHT.resolveTokens(pureBlackOled = true)
        assertEquals(0xFF000000.toInt(), tokyoOled.terminal)
        assertEquals(0xFF000000.toInt(), tokyoOled.chrome)
        assertEquals(TerminalTheme.mixArgb(0xFF000000.toInt(), 0xFFC0CAF5.toInt(), 0.06f), tokyoOled.key)
        assertEquals(TerminalTheme.mixArgb(0xFF000000.toInt(), 0xFFC0CAF5.toInt(), 0.07f), tokyoOled.tabActive)
        assertEquals(TerminalTheme.mixArgb(0xFF000000.toInt(), 0xFFC0CAF5.toInt(), 0.12f), tokyoOled.divider)
        assertEquals(TerminalTheme.mixArgb(0xFFC0CAF5.toInt(), 0xFF000000.toInt(), 0.40f), tokyoOled.textDim)
        assertEquals(TerminalTheme.mixArgb(0xFFC0CAF5.toInt(), 0xFF000000.toInt(), 0.10f), tokyoOled.icon)

        // Light themes never override to OLED black even when pureBlackOled is enabled
        val paperOled = TerminalTheme.PAPER.resolveTokens(pureBlackOled = true)
        assertTrue(paperOled.isLight)
        assertEquals(0xFFFBFBFC.toInt(), paperOled.terminal)
        assertEquals(0xFFFFFFFF.toInt(), paperOled.tabActive)
    }

    @Test
    fun resolveAndEnums_handleIdsAndLegacyFallbacksCleanly() {
        assertEquals(TerminalTheme.TOKYO_NIGHT, TerminalTheme.resolve("builtin:tokyo-night"))
        assertEquals(TerminalTheme.PAPER, TerminalTheme.resolve("builtin:paper"))
        assertEquals(TerminalTheme.MIDNIGHT, TerminalTheme.resolve(null))
        assertEquals(TerminalTheme.MIDNIGHT, TerminalTheme.resolve("builtin:marks"))
        assertEquals(TerminalTheme.MIDNIGHT, TerminalTheme.resolve("custom:Dracula"))

        assertEquals(CursorShape.BLOCK, CursorShape.fromId("block"))
        assertEquals(CursorShape.BAR, CursorShape.fromId("bar"))
        assertEquals(CursorShape.UNDERLINE, CursorShape.fromId("under"))
        assertNull(CursorShape.fromId("unknown"))

        assertEquals(CursorEffect.BLINK, CursorEffect.fromId("blink"))
        assertEquals(CursorEffect.BREATHE, CursorEffect.fromId("breathe"))
        assertEquals(CursorEffect.GLOW, CursorEffect.fromId("glow"))
        assertEquals(CursorEffect.RAINBOW, CursorEffect.fromId("rainbow"))
        assertEquals(CursorEffect.NONE, CursorEffect.fromId("none"))
        assertNull(CursorEffect.fromId("invalid"))

        assertFalse(TerminalTheme.isLight(0xFF000000.toInt()))
        assertTrue(TerminalTheme.isLight(0xFFFBFBFC.toInt()))
        assertTrue(TerminalTheme.relativeLuminance(0xFFFFFFFF.toInt()) > 0.4)
        assertFalse(TerminalTheme.relativeLuminance(0xFF1A1D23.toInt()) > 0.4)
    }

    @Test
    fun palette256_containsThemeBase16StandardCubeAndGrayscaleRamp() {
        for (theme in TerminalTheme.BUILT_INS) {
            val pal = theme.palette256
            assertEquals(256, pal.size)
            assertEquals(theme.palette, pal.subList(0, 16))
            assertEquals(0xFF000000.toInt(), pal[16])
            assertEquals(0xFF0000FF.toInt(), pal[21])
            assertEquals(0xFF00FF00.toInt(), pal[46])
            assertEquals(0xFF00FFFF.toInt(), pal[51])
            assertEquals(0xFFFF0000.toInt(), pal[196])
            assertEquals(0xFFFF8700.toInt(), pal[208])
            assertEquals(0xFFFFFF00.toInt(), pal[226])
            assertEquals(0xFFFFFFFF.toInt(), pal[231])
            assertEquals(0xFF080808.toInt(), pal[232])
            assertEquals(0xFF808080.toInt(), pal[244])
            assertEquals(0xFFEEEEEE.toInt(), pal[255])
            for (c in pal) {
                assertEquals(0xFF000000.toInt(), c and 0xFF000000.toInt())
            }
        }
    }
}
