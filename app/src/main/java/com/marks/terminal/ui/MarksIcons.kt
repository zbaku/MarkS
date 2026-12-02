package com.marks.terminal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Unified set of monochrome 24x24 rounded-stroke icons matching SessionTabBar and ExtraKeysBar.
 */
enum class MarksIconKind {
    Back,
    ChevronRight,
    Close,
    Plus,
    Minus,
    MoreVert,
    Settings,
    FontSize,
    Keyboard,
    Vibrate,
    Check,
    Restore,
    Record,
    Trash,
    Warning,
    Copy,
    Cut,
    Paste,
    Delete,
    SelectAll,
    Rename,
    CloseOthers,
    ArrowUp,
    ArrowDown,
    ArrowLeft,
    ArrowRight,
    TabSwap,
    TerminalPrompt,
    Palette,
}

/**
 * Renders a crisp vector icon from [MarksIconKind] on a 24x24 viewport.
 */
@Composable
fun MarksVectorIcon(
    kind: MarksIconKind,
    tint: Color = MarksTheme.colors.icon,
    size: Dp = 16.dp,
    strokeWidthDp: Float = MarksTheme.iconStrokeDp,
    accentTint: Color = MarksTheme.colors.accent,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val u = this.size.width / 24f
        val v = this.size.height / 24f
        val stroke = Stroke(
            width = strokeWidthDp.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        drawMarksIcon(
            kind = kind,
            u = u,
            v = v,
            tint = tint,
            accentTint = accentTint,
            stroke = stroke,
        )
    }
}

