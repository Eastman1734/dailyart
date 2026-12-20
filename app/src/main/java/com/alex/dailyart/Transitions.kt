package com.alex.dailyart

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Смена картинки «переворотом плиток»: поверхность разбивается на плитки (квадраты, треугольники,
 * кубики, шестиугольники, ромбы, треугольники Пенроуза), каждая плитка переворачивается и показывает
 * новую картинку. Один и тот же код рисует и в окне просмотра, и в кадры виджета.
 */
object Transitions {

    enum class Kind { SQUARES, TRIANGLES, CUBES, HEXAGONS, DIAMONDS, PENROSE }

    class Tile(val path: Path, val cx: Float, val cy: Float, var delay: Float, val flipX: Boolean)

    class Plan(val tiles: List<Tile>, val span: Float)

    private val SHADE = Color.argb(165, 8, 8, 10)
    private const val SQRT3 = 1.7320508f
    private val TWO_PI: Float = (2.0 * PI).toFloat()

    fun randomKind(rnd: Random): Kind {
        val all = Kind.values()
        return all[rnd.nextInt(all.size)]
    }

    // ---------- план: плитки и задержки ----------

    fun plan(kind: Kind, w: Int, h: Int, rnd: Random): Plan {
        val polys = ArrayList<FloatArray>()
        val m = min(w, h).toFloat()
        when (kind) {
            Kind.SQUARES -> squares(polys, w, h, m / 5f)
            Kind.TRIANGLES -> triangles(polys, w, h, m / 4f, rnd)
            Kind.CUBES -> cubes(polys, w, h, m / 6f)
            Kind.HEXAGONS -> hexagons(polys, w, h, m / 6f)
            Kind.DIAMONDS -> diamonds(polys, w, h, m / 4f)
            Kind.PENROSE -> penrose(polys, w, h, rnd)
        }
        val mixed = rnd.nextBoolean()
        val flipAll = rnd.nextBoolean()
        val tiles = ArrayList<Tile>(polys.size)
        for (pl in polys) {
            val n = pl.size / 2
            var minX = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            var cx = 0f
            var cy = 0f
            for (i in 0 until n) {
                val x = pl[2 * i]
                val y = pl[2 * i + 1]
                cx += x
                cy += y
                minX = min(minX, x)
                maxX = max(maxX, x)
                minY = min(minY, y)
                maxY = max(maxY, y)
            }
            if (maxX < 0f || minX > w || maxY < 0f || minY > h) continue   // вне экрана
            cx /= n
            cy /= n
            val path = Path()
            path.moveTo(pl[0], pl[1])
            for (i in 1 until n) path.lineTo(pl[2 * i], pl[2 * i + 1])
            path.close()
            tiles.add(Tile(path, cx, cy, 0f, if (mixed) rnd.nextBoolean() else flipAll))
        }
        assignDelays(tiles, w, h, rnd, kind == Kind.PENROSE)
        return Plan(tiles, 0.45f)
    }

    private fun assignDelays(tiles: List<Tile>, w: Int, h: Int, rnd: Random, radialFromCenter: Boolean) {
        if (tiles.isEmpty()) return
        val mode = if (radialFromCenter) 3 else rnd.nextInt(5)
        val fx = if (radialFromCenter) w / 2f else rnd.nextFloat() * w
        val fy = if (radialFromCenter) h / 2f else rnd.nextFloat() * h
        val vals = FloatArray(tiles.size)
        for (i in tiles.indices) {
            val t = tiles[i]
            vals[i] = when (mode) {
                0 -> rnd.nextFloat()
                1 -> t.cx / w
                2 -> t.cy / h
                3 -> hypot(t.cx - fx, t.cy - fy)
                else -> t.cx / w + t.cy / h
            }
        }
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (v in vals) {
            lo = min(lo, v)
            hi = max(hi, v)
        }
        val range = max(1e-6f, hi - lo)
        for (i in tiles.indices) tiles[i].delay = (vals[i] - lo) / range
    }

    // ---------- кадр ----------

