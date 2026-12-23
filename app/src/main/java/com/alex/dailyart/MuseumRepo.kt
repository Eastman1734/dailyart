package com.alex.dailyart

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.min

/**
 * Галерея из GALLERY_SIZE картин в общественном достоянии из двух музеев:
 * Metropolitan Museum (источник "met") и Art Institute of Chicago (источник "aic").
 * Каждый день окно сдвигается на одну картину: первая уходит, в конец добавляется следующая.
 * Сеть трогает только ensureToday() (из MuseumJobService, в фоне); виджет читает локальные файлы.
 */
object MuseumRepo {

    private const val TAG = "MuseumRepo"
    private const val MET = "https://collectionapi.metmuseum.org/public/collection/v1"
    private const val MET_SEARCH = "https://collectionapi.metmuseum.org/public/collection/v1.1/search"
    private const val AIC_SEARCH = "https://api.artic.edu/api/v1/artworks/search"
    private const val AIC_IIIF = "https://www.artic.edu/iiif/2"
    private const val AIC_WIDTH = 1200
    private const val USER_AGENT = "DailyArtWidget/1.0 (https://github.com/Eastman1734/dailyart; personal, non-commercial)"
    private const val PER_ARTIST = 40
    private const val POOL_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val SOURCE_COUNT = 3
    private const val WIKI_SPARQL = "https://query.wikidata.org/sparql"
    private const val WIKI_BUDGET_MS = 60L * 1000
    /** Сколько художников опрашивать в музеях за одну сборку пула: всех подряд слишком долго. */
    private const val MUSEUM_ARTISTS_PER_BUILD = 20
    private const val DOWNLOAD_PAUSE_MS = 1500L
    private const val SOURCE_FAILS_IN_ROW = 3

    private const val MIN_POOL = 100
    private var logFile: File? = null

    /** Запись причин в files/diag.log: logcat на некоторых телефонах ничего не показывает. */
    private fun log(msg: String) {
        Log.w(TAG, msg)
        val f = logFile ?: return
        try {
            if (f.length() > 200_000) f.delete()
            f.appendText(LocalTime.now().toString().take(8) + " " + msg + "\n")
        } catch (e: IOException) {
            Log.w(TAG, "diag: $e")
        }
    }

    /** Сколько картин в галерее. */
    const val GALLERY_SIZE = 300

    /** Художники для поиска (оба музея). Фильтр: public domain + живопись + фамилия совпала. */
    val ARTISTS: List<String> = listOf(
        "Wassily Kandinsky", "Paul Klee", "Piet Mondrian", "Robert Delaunay", "Sonia Delaunay",
        "František Kupka", "Kazimir Malevich", "Lyonel Feininger", "Franz Marc", "August Macke",
        "Alexej von Jawlensky", "Juan Gris", "Fernand Léger", "Arthur Dove", "Marsden Hartley",
        "Stuart Davis", "Joseph Mallord William Turner",
        "Claude Monet", "Vincent van Gogh", "Georges Seurat", "Paul Cézanne", "Paul Gauguin", "Henri Matisse",
        "Pablo Picasso", "Georges Braque", "Joan Miró", "Salvador Dalí", "Marc Chagall",
        "Amedeo Modigliani", "Egon Schiele", "Gustav Klimt", "Edvard Munch", "Ernst Ludwig Kirchner",
        "Emil Nolde", "Max Beckmann", "Oskar Kokoschka", "Otto Dix", "George Grosz",
        "El Lissitzky", "Lyubov Popova", "Natalia Goncharova", "Mikhail Larionov", "Theo van Doesburg",
        "Giorgio de Chirico", "Umberto Boccioni", "Giacomo Balla", "Raoul Dufy", "André Derain",
        "Maurice de Vlaminck", "Pierre Bonnard", "Édouard Vuillard", "Henri Rousseau", "Maurice Utrillo",
        "Chaïm Soutine", "Diego Rivera", "Frida Kahlo", "Georgia O'Keeffe", "Edward Hopper",
        "George Bellows", "Charles Demuth", "René Magritte", "Max Ernst", "Yves Tanguy",
        "Mark Rothko", "Jackson Pollock", "Willem de Kooning", "Francis Bacon", "Andy Warhol",
        "Roy Lichtenstein", "Gerhard Richter", "David Hockney", "Jasper Johns", "Yayoi Kusama",
        "Jean-Michel Basquiat"
    )

