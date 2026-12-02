package com.marks.terminal.ui

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.vt.TerminalTheme
import com.marks.terminal.vt.ThemeAppearance

/**
 * Full-app dynamic palette derived from [ThemeAppearance], synced across all Compose surfaces,
 * system bars, dialogs, and canvas chrome.
 */
data class MarksPalette(
    val terminal: Color,
    val chrome: Color,
    val key: Color,
    val keyPress: Color,
    val tabActive: Color,
    val divider: Color,
    val accent: Color,
    val text: Color,
    val textDim: Color,
    val icon: Color,
    val keyLabel: Color,
    val selection: Color,
    val cornerRadius: Dp,
    val shape: RoundedCornerShape,
    val dialogShape: RoundedCornerShape,
    val isLight: Boolean,
    val tabActiveBg: Color,
    val tabActiveBorder: Color,
    val tabInactiveBg: Color,
    val tabInactiveBorder: Color,
    val closeButtonPress: Color,
    val chargingFill: Color,
    val surface: Color,
    val surfaceOverlay: Color,
    val surfaceElevated: Color,
    val borderSubtle: Color,
    val borderStrong: Color,
    val accentSubtle: Color,
    val accentBorder: Color,
    val onAccent: Color,
    val success: Color,
    val danger: Color,
    val dangerSubtle: Color,
    val dangerBorder: Color,
) {
    companion object {
        fun from(appearance: ThemeAppearance): MarksPalette {
            val t = appearance.tokens
            val terminal = Color(t.terminal)
            val chrome = Color(t.chrome)
            val key = Color(t.key)
            val keyPress = Color(t.keyPress)
            val tabActive = Color(t.tabActive)
            val divider = Color(t.divider)
            val accent = Color(t.accent)
            val text = Color(t.text)
            val textDim = Color(t.textDim)
            val icon = Color(t.icon)
            val selection = Color(t.selection)
            val cornerRadius = t.cornerRadiusDp.dp
            val isLight = t.isLight
            val surface = if (isLight) Color.White else key
            val borderStrong = Color(
                TerminalTheme.mixArgb(t.divider, t.text, if (isLight) 0.18f else 0.14f),
            )
            val danger = Color(appearance.theme.palette[1])
            return MarksPalette(
                terminal = terminal,
                chrome = chrome,
                key = key,
                keyPress = keyPress,
                tabActive = tabActive,
                divider = divider,
                accent = accent,
                text = text,
                textDim = textDim,
                icon = icon,
                keyLabel = text,
                selection = selection,
                cornerRadius = cornerRadius,
                shape = RoundedCornerShape(cornerRadius),
                dialogShape = RoundedCornerShape((t.cornerRadiusDp + 4).dp),
                isLight = isLight,
                tabActiveBg = tabActive,
                tabActiveBorder = divider,
                tabInactiveBg = if (isLight) Color.Black.copy(alpha = 0.04f) else Color.White.copy(alpha = 0.03f),
                tabInactiveBorder = divider.copy(alpha = 0.55f),
                closeButtonPress = (if (isLight) Color.Black else Color.White).copy(alpha = 0.12f),
                chargingFill = accent.copy(alpha = if (isLight) 0.12f else 0.08f),
                surface = surface,
                surfaceOverlay = tabActive,
                surfaceElevated = keyPress,
                borderSubtle = divider,
                borderStrong = borderStrong,
                accentSubtle = accent.copy(alpha = if (isLight) 0.12f else 0.16f),
                accentBorder = accent.copy(alpha = if (isLight) 0.45f else 0.52f),
                onAccent = if (TerminalTheme.isLight(t.accent)) Color(0xFF111318) else Color.White,
                success = Color(appearance.theme.palette[2]),
                danger = danger,
                dangerSubtle = danger.copy(alpha = 0.14f),
                dangerBorder = danger.copy(alpha = 0.42f),
            )
        }
    }
}

