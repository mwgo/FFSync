package pl.mwgo.ffsync

import android.content.Context
import android.location.Location
import java.io.File
import java.util.Locale

/**
 * Where the phone was over the last days, from every fix the app sees while
 * the camera is around: a photo given a stale place by the camera can be
 * given the right one once it is on the phone.
 */
object LocationTrack {

    data class Fix(val time: Long, val latitude: Double, val longitude: Double, val altitude: Double, val accuracy: Float)

    private const val FILE = "track.csv"
    private const val KEEP_MS = 7 * 24 * 3600_000L
    private const val PRUNE_EVERY_MS = 3600_000L
    /** Fixes closer together than this are one. */
    private const val MIN_SPACING_MS = 5_000L
    /** One fix at most this far from the photo, either side. */
    const val NEAR_MS = 60_000L
    /** Two fixes around the photo, each at most this far, give a place between them. */
    const val BRACKET_MS = 120_000L

    private var lastTime = 0L
    private var lastPrune = 0L

    fun add(context: Context, fix: Location) {
        if (!fix.hasAccuracy() || fix.accuracy > FujifilmGeo.MAX_ACCURACY_M) return
        synchronized(this) {
            if (kotlin.math.abs(fix.time - lastTime) < MIN_SPACING_MS) return
            lastTime = fix.time
            val line = String.format(
                Locale.US, "%d,%.7f,%.7f,%.1f,%.1f\n",
                fix.time, fix.latitude, fix.longitude, fix.altitude, fix.accuracy,
            )
            runCatching {
                val file = File(context.filesDir, FILE)
                file.appendText(line)
                if (System.currentTimeMillis() - lastPrune > PRUNE_EVERY_MS) {
                    lastPrune = System.currentTimeMillis()
                    val cutoff = lastPrune - KEEP_MS
                    val kept = file.readLines().filter { (it.substringBefore(',').toLongOrNull() ?: 0L) >= cutoff }
                    file.writeText(kept.joinToString("") { "$it\n" })
                }
            }
        }
    }

    /** The fixes within [BRACKET_MS] of [time]. */
    fun around(context: Context, time: Long): List<Fix> = synchronized(this) {
        runCatching {
            File(context.filesDir, FILE).takeIf { it.exists() }?.readLines().orEmpty().mapNotNull { line ->
                val parts = line.split(',')
                val at = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                if (kotlin.math.abs(at - time) > BRACKET_MS) return@mapNotNull null
                Fix(at, parts[1].toDouble(), parts[2].toDouble(), parts[3].toDouble(), parts[4].toFloat())
            }
        }.getOrDefault(emptyList())
    }

    /**
     * The place at [time]: between the fixes just before and just after it,
     * or the nearest one alone if it is close enough; null with neither.
     */
    fun placeAt(fixes: List<Fix>, time: Long): Fix? {
        val before = fixes.filter { it.time <= time && time - it.time <= BRACKET_MS }.maxByOrNull { it.time }
        val after = fixes.filter { it.time >= time && it.time - time <= BRACKET_MS }.minByOrNull { it.time }
        if (before != null && after != null && after.time > before.time) {
            val part = (time - before.time).toDouble() / (after.time - before.time)
            return Fix(
                time,
                before.latitude + (after.latitude - before.latitude) * part,
                before.longitude + (after.longitude - before.longitude) * part,
                before.altitude + (after.altitude - before.altitude) * part,
                maxOf(before.accuracy, after.accuracy),
            )
        }
        return listOfNotNull(before, after)
            .filter { kotlin.math.abs(it.time - time) <= NEAR_MS }
            .minByOrNull { kotlin.math.abs(it.time - time) }
    }
}
