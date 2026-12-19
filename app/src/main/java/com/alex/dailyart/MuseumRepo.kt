package com.alex.dailyart

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

/**
 * «Музейный» режим: картина дня из открытой коллекции Art Institute of Chicago
 * (только public domain / CC0, официальный API без ключа).
 *
 * Сеть трогает ТОЛЬКО ensureToday() (вызывается из MuseumJobService в фоне).
 * Всё остальное читает локальный кэш, поэтому виджет не зависит от сети в момент отрисовки.
 */
object MuseumRepo {

    private const val API = "https://api.artic.edu/api/v1/artworks/search"
    private const val IIIF = "https://www.artic.edu/iiif/2"
    private const val USER_AGENT = "DailyArtWidget/1.0 (personal, non-commercial)"
    private const val IMAGE_WIDTH = 1200               // AIC рекомендует 843 или 1686; другие ширины тоже отдаёт
    private const val PER_ARTIST = 40
    private const val POOL_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

    /** Художники, чьи картины ищем (фильтр: public domain + тип «Painting» + фамилия совпала). Правь список под себя. */
    val ARTISTS: List<String> = listOf(
        "Wassily Kandinsky", "Paul Klee", "Piet Mondrian", "Robert Delaunay", "Sonia Delaunay",
        "František Kupka", "Kazimir Malevich", "Lyonel Feininger", "Franz Marc", "August Macke",
        "Alexej von Jawlensky", "Juan Gris", "Fernand Léger", "Arthur Dove", "Marsden Hartley",
        "Stuart Davis", "J. M. W. Turner"
    )

    /** Неабстрактная классика. Включить: INCLUDE_FAMOUS = true */
    private const val INCLUDE_FAMOUS = false
    private val FAMOUS: List<String> = listOf(
        "Claude Monet", "Vincent van Gogh", "Georges Seurat", "Paul Cézanne", "Paul Gauguin", "Henri Matisse"
    )

    class Painting(val title: String, val artist: String, val date: String, val imageId: String)
    class Current(val bitmap: Bitmap, val caption: String)

    // ---------- файлы ----------

    private fun dir(context: Context): File = File(context.filesDir, "museum").apply { mkdirs() }
    private fun imageFile(context: Context) = File(dir(context), "current.jpg")
    private fun metaFile(context: Context) = File(dir(context), "current.json")
    private fun poolFile(context: Context) = File(dir(context), "pool.json")

    private fun readMeta(context: Context): JSONObject? = try {
        val f = metaFile(context)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) {
        null
    }

    /** Есть ли уже картина именно за сегодня (без сети). */
    fun hasToday(context: Context): Boolean {
        val m = readMeta(context) ?: return false
        return m.optLong("epochDay", -1L) == LocalDate.now().toEpochDay() && imageFile(context).exists()
    }

    /** Последняя скачанная картина (может быть вчерашней, если сегодня сети не было). */
    fun current(context: Context): Current? {
        val img = imageFile(context)
        if (!img.exists()) return null
        val bmp = BitmapFactory.decodeFile(img.path) ?: return null
        val m = readMeta(context)
        val title = m?.optString("title").orEmpty()
        val artist = m?.optString("artist").orEmpty()
        val date = m?.optString("date").orEmpty()
        val caption = buildString {
            append(title)
            if (artist.isNotEmpty()) append(" — ").append(artist)
            if (date.isNotEmpty()) append(", ").append(date)
        }
        return Current(bmp, caption)
    }

    // ---------- сеть (только из фонового потока!) ----------

    private const val MET = "https://collectionapi.metmuseum.org/public/collection/v1"

    private class Fetched(val painting: Painting, val url: String)

    private fun metPoolFile(context: Context) = File(dir(context), "pool_met.json")

    /** true — картина за сегодня лежит в кэше. false — не вышло (нет сети и т.п.), нужен повтор. */
    fun ensureToday(context: Context): Boolean {
        return try {
            if (hasToday(context)) return true
            val today = LocalDate.now().toEpochDay()
            val pool = loadPool(context)
            Log.i("MuseumRepo", "pool size=" + (pool?.size ?: -1))
            if (pool.isNullOrEmpty()) return false
            val order = pool.sortedBy { (it.imageId.hashCode() * 31 + 7) * -1640531527 }
            val start = Math.floorMod(today, order.size.toLong()).toInt()
            for (attempt in 0 until min(30, order.size)) {
                val entry = order[(start + attempt) % order.size]
                val f = fetchObject(entry.imageId, entry.artist) ?: continue
                Log.i("MuseumRepo", "download " + f.url); if (download(context, f.url)) {
                    val p = f.painting
                    val meta = JSONObject()
                        .put("epochDay", today)
                        .put("title", p.title)
                        .put("artist", p.artist)
                        .put("date", p.date)
                    metaFile(context).writeText(meta.toString())
                    return true
                }
            }
            false
        } catch (e: Exception) {
            Log.w("MuseumRepo", "ensureToday failed: $e")
            false
        }
    }

    private fun loadPool(context: Context): List<Painting>? {
        val f = metPoolFile(context)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < POOL_MAX_AGE_MS
        if (fresh) {
            val cached = parsePool(f)
            if (!cached.isNullOrEmpty()) return cached
        }
        val loaded = fetchPool()
        if (loaded.isNotEmpty()) {
            val arr = JSONArray()
            for (p in loaded) {
                arr.put(
                    JSONObject().put("title", p.title).put("artist", p.artist)
                        .put("date", p.date).put("imageId", p.imageId)
                )
            }
            f.writeText(arr.toString())
            return loaded
        }
        return if (f.exists()) parsePool(f) else null
    }

