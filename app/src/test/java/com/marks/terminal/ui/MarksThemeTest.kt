package com.marks.terminal.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.vt.TerminalTheme
import com.marks.terminal.vt.ThemeAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarksThemeTest {
    @Test
    fun colorTokens_matchMidnightHtmlSpecAndDynamicPalettes() {
        assertEquals(Color(0xFF000000), MarksTheme.terminal)
        assertEquals(Color(0xFF000000), MarksTheme.chrome)
        assertEquals(Color(0xFF0E0F11), MarksTheme.key)
        assertEquals(
            Color(TerminalTheme.mixArgb(0xFF0E0F11.toInt(), 0xFFE6E8EC.toInt(), 0.14f)),
            MarksTheme.keyPress,
        )
        assertEquals(Color(0xFF101113), MarksTheme.tabActive)
        assertEquals(Color(0xFF1C1D20), MarksTheme.divider)
        assertEquals(Color(0xFF5B9DFF), MarksTheme.accent)
        assertEquals(Color(0xFFE6E8EC), MarksTheme.text)
        assertEquals(
            Color(TerminalTheme.mixArgb(0xFFE6E8EC.toInt(), 0xFF000000.toInt(), 0.40f)),
            MarksTheme.textDim,
        )
        assertEquals(
            Color(TerminalTheme.mixArgb(0xFFE6E8EC.toInt(), 0xFF000000.toInt(), 0.10f)),
            MarksTheme.icon,
        )
        assertEquals(Color(0xFFE6E8EC), MarksTheme.keyLabel)

        val tokyoPalette = MarksPalette.from(ThemeAppearance(TerminalTheme.TOKYO_NIGHT))
        assertFalse(tokyoPalette.isLight)
        assertEquals(10.dp, tokyoPalette.cornerRadius)
        assertEquals(RoundedCornerShape(10.dp), tokyoPalette.shape)
        assertEquals(Color(0xFF1A1B26), tokyoPalette.terminal)
        assertEquals(Color(0xFF292E42), tokyoPalette.tabActive)
        assertEquals(Color(0xFF7AA2F7), tokyoPalette.accent)

        val paperPalette = MarksPalette.from(ThemeAppearance(TerminalTheme.PAPER, pureBlackOled = true))
        assertTrue(paperPalette.isLight)
        assertEquals(8.dp, paperPalette.cornerRadius)
        assertEquals(Color(0xFFFBFBFC), paperPalette.terminal)
        assertEquals(Color.White, paperPalette.surface)
        assertEquals(Color(0xFF0969DA), paperPalette.accent)
        assertEquals(Color.White, paperPalette.onAccent)
    }

    @Test
    fun dimensionAndExtraKeyTokens_matchLockedSpec() {
        assertEquals(8.dp, MarksTheme.cornerRadius)
        assertEquals(1.dp, MarksTheme.dividerThickness)
        assertEquals(8.dp, MarksTheme.extraKeysHorizontalPadding)
        assertEquals(8.dp, MarksTheme.extraKeysTopPadding)
        assertEquals(6.dp, MarksTheme.extraKeysGap)
        assertEquals(42.dp, MarksTheme.extraKeyHeight)
        assertEquals(12.sp, MarksTheme.extraKeyTextSize)
        assertEquals(15.sp, MarksTheme.extraKeyArrowSize)
        assertEquals(0.94f, MarksTheme.extraKeyPressScale, 0.0001f)
        assertEquals(120, MarksTheme.extraKeyPressDurationMs)
    }

    @Test
    fun sessionTabTokens_matchLockedLayoutSpec() {
        assertEquals(34.dp, MarksTheme.tabBarHeight)
        assertEquals(26.dp, MarksTheme.tabHeight)
        assertEquals(136.dp, MarksTheme.tabInactiveWidth)
        assertEquals(176.dp, MarksTheme.tabActiveWidth)
        assertEquals(14.dp, MarksTheme.tabStartPadding)
        assertEquals(13.sp, MarksTheme.tabTextSize)
        assertEquals(16.dp, MarksTheme.tabActionIconSize)
        assertEquals(Color(0xFF101113), MarksTheme.tabActiveBg)
        assertEquals(Color(0xFF1C1D20), MarksTheme.tabActiveBorder)
        assertEquals(0.5.dp, MarksTheme.tabBorderThickness)
    }

    @Test
    fun animationAndCloseTokens_matchLockedSpec() {
        assertEquals(CubicBezierEasing(0.3f, 0.9f, 0.3f, 1f), MarksTheme.tabWidthEasing)
        assertEquals(300, MarksTheme.tabWidthAnimDurationMs)
        assertEquals(200, MarksTheme.tabColorAnimDurationMs)
        assertEquals(0.96f, MarksTheme.tabPressScale, 0.0001f)
        assertEquals(120, MarksTheme.tabPressDurationMs)
        assertEquals(0.92f, MarksTheme.tabActionPressScale, 0.0001f)
        assertEquals(150, MarksTheme.tabActionPressDurationMs)
        assertEquals(90f, MarksTheme.tabAddRotateDeg, 0.0001f)
        assertEquals(250, MarksTheme.tabAddRotateDurationMs)
        assertEquals(26.dp, MarksTheme.tabCloseButtonSize)
        assertEquals(5.dp, MarksTheme.tabCloseEndMargin)
        assertEquals(11.dp, MarksTheme.tabCloseIconSize)
        assertEquals(1.8f, MarksTheme.tabCloseIconStrokeDp, 0.0001f)
        assertEquals(220, MarksTheme.tabCloseAnimDurationMs)
    }

    @Test
    fun chargingAndSurfaceTokens_matchMidnightSpec() {
        assertEquals(Color(0xFF5B9DFF).copy(alpha = 0.08f), MarksTheme.chargingFill)
        assertEquals(4000, MarksTheme.chargingCycleDurationMs)
        assertEquals(Color(0xFF0E0F11), MarksTheme.surface)
        assertEquals(Color(0xFF101113), MarksTheme.surfaceOverlay)
        assertEquals(Color(0xFF6FD08C), MarksTheme.success)
        assertEquals(Color(0xFFF26D6D), MarksTheme.danger)
        assertEquals(12.dp, MarksTheme.dialogCornerRadius)
        assertEquals(1.7f, MarksTheme.iconStrokeDp, 0.0001f)
        assertEquals(44.dp, MarksTheme.settingsHeaderHeight)
    }
}
