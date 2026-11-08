package pl.mwgo.ffsync

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.util.Locale

/** What a photo on the phone says of itself in its EXIF, put into words for its details sheet. */
class PhotoDetails(
    val camera: String?,
    val lens: String?,
    val exposure: String?,
    val focal: String?,
    val focal35: Int?,
    val size: String?,
    val location: Pair<Double, Double>?,
) {
    companion object {
        /** Off the main thread: it reads the file. A film has no EXIF, only its size. */
        fun read(context: Context, uri: Uri): PhotoDetails {
            val resolver = context.contentResolver
            val bytes = runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull()?.takeIf { it > 0 }
            val exif = runCatching { resolver.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
                ?: return PhotoDetails(null, null, null, null, null, bytes?.let { megabytes(it) }, null)

            val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim()?.takeIf { it.isNotEmpty() }
            val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim()?.takeIf { it.isNotEmpty() }
            // "FUJIFILM X-E5", not "FUJIFILM FUJIFILM X-E5" when the model repeats the make.
            val camera = when {
                model == null -> make
                make == null || model.startsWith(make, ignoreCase = true) -> model
                else -> "$make $model"
            }
            val lens = exif.getAttribute(ExifInterface.TAG_LENS_MODEL)?.trim()?.takeIf { it.isNotEmpty() }

            val aperture = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0 }
                ?.let { "f/" + trimmed(it) }
            val time = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let(::shutter)
            val iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0).takeIf { it > 0 }?.let { "ISO $it" }
            val bias = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, 0.0).takeIf { kotlin.math.abs(it) >= 0.05 }
                ?.let { String.format(Locale.US, "%+.1f EV", it) }
            val exposure = listOfNotNull(aperture, time, iso, bias).joinToString(" · ").takeIf { it.isNotEmpty() }

            val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0 }?.let { trimmed(it) + " mm" }
            val focal35 = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).takeIf { it > 0 }

            val width = exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0).takeIf { it > 0 }
                ?: exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0).takeIf { it > 0 }
            val height = exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0).takeIf { it > 0 }
                ?: exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0).takeIf { it > 0 }
            val pixels = if (width != null && height != null) {
                String.format(Locale.US, "%d × %d · %.0f MP", width, height, width * height / 1_000_000.0)
            } else {
                null
            }
            val size = listOfNotNull(pixels, bytes?.let { megabytes(it) }).joinToString(" · ").takeIf { it.isNotEmpty() }

            val location = exif.latLong?.takeIf { it[0] != 0.0 || it[1] != 0.0 }?.let { it[0] to it[1] }
            return PhotoDetails(camera, lens, exposure, focal, focal35, size, location)
        }

        private fun megabytes(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)

        private fun trimmed(value: Double) =
            if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.US, "%.1f", value)

        /** 1/250 s for a short exposure, 2 s or 0.5 s otherwise. */
        private fun shutter(seconds: Double): String =
            if (seconds < 0.5) "1/${Math.round(1 / seconds)} s" else trimmed(seconds) + " s"
    }
}
