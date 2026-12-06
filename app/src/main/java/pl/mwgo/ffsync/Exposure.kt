package pl.mwgo.ffsync

import android.graphics.Bitmap
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Exposure compensation in thirds of a stop: each channel's light, sRGB undone,
 * multiplied by 2^EV and clipped, as the camera would have let in more or less.
 */
object Exposure {

    const val STEPS_PER_EV = 3
    const val MAX_STEPS = 3 * STEPS_PER_EV
    private const val STRIP_ROWS = 64

    /** Counts of each channel's 256 levels, and of the luminance's. */
    class Histogram(val red: IntArray, val green: IntArray, val blue: IntArray, val luma: IntArray) {
        constructor() : this(IntArray(256), IntArray(256), IntArray(256), IntArray(256))

        fun add(other: Histogram) {
            for (i in 0 until 256) {
                red[i] += other.red[i]
                green[i] += other.green[i]
                blue[i] += other.blue[i]
                luma[i] += other.luma[i]
            }
        }
    }

    /** Each 8-bit level to its level [thirds] of a stop brighter or darker. */
    fun table(thirds: Int): IntArray {
        val gain = 2.0.pow(thirds.toDouble() / STEPS_PER_EV)
        return IntArray(256) { level ->
            if (thirds == 0) level
            else (encode((decode(level / 255.0) * gain).coerceAtMost(1.0)) * 255).roundToInt()
        }
    }

    /** "+1⅓", "−⅔", "0": the way a camera's dial reads it. */
    fun label(thirds: Int): String {
        if (thirds == 0) return "0"
        val whole = kotlin.math.abs(thirds) / STEPS_PER_EV
        val fraction = when (kotlin.math.abs(thirds) % STEPS_PER_EV) {
            1 -> "⅓"
            2 -> "⅔"
            else -> ""
        }
        return (if (thirds > 0) "+" else "−") + (if (whole > 0 || fraction.isEmpty()) whole.toString() else "") + fraction
    }

    fun luma(red: Int, green: Int, blue: Int) = (red * 54 + green * 183 + blue * 19) shr 8

    /**
     * [source]'s pixels, [thirds] brighter or darker, into [target] of the same size
     * (which may be [source] itself, or null to only count); strips run side by side.
     * Returns what the result holds.
     */
    fun apply(source: Bitmap, target: Bitmap?, thirds: Int): Histogram {
        val lut = table(thirds)
        val width = source.width
        val height = source.height
        val strips = (height + STRIP_ROWS - 1) / STRIP_ROWS
        return (0 until strips).toList().parallelStream().map { strip ->
            val top = strip * STRIP_ROWS
            val rows = minOf(STRIP_ROWS, height - top)
            val pixels = IntArray(width * rows)
            source.getPixels(pixels, 0, width, 0, top, width, rows)
            val counts = Histogram()
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = lut[(c shr 16) and 0xFF]
                val g = lut[(c shr 8) and 0xFF]
                val b = lut[c and 0xFF]
                pixels[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
                counts.red[r]++
                counts.green[g]++
                counts.blue[b]++
                counts.luma[luma(r, g, b)]++
            }
            if (target != null && thirds != 0) target.setPixels(pixels, 0, width, 0, top, width, rows)
            counts
        }.collect(java.util.stream.Collectors.toList()).fold(Histogram()) { sum, part -> sum.add(part); sum }
    }

    private fun decode(v: Double) = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun encode(v: Double) = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055
}
