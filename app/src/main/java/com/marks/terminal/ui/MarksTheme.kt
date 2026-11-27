package com.marks.terminal.ui

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Locked MarkS UI design tokens and system animation scale reader.
 */
object MarksTheme {
    // Core color tokens
    val terminal = Color(0xFF000000)
    val chrome = Color(0xFF000000)
    val key = Color(0xFF0B0B0B)
    val keyPress = Color(0xFF1A1A1A)
    val tabActive = Color(0xFF141414)
    val divider = Color.White.copy(alpha = 0.06f)
    val accent = Color(0xFF5B9DFF)
    val text = Color(0xFFE6E8EC)
    val textDim = Color(0xFF7D8590)
    val icon = Color(0xFFA6ADB8)
    val keyLabel = Color(0xFFC9CED6)

    // Alpha derivatives & tab surface/border tokens
    val tabInactiveBg = Color.White.copy(alpha = 0.03f)
    val tabInactiveBorder = Color.White.copy(alpha = 0.03f)
    val tabActiveBg = Color(0xFF0E0E0E)
    val tabActiveBorder = Color.White.copy(alpha = 0.06f)
    val tabBorderThickness = 0.5.dp
    val closeButtonPress = Color.White.copy(alpha = 0.12f)
    val chargingFill = Color.White.copy(alpha = 0.04f)

    // Shared geometry
    val cornerRadius = 8.dp
    val shape = RoundedCornerShape(8.dp)
    val dividerThickness = 1.dp

    // ExtraKeysBar tokens
    val extraKeysHorizontalPadding = 8.dp
    val extraKeysTopPadding = 8.dp
    val extraKeysGap = 6.dp
    val extraKeyHeight = 42.dp
    val extraKeyTextSize = 12.sp
    val extraKeyArrowSize = 15.sp
    const val extraKeyPressScale = 0.94f
    const val extraKeyPressDurationMs = 120

    // SessionTabBar tokens
    val tabBarHeight = 34.dp
    val tabBarStartPadding = 8.dp
    val tabHeight = 26.dp
    val tabSpacing = 4.dp
    val tabStartPadding = 14.dp
    val tabInactiveWidth = 136.dp
    val tabActiveWidth = 176.dp
    val tabFadeWidth = 28.dp
    val tabTextSize = 13.sp
    val tabActionButtonSize = 40.dp
    val tabActionIconSize = 16.dp
    const val tabActionIconStrokeDp = 1.6f
    val tabCloseButtonSize = 26.dp
    val tabCloseEndMargin = 5.dp
    val tabCloseIconSize = 11.dp
    const val tabCloseIconStrokeDp = 1.8f

    val tabWidthEasing = CubicBezierEasing(0.3f, 0.9f, 0.3f, 1f)
    const val tabWidthAnimDurationMs = 300
    const val tabColorAnimDurationMs = 200
    const val tabPressScale = 0.96f
    const val tabPressDurationMs = 120
    const val tabActionPressScale = 0.92f
    const val tabActionPressDurationMs = 150
    const val tabAddRotateDeg = 90f
    const val tabAddRotateDurationMs = 250
    const val tabCloseAnimDurationMs = 220
    const val chargingCycleDurationMs = 4000
}

/**
 * Returns true when the global Android animator duration scale is greater than 0.
 */
fun isSystemAnimationEnabled(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) > 0f
    }.getOrDefault(true)

/**
 * Observes global animator duration scale so all UI animations disable when set to 0.
 */
@Composable
fun rememberAnimationsEnabled(): Boolean {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(isSystemAnimationEnabled(context)) }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = isSystemAnimationEnabled(context)
            }
        }
        val uri = runCatching {
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        }.getOrNull()
        if (uri != null) {
            runCatching { resolver.registerContentObserver(uri, false, observer) }
        }
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }
    return enabled
}