val LocalMarksPalette = staticCompositionLocalOf {
    MarksPalette.from(ThemeAppearance())
}

/**
 * MarkS UI design tokens, geometry/animation specs, and dynamic Compose theme accessor.
 */
object MarksTheme {
    private val defaultPalette = MarksPalette.from(ThemeAppearance())

    val colors: MarksPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalMarksPalette.current

    // Default Midnight color tokens (used by non-composable utilities and unit tests)
    val terminal = defaultPalette.terminal
    val chrome = defaultPalette.chrome
    val key = defaultPalette.key
    val keyPress = defaultPalette.keyPress
    val tabActive = defaultPalette.tabActive
    val divider = defaultPalette.divider
    val accent = defaultPalette.accent
    val text = defaultPalette.text
    val textDim = defaultPalette.textDim
    val icon = defaultPalette.icon
    val keyLabel = defaultPalette.keyLabel

    // Alpha derivatives & tab surface/border tokens
    val tabInactiveBg = defaultPalette.tabInactiveBg
    val tabInactiveBorder = defaultPalette.tabInactiveBorder
    val tabActiveBg = defaultPalette.tabActiveBg
    val tabActiveBorder = defaultPalette.tabActiveBorder
    val tabBorderThickness = 0.5.dp
    val closeButtonPress = defaultPalette.closeButtonPress
    val chargingFill = defaultPalette.chargingFill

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

    // Extended surface, border, status, and dialog tokens
    val surface = defaultPalette.surface
    val surfaceOverlay = defaultPalette.surfaceOverlay
    val surfaceElevated = defaultPalette.surfaceElevated
    val borderSubtle = defaultPalette.borderSubtle
    val borderStrong = defaultPalette.borderStrong
    val accentSubtle = defaultPalette.accentSubtle
    val accentBorder = defaultPalette.accentBorder
    val success = defaultPalette.success
    val danger = defaultPalette.danger
    val dangerSubtle = defaultPalette.dangerSubtle
    val dangerBorder = defaultPalette.dangerBorder
    val dialogCornerRadius = 12.dp
    val dialogShape = RoundedCornerShape(dialogCornerRadius)
    const val iconStrokeDp = 1.7f
    val settingsHeaderHeight = 44.dp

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
 * Full-app Material3 theme wrapper synced to [ThemeAppearance] (supports dark and Paper light themes).
 */
@Composable
fun MarksMaterialTheme(
    appearance: ThemeAppearance = ThemeAppearance(),
    content: @Composable () -> Unit,
) {
    val palette = remember(appearance) { MarksPalette.from(appearance) }
    val colorScheme = remember(palette) {
        if (palette.isLight) {
            lightColorScheme(
                primary = palette.accent,
                onPrimary = palette.onAccent,
                background = palette.terminal,
                onBackground = palette.text,
                surface = palette.surfaceOverlay,
                onSurface = palette.text,
                surfaceVariant = palette.surfaceElevated,
                onSurfaceVariant = palette.textDim,
                surfaceContainer = palette.surfaceOverlay,
                surfaceContainerHigh = palette.surfaceElevated,
                outline = palette.borderStrong,
                outlineVariant = palette.borderSubtle,
                error = palette.danger,
                onError = Color.White,
            )
        } else {
            darkColorScheme(
                primary = palette.accent,
                onPrimary = palette.onAccent,
                background = palette.terminal,
                onBackground = palette.text,
                surface = palette.surfaceOverlay,
                onSurface = palette.text,
                surfaceVariant = palette.surfaceElevated,
                onSurfaceVariant = palette.textDim,
                surfaceContainer = palette.surfaceOverlay,
                surfaceContainerHigh = palette.surfaceElevated,
                outline = palette.borderStrong,
                outlineVariant = palette.borderSubtle,
                error = palette.danger,
                onError = palette.terminal,
            )
        }
    }
    CompositionLocalProvider(LocalMarksPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content,
        )
    }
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
