package com.marks.terminal.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.ui.terminal.CursorEffectEvaluator
import com.marks.terminal.ui.terminal.CursorVisualState
import com.marks.terminal.vt.CursorEffect
import com.marks.terminal.vt.CursorShape
import com.marks.terminal.vt.TerminalTheme
import com.marks.terminal.vt.ThemeAppearance
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

/**
 * Computes the live animated [CursorVisualState] for Compose previews in Settings/ThemeSettings,
 * automatically pausing when animations or cursor effects are disabled.
 */
@Composable
fun rememberLiveCursorVisual(appearance: ThemeAppearance): CursorVisualState {
    val animationsEnabled = rememberAnimationsEnabled()
    val effectiveEffect = if (animationsEnabled) appearance.cursorEffect else CursorEffect.NONE
    var elapsedMs by remember(appearance.theme.id, effectiveEffect, appearance.tokens.accent) {
        mutableLongStateOf(0L)
    }

    LaunchedEffect(appearance.theme.id, effectiveEffect, appearance.tokens.accent) {
        if (effectiveEffect == CursorEffect.NONE) {
            elapsedMs = 0L
            return@LaunchedEffect
        }
        if (effectiveEffect == CursorEffect.BLINK) {
            elapsedMs = 0L
            while (isActive) {
                delay(550L)
                elapsedMs += 550L
            }
        } else {
            val startNanos = withFrameNanos { it }
            while (isActive) {
                withFrameNanos { now ->
                    elapsedMs = ((now - startNanos) / 1_000_000L).coerceAtLeast(0L)
                }
            }
        }
    }

    return CursorEffectEvaluator.evaluate(
        effect = effectiveEffect,
        elapsedMs = elapsedMs,
        accentArgb = appearance.tokens.accent,
        palette16 = appearance.theme.palette,
    )
}

/**
 * Full-screen Theme Studio faithfully implementing docs/MarkS 终端主题.html:
 * 3 preset themes, full-app live phone preview, cursor shape & effect, and OLED black mode.
 */
