package com.marks.terminal.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.max

/**
 * Pixel-exact procedural renderer for Box Drawing (U+2500..U+257F),
 * Block Elements (U+2580..U+259F), and 1-cell Braille Patterns (U+2800..U+28FF).
 * Eliminates 1px border seams and double-width fallback drift in TUI / tmux / AI spinners.
 */
object BoxDrawingRenderer {
    const val ARM_NONE = 0
    const val ARM_LIGHT = 1
    const val ARM_HEAVY = 2
    const val ARM_DOUBLE = 3
    private val arcPath = Path()

    /**
     * Packed arm weights for U+2500..U+257F:
     * bits 0..1 = left, bits 2..3 = right, bits 4..5 = up, bits 6..7 = down.
     */
    private val boxMaskTable: IntArray = IntArray(128).apply {
        fun p(l: Int, r: Int, u: Int, d: Int): Int =
            (l and 3) or ((r and 3) shl 2) or ((u and 3) shl 4) or ((d and 3) shl 6)

        val L = ARM_LIGHT; val H = ARM_HEAVY; val D = ARM_DOUBLE; val N = ARM_NONE
        this[0x00] = p(L, L, N, N); this[0x01] = p(H, H, N, N) // ─ ━
        this[0x02] = p(N, N, L, L); this[0x03] = p(N, N, H, H) // │ ┃
        this[0x04] = p(L, L, N, N); this[0x05] = p(H, H, N, N) // ┄ ┅
        this[0x06] = p(N, N, L, L); this[0x07] = p(N, N, H, H) // ┆ ┇
        this[0x08] = p(L, L, N, N); this[0x09] = p(H, H, N, N) // ┈ ┉
        this[0x0A] = p(N, N, L, L); this[0x0B] = p(N, N, H, H) // ┊ ┋
        this[0x0C] = p(N, L, N, L); this[0x0D] = p(N, H, N, L) // ┌ ┍
        this[0x0E] = p(N, L, N, H); this[0x0F] = p(N, H, N, H) // ┎ ┏
        this[0x10] = p(L, N, N, L); this[0x11] = p(H, N, N, L) // ┐ ┑
        this[0x12] = p(L, N, N, H); this[0x13] = p(H, N, N, H) // ┒ ┓
        this[0x14] = p(N, L, L, N); this[0x15] = p(N, H, L, N) // └ ┕
        this[0x16] = p(N, L, H, N); this[0x17] = p(N, H, H, N) // ┖ ┗
        this[0x18] = p(L, N, L, N); this[0x19] = p(H, N, L, N) // ┘ ┙
        this[0x1A] = p(L, N, H, N); this[0x1B] = p(H, N, H, N) // ┚ ┛
        this[0x1C] = p(N, L, L, L); this[0x1D] = p(N, H, L, L) // ├ ┝
        this[0x1E] = p(N, L, H, L); this[0x1F] = p(N, L, L, H) // ┞ ┟
        this[0x20] = p(N, L, H, H); this[0x21] = p(N, H, H, L) // ┠ ┡
        this[0x22] = p(N, H, L, H); this[0x23] = p(N, H, H, H) // ┢ ┣
        this[0x24] = p(L, N, L, L); this[0x25] = p(H, N, L, L) // ┤ ┥
        this[0x26] = p(L, N, H, L); this[0x27] = p(L, N, L, H) // ┦ ┧
        this[0x28] = p(L, N, H, H); this[0x29] = p(H, N, H, L) // ┨ ┩
        this[0x2A] = p(H, N, L, H); this[0x2B] = p(H, N, H, H) // ┪ ┫
        this[0x2C] = p(L, L, N, L); this[0x2D] = p(H, L, N, L) // ┬ ┭
        this[0x2E] = p(L, H, N, L); this[0x2F] = p(H, H, N, L) // ┮ ┯
        this[0x30] = p(L, L, N, H); this[0x31] = p(H, L, N, H) // ┰ ┱
        this[0x32] = p(L, H, N, H); this[0x33] = p(H, H, N, H) // ┲ ┳
        this[0x34] = p(L, L, L, N); this[0x35] = p(H, L, L, N) // ┴ ┵
        this[0x36] = p(L, H, L, N); this[0x37] = p(H, H, L, N) // ┶ ┷
        this[0x38] = p(L, L, H, N); this[0x39] = p(H, L, H, N) // ┸ ┹
        this[0x3A] = p(L, H, H, N); this[0x3B] = p(H, H, H, N) // ┺ ┻
        this[0x3C] = p(L, L, L, L); this[0x3D] = p(H, L, L, L) // ┼ ┽
        this[0x3E] = p(L, H, L, L); this[0x3F] = p(H, H, L, L) // ┾ ┿
        this[0x40] = p(L, L, H, L); this[0x41] = p(L, L, L, H) // ╀ ╁
        this[0x42] = p(L, L, H, H); this[0x43] = p(H, L, H, L) // ╂ ╃
        this[0x44] = p(L, H, H, L); this[0x45] = p(H, L, L, H) // ╄ ╅
        this[0x46] = p(L, H, L, H); this[0x47] = p(H, H, H, L) // ╆ ╇
        this[0x48] = p(H, H, L, H); this[0x49] = p(H, L, H, H) // ╈ ╉
        this[0x4A] = p(L, H, H, H); this[0x4B] = p(H, H, H, H) // ╊ ╋
        this[0x4C] = p(L, L, N, N); this[0x4D] = p(H, H, N, N) // ╌ ╍
        this[0x4E] = p(N, N, L, L); this[0x4F] = p(N, N, H, H) // ╎ ╏
        this[0x50] = p(D, D, N, N); this[0x51] = p(N, N, D, D) // ═ ║
        this[0x52] = p(N, D, N, L); this[0x53] = p(N, L, N, D) // ╒ ╓
        this[0x54] = p(N, D, N, D); this[0x55] = p(D, N, N, L) // ╔ ╕
        this[0x56] = p(L, N, N, D); this[0x57] = p(D, N, N, D) // ╖ ╗
        this[0x58] = p(N, D, L, N); this[0x59] = p(N, L, D, N) // ╘ ╙
        this[0x5A] = p(N, D, D, N); this[0x5B] = p(D, N, L, N) // ╚ ╛
        this[0x5C] = p(L, N, D, N); this[0x5D] = p(D, N, D, N) // ╜ ╝
        this[0x5E] = p(N, D, L, L); this[0x5F] = p(N, L, D, D) // ╞ ╟
        this[0x60] = p(N, D, D, D); this[0x61] = p(D, N, L, L) // ╠ ╡
        this[0x62] = p(L, N, D, D); this[0x63] = p(D, N, D, D) // ╢ ╣
        this[0x64] = p(D, D, N, L); this[0x65] = p(L, L, N, D) // ╤ ╥
        this[0x66] = p(D, D, N, D); this[0x67] = p(D, D, L, N) // ╦ ╧
        this[0x68] = p(L, L, D, N); this[0x69] = p(D, D, D, N) // ╨ ╩
        this[0x6A] = p(D, D, L, L); this[0x6B] = p(L, L, D, D) // ╪ ╫
        this[0x6C] = p(D, D, D, D)                             // ╬
        this[0x6D] = p(N, L, N, L); this[0x6E] = p(L, N, N, L) // ╭ ╮
        this[0x6F] = p(L, N, L, N); this[0x70] = p(N, L, L, N) // ╯ ╰
        this[0x74] = p(L, N, N, N); this[0x75] = p(N, N, L, N) // ╴ ╵
        this[0x76] = p(N, L, N, N); this[0x77] = p(N, N, N, L) // ╶ ╷
        this[0x78] = p(H, N, N, N); this[0x79] = p(N, N, H, N) // ╸ ╹
        this[0x7A] = p(N, H, N, N); this[0x7B] = p(N, N, N, H) // ╺ ╻
        this[0x7C] = p(L, H, N, N); this[0x7D] = p(N, N, L, H) // ╼ ╽
        this[0x7E] = p(H, L, N, N); this[0x7F] = p(N, N, H, L) // ╾ ╿
    }

