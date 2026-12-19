package com.alex.dailyart

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max

/**
 * Виджет = StackView из двух «карточек»: [0] сгенерированная картина, [1] картина из музея.
 * Свайп по виджету (вверх/вниз) перелистывает карточки по кругу — это и есть переключение режима.
 * Горизонтальный свайп виджету недоступен: его забирает лаунчер для смены рабочих столов.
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
        context.getSystemService(AlarmManager::class.java).cancel(alarmIntent(context))
        MuseumJobService.cancel(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_NEW_DAY,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                refreshAll(context)
                scheduleNextDay(context)
                MuseumJobService.schedule(context)
            }
        }
    }

    companion object {
        const val ACTION_NEW_DAY = "com.alex.dailyart.NEW_DAY"
        private const val MAX_SIDE = 1100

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

        private fun render(context: Context, mgr: AppWidgetManager, id: Int) {
            val (w, h) = targetSize(context, mgr, id)

            val generated = ArtGenerator.render(w, h, LocalDate.now().toEpochDay())

            val cur = MuseumRepo.current(context)
            val museum: Bitmap? = cur?.let {
                val composed = MuseumRepo.compose(it.bitmap, w, h)
                it.bitmap.recycle()
                composed
            }
            val museumCaption = cur?.caption ?: context.getString(R.string.museum_pending)

            val items = RemoteViews.RemoteCollectionItems.Builder()
                .addItem(0L, itemView(context, generated, null, ViewerActivity.MODE_GENERATED))
                .addItem(1L, itemView(context, museum, museumCaption, ViewerActivity.MODE_MUSEUM))
                .setViewTypeCount(1)
                .setHasStableIds(false)
                .build()

            val template = PendingIntent.getActivity(
                context, 0, Intent(context, ViewerActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )

            val views = RemoteViews(context.packageName, R.layout.widget_art)
            views.setRemoteAdapter(R.id.stack, items)
            views.setEmptyView(R.id.stack, R.id.empty)
            views.setPendingIntentTemplate(R.id.stack, template)
            mgr.updateAppWidget(id, views)
        }

        private fun itemView(context: Context, bmp: Bitmap?, caption: String?, mode: Int): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.item_art)
            if (bmp != null) rv.setImageViewBitmap(R.id.art, bmp)
            if (caption != null) {
                rv.setTextViewText(R.id.caption, caption)
                rv.setViewVisibility(R.id.caption, View.VISIBLE)
            } else {
                rv.setViewVisibility(R.id.caption, View.GONE)
            }
            rv.setOnClickFillInIntent(R.id.item_root, Intent().putExtra(ViewerActivity.EXTRA_MODE, mode))
            return rv
        }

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
            context.getSystemService(AlarmManager::class.java)
                .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarmIntent(context))
        }
    }
}
