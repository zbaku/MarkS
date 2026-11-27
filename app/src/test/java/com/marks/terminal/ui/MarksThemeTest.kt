package com.marks.terminal.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

class MarksThemeTest {
    @Test
    fun colorTokens_matchExactLockedHexPalette() {
        assertEquals(Color(0xFF000000), MarksTheme.terminal)
        assertEquals(Color(0xFF000000), MarksTheme.chrome)
        assertEquals(Color(0xFF0B0B0B), MarksTheme.key)
        assertEquals(Color(0xFF1A1A1A), MarksTheme.keyPress)
        assertEquals(Color(0xFF141414), MarksTheme.tabActive)
        assertEquals(Color.White.copy(alpha = 0.06f), MarksTheme.divider)
        assertEquals(Color(0xFF5B9DFF), MarksTheme.accent)
        assertEquals(Color(0xFFE6E8EC), MarksTheme.text)
        assertEquals(Color(0xFF7D8590), MarksTheme.textDim)
        assertEquals(Color(0xFFA6ADB8), MarksTheme.icon)
        assertEquals(Color(0xFFC9CED6), MarksTheme.keyLabel)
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
    fun sessionTabTokens_matchFlatUltraFaintSpec() {
        assertEquals(34.dp, MarksTheme.tabBarHeight)
        assertEquals(26.dp, MarksTheme.tabHeight)
        assertEquals(136.dp, MarksTheme.tabInactiveWidth)
        assertEquals(176.dp, MarksTheme.tabActiveWidth)
        assertEquals(14.dp, MarksTheme.tabStartPadding)
        assertEquals(13.sp, MarksTheme.tabTextSize)
        assertEquals(16.dp, MarksTheme.tabActionIconSize)
        assertEquals(Color(0xFF0E0E0E), MarksTheme.tabActiveBg)
        assertEquals(Color.White.copy(alpha = 0.03f), MarksTheme.tabInactiveBg)
        assertEquals(Color.White.copy(alpha = 0.03f), MarksTheme.tabInactiveBorder)
        assertEquals(Color.White.copy(alpha = 0.06f), MarksTheme.tabActiveBorder)
        assertEquals(0.5.dp, MarksTheme.tabBorderThickness)
    }

    @Test
    fun step3AnimationAndCloseTokens_matchLockedSpec() {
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
    fun step4ChargingTokens_matchLockedSpec() {
        assertEquals(Color.White.copy(alpha = 0.04f), MarksTheme.chargingFill)
        assertEquals(4000, MarksTheme.chargingCycleDurationMs)
    }
}
