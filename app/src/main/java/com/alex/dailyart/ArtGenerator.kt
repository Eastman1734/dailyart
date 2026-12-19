package com.alex.dailyart

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Процедурная абстрактная живопись. Картина полностью определяется номером дня
 * (epochDay): тот же день -> та же картина, любого размера. Без сети, без хранилища.
 *
 * Все координаты — доли от ширины/высоты, число вызовов random не зависит от размера,
 * поэтому виджет и полноэкранный просмотр показывают одну и ту же композицию.
 */
object ArtGenerator {

    private const val STYLE_COUNT = 6
    private val TWO_PI: Float = (2.0 * PI).toFloat()

    private fun rgb(hex: Int): Int = hex or (0xFF shl 24)

    // [0] = фон, [1..5] = акценты
    private val PALETTES: List<IntArray> = listOf(
        intArrayOf(0xF4ECE1, 0xD1495B, 0xEDAE49, 0x00798C, 0x30638E, 0x003D5B),
        intArrayOf(0xEFE6D8, 0x9C4A1A, 0xD98324, 0x5B6C5D, 0x2E3A3F, 0xC9B79C),
        intArrayOf(0x2B1B17, 0xA63A2B, 0xE07B39, 0xF2C14E, 0x6B2D3C, 0x3A2C5C),
        intArrayOf(0x0F1B2D, 0x3E92CC, 0xF7F7F2, 0xD8315B, 0x1E3888, 0x47A8BD),
        intArrayOf(0xFBF6EF, 0xF6BD60, 0xF28482, 0x84A59D, 0xF5CAC3, 0x7A9E9F),
        intArrayOf(0xEDE6D6, 0xE63946, 0xF1C40F, 0x1D3557, 0x457B9D, 0x222222),
        intArrayOf(0xE9EDDE, 0x2D6A4F, 0x74C69D, 0xD4A373, 0x1B4332, 0xE76F51),
        intArrayOf(0xF5F5F0, 0x111111, 0x333333, 0xE4572E, 0x999999, 0xCFCFC8),
        intArrayOf(0x0B0B12, 0xFF2E63, 0x08D9D6, 0xEAEAEA, 0x7C4DFF, 0xFFC857),
        intArrayOf(0xE8F1F2, 0x13293D, 0x006494, 0x247BA0, 0x1B98E0, 0xF0A202)
    ).map { p -> IntArray(p.size) { rgb(p[it]) } }