    /** key = "met-<id объекта>" или "aic-<image_id>". */
    class Painting(val key: String, val title: String, val artist: String, val date: String) {
        val caption: String
            get() = buildString {
                append(title)
                if (artist.isNotEmpty()) append(" — ").append(artist)
                if (date.isNotEmpty()) append(", ").append(date)
            }
    }

    /** Кандидат в пуле. У Met данные картины узнаём при проверке объекта, у AIC они есть сразу. */
    private class Candidate(
        val source: String, val key: String, val query: String,
        val title: String, val artist: String, val date: String, val url: String
    )

    private class Resolved(val painting: Painting, val url: String)

    private sealed class Probe {
        object Skip : Probe()
        object NetError : Probe()
        class Ok(val resolved: Resolved) : Probe()
    }

    private class HttpError(val code: Int) : IOException("HTTP $code")

    private class State(var epochDay: Long, var cursor: Int, val items: MutableList<Painting>)

    // ---------- файлы ----------

    private fun dir(context: Context): File = File(context.filesDir, "museum").apply { mkdirs() }
    private fun galleryDir(context: Context): File = File(dir(context), "gallery2").apply { mkdirs() }
    private fun imageFile(context: Context, key: String) = File(galleryDir(context), "$key.jpg")
    private fun stateFile(context: Context) = File(galleryDir(context), "gallery.json")
    private fun poolFile(context: Context) = File(dir(context), "pool_v4.json")

