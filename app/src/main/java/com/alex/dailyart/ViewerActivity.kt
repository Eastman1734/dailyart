package com.alex.dailyart

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Просмотр: картина целиком, свайп влево/вправо листает галерею со сменой «переворотом плиток».
 * Тап прячет/показывает подпись, кнопку и системные панели.
 */
class ViewerActivity : Activity() {

    companion object {
        const val EXTRA_ID = "painting_id"
    }

    private lateinit var gallery: GalleryView
    private lateinit var captionView: TextView
    private lateinit var saveButton: Button
    private var list: List<MuseumRepo.Painting> = emptyList()
    private var uiVisible = true

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // без этого загрузка запускалась только из виджета
        MuseumJobService.schedule(applicationContext)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        gallery = GalleryView(this)
        root.addView(
            gallery,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        captionView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            gravity = Gravity.CENTER
        }
        val capLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
        )
        capLp.topMargin = dp(48)
        capLp.leftMargin = dp(16)
        capLp.rightMargin = dp(16)
        root.addView(captionView, capLp)

        saveButton = Button(this).apply {
            text = getString(R.string.save_to_gallery)
            isEnabled = false
            setOnClickListener { saveToGallery() }
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        lp.bottomMargin = dp(32)
        root.addView(saveButton, lp)
        setContentView(root)

        // Android 15: окно рисуется под системными панелями — сдвигаем подпись и кнопку
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            lp.bottomMargin = bars.bottom + dp(24)
            saveButton.layoutParams = lp
            capLp.topMargin = bars.top + dp(12)
            captionView.layoutParams = capLp
            insets
        }

        gallery.onTap = { setUiVisible(!uiVisible) }
        gallery.onPageChanged = { showInfo(it) }

        val wantedKey = intent.getStringExtra(EXTRA_ID)
        Thread {
            val l = MuseumRepo.gallery(applicationContext)
            runOnUiThread {
                if (!isDestroyed) onGalleryLoaded(l, wantedKey)
            }
        }.start()
        fillNow()
    }

    /** Пока приложение открыто, грузим сразу: фоновое задание система может долго не запускать. */
    private fun fillNow() {
        val app = applicationContext
        if (MuseumRepo.hasToday(app)) return
        val cm = getSystemService(ConnectivityManager::class.java)!!
        if (cm.activeNetwork != null && cm.isActiveNetworkMetered) return // только Wi-Fi
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // экран не гаснет до конца загрузки
        Thread {
            MuseumRepo.ensureToday(app) {
                ArtWidgetProvider.refreshAll(app)
                reload()
            }
            ArtWidgetProvider.refreshAll(app)
            reload()
            runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }.start()
    }

    private fun reload() {
        val l = MuseumRepo.gallery(applicationContext)
        runOnUiThread {
            if (!isDestroyed && l.isNotEmpty() && l.map { it.key } != list.map { it.key }) {
                onGalleryLoaded(l, list.getOrNull(gallery.index)?.key)
            }
        }
    }

    private fun onGalleryLoaded(l: List<MuseumRepo.Painting>, wantedKey: String?) {
        list = l
        if (l.isEmpty()) {
            captionView.text = getString(R.string.museum_pending)
            return
        }
        gallery.count = l.size
        gallery.provider = { i -> MuseumRepo.loadBitmap(applicationContext, l[i]) }
        val start = l.indexOfFirst { it.key == wantedKey }.coerceAtLeast(0)
        gallery.setPage(start)
        showInfo(start)
        saveButton.isEnabled = true
    }

    private fun showInfo(i: Int) {
        if (i !in list.indices) return
        captionView.text = "${i + 1}/${list.size}\n${list[i].caption}"
    }

    private fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        for (v in arrayOf<View>(captionView, saveButton)) {
            if (visible) v.visibility = View.VISIBLE
            v.animate().alpha(if (visible) 1f else 0f).setDuration(180L).withEndAction {
                if (!visible) v.visibility = View.GONE
            }.start()
        }
        val c = window.insetsController ?: return
        if (visible) {
            c.show(WindowInsets.Type.systemBars())
        } else {
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsets.Type.systemBars())
        }
    }

    private fun saveToGallery() {
        val p = list.getOrNull(gallery.index) ?: return
        saveButton.isEnabled = false
        Thread {
            var ok = false
            try {
                val bmp = MuseumRepo.loadBitmap(applicationContext, p)
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "museum_${p.key}.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DailyArt")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (bmp != null && uri != null) {
                    contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    ok = true
                }
            } catch (e: Exception) {
                ok = false
            }
            runOnUiThread {
                saveButton.isEnabled = true
                Toast.makeText(
                    this,
                    getString(if (ok) R.string.saved else R.string.save_failed),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }.start()
    }
}
