package pl.mwgo.ffsync

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import pl.mwgo.ffsync.FilmHint.Place
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.roundToLong

/**
 * What surrounds a place, from OpenStreetMap and Open-Meteo's terrain heights,
 * and how cloudy it is there. Only the centre of a cell some 200 m across
 * leaves the phone; a cell's surroundings are kept on disk, its sky for half an hour.
 */
object Surroundings {

    data class Result(val place: Place?, val cloudCover: Int?)

    private const val FILE = "surroundings.json"
    private const val PLACE_CELL = 0.002
    private const val SKY_CELL = 0.05
    private const val SKY_FRESH_MS = 30 * 60_000L
    private const val RETRY_MS = 5 * 60_000L
    private const val KEEP_CELLS = 500
    private const val TIMEOUT_MS = 20_000
    /** OpenStreetMap's servers queue a query while busy. */
    private const val OVERPASS_TIMEOUT_MS = 45_000
    private const val AGENT = "FFSync/0.1 (Android)"

    private val executor = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var places: LinkedHashMap<String, Place>? = null
    private val skies = HashMap<String, Pair<Long, Int>>()
    private val failed = HashMap<String, Long>()
    private val asking = HashSet<String>()

    /** What is known without asking anyone. */
    fun known(context: Context, latitude: Double, longitude: Double): Result = synchronized(this) {
        val place = loaded(context)[cell(latitude, longitude, PLACE_CELL)]
        val sky = skies[cell(latitude, longitude, SKY_CELL)]
            ?.takeIf { System.currentTimeMillis() - it.first <= SKY_FRESH_MS }?.second
        Result(place, sky)
    }

    /** What is missing is asked for in the background, [done] then called on the main thread. */
    fun lookUp(context: Context, latitude: Double, longitude: Double, done: (Result) -> Unit) {
        val app = context.applicationContext
        val placeKey = cell(latitude, longitude, PLACE_CELL)
        val skyKey = cell(latitude, longitude, SKY_CELL)
        val now = System.currentTimeMillis()
        val (needPlace, needSky) = synchronized(this) {
            val known = known(app, latitude, longitude)
            fun wanted(key: String, missing: Boolean) =
                missing && key !in asking && now - (failed[key] ?: 0L) > RETRY_MS
            val place = wanted(placeKey, known.place == null)
            val sky = wanted(skyKey, known.cloudCover == null)
            if (place) asking += placeKey
            if (sky) asking += skyKey
            place to sky
        }
        if (!needPlace && !needSky) return
        executor.execute {
            if (needSky) {
                val (lat, lon) = centre(skyKey)
                val cover = runCatching { askCloudCover(lat, lon) }
                    .onFailure { Log.w(Prefs.TAG, "Sky unknown: $it") }.getOrNull()
                synchronized(this) {
                    asking -= skyKey
                    if (cover == null) failed[skyKey] = System.currentTimeMillis()
                    else skies[skyKey] = System.currentTimeMillis() to cover
                }
                // The sky comes quickly, OpenStreetMap may take its time.
                if (needPlace) known(app, latitude, longitude).let { main.post { done(it) } }
            }
            if (needPlace) {
                val (lat, lon) = centre(placeKey)
                val place = runCatching { askPlace(lat, lon) }
                    .onFailure { Log.w(Prefs.TAG, "Surroundings unknown: $it") }.getOrNull()
                synchronized(this) {
                    asking -= placeKey
                    if (place == null) failed[placeKey] = System.currentTimeMillis() else remember(app, placeKey, place)
                }
            }
            val result = known(app, latitude, longitude)
            main.post { done(result) }
        }
    }

    fun cell(latitude: Double, longitude: Double, size: Double = PLACE_CELL): String =
        String.format(Locale.US, "%.3f,%.3f", (latitude / size).roundToLong() * size, (longitude / size).roundToLong() * size)

    /**
     * A town wins over the rest, then trees overhead, then water close by,
     * then high or steep ground; anything else is open country.
     */
    fun classify(areas: Set<String>, buildings: Int, water: Int, heights: List<Double>): Place {
        val builtUp = areas.any { it in BUILT_UP }
        return when {
            buildings >= 15 || (builtUp && buildings >= 5) -> Place.CITY
            "landuse=forest" in areas || "natural=wood" in areas -> Place.FOREST
            water > 0 || "natural=water" in areas || "natural=beach" in areas -> Place.WATER
            mountainous(heights) || "natural=mountain_range" in areas -> Place.MOUNTAINS
            else -> Place.OPEN
        }
    }