    fun isProcedural(cp: Int): Boolean {
        return cp in 0x2500..0x259F || cp in 0x2800..0x28FF
    }

    fun boxMask(cp: Int): Int {
        if (cp !in 0x2500..0x257F) return 0
        return boxMaskTable[cp - 0x2500]
    }

    fun brailleDotActive(cp: Int, dotCol: Int, dotRow: Int): Boolean {
        if (cp !in 0x2800..0x28FF) return false
        val bits = cp - 0x2800
        val bitIndex = when (dotRow) {
            0 -> if (dotCol == 0) 0 else 3
            1 -> if (dotCol == 0) 1 else 4
            2 -> if (dotCol == 0) 2 else 5
            3 -> if (dotCol == 0) 6 else 7
            else -> return false
        }
        return (bits and (1 shl bitIndex)) != 0
    }

    fun draw(
        canvas: Canvas,
        cp: Int,
        x: Float,
        y: Float,
        cellW: Float,
        cellH: Float,
        color: Int,
        paint: Paint,
    ) {
        val prevColor = paint.color
        val prevStyle = paint.style
        val prevStroke = paint.strokeWidth
        val prevCap = paint.strokeCap
        val prevAlpha = paint.alpha
        paint.color = color

        when (cp) {
            in 0x2500..0x257F -> drawBoxDrawing(canvas, cp, x, y, cellW, cellH, paint)
            in 0x2580..0x259F -> drawBlockElement(canvas, cp, x, y, cellW, cellH, paint)
            in 0x2800..0x28FF -> drawBraille(canvas, cp, x, y, cellW, cellH, paint)
        }

        paint.color = prevColor
        paint.style = prevStyle
        paint.strokeWidth = prevStroke
        paint.strokeCap = prevCap
        paint.alpha = prevAlpha
    }

