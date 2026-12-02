package com.marks.terminal.vt

import kotlin.math.pow
import kotlin.math.roundToInt

/** Cursor geometry exposed in Theme Settings and synced to libghostty-vt via DECSCUSR/default style. */
enum class CursorShape(
    val id: String,
    val label: String,
    val nativeStyle: Int,
) {
    BLOCK("block", "块", GhosttyNative.CURSOR_BLOCK),
    BAR("bar", "竖线", GhosttyNative.CURSOR_BAR),
    UNDERLINE("under", "下划线", GhosttyNative.CURSOR_UNDERLINE);

    companion object {
        fun fromId(id: String?): CursorShape? = entries.firstOrNull { it.id == id }
    }
}

/** Cursor animation effect synchronized across GhosttyTerminalView and ThemeSettingsScreen preview. */
enum class CursorEffect(
    val id: String,
    val label: String,
) {
    BLINK("blink", "闪烁"),
    BREATHE("breathe", "呼吸"),
    GLOW("glow", "光晕"),
    RAINBOW("rainbow", "七彩"),
    NONE("none", "静止");

    companion object {
        fun fromId(id: String?): CursorEffect? = entries.firstOrNull { it.id == id }
    }
}

/** Derived UI + VT color tokens computed from a [TerminalTheme] and optional [pureBlackOled] mode. */
data class ResolvedThemeTokens(
    val terminal: Int,
    val chrome: Int,
    val key: Int,
    val keyPress: Int,
    val tabActive: Int,
    val divider: Int,
    val accent: Int,
    val text: Int,
    val textDim: Int,
    val icon: Int,
    val selection: Int,
    val isLight: Boolean,
    val cornerRadiusDp: Int,
)

/**
 * Full-app preset terminal color scheme matching docs/MarkS 终端主题.html,
 * expanded to a complete 256-color xterm palette ([palette256]: 0..15 theme ANSI,
 * 16..231 6x6x6 RGB cube, 232..255 grayscale ramp) alongside 24-bit TrueColor.
 */