@Composable
fun ThemeSettingsScreen(
    appearance: ThemeAppearance,
    onSelectTheme: (TerminalTheme) -> Unit,
    onSelectCursorShape: (CursorShape) -> Unit,
    onSelectCursorEffect: (CursorEffect) -> Unit,
    onTogglePureBlackOled: (Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)

    val colors = MarksTheme.colors
    val cursorVisual = rememberLiveCursorVisual(appearance)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.terminal)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // 44dp Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(MarksTheme.settingsHeaderHeight)
                .padding(start = 6.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MarksIconButton(
                icon = MarksIconKind.Back,
                contentDescription = "返回设置",
                onClick = onBack,
            )
            Text(
                text = "终端主题",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.text,
            )
        }

        MarksDivider()

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 14.dp),
        ) {
            Text(
                text = "3 套主题，点选切换，整套界面、ANSI 色板和光标同步变化。",
                fontSize = 12.5.sp,
                color = colors.textDim,
                modifier = Modifier.padding(bottom = 14.dp),
            )

            ThemeSectionHeading("主题")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                for (preset in TerminalTheme.BUILT_INS) {
                    val selected = preset.id == appearance.theme.id
                    ThemePresetChip(
                        theme = preset,
                        selected = selected,
                        onClick = { onSelectTheme(preset) },
                    )
                }
            }

            LivePhoneThemePreview(
                appearance = appearance,
                cursorVisual = cursorVisual,
            )

            ThemeSectionHeading("光标形状", topPadding = 18.dp)
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (shape in CursorShape.entries) {
                    OptionChip(
                        label = shape.label,
                        selected = shape == appearance.cursorShape,
                        onClick = { onSelectCursorShape(shape) },
                    )
                }
            }

            ThemeSectionHeading("光标动效", topPadding = 16.dp)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (effect in CursorEffect.entries) {
                    OptionChip(
                        label = effect.label,
                        selected = effect == appearance.cursorEffect,
                        onClick = { onSelectCursorEffect(effect) },
                    )
                }
            }

            ThemeSectionHeading("背景", topPadding = 16.dp)
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val oledSupported = !appearance.theme.isLight
                OptionChip(
                    label = "纯黑底（OLED）",
                    selected = oledSupported && appearance.pureBlackOled,
                    enabled = oledSupported,
                    onClick = { onTogglePureBlackOled(true) },
                )
                OptionChip(
                    label = "主题原色底",
                    selected = !oledSupported || !appearance.pureBlackOled,
                    onClick = { onTogglePureBlackOled(false) },
                )
            }
            if (appearance.theme.isLight) {
                Text(
                    text = "浅色主题固定使用纸白底色。",
                    fontSize = 11.sp,
                    color = colors.textDim,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ThemeSectionHeading(
    title: String,
    topPadding: Dp = 0.dp,
) {
    Text(
        text = title,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = MarksTheme.colors.textDim,
        modifier = Modifier.padding(top = topPadding, bottom = 8.dp),
    )
}

@Composable
private fun ThemePresetChip(
    theme: TerminalTheme,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MarksTheme.colors
    val borderColor = if (selected) colors.accent else colors.divider
    val borderWidth = if (selected) 1.5.dp else 0.75.dp
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surface)
            .border(borderWidth, borderColor, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
    ) {
        val swatchColors = listOf(
            Color(theme.background),
            Color(theme.accent),
            Color(theme.palette[1]),
            Color(theme.palette[2]),
        )
        Row(horizontalArrangement = Arrangement.spacedBy((-2.5).dp)) {
            for (c in swatchColors) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(c)
                        .border(0.75.dp, colors.divider, CircleShape),
                )
            }
        }
        Text(
            text = theme.name,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = colors.text,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun OptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = MarksTheme.colors
    val borderColor = if (selected && enabled) colors.accent else colors.divider
    val borderWidth = if (selected && enabled) 1.5.dp else 0.75.dp
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(36.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surface)
            .border(borderWidth, borderColor, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = colors.text,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun LivePhoneThemePreview(
    appearance: ThemeAppearance,
    cursorVisual: CursorVisualState,
) {
    val t = appearance.tokens
    val pal = appearance.theme.palette
    val chromeBg = Color(t.chrome)
    val termBg = Color(t.terminal)
    val tabBg = Color(t.tabActive)
    val divCol = Color(t.divider)
    val iconCol = Color(t.icon)
    val fgCol = Color(t.text)
    val selBg = Color(t.selection)
    val keyBg = Color(t.key)
    val itemRadius = RoundedCornerShape(t.cornerRadiusDp.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(termBg)
            .border(0.75.dp, divCol, RoundedCornerShape(14.dp)),
    ) {
        // Mini Tab Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .background(chromeBg)
                .padding(start = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(156.dp)
                    .height(26.dp)
                    .clip(itemRadius)
                    .background(tabBg)
                    .border(0.75.dp, divCol, itemRadius),
            ) {
                Text(
                    text = "MarkS",
                    fontSize = 12.5.sp,
                    color = fgCol,
                    modifier = Modifier.align(Alignment.Center),
                    maxLines = 1,
                )
                MarksVectorIcon(
                    kind = MarksIconKind.Close,
                    tint = iconCol,
                    size = 10.dp,
                    strokeWidthDp = 1.6f,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 9.dp),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(34.dp),
            ) {
                MarksVectorIcon(kind = MarksIconKind.Plus, tint = iconCol, size = 14.dp)
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(34.dp),
            ) {
                MarksVectorIcon(kind = MarksIconKind.MoreVert, tint = iconCol, size = 14.dp)
            }
        }

        // Mini Terminal Output mirroring docs/MarkS 终端主题.html lines 117-129
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(termBg)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            val lineHeight = 16.5.sp
            val fontSize = 11.sp
            val p = pal.map { Color(it) }

            @Composable
            fun PromptLine(cmd: @Composable () -> Unit) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = p[10], fontWeight = FontWeight.Bold)) { append("root@localhost") }
                            withStyle(SpanStyle(color = fgCol)) { append(":") }
                            withStyle(SpanStyle(color = p[12], fontWeight = FontWeight.Bold)) { append("~") }
                            withStyle(SpanStyle(color = fgCol)) { append("# ") }
                        },
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                    cmd()
                }
            }

            fun styledLine(text: androidx.compose.ui.text.AnnotatedString) = text

            PromptLine {
                Text("ls --color", fontSize = fontSize, lineHeight = lineHeight, fontFamily = FontFamily.Monospace, color = fgCol, maxLines = 1)
            }
            Text(
                text = styledLine(
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = p[12], fontWeight = FontWeight.Bold)) { append("bin  docs  ") }
                        withStyle(SpanStyle(color = p[10])) { append("run.sh  ") }
                        withStyle(SpanStyle(color = p[9])) { append("logs.tar.gz  ") }
                        withStyle(SpanStyle(color = p[14])) { append("notes") }
                    },
                ),
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            PromptLine {
                Text("git status -s", fontSize = fontSize, lineHeight = lineHeight, fontFamily = FontFamily.Monospace, color = fgCol, maxLines = 1)
            }
            Text(
                text = buildAnnotatedString {
                    append(" ")
                    withStyle(SpanStyle(color = p[1])) { append("M") }
                    withStyle(SpanStyle(color = fgCol)) { append(" app/Tab.kt") }
                },
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = p[2])) { append("A") }
                    withStyle(SpanStyle(color = fgCol)) { append("  Theme.kt") }
                },
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = p[1])) { append("??") }
                    withStyle(SpanStyle(color = fgCol)) { append(" notes.md") }
                },
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )

            PromptLine {
                Text("./build.sh", fontSize = fontSize, lineHeight = lineHeight, fontFamily = FontFamily.Monospace, color = fgCol, maxLines = 1)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.height(16.5.dp),
            ) {
                Text(
                    text = "[",
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontFamily = FontFamily.Monospace,
                    color = p[3],
                    maxLines = 1,
                )
                Canvas(modifier = Modifier.width(96.dp).height(10.5.dp)) {
                    val splitX = (size.width * 10f / 14f).roundToInt().toFloat()
                    drawRect(
                        color = p[2],
                        topLeft = Offset.Zero,
                        size = Size(splitX, size.height),
                    )
                    drawRect(
                        color = p[8].copy(alpha = 0.30f),
                        topLeft = Offset(splitX, 0f),
                        size = Size(size.width - splitX, size.height),
                    )
                }
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = p[3])) { append("]") }
                        withStyle(SpanStyle(color = fgCol)) { append(" 71%") }
                    },
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = p[3])) { append("warning") }
                    withStyle(SpanStyle(color = fgCol)) { append(": deprecated API") }
                },
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = p[1])) { append("error") }
                    withStyle(SpanStyle(color = fgCol)) { append(": missing symbol") }
                },
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = p[2])) { append("ok") }
                    withStyle(SpanStyle(color = fgCol)) { append(" 24 passed") }
                },
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )

            PreviewAnsiColorBar("标准", p.subList(0, 8), fgCol, fontSize, lineHeight)
            PreviewAnsiColorBar("高亮", p.subList(8, 16), fgCol, fontSize, lineHeight)

            PromptLine {
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = fgCol)) { append("man ") }
                        withStyle(SpanStyle(color = fgCol, background = selBg)) { append("marks-doctor") }
                    },
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }

            PromptLine {
                LiveCursorGlyph(
                    shape = appearance.cursorShape,
                    visual = cursorVisual,
                )
            }
        }

        // Mini 2x7 ExtraKeys Grid
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(chromeBg)
                .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val row1 = listOf("ESC", "/", "-", "HOME", "↑", "END", "PGUP")
            val row2 = listOf("TAB", "CTRL", "ALT", "←", "↓", "→", "PGDN")
            for (row in listOf(row1, row2)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (label in row) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clip(itemRadius)
                                .background(keyBg),
                        ) {
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = fgCol,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveCursorGlyph(
    shape: CursorShape,
    visual: CursorVisualState,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(width = 8.dp, height = 14.dp)) {
        val alpha = visual.alpha.coerceIn(0f, 1f)
        if (alpha <= 0.01f) return@Canvas
        val col = Color(visual.colorArgb).copy(alpha = alpha)
        val rectTopLeft: Offset
        val rectSize: Size
        when (shape) {
            CursorShape.BLOCK -> {
                rectTopLeft = Offset(0f, 0.5.dp.toPx())
                rectSize = Size(7.5.dp.toPx(), 13.dp.toPx())
            }
            CursorShape.BAR -> {
                rectTopLeft = Offset(0f, 0.5.dp.toPx())
                rectSize = Size(2.dp.toPx(), 13.dp.toPx())
            }
            CursorShape.UNDERLINE -> {
                val h = 2.dp.toPx()
                rectTopLeft = Offset(0f, size.height - h)
                rectSize = Size(7.5.dp.toPx(), h)
            }
        }
        if (visual.glowRadiusDp > 0f) {
            val cx = rectTopLeft.x + rectSize.width * 0.5f
            val cy = rectTopLeft.y + rectSize.height * 0.5f
            val haloR = visual.glowRadiusDp.dp.toPx()
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(visual.colorArgb).copy(alpha = 0.52f), Color.Transparent),
                    center = Offset(cx, cy),
                    radius = haloR,
                ),
                radius = haloR,
                center = Offset(cx, cy),
            )
        }
        drawRect(color = col, topLeft = rectTopLeft, size = rectSize)
    }
}

@Composable
private fun PreviewAnsiColorBar(
    label: String,
    colors: List<Color>,
    labelColor: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.height(16.5.dp),
    ) {
        Text(
            text = "$label ",
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontFamily = FontFamily.Monospace,
            color = labelColor,
            maxLines = 1,
        )
        Canvas(modifier = Modifier.width(176.dp).height(11.dp)) {
            for (i in 0 until 8) {
                val x0 = (i * size.width / 8f).roundToInt().toFloat()
                val x1 = ((i + 1) * size.width / 8f).roundToInt().toFloat()
                drawRect(
                    color = colors[i],
                    topLeft = Offset(x0, 0f),
                    size = Size(x1 - x0, size.height),
                )
            }
        }
    }
}
