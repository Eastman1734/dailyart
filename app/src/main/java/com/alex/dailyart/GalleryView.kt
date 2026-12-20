package com.alex.dailyart

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import java.util.Random
import kotlin.math.abs
import kotlin.math.min

/**
 * Полноэкранная галерея: картина целиком по центру, свайп влево/вправо — следующая/предыдущая
 * со сменой «переворотом плиток» (случайный вид), тап — onTap.
 */
class GalleryView(context: Context) : View(context) {

    var provider: ((Int) -> Bitmap?)? = null
    var count: Int = 0
    var onTap: (() -> Unit)? = null
    var onPageChanged: ((Int) -> Unit)? = null

    /** Индекс показываемой (при анимации — целевой) картины. */
    var index: Int = 0
        private set

    private var current: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private val rnd = Random()

    private var anim: ValueAnimator? = null
    private var pageFrom: Bitmap? = null
    private var pageTo: Bitmap? = null
    private var plan: Transitions.Plan? = null
    private var progress = 0f

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (abs(velocityX) < abs(velocityY)) return false
            go(if (velocityX < 0f) 1 else -1)
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean = detector.onTouchEvent(event)

    fun setPage(i: Int) {
        index = i
        current = provider?.invoke(i)
        invalidate()
    }

    private fun go(delta: Int) {
        if (anim != null || count < 2) return
        val fromBmp = current ?: return
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        val target = Math.floorMod(index + delta, count)
        val toBmp = provider?.invoke(target) ?: return

        val pw = (w * PAGE_SCALE).toInt().coerceAtLeast(2)
        val ph = (h * PAGE_SCALE).toInt().coerceAtLeast(2)
        pageFrom = page(fromBmp, pw, ph)
        pageTo = page(toBmp, pw, ph)
        plan = Transitions.plan(Transitions.randomKind(rnd), w, h, rnd)
        progress = 0f
        index = target
        onPageChanged?.invoke(target)

        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    current = toBmp
                    anim = null
                    pageFrom?.recycle()
                    pageTo?.recycle()
                    pageFrom = null
                    pageTo = null
                    plan = null
                    invalidate()
                }
            })
            start()
        }
    }

    /** Страница для анимации: картина целиком по центру на чёрном, в уменьшенном размере. */
    private fun page(src: Bitmap, pw: Int, ph: Int): Bitmap {
        val out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(Color.BLACK)
        val k = min(pw.toFloat() / src.width, ph.toFloat() / src.height)
        val dw = src.width * k
        val dh = src.height * k
        val l = (pw - dw) / 2f
        val t = (ph - dh) / 2f
        cv.drawBitmap(src, null, RectF(l, t, l + dw, t + dh), paint)
        return out
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val a = pageFrom
        val b = pageTo
        val p = plan
        if (anim != null && a != null && b != null && p != null) {
            Transitions.draw(canvas, a, b, p, progress, width, height)
            return
        }
        val cur = current ?: return
        val k = min(width.toFloat() / cur.width, height.toFloat() / cur.height)
        val dw = cur.width * k
        val dh = cur.height * k
        val l = (width - dw) / 2f
        val t = (height - dh) / 2f
        dst.set(l, t, l + dw, t + dh)
        canvas.drawBitmap(cur, null, dst, paint)
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val PAGE_SCALE = 0.5f
        private const val DURATION_MS = 900L
    }
}