    /** The first height the spot itself, the rest a kilometre around it. */
    fun mountainous(heights: List<Double>): Boolean {
        val spot = heights.firstOrNull() ?: return false
        return spot >= 800 || heights.max() - heights.min() >= 150
    }

    private val OVERPASS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
    )

    private val BUILT_UP = setOf(
        "landuse=residential", "landuse=commercial", "landuse=retail", "landuse=industrial",
    )

    private fun askPlace(latitude: Double, longitude: Double): Place {
        val at = String.format(Locale.US, "%.5f,%.5f", latitude, longitude)
        val query = """
            [out:json][timeout:40];
            is_in($at)->.a;
            area.a[~"^(landuse|natural)$"~"."];
            out tags;
            way(around:200,$at)[building];
            out count;
            nwr(around:250,$at)[~"^(natural|water|waterway)$"~"^(water|coastline|beach|lake|pond|river|riverbank)$"];
            out count;
        """.trimIndent()
        val form = "data=" + URLEncoder.encode(query, "UTF-8")
        // The main server turns queries away when busy; a mirror then answers instead.
        var failure: Throwable? = null
        val text = OVERPASS.firstNotNullOfOrNull { server ->
            runCatching { request(server, form, OVERPASS_TIMEOUT_MS) }.onFailure { failure = it }.getOrNull()
        } ?: throw failure ?: IllegalStateException("No Overpass server")
        val answer = JSONObject(text)
        val areas = HashSet<String>()
        val counts = ArrayList<Int>()
        val elements = answer.optJSONArray("elements") ?: JSONArray()
        for (i in 0 until elements.length()) {
            val element = elements.getJSONObject(i)
            val tags = element.optJSONObject("tags") ?: continue
            when (element.optString("type")) {
                "area" -> for (key in listOf("landuse", "natural")) {
                    tags.optString(key).takeIf { it.isNotEmpty() }?.let { areas += "$key=$it" }
                }
                "count" -> counts += tags.optString("total").toIntOrNull() ?: 0
            }
        }
        return classify(areas, counts.getOrElse(0) { 0 }, counts.getOrElse(1) { 0 }, heights(latitude, longitude))
    }

    private fun heights(latitude: Double, longitude: Double): List<Double> {
        val dLat = 0.009
        val dLon = 0.009 / cos(Math.toRadians(latitude)).coerceAtLeast(0.1)
        val points = listOf(0.0 to 0.0, dLat to 0.0, -dLat to 0.0, 0.0 to dLon, 0.0 to -dLon)
        val lats = points.joinToString(",") { String.format(Locale.US, "%.5f", latitude + it.first) }
        val lons = points.joinToString(",") { String.format(Locale.US, "%.5f", longitude + it.second) }
        val answer = JSONObject(get("https://api.open-meteo.com/v1/elevation?latitude=$lats&longitude=$lons"))
        val list = answer.getJSONArray("elevation")
        return (0 until list.length()).map { list.getDouble(it) }
    }

    private fun askCloudCover(latitude: Double, longitude: Double): Int {
        val url = String.format(
            Locale.US, "https://api.open-meteo.com/v1/forecast?latitude=%.3f&longitude=%.3f&current=cloud_cover",
            latitude, longitude,
        )
        return JSONObject(get(url)).getJSONObject("current").getInt("cloud_cover")
    }

    private fun get(url: String): String = request(url, null, TIMEOUT_MS)

    private fun request(url: String, form: String?, timeout: Int): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = timeout
            connection.setRequestProperty("User-Agent", AGENT)
            if (form != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.outputStream.use { it.write(form.toByteArray()) }
            }
            if (connection.responseCode !in 200..299) error("HTTP ${connection.responseCode} from ${URL(url).host}")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun centre(key: String): Pair<Double, Double> =
        key.split(',').let { it[0].toDouble() to it[1].toDouble() }

    private fun loaded(context: Context): LinkedHashMap<String, Place> {
        places?.let { return it }
        val map = LinkedHashMap<String, Place>()
        runCatching {
            val file = File(context.filesDir, FILE)
            if (file.exists()) {
                val json = JSONObject(file.readText())
                for (key in json.keys()) runCatching { map[key] = Place.valueOf(json.getString(key)) }
            }
        }
        places = map
        return map
    }

    private fun remember(context: Context, key: String, place: Place) {
        val map = loaded(context)
        map.remove(key)
        map[key] = place
        while (map.size > KEEP_CELLS) map.remove(map.keys.first())
        runCatching {
            val json = JSONObject()
            map.forEach { (cell, value) -> json.put(cell, value.name) }
            File(context.filesDir, FILE).writeText(json.toString())
        }
    }
}