data class TerminalTheme(
    val id: String,
    val name: String,
    val isLight: Boolean,
    val cornerRadiusDp: Int,
    val defaultCursorShape: CursorShape,
    val defaultCursorEffect: CursorEffect,
    val background: Int,
    val key: Int,
    val tabActive: Int,
    val divider: Int,
    val accent: Int,
    val text: Int,
    val palette: List<Int>,
) {
    init {
        require(palette.size == 16) { "ANSI palette must have exactly 16 entries" }
    }

    val palette256: List<Int> = buildPalette256(palette)
    val foreground: Int get() = text
    val cursor: Int get() = accent
    val isLightBackground: Boolean get() = isLight

    /** Resolves derived UI/VT tokens, applying the OLED pure-black rule only on dark themes. */
    fun resolveTokens(pureBlackOled: Boolean = false): ResolvedThemeTokens {
        val useOled = pureBlackOled && !isLight
        val bg = if (useOled) 0xFF000000.toInt() else background
        val resolvedKey = if (useOled) mixArgb(bg, text, 0.06f) else key
        val resolvedKeyPress = mixArgb(resolvedKey, text, 0.14f)
        val resolvedTab = if (useOled) mixArgb(bg, text, 0.07f) else tabActive
        val resolvedDiv = if (useOled) mixArgb(bg, text, 0.12f) else divider
        val resolvedDim = mixArgb(text, bg, 0.40f)
        val resolvedIcon = mixArgb(text, bg, 0.10f)
        val resolvedSelection = (accent and 0x00FFFFFF) or (0x47 shl 24)
        return ResolvedThemeTokens(
            terminal = bg,
            chrome = bg,
            key = resolvedKey,
            keyPress = resolvedKeyPress,
            tabActive = resolvedTab,
            divider = resolvedDiv,
            accent = accent,
            text = text,
            textDim = resolvedDim,
            icon = resolvedIcon,
            selection = resolvedSelection,
            isLight = isLight,
            cornerRadiusDp = cornerRadiusDp,
        )
    }

    companion object {
        private const val BUILT_IN_ID_PREFIX = "builtin:"

        val MIDNIGHT: TerminalTheme = builtIn(
            id = "midnight",
            name = "Midnight",
            isLight = false,
            cornerRadiusDp = 8,
            defaultCursorShape = CursorShape.BLOCK,
            defaultCursorEffect = CursorEffect.BREATHE,
            bg = "000000",
            key = "0E0F11",
            tabActive = "101113",
            divider = "1C1D20",
            accent = "5B9DFF",
            text = "E6E8EC",
            "1A1D23", "F26D6D", "6FD08C", "F5C542", "5B9DFF", "C58AF9", "4FD1C5", "C9CED6",
            "4A515C", "FF8A8A", "8FE3A8", "FFD966", "85B8FF", "D9A8FF", "7DE3D8", "FFFFFF",
        )

        val TOKYO_NIGHT: TerminalTheme = builtIn(
            id = "tokyo-night",
            name = "Tokyo Night",
            isLight = false,
            cornerRadiusDp = 10,
            defaultCursorShape = CursorShape.BAR,
            defaultCursorEffect = CursorEffect.GLOW,
            bg = "1A1B26",
            key = "24283B",
            tabActive = "292E42",
            divider = "2F334D",
            accent = "7AA2F7",
            text = "C0CAF5",
            "15161E", "F7768E", "9ECE6A", "E0AF68", "7AA2F7", "BB9AF7", "7DCFFF", "A9B1D6",
            "414868", "F7768E", "9ECE6A", "E0AF68", "7AA2F7", "BB9AF7", "7DCFFF", "C0CAF5",
        )

        val PAPER: TerminalTheme = builtIn(
            id = "paper",
            name = "Paper（浅色）",
            isLight = true,
            cornerRadiusDp = 8,
            defaultCursorShape = CursorShape.BLOCK,
            defaultCursorEffect = CursorEffect.BLINK,
            bg = "FBFBFC",
            key = "E6E8EC",
            tabActive = "FFFFFF",
            divider = "D8DBE0",
            accent = "0969DA",
            text = "1F2328",
            "24292F", "CF222E", "116329", "9A6700", "0969DA", "8250DF", "1B7C83", "6E7781",
            "57606A", "A40E26", "1A7F37", "BF8700", "218BFF", "A475F9", "3192AA", "8C959F",
        )

        val DEFAULT: TerminalTheme = MIDNIGHT

        val BUILT_INS: List<TerminalTheme> = listOf(
            MIDNIGHT,
            TOKYO_NIGHT,
            PAPER,
        )

        fun resolve(id: String?): TerminalTheme =
            BUILT_INS.firstOrNull { it.id == id } ?: DEFAULT

        /**
         * Expands an ANSI 16-color palette into the full 256-color xterm palette:
         * - 0..15: theme base-16 ANSI colors
         * - 16..231: standard 6x6x6 RGB cube (levels 0x00, 0x5F, 0x87, 0xAF, 0xD7, 0xFF)
         * - 232..255: standard 24-step grayscale ramp (0x08..0xEE, step 10)
         */
        fun buildPalette256(base16: List<Int>): List<Int> {
            require(base16.size == 16) { "Base ANSI palette must have exactly 16 entries" }
            val levels = intArrayOf(0x00, 0x5F, 0x87, 0xAF, 0xD7, 0xFF)
            return List(256) { idx ->
                when {
                    idx < 16 -> base16[idx]
                    idx < 232 -> {
                        val c = idx - 16
                        val r = levels[c / 36]
                        val g = levels[(c / 6) % 6]
                        val b = levels[c % 6]
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    else -> {
                        val v = 8 + (idx - 232) * 10
                        (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                    }
                }
            }
        }

        /** True when [argb] is light enough that dark text/chrome reads better on it. */
        fun isLight(argb: Int): Boolean {
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            return 0.299 * r + 0.587 * g + 0.114 * b > 127.5
        }

        /** WCAG sRGB relative luminance in 0.0..1.0 (matches HTML swatch label threshold). */
        fun relativeLuminance(argb: Int): Double {
            fun lin(channel: Int): Double {
                val c = channel / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            val r = lin((argb shr 16) and 0xFF)
            val g = lin((argb shr 8) and 0xFF)
            val b = lin(argb and 0xFF)
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        /** Linear RGB interpolation between opaque colors [a] and [b] with weight [p] in 0..1. */
        fun mixArgb(a: Int, b: Int, p: Float): Int {
            val t = p.coerceIn(0f, 1f)
            val r = (((a shr 16) and 0xFF) * (1f - t) + ((b shr 16) and 0xFF) * t).roundToInt().coerceIn(0, 255)
            val g = (((a shr 8) and 0xFF) * (1f - t) + ((b shr 8) and 0xFF) * t).roundToInt().coerceIn(0, 255)
            val bl = ((a and 0xFF) * (1f - t) + (b and 0xFF) * t).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }

        private fun builtIn(
            id: String,
            name: String,
            isLight: Boolean,
            cornerRadiusDp: Int,
            defaultCursorShape: CursorShape,
            defaultCursorEffect: CursorEffect,
            bg: String,
            key: String,
            tabActive: String,
            divider: String,
            accent: String,
            text: String,
            vararg palette: String,
        ) = TerminalTheme(
            id = BUILT_IN_ID_PREFIX + id,
            name = name,
            isLight = isLight,
            cornerRadiusDp = cornerRadiusDp,
            defaultCursorShape = defaultCursorShape,
            defaultCursorEffect = defaultCursorEffect,
            background = argb(bg),
            key = argb(key),
            tabActive = argb(tabActive),
            divider = argb(divider),
            accent = argb(accent),
            text = argb(text),
            palette = palette.map(::argb),
        )

        private fun argb(hexNoHash: String): Int = (0xFF000000L or hexNoHash.toLong(16)).toInt()
    }
}

/** Complete user-facing appearance state rendered uniformly across VT canvas and Compose chrome. */
data class ThemeAppearance(
    val theme: TerminalTheme = TerminalTheme.DEFAULT,
    val cursorShape: CursorShape = theme.defaultCursorShape,
    val cursorEffect: CursorEffect = theme.defaultCursorEffect,
    val pureBlackOled: Boolean = false,
) {
    val tokens: ResolvedThemeTokens = theme.resolveTokens(pureBlackOled)
    val effectiveBackground: Int get() = tokens.terminal
}