private fun DrawScope.drawMarksIcon(
    kind: MarksIconKind,
    u: Float,
    v: Float,
    tint: Color,
    accentTint: Color,
    stroke: Stroke,
) {
    fun pt(x: Float, y: Float) = Offset(x * u, y * v)
    fun path(block: Path.() -> Unit) = drawPath(Path().apply(block), color = tint, style = stroke)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color = tint) {
        drawLine(
            color = color,
            start = pt(x1, y1),
            end = pt(x2, y2),
            strokeWidth = stroke.width,
            cap = StrokeCap.Round,
        )
    }
    fun roundBox(x: Float, y: Float, w: Float, h: Float, r: Float) {
        drawRoundRect(
            color = tint,
            topLeft = pt(x, y),
            size = Size(w * u, h * v),
            cornerRadius = CornerRadius(r * u, r * v),
            style = stroke,
        )
    }

    when (kind) {
        MarksIconKind.Back -> {
            line(19f, 12f, 5f, 12f)
            path { moveTo(12f * u, 19f * v); lineTo(5f * u, 12f * v); lineTo(12f * u, 5f * v) }
        }
        MarksIconKind.ChevronRight -> {
            path { moveTo(9f * u, 6f * v); lineTo(15f * u, 12f * v); lineTo(9f * u, 18f * v) }
        }
        MarksIconKind.Close -> {
            line(6f, 6f, 18f, 18f)
            line(18f, 6f, 6f, 18f)
        }
        MarksIconKind.Plus -> {
            line(12f, 5f, 12f, 19f)
            line(5f, 12f, 19f, 12f)
        }
        MarksIconKind.Minus -> {
            line(5f, 12f, 19f, 12f)
        }
        MarksIconKind.MoreVert -> {
            val r = (stroke.width * 0.65f).coerceAtLeast(1.3f * u)
            val cx = 12f * u
            drawCircle(tint, radius = r, center = Offset(cx, 5.5f * v))
            drawCircle(tint, radius = r, center = Offset(cx, 12f * v))
            drawCircle(tint, radius = r, center = Offset(cx, 18.5f * v))
        }
        MarksIconKind.Settings -> {
            drawCircle(tint, radius = 3.2f * u, center = pt(12f, 12f), style = stroke)
            drawCircle(tint, radius = 7.4f * u, center = pt(12f, 12f), style = stroke)
            for (i in 0 until 8) {
                val angle = i * (PI / 4.0)
                val x1 = (12.0 + 7.4 * cos(angle)).toFloat()
                val y1 = (12.0 + 7.4 * sin(angle)).toFloat()
                val x2 = (12.0 + 10.0 * cos(angle)).toFloat()
                val y2 = (12.0 + 10.0 * sin(angle)).toFloat()
                line(x1, y1, x2, y2)
            }
        }
        MarksIconKind.FontSize -> {
            path { moveTo(4f * u, 7f * v); lineTo(4f * u, 4.5f * v); lineTo(20f * u, 4.5f * v); lineTo(20f * u, 7f * v) }
            line(12f, 4.5f, 12f, 19.5f)
            line(8.5f, 19.5f, 15.5f, 19.5f)
        }
        MarksIconKind.Keyboard -> {
            roundBox(2.5f, 6f, 19f, 12f, 2.2f)
            line(6f, 10f, 6.2f, 10f)
            line(10f, 10f, 10.2f, 10f)
            line(14f, 10f, 14.2f, 10f)
            line(18f, 10f, 18.2f, 10f)
            line(7f, 14f, 17f, 14f)
        }
        MarksIconKind.Vibrate -> {
            roundBox(7f, 4f, 10f, 16f, 2f)
            line(3.2f, 8f, 3.2f, 16f)
            line(20.8f, 8f, 20.8f, 16f)
        }
        MarksIconKind.Check -> {
            path { moveTo(5f * u, 12.5f * v); lineTo(10f * u, 17.5f * v); lineTo(19.5f * u, 6.5f * v) }
        }
        MarksIconKind.Restore -> {
            drawArc(
                color = tint,
                startAngle = -140f,
                sweepAngle = 290f,
                useCenter = false,
                topLeft = pt(3.5f, 3.5f),
                size = Size(17f * u, 17f * v),
                style = stroke,
            )
            path { moveTo(3.5f * u, 4f * v); lineTo(3.5f * u, 9f * v); lineTo(8.5f * u, 9f * v) }
        }
        MarksIconKind.Record -> {
            drawCircle(tint, radius = 8.5f * u, center = pt(12f, 12f), style = stroke)
            drawCircle(tint, radius = 3.6f * u, center = pt(12f, 12f))
        }
        MarksIconKind.Trash -> {
            line(4f, 6.5f, 20f, 6.5f)
            path { moveTo(9.5f * u, 6.5f * v); lineTo(9.5f * u, 4f * v); lineTo(14.5f * u, 4f * v); lineTo(14.5f * u, 6.5f * v) }
            path { moveTo(6f * u, 6.5f * v); lineTo(7.2f * u, 19.5f * v); lineTo(16.8f * u, 19.5f * v); lineTo(18f * u, 6.5f * v) }
            line(10f, 10.5f, 10f, 16f)
            line(14f, 10.5f, 14f, 16f)
        }
        MarksIconKind.Warning -> {
            path {
                moveTo(12f * u, 3.5f * v)
                lineTo(21f * u, 19.5f * v)
                lineTo(3f * u, 19.5f * v)
                close()
            }
            line(12f, 9.5f, 12f, 14f)
            line(12f, 17f, 12.1f, 17f)
        }
        MarksIconKind.Copy -> {
            roundBox(9f, 9f, 11f, 11f, 2f)
            path { moveTo(5f * u, 15f * v); lineTo(4f * u, 15f * v); lineTo(4f * u, 4f * v); lineTo(15f * u, 4f * v); lineTo(15f * u, 5f * v) }
        }
        MarksIconKind.Cut -> {
            drawCircle(tint, radius = 2.8f * u, center = pt(6.5f, 6.5f), style = stroke)
            drawCircle(tint, radius = 2.8f * u, center = pt(6.5f, 17.5f), style = stroke)
            line(8.6f, 15.4f, 19.5f, 4.5f)
            line(8.6f, 8.6f, 12.2f, 12.2f)
            line(14.5f, 14.5f, 19.5f, 19.5f)
        }
        MarksIconKind.Paste -> {
            roundBox(5f, 4.5f, 14f, 16f, 2f)
            roundBox(9f, 2.5f, 6f, 3.5f, 1f)
            line(8.5f, 11.5f, 15.5f, 11.5f)
            line(8.5f, 15.5f, 15.5f, 15.5f)
        }
        MarksIconKind.Delete -> {
            path {
                moveTo(20.5f * u, 5.5f * v)
                lineTo(8.5f * u, 5.5f * v)
                lineTo(3f * u, 12f * v)
                lineTo(8.5f * u, 18.5f * v)
                lineTo(20.5f * u, 18.5f * v)
                close()
            }
            line(12f, 9.5f, 17f, 14.5f)
            line(17f, 9.5f, 12f, 14.5f)
        }
        MarksIconKind.SelectAll -> {
            roundBox(4.5f, 4.5f, 15f, 15f, 2.2f)
            path { moveTo(8.5f * u, 12.2f * v); lineTo(11f * u, 14.8f * v); lineTo(15.8f * u, 9.2f * v) }
        }
        MarksIconKind.Rename -> {
            line(12f, 20f, 20f, 20f)
            path {
                moveTo(16f * u, 4f * v)
                lineTo(19.5f * u, 7.5f * v)
                lineTo(8.5f * u, 18.5f * v)
                lineTo(4.5f * u, 19.5f * v)
                lineTo(5.5f * u, 15.5f * v)
                close()
            }
        }
        MarksIconKind.CloseOthers -> {
            roundBox(4.5f, 4.5f, 15f, 15f, 2.2f)
            line(9f, 9f, 15f, 15f)
            line(15f, 9f, 9f, 15f)
        }
        MarksIconKind.ArrowUp -> {
            line(12f, 19f, 12f, 5f)
            path { moveTo(6f * u, 11f * v); lineTo(12f * u, 5f * v); lineTo(18f * u, 11f * v) }
        }
        MarksIconKind.ArrowDown -> {
            line(12f, 5f, 12f, 19f)
            path { moveTo(18f * u, 13f * v); lineTo(12f * u, 19f * v); lineTo(6f * u, 13f * v) }
        }
        MarksIconKind.ArrowLeft -> {
            line(19f, 12f, 5f, 12f)
            path { moveTo(11f * u, 6f * v); lineTo(5f * u, 12f * v); lineTo(11f * u, 18f * v) }
        }
        MarksIconKind.ArrowRight -> {
            line(5f, 12f, 19f, 12f)
            path { moveTo(13f * u, 6f * v); lineTo(19f * u, 12f * v); lineTo(13f * u, 18f * v) }
        }
        MarksIconKind.TabSwap -> {
            line(4f, 8f, 19f, 8f)
            path { moveTo(15f * u, 4f * v); lineTo(19f * u, 8f * v); lineTo(15f * u, 12f * v) }
            line(20f, 16f, 5f, 16f)
            path { moveTo(9f * u, 12f * v); lineTo(5f * u, 16f * v); lineTo(9f * u, 20f * v) }
        }
        MarksIconKind.TerminalPrompt -> {
            path { moveTo(5f * u, 7f * v); lineTo(11f * u, 12f * v); lineTo(5f * u, 17f * v) }
            line(13f, 17f, 19f, 17f, color = accentTint)
        }
        MarksIconKind.Palette -> {
            drawCircle(tint, radius = 8f * u, center = pt(12f, 12f), style = stroke)
            val r = 8f * u
            drawArc(
                color = tint,
                startAngle = -90f,
                sweepAngle = 180f,
                useCenter = true,
                topLeft = Offset(12f * u - r, 12f * v - r),
                size = Size(r * 2f, r * 2f),
            )
        }
    }
}
