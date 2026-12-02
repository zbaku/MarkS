package com.marks.terminal.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

enum class MarksButtonTone {
    PRIMARY,
    SECONDARY,
    DANGER,
}

/**
 * Unified 8dp rounded keycap-style action button used across Settings, Dialogs, and BootScreen.
 */
@Composable
fun MarksButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: MarksIconKind? = null,
    tone: MarksButtonTone = MarksButtonTone.SECONDARY,
    enabled: Boolean = true,
    compact: Boolean = false,
) {
    val animationsEnabled = rememberAnimationsEnabled()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) MarksTheme.extraKeyPressScale else 1f,
        animationSpec = if (animationsEnabled) tween(MarksTheme.extraKeyPressDurationMs) else snap(),
        label = "marksBtnScale",
    )

    val colors = MarksTheme.colors
    val (bg, borderColor, textColor, iconColor) = when (tone) {
        MarksButtonTone.PRIMARY -> QuadStyle(
            bg = colors.accentSubtle,
            border = colors.accentBorder,
            text = colors.text,
            icon = colors.accent,
        )
        MarksButtonTone.SECONDARY -> QuadStyle(
            bg = colors.surfaceElevated,
            border = colors.borderSubtle,
            text = colors.keyLabel,
            icon = colors.icon,
        )
        MarksButtonTone.DANGER -> QuadStyle(
            bg = colors.dangerSubtle,
            border = colors.dangerBorder,
            text = colors.danger,
            icon = colors.danger,
        )
    }

    val resolvedBg = if (pressed && enabled) colors.keyPress else bg

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        modifier = modifier
            .height(if (compact) 28.dp else 36.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(colors.shape)
            .background(resolvedBg)
            .border(0.5.dp, borderColor, colors.shape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = if (compact) 8.dp else 12.dp),
    ) {
        if (icon != null) {
            MarksVectorIcon(
                kind = icon,
                tint = iconColor,
                size = if (compact) 13.dp else 14.dp,
            )
        }
        Text(
            text = label,
            color = textColor,
            fontSize = if (compact) 11.5.sp else 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class QuadStyle(
    val bg: Color,
    val border: Color,
    val text: Color,
    val icon: Color,
)

/**
 * Unified 8dp rounded icon button with press scale feedback and accessibility semantics.
 */
@Composable
fun MarksIconButton(
    icon: MarksIconKind,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    iconSize: Dp = 18.dp,
    tint: Color = MarksTheme.colors.icon,
    background: Color = Color.Transparent,
    borderColor: Color? = null,
    enabled: Boolean = true,
) {
    val colors = MarksTheme.colors
    val animationsEnabled = rememberAnimationsEnabled()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) MarksTheme.tabActionPressScale else 1f,
        animationSpec = if (animationsEnabled) tween(MarksTheme.tabActionPressDurationMs) else snap(),
        label = "marksIconBtnScale",
    )
    val resolvedBg = if (pressed && enabled) colors.keyPress else background
    val baseMod = modifier
        .size(size)
        .alpha(if (enabled) 1f else 0.45f)
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clip(colors.shape)
        .background(resolvedBg)
        .let { m -> if (borderColor != null) m.border(0.5.dp, borderColor, colors.shape) else m }
        .clickable(
            enabled = enabled,
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick,
        )
        .semantics { this.contentDescription = contentDescription }

    Box(contentAlignment = Alignment.Center, modifier = baseMod) {
        MarksVectorIcon(kind = icon, tint = if (pressed && enabled) colors.text else tint, size = iconSize)
    }
}

/**
 * Flat capsule switch styled with MarksTheme dynamic palette.
 */