    private fun readState(context: Context): State {
        return try {
            val f = stateFile(context)
            if (!f.exists()) return State(-1L, 0, mutableListOf())
            val o = JSONObject(f.readText())
            val arr = o.getJSONArray("items")
            val items = mutableListOf<Painting>()
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                items.add(Painting(e.getString("key"), e.optString("title"), e.optString("artist"), e.optString("date")))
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
                JSONObject().put("key", p.key).put("title", p.title)
                    .put("artist", p.artist).put("date", p.date)
            )
        }
        val o = JSONObject().put("epochDay", st.epochDay).put("cursor", st.cursor).put("items", arr)
        stateFile(context).writeText(o.toString())
    }

    // ---------- чтение (без сети) ----------

    /** Картины, чьи файлы реально лежат на диске, в порядке показа. */
    fun gallery(context: Context): List<Painting> =
        readState(context).items.filter { imageFile(context, it.key).exists() }

    fun loadBitmap(context: Context, p: Painting): Bitmap? =
        BitmapFactory.decodeFile(imageFile(context, p.key).path)

    /** Галерея на сегодня собрана полностью. */
    fun hasToday(context: Context): Boolean {
        val st = readState(context)
        return st.epochDay == LocalDate.now().toEpochDay() && st.items.size >= GALLERY_SIZE
    }

    /** Картина на весь виджет: масштаб до заполнения и обрезка по центру, без полей. */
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

    // ---------- сохранение в галерею телефона ----------

    enum class Saved { ORIGINAL, COPY, FAILED }

    /** Качает оригинал и пишет в Pictures/DailyArt; если не вышло — копирует уменьшенный файл из кэша. Только из фонового потока. */
    fun save(context: Context, p: Painting, progress: (Int) -> Unit): Saved {
        logFile = File(context.filesDir, "diag.log")
        try {
            val url = originalUrl(context, p.key)
            if (!url.isNullOrEmpty() && saveOriginal(context, "museum_${p.key}_original", url, progress)) return Saved.ORIGINAL
        } catch (e: Exception) {
            log("save original ${p.key}: $e")
        }
        val copied = insertImage(context, "museum_${p.key}.jpg", "image/jpeg") { out ->
            imageFile(context, p.key).inputStream().use { it.copyTo(out) }
        }
        return if (copied) Saved.COPY else Saved.FAILED
    }

    private fun originalUrl(context: Context, key: String): String? = when {
        key.startsWith("met-") -> str(JSONObject(httpGet("$MET/objects/" + key.removePrefix("met-"))), "primaryImage")
        // полный размер Чикагский музей не отдаёт, 1686 px — наибольший из описанных в его API
        key.startsWith("aic-") -> "$AIC_IIIF/" + key.removePrefix("aic-") + "/full/1686,/0/default.jpg"
        key.startsWith("wd-") -> wikiUrl(context, key)?.substringBefore("?width=")
        else -> null
    }

    private fun wikiUrl(context: Context, key: String): String? {
        val cache = JSONObject(File(dir(context), "wiki.json").readText())
        for (artist in cache.keys()) {
            val arr = cache.getJSONArray(artist)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.getString("key") == key) return o.getString("url")
            }
        }
        return null
    }

    private fun saveOriginal(context: Context, name: String, url: String, progress: (Int) -> Unit): Boolean {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            identify(c)
            if (c.responseCode != 200) {
                log("original HTTP " + c.responseCode + " " + url)
                return false
            }
            val mime = c.contentType?.substringBefore(';')?.trim() ?: return false
            val ext = when (mime) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/tiff" -> "tif"
                "image/gif" -> "gif"
                else -> return false
            }
            val total = c.contentLengthLong
            return insertImage(context, "$name.$ext", mime) { out ->
                c.inputStream.use { ins ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = -1
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = if (total > 0) (done * 100 / total).toInt() else -1
                        if (percent != shown) {
                            shown = percent
                            progress(percent)
                        }
                    }
                    if (total > 0 && done != total) throw IOException("обрыв загрузки: $done из $total")
                }
            }
        } finally {
            c.disconnect()
        }
    }

    /** Пока файл пишется, он скрыт из галереи; недописанный удаляется. */
    private fun insertImage(context: Context, name: String, mime: String, write: (OutputStream) -> Unit): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DailyArt")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)!!.use { write(it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            true
        } catch (e: Exception) {
            log("save $name: $e")
            resolver.delete(uri, null, null)
            false
        }
    }

    // ---------- сеть (только из фонового потока!) ----------

    /** true — галерея на сегодня собрана полностью. false — не вышло (сеть и т.п.), нужен повтор. */
    @Synchronized
    fun ensureToday(context: Context, onAdded: () -> Unit = {}): Boolean {
        logFile = File(context.filesDir, "diag.log")
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)!!
            log("start: network=" + (cm.activeNetwork != null) + " metered=" + cm.isActiveNetworkMetered)
            val today = LocalDate.now().toEpochDay()
            val st = readState(context)
            if (st.epochDay == today && st.items.size >= GALLERY_SIZE) return true

            // файлы прежних версий
            File(dir(context), "current.jpg").delete()
            File(dir(context), "current.json").delete()
            File(dir(context), "pool_met.json").delete()
            File(dir(context), "pool_v3.json").delete()
            File(dir(context), "gallery").deleteRecursively()

            // окно сдвигается: за каждый пропущенный день первая картина уходит
            if (st.epochDay in 0 until today) {
                val shift = min(today - st.epochDay, GALLERY_SIZE.toLong()).toInt()
                repeat(shift) {
                    if (st.items.isNotEmpty()) {
                        val gone = st.items.removeAt(0)
                        imageFile(context, gone.key).delete()
                    }
                }
            }
            st.epochDay = today
            writeState(context, st)

            val pool = loadPool(context)
            if (pool.isNullOrEmpty()) return false
            val order = pool.sortedBy { (it.key.hashCode() * 31 + 7) * -1640531527 }
            if (st.items.isEmpty() && st.cursor == 0) {
                st.cursor = Math.floorMod(today, order.size.toLong()).toInt()
            }

            // источник, который 3 раза подряд не отвечает, на этот запуск отключаем — остальные продолжают
            val fails = HashMap<String, Int>()
            val blocked = HashSet<String>()
            var tried = 0
            while (st.items.size < GALLERY_SIZE && tried < order.size && blocked.size < SOURCE_COUNT) {
                if (cm.isActiveNetworkMetered) { // Wi-Fi пропал: мобильный трафик не тратим
                    log("stop: network became metered")
                    break
                }
                val c = order[st.cursor % order.size]
                st.cursor = (st.cursor + 1) % order.size
                tried++
                if (c.source in blocked) continue
                if (st.items.any { it.key == c.key }) continue

                val probe = if (c.source == "met") probeMet(c) else Probe.Ok(
                    Resolved(Painting(c.key, c.title, c.artist, c.date), c.url)
                )
                when (probe) {
                    is Probe.Skip -> continue
                    is Probe.NetError -> {
                        val n = (fails[c.source] ?: 0) + 1
                        fails[c.source] = n
                        if (n >= SOURCE_FAILS_IN_ROW) {
                            blocked.add(c.source)
                            log("source " + c.source + " disabled for this run")
                        }
                    }
                    is Probe.Ok -> {
                        Thread.sleep(DOWNLOAD_PAUSE_MS) // Wikimedia отвечает 429 на частые запросы
                        if (download(imageFile(context, c.key), probe.resolved.url)) {
                            fails[c.source] = 0
                            st.items.add(probe.resolved.painting)
                            writeState(context, st)
                            onAdded() // картина видна сразу, не дожидаясь всех двенадцати
                            log("gallery " + st.items.size + "/" + GALLERY_SIZE + " [" + c.source + "]: " + probe.resolved.painting.caption)
                        } else {
                            val n = (fails[c.source] ?: 0) + 1
                            fails[c.source] = n
                            if (n >= SOURCE_FAILS_IN_ROW) {
                                blocked.add(c.source)
                                log("source " + c.source + " disabled for this run")
                            }
                        }
                    }
                }
            }
            writeState(context, st)
            log("end: gallery=" + st.items.size + " tried=" + tried + " pool=" + order.size + " blocked=" + blocked)
            st.items.size >= GALLERY_SIZE
        } catch (e: Exception) {
            log("ensureToday failed: $e")
            false
        }
    }

    // ---------- пул кандидатов ----------

    private fun museumPool(context: Context): List<Candidate>? {
        val f = poolFile(context)
        val cached = if (f.exists()) parsePool(f) else null
        if (!cached.isNullOrEmpty()) {
            val age = System.currentTimeMillis() - f.lastModified()
            val hasAic = cached.any { it.source == "aic" }
            val hasMet = cached.any { it.source == "met" }
            // неполный пул (без одного из музеев) пересобираем раз в сутки
            if (cached.size >= MIN_POOL && (age < DAY_MS || (hasAic && hasMet && age < POOL_MAX_AGE_MS))) return cached
        }
        val loaded = fetchPool()
        if (loaded.isNotEmpty() && (loaded.size >= MIN_POOL || loaded.size >= (cached?.size ?: 0))) {
            val arr = JSONArray()
            for (c in loaded) {
                arr.put(
                    JSONObject().put("source", c.source).put("key", c.key).put("query", c.query)
                        .put("title", c.title).put("artist", c.artist).put("date", c.date).put("url", c.url)
                )
            }
            f.writeText(arr.toString())
            return loaded
        }
        return cached
    }

    private fun loadPool(context: Context): List<Candidate> =
        museumPool(context).orEmpty() + wikiPool(context)

    // ---------- Wikimedia Commons (отбор через Wikidata) ----------

    /**
     * Список копится по художникам в wiki.json: системное задание ограничено по времени,
     * поэтому то, что не успели или что не ответило, доберётся в следующий раз.
     */
    private fun wikiPool(context: Context): List<Candidate> {
        val f = File(dir(context), "wiki.json")
        val cache = try { JSONObject(f.readText()) } catch (e: Exception) { JSONObject() }
        val stop = System.currentTimeMillis() + WIKI_BUDGET_MS
        var failures = 0
        for (artist in ARTISTS.shuffled()) {
            if (cache.has(artist)) continue
            if (failures >= 3 || System.currentTimeMillis() > stop) break
            try {
                Thread.sleep(1100)
                cache.put(artist, wikiSearch(artist))
                f.writeText(cache.toString())
                failures = 0
            } catch (e: Exception) {
                log("wiki search $artist failed: $e")
                failures++
            }
        }
        val out = LinkedHashMap<String, Candidate>()
        for (artist in ARTISTS) {
            val arr = cache.optJSONArray(artist) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val key = o.getString("key")
                out[key] = Candidate("wiki", key, artist, o.optString("title"), artist, o.optString("date"), o.getString("url"))
            }
        }
        log("wiki pool size=" + out.size)
        return out.values.toList()
    }

    private fun wikiSearch(artist: String): JSONArray {
        val sparql = "SELECT ?item ?itemLabel ?img ?d WHERE { ?c rdfs:label|skos:altLabel \"" + artist + "\"@en; wdt:P31 wd:Q5. " +
                "?item wdt:P170 ?c; wdt:P31 wd:Q3305213; wdt:P18 ?img; wikibase:sitelinks ?n. OPTIONAL { ?item wdt:P571 ?d } " +
                "SERVICE wikibase:label { bd:serviceParam wikibase:language \"ru,en,mul\". } } ORDER BY DESC(?n) LIMIT 80"
        val rows = JSONObject(httpGet(WIKI_SPARQL + "?format=json&query=" + URLEncoder.encode(sparql, "UTF-8")))
            .getJSONObject("results").getJSONArray("bindings")
        val out = JSONArray()
        for (i in 0 until rows.length()) {
            val o = rows.getJSONObject(i)
            fun value(name: String) = o.optJSONObject(name)?.optString("value") ?: ""
            val date = value("d")
            out.put(
                JSONObject()
                    .put("key", "wd-" + value("item").substringAfterLast('/'))
                    .put("title", value("itemLabel"))
                    .put("date", if (date.length > 4 && date[0].isDigit()) date.take(4) else "")
                    .put("url", value("img").replace("http://", "https://") + "?width=960")
            )
        }
        return out
    }

    private fun parsePool(f: File): List<Candidate>? = try {
        val arr = JSONArray(f.readText())
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Candidate(
                o.getString("source"), o.getString("key"), o.optString("query"),
                o.optString("title"), o.optString("artist"), o.optString("date"), o.optString("url")
            )
        }
    } catch (e: Exception) {
        null
    }

    private fun fetchPool(): List<Candidate> {
        val result = LinkedHashMap<String, Candidate>()
        val artists = ARTISTS.shuffled().take(MUSEUM_ARTISTS_PER_BUILD)
        fetchMetPool(artists, result)
        fetchAicPool(artists, result)
        log("pool size=" + result.size)
        return result.values.toList()
    }

    private fun fetchMetPool(artists: List<String>, out: MutableMap<String, Candidate>) {
        var failures = 0
        for (artist in artists) {
            try {
                var ids = metSearchIds(artist, true)
                if (ids.isEmpty()) ids = metSearchIds(artist, false)
                failures = 0
                log("met search " + artist + ": " + ids.size)
                for (id in ids) out["met-$id"] = Candidate("met", "met-$id", artist, "", "", "", "")
            } catch (e: Exception) {
                log("met search $artist failed: $e")
                failures++
                if (failures >= 3) break
            }
        }
    }

    private fun metSearchIds(artist: String, paintingsOnly: Boolean): List<String> {
        val url = MET_SEARCH + "?limit=" + PER_ARTIST + "&hasImages=true&isPublicDomain=true&artistOrCulture=true" +
                (if (paintingsOnly) "&medium=Paintings" else "") +
                "&q=" + URLEncoder.encode(artist, "UTF-8")
        val arr = JSONObject(httpGet(url)).optJSONArray("objectIDs") ?: return emptyList()
        return (0 until min(arr.length(), PER_ARTIST)).map { arr.getLong(it).toString() }
    }

    private fun fetchAicPool(artists: List<String>, out: MutableMap<String, Candidate>) {
        var failures = 0
        for (artist in artists) {
            try {
                Thread.sleep(1000) // Чикаго: не чаще 60 запросов в минуту
                val surname = artist.substringAfterLast(' ')
                val url = AIC_SEARCH + "?q=" + URLEncoder.encode(artist, "UTF-8") +
                        "&query%5Bterm%5D%5Bis_public_domain%5D=true" +
                        "&fields=id,title,artist_title,date_display,image_id,artwork_type_title" +
                        "&limit=" + PER_ARTIST
                val data = JSONObject(httpGet(url)).getJSONArray("data")
                failures = 0
                var n = 0
                for (i in 0 until data.length()) {
                    val o = data.getJSONObject(i)
                    val imageId = str(o, "image_id")
                    if (imageId.isEmpty()) continue
                    if (!str(o, "artwork_type_title").equals("Painting", ignoreCase = true)) continue
                    val who = str(o, "artist_title")
                    if (!who.contains(surname, ignoreCase = true)) continue
                    out["aic-$imageId"] = Candidate(
                        "aic", "aic-$imageId", artist,
                        str(o, "title"), who, str(o, "date_display"),
                        "$AIC_IIIF/$imageId/full/$AIC_WIDTH,/0/default.jpg"
                    )
                    n++
                }
                log("aic search " + artist + ": " + n)
            } catch (e: Exception) {
                log("aic search $artist failed: $e")
                failures++
                if (failures >= 3) break
            }
        }
    }

    // ---------- Met: проверка объекта ----------

    private fun probeMet(c: Candidate): Probe {
        val id = c.key.removePrefix("met-")
        return try {
            Thread.sleep(250)
            val o = JSONObject(httpGet("$MET/objects/$id"))
            if (!o.optBoolean("isPublicDomain", false)) return skip(id, "not public domain")
            val img = str(o, "primaryImageSmall").ifEmpty { str(o, "primaryImage") }
            if (img.isEmpty()) return skip(id, "no image")
            val kind = str(o, "classification") + " " + str(o, "objectName")
            if (!kind.contains("paint", ignoreCase = true)) return skip(id, "not a painting")
            val who = str(o, "artistDisplayName")
            if (!who.contains(c.query.substringAfterLast(' '), ignoreCase = true)) return skip(id, "other artist")
            Probe.Ok(Resolved(Painting(c.key, str(o, "title"), who, str(o, "objectDate")), img))
        } catch (e: HttpError) {
            if (e.code == 404) {
                skip(id, "404")
            } else {
                log("object $id: $e")
                Probe.NetError
            }
        } catch (e: IOException) {
            log("object $id: $e")
            Probe.NetError
        } catch (e: Exception) {
            log("object $id parse failed: $e")
            Probe.Skip
        }
    }

    private fun skip(id: String, why: String): Probe {
        log("met $id skip: $why")
        return Probe.Skip
    }

    /** org.json: optString на JSON null возвращает строку "null" — обходим. */
    private fun str(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key, "")

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            identify(c)
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code != 200) throw HttpError(code)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** Институт искусств Чикаго просит своих клиентов присылать заголовок AIC-User-Agent. */
    private fun identify(c: HttpURLConnection) {
        // картинки: на нашу подпись сайт отвечает 403, поэтому User-Agent оставляем системный
        if (c.url.host == "www.artic.edu") {
            c.setRequestProperty("AIC-User-Agent", "DailyArt (https://github.com/Eastman1734/dailyart)")
            return
        }
        c.setRequestProperty("User-Agent", USER_AGENT)
        if (c.url.host.endsWith("artic.edu")) c.setRequestProperty("AIC-User-Agent", USER_AGENT)
    }

    private fun download(target: File, url: String): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            identify(c)
            if (c.responseCode != 200) {
                log("image HTTP " + c.responseCode + " " + url)
                return false
            }
            c.inputStream.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
        } catch (e: Exception) {
            log("download failed: $e")
            tmp.delete()
            return false
        } finally {
            c.disconnect()
        }
        // проверка: файл действительно декодируется как картинка
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tmp.path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            log("not an image: $url")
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