    private fun drawBoxDrawing(
        canvas: Canvas,
        cp: Int,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        paint: Paint,
    ) {
        val light = max(1.5f, w * 0.10f)
        val heavy = light * 2.0f
        val dblGap = max(2.0f, light * 1.4f)
        val cx = x + w * 0.5f
        val cy = y + h * 0.5f

        // Diagonals ╱ ╲ ╳
        if (cp in 0x2571..0x2573) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = light
            paint.strokeCap = Paint.Cap.BUTT
            if (cp == 0x2571 || cp == 0x2573) canvas.drawLine(x + w, y, x, y + h, paint)
            if (cp == 0x2572 || cp == 0x2573) canvas.drawLine(x, y, x + w, y + h, paint)
            return
        }

        // Rounded arcs ╭ ╮ ╯ ╰ rendered as a single continuous path for seamless joins
        if (cp in 0x256D..0x2570) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = light
            paint.strokeCap = Paint.Cap.BUTT
            paint.strokeJoin = Paint.Join.ROUND
            val r = max(2f, minOf(w, h) * 0.45f)
            arcPath.reset()
            when (cp) {
                0x256D -> { // ╭ right -> arc -> down
                    arcPath.moveTo(x + w, cy)
                    arcPath.lineTo(cx + r, cy)
                    arcPath.arcTo(RectF(cx, cy, cx + 2 * r, cy + 2 * r), 270f, -90f, false)
                    arcPath.lineTo(cx, y + h)
                }
                0x256E -> { // ╮ left -> arc -> down
                    arcPath.moveTo(x, cy)
                    arcPath.lineTo(cx - r, cy)
                    arcPath.arcTo(RectF(cx - 2 * r, cy, cx, cy + 2 * r), 270f, 90f, false)
                    arcPath.lineTo(cx, y + h)
                }
                0x256F -> { // ╯ left -> arc -> up
                    arcPath.moveTo(x, cy)
                    arcPath.lineTo(cx - r, cy)
                    arcPath.arcTo(RectF(cx - 2 * r, cy - 2 * r, cx, cy), 90f, -90f, false)
                    arcPath.lineTo(cx, y)
                }
                0x2570 -> { // ╰ right -> arc -> up
                    arcPath.moveTo(x + w, cy)
                    arcPath.lineTo(cx + r, cy)
                    arcPath.arcTo(RectF(cx, cy - 2 * r, cx + 2 * r, cy), 90f, 90f, false)
                    arcPath.lineTo(cx, y)
                }
            }
            canvas.drawPath(arcPath, paint)
            return
        }

        // Dashed horizontal / vertical lines
        val dashCount = when (cp) {
            0x254C, 0x254D, 0x254E, 0x254F -> 2
            0x2504, 0x2505, 0x2506, 0x2507 -> 3
            0x2508, 0x2509, 0x250A, 0x250B -> 4
            else -> 0
        }
        val mask = boxMask(cp)
        val left = mask and 3
        val right = (mask ushr 2) and 3
        val up = (mask ushr 4) and 3
        val down = (mask ushr 6) and 3

        paint.style = Paint.Style.FILL
        if (dashCount > 0) {
            val isHoriz = left != 0
            val thick = if ((left == ARM_HEAVY) || (up == ARM_HEAVY)) heavy else light
            if (isHoriz) {
                val seg = w / dashCount
                for (i in 0 until dashCount) {
                    val sx = x + i * seg
                    canvas.drawRect(sx, cy - thick * 0.5f, sx + seg * 0.65f, cy + thick * 0.5f, paint)
                }
            } else {
                val seg = h / dashCount
                for (i in 0 until dashCount) {
                    val sy = y + i * seg
                    canvas.drawRect(cx - thick * 0.5f, sy, cx + thick * 0.5f, sy + seg * 0.65f, paint)
                }
            }
            return
        }

        // Solid arms snapped to exact cell edges so neighboring cells join seamlessly
        val maxV = maxOf(up, down)
        val maxH = maxOf(left, right)
        val vExt = if (maxV == ARM_DOUBLE) dblGap + light * 0.5f else if (maxV == ARM_HEAVY) heavy * 0.5f else light * 0.5f
        val hExt = if (maxH == ARM_DOUBLE) dblGap + light * 0.5f else if (maxH == ARM_HEAVY) heavy * 0.5f else light * 0.5f

        fun drawArmH(kind: Int, x0: Float, x1: Float) {
            when (kind) {
                ARM_LIGHT -> canvas.drawRect(x0, cy - light * 0.5f, x1, cy + light * 0.5f, paint)
                ARM_HEAVY -> canvas.drawRect(x0, cy - heavy * 0.5f, x1, cy + heavy * 0.5f, paint)
                ARM_DOUBLE -> {
                    canvas.drawRect(x0, cy - dblGap - light * 0.5f, x1, cy - dblGap + light * 0.5f, paint)
                    canvas.drawRect(x0, cy + dblGap - light * 0.5f, x1, cy + dblGap + light * 0.5f, paint)
                }
            }
        }

        fun drawArmV(kind: Int, y0: Float, y1: Float) {
            when (kind) {
                ARM_LIGHT -> canvas.drawRect(cx - light * 0.5f, y0, cx + light * 0.5f, y1, paint)
                ARM_HEAVY -> canvas.drawRect(cx - heavy * 0.5f, y0, cx + heavy * 0.5f, y1, paint)
                ARM_DOUBLE -> {
                    canvas.drawRect(cx - dblGap - light * 0.5f, y0, cx - dblGap + light * 0.5f, y1, paint)
                    canvas.drawRect(cx + dblGap - light * 0.5f, y0, cx + dblGap + light * 0.5f, y1, paint)
                }
            }
        }

        if (left != 0) drawArmH(left, x, cx + if (right != 0 || maxV != 0) (if (left == ARM_DOUBLE) light * 0.5f else vExt) else light * 0.5f)
        if (right != 0) drawArmH(right, cx - if (left != 0 || maxV != 0) (if (right == ARM_DOUBLE) light * 0.5f else vExt) else light * 0.5f, x + w)
        if (up != 0) drawArmV(up, y, cy + if (down != 0 || maxH != 0) (if (up == ARM_DOUBLE) light * 0.5f else hExt) else light * 0.5f)
        if (down != 0) drawArmV(down, cy - if (up != 0 || maxH != 0) (if (down == ARM_DOUBLE) light * 0.5f else hExt) else light * 0.5f, y + h)
    }

    private fun drawBlockElement(
        canvas: Canvas,
        cp: Int,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        paint: Paint,
    ) {
        paint.style = Paint.Style.FILL
        val hw = w * 0.5f
        val hh = h * 0.5f
        when (cp) {
            0x2580 -> canvas.drawRect(x, y, x + w, y + hh, paint) // ▀
            in 0x2581..0x2588 -> { // ▁..█
                val frac = (cp - 0x2580) / 8f
                canvas.drawRect(x, y + h * (1f - frac), x + w, y + h, paint)
            }
            in 0x2589..0x258F -> { // ▉..▏
                val frac = (0x2590 - cp) / 8f
                canvas.drawRect(x, y, x + w * frac, y + h, paint)
            }
            0x2590 -> canvas.drawRect(x + hw, y, x + w, y + h, paint) // ▐
            0x2591 -> { paint.alpha = (paint.alpha * 0.25f).toInt(); canvas.drawRect(x, y, x + w, y + h, paint) } // ░
            0x2592 -> { paint.alpha = (paint.alpha * 0.50f).toInt(); canvas.drawRect(x, y, x + w, y + h, paint) } // ▒
            0x2593 -> { paint.alpha = (paint.alpha * 0.75f).toInt(); canvas.drawRect(x, y, x + w, y + h, paint) } // ▓
            0x2594 -> canvas.drawRect(x, y, x + w, y + h * 0.125f, paint) // ▔
            0x2595 -> canvas.drawRect(x + w * 0.875f, y, x + w, y + h, paint) // ▕
            else -> {
                // Quadrants U+2596..U+259F: bit 0=UL, 1=UR, 2=LL, 3=LR
                val mask = when (cp) {
                    0x2596 -> 0b0100; 0x2597 -> 0b1000; 0x2598 -> 0b0001; 0x2599 -> 0b1101
                    0x259A -> 0b1001; 0x259B -> 0b0111; 0x259C -> 0b1011; 0x259D -> 0b0010
                    0x259E -> 0b0110; 0x259F -> 0b1110; else -> 0
                }
                if ((mask and 1) != 0) canvas.drawRect(x, y, x + hw, y + hh, paint)
                if ((mask and 2) != 0) canvas.drawRect(x + hw, y, x + w, y + hh, paint)
                if ((mask and 4) != 0) canvas.drawRect(x, y + hh, x + hw, y + h, paint)
                if ((mask and 8) != 0) canvas.drawRect(x + hw, y + hh, x + w, y + h, paint)
            }
        }
    }

    private fun drawBraille(
        canvas: Canvas,
        cp: Int,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        paint: Paint,
    ) {
        if (cp == 0x2800) return
        paint.style = Paint.Style.FILL
        val radius = max(1.0f, minOf(w * 0.14f, h * 0.085f))
        val cx0 = x + w * 0.30f
        val cx1 = x + w * 0.70f
        for (row in 0..3) {
            val cy = y + h * (0.16f + row * 0.225f)
            if (brailleDotActive(cp, 0, row)) canvas.drawCircle(cx0, cy, radius, paint)
            if (brailleDotActive(cp, 1, row)) canvas.drawCircle(cx1, cy, radius, paint)
        }
    }
}
