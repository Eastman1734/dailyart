package com.alex.dailyart

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import kotlin.math.min

/**
 * Галерея из GALLERY_SIZE картин Metropolitan Museum (только public domain).
 * Каждый день окно сдвигается на одну картину: первая уходит, в конец добавляется следующая.
 * Сеть трогает только ensureToday() (из MuseumJobService, в фоне); виджет читает локальные файлы.
 */
object MuseumRepo {

    private const val TAG = "MuseumRepo"
    private const val MET = "https://collectionapi.metmuseum.org/public/collection/v1"
    private const val MET_SEARCH = "https://collectionapi.metmuseum.org/public/collection/v1.1/search"
    private const val USER_AGENT = "DailyArtWidget/1.0 (personal, non-commercial)"
    private const val PER_ARTIST = 40
    private const val POOL_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_FAILURES_IN_ROW = 5

    /** Сколько картин в галерее (столько карточек листает свайп). */
    const val GALLERY_SIZE = 12

    /** Художники для поиска. Фильтр на стороне приложения: public domain + живопись + фамилия совпала. */
    val ARTISTS: List<String> = listOf(
        "Wassily Kandinsky", "Paul Klee", "Piet Mondrian", "Robert Delaunay", "Sonia Delaunay",
        "František Kupka", "Kazimir Malevich", "Lyonel Feininger", "Franz Marc", "August Macke",
        "Alexej von Jawlensky", "Juan Gris", "Fernand Léger", "Arthur Dove", "Marsden Hartley",
        "Stuart Davis", "Joseph Mallord William Turner",
        "Claude Monet", "Vincent van Gogh", "Georges Seurat", "Paul Cézanne", "Paul Gauguin", "Henri Matisse"
    )

    /** title/artist/date + id объекта Met (в пуле artist — строка поиска, в галерее — настоящий автор). */
    class Painting(val title: String, val artist: String, val date: String, val imageId: String) {
        val caption: String
            get() = buildString {
                append(title)
                if (artist.isNotEmpty()) append(" — ").append(artist)
                if (date.isNotEmpty()) append(", ").append(date)
            }
    }

    private class Fetched(val painting: Painting, val url: String)

    private sealed class Probe {
        object Skip : Probe()
        object NetError : Probe()
        class Ok(val fetched: Fetched) : Probe()
    }

    private class HttpError(val code: Int) : IOException("HTTP $code")

    private class State(var epochDay: Long, var cursor: Int, val items: MutableList<Painting>)

    // ---------- файлы ----------

    private fun dir(context: Context): File = File(context.filesDir, "museum").apply { mkdirs() }
    private fun galleryDir(context: Context): File = File(dir(context), "gallery").apply { mkdirs() }
    private fun imageFile(context: Context, id: String) = File(galleryDir(context), "$id.jpg")
    private fun stateFile(context: Context) = File(galleryDir(context), "gallery.json")
    private fun poolFile(context: Context) = File(dir(context), "pool_met.json")