    fun render(width: Int, height: Int, epochDay: Long): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val rnd = Random(mix(epochDay))
        val pal = PALETTES[rnd.nextInt(PALETTES.size)]
        val style = Math.floorMod(epochDay, STYLE_COUNT.toLong()).toInt()
        val w = width.toFloat()
        val h = height.toFloat()
        when (style) {
            0 -> colorField(cv, w, h, rnd, pal)
            1 -> kandinsky(cv, w, h, rnd, pal)
            2 -> flowField(cv, w, h, rnd, pal)
            3 -> grid(cv, w, h, rnd, pal)
            4 -> layers(cv, w, h, rnd, pal)
            else -> strata(cv, w, h, rnd, pal)
        }
        grain(cv, w, h, rnd)
        return bmp
    }

    // ---------- стили ----------

    /** Ротко: мягкие светящиеся блоки цвета */
    private fun colorField(cv: Canvas, w: Float, h: Float, rnd: Random, pal: IntArray) {
        val m = min(w, h)
        val dark = luminance(pal[0]) < 0.5f
        cv.drawColor(shade(accent(pal, rnd), if (dark) 0.5f else 0.9f))
        val n = 2 + rnd.nextInt(2)
        val gap = h * 0.03f
        val top = h * rnd.range(0.07f, 0.12f)
        val bottom = h * rnd.range(0.88f, 0.93f)
        val usable = bottom - top - gap * (n - 1)
        val weights = FloatArray(n) { 0.6f + rnd.nextFloat() }
        val sum = weights.sum()
        var y = top
        for (i in 0 until n) {
            val bh = usable * weights[i] / sum
            val left = w * rnd.range(0.08f, 0.14f)
            val right = w * (1f - rnd.range(0.08f, 0.14f))
            val blur = m * 0.025f
            val p1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accent(pal, rnd)
                maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
            }
            cv.drawRect(left, y, right, y + bh, p1)
            val inset = m * 0.05f
            val p2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = withAlpha(accent(pal, rnd), 110)
                maskFilter = BlurMaskFilter(blur * 1.5f, BlurMaskFilter.Blur.NORMAL)
            }
            cv.drawRect(left + inset, y + inset, right - inset, y + bh - inset, p2)
            y += bh + gap
        }
    }

    /** Кандинский: круги, мишени, линии, треугольники, точки */
    private fun kandinsky(cv: Canvas, w: Float, h: Float, rnd: Random, pal: IntArray) {
        val m = min(w, h)
        val ink = inkFor(pal)
        cv.drawColor(pal[0])
        repeat(3 + rnd.nextInt(3)) {
            cv.drawCircle(
                w * rnd.nextFloat(), h * rnd.nextFloat(),
                m * rnd.range(0.08f, 0.26f),
                paint(withAlpha(accent(pal, rnd), 210))
            )
        }
        repeat(1 + rnd.nextInt(2)) {
            val cx = w * rnd.range(0.15f, 0.85f)
            val cy = h * rnd.range(0.15f, 0.85f)
            var r = m * rnd.range(0.12f, 0.22f)
            for (k in 0 until 4) {
                cv.drawCircle(cx, cy, r, paint(accent(pal, rnd)))
                r *= 0.68f
            }
        }
        val lp = paint(ink, Paint.Style.STROKE).apply { strokeCap = Paint.Cap.ROUND }
        repeat(8 + rnd.nextInt(8)) {
            lp.strokeWidth = m * rnd.range(0.002f, 0.009f)
            lp.color = if (rnd.nextInt(3) == 0) accent(pal, rnd) else ink
            val x = w * rnd.nextFloat()
            val y = h * rnd.nextFloat()
            val a = rnd.nextFloat() * TWO_PI
            val len = m * rnd.range(0.2f, 0.9f)
            cv.drawLine(x, y, x + cos(a) * len, y + sin(a) * len, lp)
        }
        repeat(2 + rnd.nextInt(3)) {
            val cx = w * rnd.nextFloat()
            val cy = h * rnd.nextFloat()
            val r = m * rnd.range(0.05f, 0.16f)
            val rot = rnd.nextFloat() * TWO_PI
            val path = Path()
            for (k in 0 until 3) {
                val a = rot + k * TWO_PI / 3f
                val px = cx + cos(a) * r
                val py = cy + sin(a) * r
                if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            cv.drawPath(path, paint(accent(pal, rnd)))
        }
        val ap = paint(ink, Paint.Style.STROKE).apply { strokeWidth = m * 0.006f }
        val acx = w * rnd.range(0.2f, 0.8f)
        val acy = h * rnd.range(0.2f, 0.8f)
        val ar = m * rnd.range(0.15f, 0.35f)
        cv.drawArc(RectF(acx - ar, acy - ar, acx + ar, acy + ar), rnd.range(0f, 360f), rnd.range(90f, 220f), false, ap)
        repeat(14 + rnd.nextInt(14)) {
            cv.drawCircle(w * rnd.nextFloat(), h * rnd.nextFloat(), m * rnd.range(0.004f, 0.014f), paint(ink))
        }
    }

    /** Поле течения: тысячи тонких прозрачных штрихов вдоль случайного векторного поля */
    private fun flowField(cv: Canvas, w: Float, h: Float, rnd: Random, pal: IntArray) {
        val m = min(w, h)
        cv.drawColor(pal[0])
        val f1 = rnd.range(1.5f, 4f)
        val f2 = rnd.range(1.5f, 4f)
        val f3 = rnd.range(2f, 6f)
        val p1 = rnd.range(0f, TWO_PI)
        val p2 = rnd.range(0f, TWO_PI)
        val p3 = rnd.range(0f, TWO_PI)
        val step = m * 0.007f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val path = Path()
        repeat(1600) {
            var x = w * rnd.nextFloat()
            var y = h * rnd.nextFloat()
            p.color = withAlpha(accent(pal, rnd), 60 + rnd.nextInt(80))
            p.strokeWidth = m * rnd.range(0.0015f, 0.005f)
            val steps = 40 + rnd.nextInt(60)
            path.reset()
            path.moveTo(x, y)
            for (s in 0 until steps) {
                val u = x / w
                val v = y / h
                val a = TWO_PI * (sin(u * f1 * TWO_PI + p1) * cos(v * f2 * TWO_PI + p2) +
                        0.5f * sin((u + v) * f3 + p3))
                x += cos(a) * step
                y += sin(a) * step
                path.lineTo(x, y)
            }
            cv.drawPath(path, p)
        }
    }

    /** Мондриан / де Стейл: рекурсивное деление, чёрные линии */
    private fun grid(cv: Canvas, w: Float, h: Float, rnd: Random, pal: IntArray) {
        val m = min(w, h)
        val ink = inkFor(pal)
        cv.drawColor(pal[0])
        val cells = ArrayList<RectF>()
        fun split(l: Float, t: Float, r: Float, b: Float, depth: Int) {
            val cw = r - l
            val ch = b - t
            val stop = depth >= 5 || (depth >= 2 && rnd.nextFloat() < 0.18f)
            if (stop) {
                cells.add(RectF(l, t, r, b))
                return
            }
            if (cw / w > ch / h) {
                val x = l + cw * rnd.range(0.3f, 0.7f)
                split(l, t, x, b, depth + 1)
                split(x, t, r, b, depth + 1)
            } else {
                val y = t + ch * rnd.range(0.3f, 0.7f)
                split(l, t, r, y, depth + 1)
                split(l, y, r, b, depth + 1)
            }
        }
        split(0f, 0f, w, h, 0)
        for (c in cells) {
            val col = if (rnd.nextFloat() < 0.5f) pal[0] else accent(pal, rnd)
            cv.drawRect(c, paint(col))
        }
        val border = paint(ink, Paint.Style.STROKE).apply { strokeWidth = m * 0.012f }
        for (c in cells) cv.drawRect(c, border)
    }

    /** Наложение прозрачных форм (multiply на светлом фоне, screen на тёмном) */
    private fun layers(cv: Canvas, w: Float, h: Float, rnd: Random, pal: IntArray) {
        val m = min(w, h)
        val dark = luminance(pal[0]) < 0.5f
        cv.drawColor(pal[0])
        val mode = if (dark) PorterDuff.Mode.SCREEN else PorterDuff.Mode.MULTIPLY
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(mode) }
        repeat(9 + rnd.nextInt(5)) {
            p.color = withAlpha(accent(pal, rnd), 200)
            val cx = w * rnd.range(-0.05f, 1.05f)
            val cy = h * rnd.range(-0.05f, 1.05f)
            val s = m * rnd.range(0.18f, 0.55f)
            when (rnd.nextInt(3)) {
                0 -> cv.drawCircle(cx, cy, s * 0.5f, p)
                1 -> {
                    cv.save()
                    cv.rotate(rnd.range(-45f, 45f), cx, cy)
                    cv.drawRect(cx - s * 0.5f, cy - s * 0.35f, cx + s * 0.5f, cy + s * 0.35f, p)
                    cv.restore()
                }
                else -> cv.drawArc(
                    RectF(cx - s * 0.5f, cy - s * 0.5f, cx + s * 0.5f, cy + s * 0.5f),
                    rnd.range(0f, 360f), 180f, true, p
                )
            }
        }
    }

    /** Слои-горы/волны с градиентом и солнцем */
    private fun strata(cv: Canvas, w: Float, h: Float, rnd: Random, pal: IntArray) {
        val m = min(w, h)
        cv.drawColor(pal[0])
        cv.drawCircle(
            w * rnd.range(0.25f, 0.75f), h * rnd.range(0.2f, 0.4f),
            m * rnd.range(0.14f, 0.24f), paint(accent(pal, rnd))
        )
        val n = 6 + rnd.nextInt(4)
        for (i in 0 until n) {
            val base = h * (0.3f + 0.7f * i / n)
            val a1 = h * rnd.range(0.03f, 0.09f)
            val f1 = rnd.range(0.8f, 2.2f)
            val p1 = rnd.range(0f, TWO_PI)
            val a2 = a1 * 0.4f
            val f2 = f1 * rnd.range(2f, 3.5f)
            val p2 = rnd.range(0f, TWO_PI)
            val color = accent(pal, rnd)
            val path = Path()
            path.moveTo(0f, h)
            val dx = max(2f, w / 220f)
            var x = 0f
            while (x <= w + dx) {
                val u = x / w
                val y = base + a1 * sin(u * f1 * TWO_PI + p1) + a2 * sin(u * f2 * TWO_PI + p2)
                path.lineTo(x, y)
                x += dx
            }
            path.lineTo(w + dx, h)
            path.close()
            val grad = LinearGradient(0f, base - a1, 0f, h, color, shade(color, 0.7f), Shader.TileMode.CLAMP)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = grad }
            cv.drawPath(path, p)
        }
    }

    // ---------- вспомогательное ----------

    /** Лёгкое «зерно» поверх — чтобы выглядело как холст, а не как векторная картинка */
    private fun grain(cv: Canvas, w: Float, h: Float, rnd: Random) {
        val p = Paint().apply {
            strokeWidth = max(1f, min(w, h) / 700f)
            strokeCap = Paint.Cap.SQUARE
        }
        val n = min((w * h / 45f).toInt(), 120_000)
        repeat(n) {
            p.color = if (rnd.nextBoolean()) Color.argb(16, 255, 255, 255) else Color.argb(16, 0, 0, 0)
            cv.drawPoint(rnd.nextFloat() * w, rnd.nextFloat() * h, p)
        }
    }

    /** splitmix64: соседние дни дают совсем разные сиды (у java.util.Random первые значения соседних сидов коррелируют) */
    private fun mix(x: Long): Long {
        var z = x + 0x9E3779B97F4A7C15uL.toLong()
        z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
        z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
        return z xor (z ushr 31)
    }

    private fun Random.range(a: Float, b: Float): Float = a + nextFloat() * (b - a)

    private fun accent(pal: IntArray, rnd: Random): Int = pal[1 + rnd.nextInt(pal.size - 1)]

    private fun inkFor(pal: IntArray): Int =
        if (luminance(pal[0]) < 0.5f) Color.rgb(242, 242, 238) else Color.rgb(24, 24, 28)

    private fun luminance(c: Int): Float =
        (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f

    private fun withAlpha(c: Int, a: Int): Int = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    private fun shade(c: Int, f: Float): Int = Color.rgb(
        (Color.red(c) * f).toInt().coerceIn(0, 255),
        (Color.green(c) * f).toInt().coerceIn(0, 255),
        (Color.blue(c) * f).toInt().coerceIn(0, 255)
    )

    private fun paint(color: Int, style: Paint.Style = Paint.Style.FILL): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.style = style
        }
}