    private fun parsePool(f: File): List<Painting>? = try {
        val arr = JSONArray(f.readText())
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Painting(o.getString("title"), o.getString("artist"), o.getString("date"), o.getString("imageId"))
        }
    } catch (e: Exception) {
        null
    }

    private fun searchIds(artist: String, paintingsOnly: Boolean): List<String> {
        val url = MET.replace("/v1", "/v1.1") + "/search?limit=" + PER_ARTIST + "&hasImages=true&isPublicDomain=true&artistOrCulture=true" +
                (if (paintingsOnly) "&medium=Paintings" else "") +
                "&q=" + URLEncoder.encode(artist, "UTF-8")
        val arr = JSONObject(httpGet(url)).optJSONArray("objectIDs") ?: return emptyList()
        return (0 until min(arr.length(), PER_ARTIST)).map { arr.getLong(it).toString() }
    }

    /** В пул кладём только id объектов Met; поле artist хранит строку поиска. */
    private fun fetchPool(): List<Painting> {
        val result = LinkedHashMap<String, Painting>()
        val names = if (INCLUDE_FAMOUS) ARTISTS + FAMOUS else ARTISTS
        for (artist in names) {
            try {
                var ids = searchIds(artist, true)
                if (ids.isEmpty()) ids = searchIds(artist, false)
                Log.i("MuseumRepo", "search " + artist + ": " + ids.size); for (id in ids) result[id] = Painting("", artist, "", id)
            } catch (e: Exception) {
                Log.w("MuseumRepo", "search $artist failed: $e")
            }
        }
        return result.values.toList()
    }

    private fun fetchObject(id: String, artistQuery: String): Fetched? {
        return try {
            val o = JSONObject(httpGet("$MET/objects/$id"))
            if (!o.optBoolean("isPublicDomain", false)) { Log.i("MuseumRepo", "$id not public domain"); return null }
            val img = str(o, "primaryImageSmall").ifEmpty { str(o, "primaryImage") }
            if (img.isEmpty()) { Log.i("MuseumRepo", "$id no image"); return null }
            val kind = str(o, "classification") + " " + str(o, "objectName")
            if (!kind.contains("paint", ignoreCase = true)) { Log.i("MuseumRepo", "$id not painting: $kind"); return null }
            val who = str(o, "artistDisplayName")
            if (!who.contains(artistQuery.substringAfterLast(' '), ignoreCase = true)) { Log.i("MuseumRepo", "$id wrong artist: $who"); return null }
            Fetched(Painting(str(o, "title"), who, str(o, "objectDate"), id), img)
        } catch (e: Exception) {
            Log.w("MuseumRepo", "object $id failed: $e")
            null
        }
    }

    /** org.json: optString на JSON null возвращает строку "null" — обходим. */
    private fun str(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key, "")

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code != 200) {
                Log.w("MuseumRepo", "HTTP $code for $url")
                throw IOException("HTTP $code")
            }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun download(context: Context, url: String): Boolean {
        val tmp = File(dir(context), "current.tmp")
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", USER_AGENT)
            if (c.responseCode != 200) {
                Log.w("MuseumRepo", "image HTTP " + c.responseCode + " " + url)
                return false
            }
            c.inputStream.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
        } catch (e: Exception) {
            Log.w("MuseumRepo", "download failed: $e")
            tmp.delete()
            return false
        } finally {
            c.disconnect()
        }
        // проверка: файл действительно декодируется как картинка
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tmp.path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            tmp.delete()
            return false
        }
        val target = imageFile(context)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return true
    }
    // ---------- композиция для виджета ----------

    /**
     * Картина целиком (без обрезки!) по центру, фон — её же размытая копия.
     * Виджет 2:1, а картины бывают любой пропорции: обрезка по центру превращала бы картину в полоску.
     * Снизу оставлено место под подпись.
     */
    fun compose(src: Bitmap, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

        // фон: кроп под пропорцию виджета -> крошечная копия -> растяжка с фильтрацией = размытие
        val sa = src.width.toFloat() / src.height
        val da = w.toFloat() / h
        val crop = if (sa > da) {
            val cw = (src.height * da).toInt()
            Rect((src.width - cw) / 2, 0, (src.width + cw) / 2, src.height)
        } else {
            val ch = (src.width / da).toInt()
            Rect(0, (src.height - ch) / 2, src.width, (src.height + ch) / 2)
        }
        val small = Bitmap.createBitmap(max(8, w / 24), max(8, h / 24), Bitmap.Config.ARGB_8888)
        Canvas(small).drawBitmap(src, crop, Rect(0, 0, small.width, small.height), paint)
        cv.drawBitmap(small, null, Rect(0, 0, w, h), paint)
        small.recycle()
        cv.drawColor(Color.argb(90, 0, 0, 0))

        // сама картина
        val topM = h * 0.05f
        val bottomM = h * 0.14f
        val sideM = w * 0.04f
        val availW = w - 2 * sideM
        val availH = h - topM - bottomM
        val k = min(availW / src.width, availH / src.height)
        val dw = src.width * k
        val dh = src.height * k
        val left = (w - dw) / 2f
        val top = topM + (availH - dh) / 2f
        cv.drawBitmap(src, null, RectF(left, top, left + dw, top + dh), paint)
        return out
    }
}