    private fun readState(context: Context): State {
        return try {
            val f = stateFile(context)
            if (!f.exists()) return State(-1L, 0, mutableListOf())
            val o = JSONObject(f.readText())
            val arr = o.getJSONArray("items")
            val items = mutableListOf<Painting>()
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                items.add(Painting(e.optString("title"), e.optString("artist"), e.optString("date"), e.getString("id")))
            }
            State(o.optLong("epochDay", -1L), o.optInt("cursor", 0), items)
        } catch (e: Exception) {
            State(-1L, 0, mutableListOf())
        }
    }

    private fun writeState(context: Context, st: State) {
        val arr = JSONArray()
        for (p in st.items) {
            arr.put(
                JSONObject().put("id", p.imageId).put("title", p.title)
                    .put("artist", p.artist).put("date", p.date)
            )
        }
        val o = JSONObject().put("epochDay", st.epochDay).put("cursor", st.cursor).put("items", arr)
        stateFile(context).writeText(o.toString())
    }

    // ---------- чтение (без сети) ----------

    /** Картины, чьи файлы реально лежат на диске, в порядке показа. */
    fun gallery(context: Context): List<Painting> =
        readState(context).items.filter { imageFile(context, it.imageId).exists() }

    fun loadBitmap(context: Context, p: Painting): Bitmap? =
        BitmapFactory.decodeFile(imageFile(context, p.imageId).path)

    /** Галерея на сегодня собрана полностью. */
    fun hasToday(context: Context): Boolean {
        val st = readState(context)
        return st.epochDay == LocalDate.now().toEpochDay() && st.items.size >= GALLERY_SIZE
    }

    /**
     * Картина на весь виджет: масштаб до заполнения и обрезка по центру, без полей.
     */
    fun fill(src: Bitmap, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sa = src.width.toFloat() / src.height
        val da = w.toFloat() / h
        val crop = if (sa > da) {
            val cw = (src.height * da).toInt()
            Rect((src.width - cw) / 2, 0, (src.width + cw) / 2, src.height)
        } else {
            val ch = (src.width / da).toInt()
            Rect(0, (src.height - ch) / 2, src.width, (src.height + ch) / 2)
        }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        Canvas(out).drawBitmap(src, crop, Rect(0, 0, w, h), paint)
        return out
    }

    // ---------- сеть (только из фонового потока!) ----------

    /** true — галерея на сегодня собрана полностью. false — не вышло (сеть и т.п.), нужен повтор. */
    fun ensureToday(context: Context): Boolean {
        return try {
            val today = LocalDate.now().toEpochDay()
            val st = readState(context)
            if (st.epochDay == today && st.items.size >= GALLERY_SIZE) return true

            // старые файлы от версии с одной картиной
            File(dir(context), "current.jpg").delete()
            File(dir(context), "current.json").delete()

            // окно сдвигается: за каждый пропущенный день первая картина уходит
            if (st.epochDay in 0 until today) {
                val shift = min(today - st.epochDay, GALLERY_SIZE.toLong()).toInt()
                repeat(shift) {
                    if (st.items.isNotEmpty()) {
                        val gone = st.items.removeAt(0)
                        imageFile(context, gone.imageId).delete()
                    }
                }
            }
            st.epochDay = today
            writeState(context, st)

            val pool = loadPool(context)
            if (pool.isNullOrEmpty()) return false
            val order = pool.sortedBy { (it.imageId.hashCode() * 31 + 7) * -1640531527 }
            if (st.items.isEmpty() && st.cursor == 0) {
                st.cursor = Math.floorMod(today, order.size.toLong()).toInt()
            }

            var failures = 0
            var tried = 0
            while (st.items.size < GALLERY_SIZE && tried < order.size && failures < MAX_FAILURES_IN_ROW) {
                val entry = order[st.cursor % order.size]
                st.cursor = (st.cursor + 1) % order.size
                tried++
                if (st.items.any { it.imageId == entry.imageId }) continue
                when (val r = probe(entry.imageId, entry.artist)) {
                    is Probe.Skip -> continue
                    is Probe.NetError -> {
                        failures++
                        continue
                    }
                    is Probe.Ok -> {
                        if (download(imageFile(context, entry.imageId), r.fetched.url)) {
                            failures = 0
                            st.items.add(r.fetched.painting)
                            writeState(context, st)
                            Log.i(TAG, "gallery " + st.items.size + "/" + GALLERY_SIZE + ": " + r.fetched.painting.caption)
                        } else {
                            failures++
                        }
                    }
                }
            }
            writeState(context, st)
            st.items.size >= GALLERY_SIZE
        } catch (e: Exception) {
            Log.w(TAG, "ensureToday failed: $e")
            false
        }
    }

    private fun loadPool(context: Context): List<Painting>? {
        val f = poolFile(context)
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
        val url = MET_SEARCH + "?limit=" + PER_ARTIST + "&hasImages=true&isPublicDomain=true&artistOrCulture=true" +
                (if (paintingsOnly) "&medium=Paintings" else "") +
                "&q=" + URLEncoder.encode(artist, "UTF-8")
        val arr = JSONObject(httpGet(url)).optJSONArray("objectIDs") ?: return emptyList()
        return (0 until min(arr.length(), PER_ARTIST)).map { arr.getLong(it).toString() }
    }

    /** В пул кладём только id объектов Met; поле artist хранит строку поиска. */
    private fun fetchPool(): List<Painting> {
        val result = LinkedHashMap<String, Painting>()
        var failures = 0
        for (artist in ARTISTS) {
            try {
                var ids = searchIds(artist, true)
                if (ids.isEmpty()) ids = searchIds(artist, false)
                failures = 0
                Log.i(TAG, "search " + artist + ": " + ids.size)
                for (id in ids) result[id] = Painting("", artist, "", id)
            } catch (e: Exception) {
                Log.w(TAG, "search $artist failed: $e")
                failures++
                if (failures >= 3) break
            }
        }
        return result.values.toList()
    }

    private fun probe(id: String, artistQuery: String): Probe {
        return try {
            val o = JSONObject(httpGet("$MET/objects/$id"))
            if (!o.optBoolean("isPublicDomain", false)) return Probe.Skip
            val img = str(o, "primaryImageSmall").ifEmpty { str(o, "primaryImage") }
            if (img.isEmpty()) return Probe.Skip
            val kind = str(o, "classification") + " " + str(o, "objectName")
            if (!kind.contains("paint", ignoreCase = true)) return Probe.Skip
            val who = str(o, "artistDisplayName")
            if (!who.contains(artistQuery.substringAfterLast(' '), ignoreCase = true)) return Probe.Skip
            Probe.Ok(Fetched(Painting(str(o, "title"), who, str(o, "objectDate"), id), img))
        } catch (e: HttpError) {
            if (e.code == 404) {
                Probe.Skip
            } else {
                Log.w(TAG, "object $id: $e")
                Probe.NetError
            }
        } catch (e: IOException) {
            Log.w(TAG, "object $id: $e")
            Probe.NetError
        } catch (e: Exception) {
            Log.w(TAG, "object $id parse failed: $e")
            Probe.Skip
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
            if (code != 200) throw HttpError(code)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun download(target: File, url: String): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", USER_AGENT)
            if (c.responseCode != 200) {
                Log.w(TAG, "image HTTP " + c.responseCode + " " + url)
                return false
            }
            c.inputStream.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
        } catch (e: Exception) {
            Log.w(TAG, "download failed: $e")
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
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return true
    }
}
