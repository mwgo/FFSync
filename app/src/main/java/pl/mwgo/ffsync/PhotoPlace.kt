package pl.mwgo.ffsync

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * A photo's place put right from the phone's own track. The camera stamps a
 * photo with the last place it was told, which can be minutes old when the
 * camera was just switched on; the fix's time beside it gives that away.
 */
object PhotoPlace {

    /** A place this much older or newer than the photo is taken as stale. */
    private const val STALE_MS = 60_000L

    /** On a worker: rewrites the JPEG at [uri] in place when the track knows better. */
    fun correct(context: Context, uri: Uri, name: String) {
        runCatching {
            val read = context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                captureTime(exif)?.let { it to (if (exif.latLong != null) gpsTime(exif) else null) }
            } ?: return
            val (taken, stamped) = read
            if (stamped != null && kotlin.math.abs(taken - stamped) <= STALE_MS) return
            val place = LocationTrack.placeAt(LocationTrack.around(context, taken), taken) ?: return
            // No better than what the camera gave.
            if (stamped != null && kotlin.math.abs(place.time - taken) >= kotlin.math.abs(stamped - taken)) return
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { descriptor ->
                val exif = ExifInterface(descriptor.fileDescriptor)
                exif.setLatLong(place.latitude, place.longitude)
                exif.setAltitude(place.altitude)
                val utc = TimeZone.getTimeZone("UTC")
                exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, SimpleDateFormat("yyyy:MM:dd", Locale.US).apply { timeZone = utc }.format(place.time))
                exif.setAttribute(
                    ExifInterface.TAG_GPS_TIMESTAMP,
                    SimpleDateFormat("HH'/1,'mm'/1,'ss'/1'", Locale.US).apply { timeZone = utc }.format(place.time),
                )
                exif.saveAttributes()
            }
            GeoLog.add(
                context,
                "Place of $name put right from the phone's track: %.5f, %.5f, the camera's was %s".format(
                    Locale.US, place.latitude, place.longitude,
                    stamped?.let { "${(taken - it) / 1000} s old" } ?: "missing",
                ),
            )
        }.onFailure { GeoLog.add(context, "Place of $name not put right: $it") }
    }

    /** DateTimeOriginal with its offset; the phone's zone when the camera gave none. */
    internal fun captureTime(exif: ExifInterface): Long? {
        val local = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: return null
        val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
        return parse(local, offset)
    }

    internal fun parse(local: String, offset: String?): Long? = runCatching {
        val zone = offset?.takeIf { Regex("[+-]\\d{2}:\\d{2}").matches(it) }?.let { TimeZone.getTimeZone("GMT$it") }
            ?: TimeZone.getDefault()
        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply { timeZone = zone }.parse(local)!!.time
    }.getOrNull()

    /** GPSDateStamp and GPSTimeStamp, in UTC. */
    private fun gpsTime(exif: ExifInterface): Long? {
        val date = exif.getAttribute(ExifInterface.TAG_GPS_DATESTAMP) ?: return null
        val time = exif.getAttribute(ExifInterface.TAG_GPS_TIMESTAMP) ?: return null
        return gpsTime(date, time)
    }

    /** "2026:11:08" and "9/1,3/1,27/1", or "09:03:27" as some writers put it. */
    internal fun gpsTime(date: String, time: String): Long? = runCatching {
        val parts = time.split(',', ':').map { part ->
            val (top, bottom) = (part.split('/') + "1").let { it[0].trim().toDouble() to it[1].trim().toDouble() }
            top / bottom
        }
        val (hours, minutes, seconds) = parts
        val day = SimpleDateFormat("yyyy:MM:dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(date)!!.time
        day + ((hours * 3600 + minutes * 60 + seconds) * 1000).toLong()
    }.getOrNull()
}