    /** Рисует кадр перехода: t = 0 — картинка from, t = 1 — картинка to. Обе страницы растягиваются на w×h. */
    fun draw(cv: Canvas, from: Bitmap, to: Bitmap, plan: Plan, t: Float, w: Int, h: Int) {
        val dst = Rect(0, 0, w, h)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        if (t <= 0f) {
            cv.drawBitmap(from, null, dst, paint)
            return
        }
        if (t >= 1f) {
            cv.drawBitmap(to, null, dst, paint)
            return
        }
        cv.drawBitmap(from, null, dst, paint)
        val span = plan.span
        for (tile in plan.tiles) {
            val p = ((t - tile.delay * (1f - span)) / span).coerceIn(0f, 1f)
            if (p <= 0f) continue
            if (p >= 1f) {
                cv.save()
                cv.clipPath(tile.path)
                cv.drawBitmap(to, null, dst, paint)
                cv.restore()
                continue
            }
            // полупрозрачная «тень» под переворачивающейся плиткой
            cv.save()
            cv.clipPath(tile.path)
            cv.drawColor(SHADE)
            cv.restore()
            val s = abs(cos(PI * p)).toFloat()
            if (s < 0.03f) continue
            cv.save()
            if (tile.flipX) cv.scale(s, 1f, tile.cx, tile.cy) else cv.scale(1f, s, tile.cx, tile.cy)
            cv.clipPath(tile.path)
            cv.drawBitmap(if (p < 0.5f) from else to, null, dst, paint)
            cv.restore()
        }
    }

    // ---------- плитки ----------

