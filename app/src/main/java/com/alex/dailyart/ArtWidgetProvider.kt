package com.alex.dailyart

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Виджет: одна картина на весь виджет (масштаб + обрезка по центру), подпись снизу.
 * Левая четверть виджета — предыдущая картина, правая — следующая, середина — открыть просмотр.
 * Смена картины сопровождается анимацией «переворота плиток», которая проигрывается кадрами
 * (серия обновлений виджета). Выключается константой WIDGET_ANIMATION.
 *
 * Свайп по виджету на рабочем столе недоступен: горизонтальные жесты забирает лаунчер,
 * а единственный «листающий» элемент RemoteViews — StackView — рисует стопку.
 */
class ArtWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) render(context, appWidgetManager, id)
        scheduleNextDay(context)
        MuseumJobService.schedule(context)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle
    ) {
        render(context, appWidgetManager, appWidgetId)
    }

    override fun onEnabled(context: Context) {
        scheduleNextDay(context)
        MuseumJobService.schedule(context)
    }

    override fun onDisabled(context: Context) {
        context.getSystemService(AlarmManager::class.java)!!.cancel(alarmIntent(context))
        MuseumJobService.cancel(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_NEXT, ACTION_PREV -> {
                val delta = if (intent.action == ACTION_NEXT) 1 else -1
                val pending = goAsync()
                Thread {
                    try {
                        step(context.applicationContext, delta)
                    } catch (e: Exception) {
                        Log.w(TAG, "step failed: $e")
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
            ACTION_NEW_DAY -> {
                setPos(context, 0)
                refreshAll(context)
                scheduleNextDay(context)
                MuseumJobService.schedule(context)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                refreshAll(context)
                scheduleNextDay(context)
                MuseumJobService.schedule(context)
            }
        }
    }

    private class AnimJob(
        val id: Int, val w: Int, val h: Int,
        val from: Bitmap, val to: Bitmap, val plan: Transitions.Plan
    )

    companion object {
        private const val TAG = "ArtWidget"
        const val ACTION_NEW_DAY = "com.alex.dailyart.NEW_DAY"
        const val ACTION_NEXT = "com.alex.dailyart.NEXT"
        const val ACTION_PREV = "com.alex.dailyart.PREV"

        /** Анимация смены картинки в виджете. false — просто мгновенная смена. */
        private const val WIDGET_ANIMATION = true
        private const val FRAMES = 14
        private const val FRAME_MS = 50L

        private const val MAX_SIDE = 1100
        private const val PREFS = "dailyart_state"
        private val animating = AtomicBoolean(false)

        private fun getPos(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("pos", 0)

        private fun setPos(context: Context, v: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("pos", v).commit()
        }

        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, ArtWidgetProvider::class.java))
            for (id in ids) render(context, mgr, id)
        }

        private fun targetSize(context: Context, mgr: AppWidgetManager, id: Int): Pair<Int, Int> {
            val o = mgr.getAppWidgetOptions(id)
            val density = context.resources.displayMetrics.density
            // портретный размер виджета: ширина = MIN_WIDTH, высота = MAX_HEIGHT
            var w = (o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250) * density).toInt().coerceAtLeast(200)
            var h = (o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 250) * density).toInt().coerceAtLeast(200)
            val longest = max(w, h)
            if (longest > MAX_SIDE) {
                val k = MAX_SIDE.toFloat() / longest
                w = (w * k).toInt()
                h = (h * k).toInt()
            }
            return Pair(w, h)
        }

        private fun card(context: Context, p: MuseumRepo.Painting, w: Int, h: Int): Bitmap? {
            val src = MuseumRepo.loadBitmap(context, p) ?: return null
            val out = MuseumRepo.fill(src, w, h)
            src.recycle()
            return out
        }

        private fun render(context: Context, mgr: AppWidgetManager, id: Int) {
            val (w, h) = targetSize(context, mgr, id)
            val list = MuseumRepo.gallery(context)
            val pos = if (list.isEmpty()) 0 else getPos(context).coerceIn(0, list.size - 1)
            val p = list.getOrNull(pos)
            val bmp = p?.let { card(context, it, w, h) }

            val views = baseViews(context, p)
            if (bmp != null && p != null) {
                views.setImageViewBitmap(R.id.art, bmp)
                views.setTextViewText(R.id.caption, p.caption)
            } else {
                views.setTextViewText(R.id.caption, context.getString(R.string.museum_pending))
            }
            views.setViewVisibility(R.id.caption, View.VISIBLE)
            mgr.updateAppWidget(id, views)
        }

        /** Общая часть: нажатия на три зоны. */
        private fun baseViews(context: Context, p: MuseumRepo.Painting?): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.widget_art)
            v.setOnClickPendingIntent(R.id.zone_prev, navIntent(context, ACTION_PREV, 1))
            v.setOnClickPendingIntent(R.id.zone_next, navIntent(context, ACTION_NEXT, 2))
            val open = Intent(context, ViewerActivity::class.java)
            if (p != null) open.putExtra(ViewerActivity.EXTRA_ID, p.key)
            v.setOnClickPendingIntent(
                R.id.zone_open,
                PendingIntent.getActivity(context, 3, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            )
            return v
        }

        private fun navIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val i = Intent(context, ArtWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context, requestCode, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        // ---------- листание ----------

        private fun step(context: Context, delta: Int) {
            if (!animating.compareAndSet(false, true)) return   // предыдущая смена ещё идёт
            try {
                val list = MuseumRepo.gallery(context)
                if (list.size < 2) return
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, ArtWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val from = getPos(context).coerceIn(0, list.size - 1)
                val to = Math.floorMod(from + delta, list.size)
                setPos(context, to)
                if (WIDGET_ANIMATION) {
                    try {
                        animate(context, mgr, ids, list[from], list[to])
                    } catch (e: Exception) {
                        Log.w(TAG, "animation failed: $e")
                    }
                }
                refreshAll(context)
            } finally {
                animating.set(false)
            }
        }

        private fun animate(
            context: Context, mgr: AppWidgetManager, ids: IntArray,
            a: MuseumRepo.Painting, b: MuseumRepo.Painting
        ) {
            val seed = System.nanoTime()
            val kind = Transitions.randomKind(Random(seed))
            val jobs = ArrayList<AnimJob>()
            for (id in ids) {
                val (w, h) = targetSize(context, mgr, id)
                val fa = card(context, a, w, h) ?: continue
                val fb = card(context, b, w, h) ?: continue
                jobs.add(AnimJob(id, w, h, fa, fb, Transitions.plan(kind, w, h, Random(seed))))
            }
            val captionTo = b.caption
            for (i in 1 until FRAMES) {
                val t0 = SystemClock.uptimeMillis()
                val t = i.toFloat() / FRAMES
                for (j in jobs) {
                    val frame = Bitmap.createBitmap(j.w, j.h, Bitmap.Config.ARGB_8888)
                    Transitions.draw(Canvas(frame), j.from, j.to, j.plan, t, j.w, j.h)
                    val v = RemoteViews(context.packageName, R.layout.widget_art)
                    v.setImageViewBitmap(R.id.art, frame)
                    if (t >= 0.5f) v.setTextViewText(R.id.caption, captionTo)
                    mgr.partiallyUpdateAppWidget(j.id, v)
                }
                val spent = SystemClock.uptimeMillis() - t0
                if (spent < FRAME_MS) Thread.sleep(FRAME_MS - spent)
            }
        }

        // ---------- смена дня ----------

        private fun alarmIntent(context: Context): PendingIntent {
            val i = Intent(context, ArtWidgetProvider::class.java).setAction(ACTION_NEW_DAY)
            return PendingIntent.getBroadcast(
                context, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /** Будильник на 00:01 по местному времени. Неточный (без спец-разрешений), но проходит сквозь Doze. */
        private fun scheduleNextDay(context: Context) {
            val next = LocalDate.now().plusDays(1)
                .atStartOfDay(ZoneId.systemDefault())
                .plusMinutes(1)
                .toInstant().toEpochMilli()
            context.getSystemService(AlarmManager::class.java)!!
                .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarmIntent(context))
        }
    }
}