@Composable
fun MarksSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MarksTheme.colors
    val animationsEnabled = rememberAnimationsEnabled()
    val colorSpec = if (animationsEnabled) tween<Color>(180) else snap()
    val dpSpec = if (animationsEnabled) tween<Dp>(180) else snap()

    val trackColor by animateColorAsState(
        targetValue = if (checked) colors.accent else colors.surfaceElevated,
        animationSpec = colorSpec,
        label = "switchTrack",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) colors.accent else colors.borderStrong,
        animationSpec = colorSpec,
        label = "switchBorder",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) colors.onAccent else colors.textDim,
        animationSpec = colorSpec,
        label = "switchThumbColor",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 18.dp else 0.dp,
        animationSpec = dpSpec,
        label = "switchThumbOffset",
    )

    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = modifier
            .width(42.dp)
            .height(24.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .background(trackColor)
            .border(0.5.dp, borderColor, CircleShape)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(2.dp),
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(18.dp)
                .clip(CircleShape)
                .background(thumbColor),
        )
    }
}

/**
 * Grouped dark section card used across SettingsScreen.
 */
@Composable
fun MarksSectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MarksTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.textDim,
            letterSpacing = 0.3.sp,
            modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(colors.shape)
                .background(colors.surface)
                .border(0.5.dp, colors.borderSubtle, colors.shape),
            content = content,
        )
    }
}

/**
 * Single row inside a [MarksSectionCard] with uniform leading vector icon and optional trailing control.
 */
@Composable
fun MarksSettingRow(
    icon: MarksIconKind,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MarksTheme.colors
    val rowMod = modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .alpha(if (enabled) 1f else 0.45f)
        .let { m -> if (onClick != null) m.clickable(enabled = enabled, onClick = onClick) else m }
        .padding(horizontal = 12.dp, vertical = 10.dp)

    Row(
        modifier = rowMod,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MarksVectorIcon(
            kind = icon,
            tint = if (danger) colors.danger else colors.icon,
            size = 16.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (danger) colors.danger else colors.text,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = colors.textDim,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (trailing != null) {
            trailing()
        }
    }
}

@Composable
fun MarksDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(MarksTheme.colors.borderSubtle),
    )
}

/**
 * Compact menu item with leading vector icon for DropdownMenu.
 */
@Composable
fun MarksDropdownMenuItem(
    icon: MarksIconKind,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    accent: Boolean = false,
    danger: Boolean = false,
) {
    val colors = MarksTheme.colors
    val fg = when {
        !enabled -> colors.textDim
        danger -> colors.danger
        else -> colors.text
    }
    val iconTint = when {
        !enabled -> colors.textDim
        danger -> colors.danger
        accent -> colors.accent
        else -> colors.icon
    }
    DropdownMenuItem(
        enabled = enabled,
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        modifier = Modifier.height(38.dp),
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MarksVectorIcon(kind = icon, tint = iconTint, size = 15.dp)
                Text(
                    text = label,
                    color = fg,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        },
    )
}

/**
 * Unified dialog with hairline border, leading status icon, and equal-width keycap actions.
 */
@Composable
fun MarksDialog(
    icon: MarksIconKind,
    title: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    dismissLabel: String = "取消",
    confirmTone: MarksButtonTone = MarksButtonTone.PRIMARY,
    iconTint: Color = if (confirmTone == MarksButtonTone.DANGER) MarksTheme.colors.danger else MarksTheme.colors.accent,
    body: String? = null,
    confirmEnabled: Boolean = true,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = MarksTheme.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 340.dp)
                .fillMaxWidth(0.9f)
                .clip(colors.dialogShape)
                .background(colors.surfaceOverlay)
                .border(0.5.dp, colors.borderStrong, colors.dialogShape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                MarksVectorIcon(kind = icon, tint = iconTint, size = 18.dp)
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.text,
                )
            }
            if (!body.isNullOrBlank()) {
                Text(
                    text = body,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = colors.icon,
                )
            }
            if (content != null) {
                content()
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MarksButton(
                    label = dismissLabel,
                    tone = MarksButtonTone.SECONDARY,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                MarksButton(
                    label = confirmLabel,
                    tone = confirmTone,
                    enabled = confirmEnabled,
                    onClick = onConfirm,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