    private fun squares(out: MutableList<FloatArray>, w: Int, h: Int, s: Float) {
        val cols = ceil(w / s).toInt().coerceAtLeast(1)
        val rows = ceil(h / s).toInt().coerceAtLeast(1)
        val cw = w.toFloat() / cols
        val ch = h.toFloat() / rows
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val x = c * cw
                val y = r * ch
                out.add(floatArrayOf(x, y, x + cw, y, x + cw, y + ch, x, y + ch))
            }
        }
    }

    private fun triangles(out: MutableList<FloatArray>, w: Int, h: Int, s: Float, rnd: Random) {
        val cols = ceil(w / s).toInt().coerceAtLeast(1)
        val rows = ceil(h / s).toInt().coerceAtLeast(1)
        val cw = w.toFloat() / cols
        val ch = h.toFloat() / rows
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val x = c * cw
                val y = r * ch
                if (rnd.nextBoolean()) {
                    out.add(floatArrayOf(x, y, x + cw, y, x + cw, y + ch))
                    out.add(floatArrayOf(x, y, x + cw, y + ch, x, y + ch))
                } else {
                    out.add(floatArrayOf(x, y, x + cw, y, x, y + ch))
                    out.add(floatArrayOf(x + cw, y, x + cw, y + ch, x, y + ch))
                }
            }
        }
    }

    private fun diamonds(out: MutableList<FloatArray>, w: Int, h: Int, d: Float) {
        val r = hypot(w.toFloat(), h.toFloat()) / 2f
        val n = ceil(2f * r / d).toInt() + 1
        val k = 0.70710678f
        val ox = w / 2f
        val oy = h / 2f
        for (i in 0 until n) {
            for (j in 0 until n) {
                val u0 = -r + i * d
                val v0 = -r + j * d
                val us = floatArrayOf(u0, u0 + d, u0 + d, u0)
                val vs = floatArrayOf(v0, v0, v0 + d, v0 + d)
                val poly = FloatArray(8)
                for (q in 0 until 4) {
                    poly[2 * q] = ox + (us[q] - vs[q]) * k
                    poly[2 * q + 1] = oy + (us[q] + vs[q]) * k
                }
                out.add(poly)
            }
        }
    }

    private fun hexVerts(cx: Float, cy: Float, s: Float): FloatArray {
        val v = FloatArray(12)
        for (k in 0 until 6) {
            val a = ((60 * k - 90) * PI / 180.0).toFloat()
            v[2 * k] = cx + s * cos(a)
            v[2 * k + 1] = cy + s * sin(a)
        }
        return v
    }

    private fun hexCenters(w: Int, h: Int, s: Float): List<FloatArray> {
        val dx = SQRT3 * s
        val dy = 1.5f * s
        val rows = ceil(h / dy).toInt() + 2
        val cols = ceil(w / dx).toInt() + 2
        val res = ArrayList<FloatArray>()
        for (r in -1 until rows) {
            for (c in -1 until cols) {
                val x = c * dx + (if ((r and 1) != 0) dx / 2f else 0f)
                res.add(floatArrayOf(x, r * dy))
            }
        }
        return res
    }

    private fun hexagons(out: MutableList<FloatArray>, w: Int, h: Int, s: Float) {
        for (c in hexCenters(w, h, s)) out.add(hexVerts(c[0], c[1], s))
    }

    /** «Кубики»: каждый шестиугольник состоит из трёх ромбов — вид изометрического куба. */
    private fun cubes(out: MutableList<FloatArray>, w: Int, h: Int, s: Float) {
        for (c in hexCenters(w, h, s)) {
            val v = hexVerts(c[0], c[1], s)
            var k = 0
            while (k < 6) {
                val a = k
                val b = (k + 1) % 6
                val e = (k + 2) % 6
                out.add(
                    floatArrayOf(
                        c[0], c[1],
                        v[2 * a], v[2 * a + 1],
                        v[2 * b], v[2 * b + 1],
                        v[2 * e], v[2 * e + 1]
                    )
                )
                k += 2
            }
        }
    }

    /**
     * Мозаика Пенроуза (P3) делением треугольников Робинсона: «колесо» из 10 треугольников,
     * каждый шаг дробит их в золотой пропорции. Вокруг центра возникают пятилучевые «звёзды».
     */
    private fun penrose(out: MutableList<FloatArray>, w: Int, h: Int, rnd: Random) {
        val phi = (1.0 + sqrt(5.0)) / 2.0
        val rad = hypot(w.toDouble(), h.toDouble()) / 2.0 / cos(PI / 10.0) * 1.02
        var tris = ArrayList<DoubleArray>()
        for (i in 0 until 10) {
            var bx = cos((2 * i - 1) * PI / 10.0)
            var by = sin((2 * i - 1) * PI / 10.0)
            var cx = cos((2 * i + 1) * PI / 10.0)
            var cy = sin((2 * i + 1) * PI / 10.0)
            if (i % 2 == 0) {
                val tx = bx
                val ty = by
                bx = cx
                by = cy
                cx = tx
                cy = ty
            }
            tris.add(doubleArrayOf(0.0, 0.0, 0.0, bx, by, cx, cy))
        }
        val target = min(w, h) / 6.0
        val n = (ln(rad / target) / ln(phi)).roundToInt().coerceIn(3, 6)
        repeat(n) { tris = subdivide(tris, phi) }
        val rot = rnd.nextDouble() * 2.0 * PI
        val cr = cos(rot)
        val sr = sin(rot)
        val ox = w / 2.0
        val oy = h / 2.0
        for (t in tris) {
            val poly = FloatArray(6)
            for (q in 0 until 3) {
                val x = t[1 + 2 * q] * rad
                val y = t[2 + 2 * q] * rad
                poly[2 * q] = (ox + x * cr - y * sr).toFloat()
                poly[2 * q + 1] = (oy + x * sr + y * cr).toFloat()
            }
            out.add(poly)
        }
    }

    private fun subdivide(src: List<DoubleArray>, phi: Double): ArrayList<DoubleArray> {
        val res = ArrayList<DoubleArray>(src.size * 3)
        for (t in src) {
            val ax = t[1]
            val ay = t[2]
            val bx = t[3]
            val by = t[4]
            val cx = t[5]
            val cy = t[6]
            if (t[0] == 0.0) {
                val px = ax + (bx - ax) / phi
                val py = ay + (by - ay) / phi
                res.add(doubleArrayOf(0.0, cx, cy, px, py, bx, by))
                res.add(doubleArrayOf(1.0, px, py, cx, cy, ax, ay))
            } else {
                val qx = bx + (ax - bx) / phi
                val qy = by + (ay - by) / phi
                val rx = bx + (cx - bx) / phi
                val ry = by + (cy - by) / phi
                res.add(doubleArrayOf(1.0, rx, ry, cx, cy, ax, ay))
                res.add(doubleArrayOf(1.0, qx, qy, rx, ry, bx, by))
                res.add(doubleArrayOf(0.0, rx, ry, qx, qy, ax, ay))
            }
        }
        return res
    }
}
