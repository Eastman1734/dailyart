package com.alex.dailyart

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast

/** Тап по виджету: выбранная картина целиком на чёрном фоне, подпись сверху, сохранение в галерею. */
class ViewerActivity : Activity() {

    companion object {
        const val EXTRA_ID = "painting_id"
    }

    private var bitmap: Bitmap? = null
    private var fileName = "museum.jpg"
    private lateinit var imageView: ImageView
    private lateinit var captionView: TextView
    private lateinit var saveButton: Button

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        imageView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(
            imageView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        captionView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val capLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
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

        val wantedId = intent.getStringExtra(EXTRA_ID)
        Thread {
            val list = MuseumRepo.gallery(applicationContext)
            val p = list.firstOrNull { it.imageId == wantedId } ?: list.firstOrNull()
            val bmp = p?.let { MuseumRepo.loadBitmap(applicationContext, it) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (p != null && bmp != null) {
                    bitmap = bmp
                    fileName = "museum_${p.imageId}.jpg"
                    imageView.setImageBitmap(bmp)
                    captionView.text = p.caption
                    saveButton.isEnabled = true
                } else {
                    captionView.text = getString(R.string.museum_pending)
                }
                captionView.visibility = View.VISIBLE
            }
        }.start()
    }

    private fun saveToGallery() {
        val bmp = bitmap ?: return
        saveButton.isEnabled = false
        Thread {
            var ok = false
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DailyArt")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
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
