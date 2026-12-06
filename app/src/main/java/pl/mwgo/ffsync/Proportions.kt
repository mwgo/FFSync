package pl.mwgo.ffsync

import kotlin.math.abs

/**
 * The standard frame proportions a dragged frame catches on: width to height,
 * each landscape one with its portrait twin.
 */
object Proportions {

    class Standard(val name: String, val ratio: Float)

    val STANDARD: List<Standard> = listOf(
        1 to 1, 5 to 4, 4 to 3, 3 to 2, 16 to 9, 2 to 1, 65 to 24,
    ).flatMap { (w, h) ->
        if (w == h) listOf(Standard("$w:$h", 1f))
        else listOf(Standard("$w:$h", w.toFloat() / h), Standard("$h:$w", h.toFloat() / w))
    }

    /** The standard proportions [ratio] is, or null for any other. */
    fun named(ratio: Float): Standard? = STANDARD.firstOrNull { abs(it.ratio - ratio) < ratio * 0.002f }

    /**
     * How far, in pixels, a [width] by [height] frame's free sides would move to
     * take [ratio]: the width only if [widthFree], the height only if [heightFree],
     * whichever moves less when both are.
     */
    fun distance(width: Float, height: Float, ratio: Float, widthFree: Boolean, heightFree: Boolean): Float {
        val byWidth = if (widthFree) abs(height * ratio - width) else Float.MAX_VALUE
        val byHeight = if (heightFree) abs(width / ratio - height) else Float.MAX_VALUE
        return minOf(byWidth, byHeight)
    }

    /** Whether [distance] is shortest moving the width rather than the height. */
    fun byWidth(width: Float, height: Float, ratio: Float, widthFree: Boolean, heightFree: Boolean): Boolean {
        if (!heightFree) return true
        if (!widthFree) return false
        return abs(height * ratio - width) <= abs(width / ratio - height)
    }

    /**
     * The proportions the frame holds to while dragged: the one it [held] until
     * the finger has pulled [release] pixels away from it, otherwise the nearest
     * one within [catch] pixels, or none.
     */
    fun snap(
        width: Float, height: Float, widthFree: Boolean, heightFree: Boolean,
        held: Standard?, catch: Float, release: Float,
    ): Standard? {
        if (held != null && distance(width, height, held.ratio, widthFree, heightFree) <= release) return held
        return STANDARD
            .map { it to distance(width, height, it.ratio, widthFree, heightFree) }
            .filter { it.second <= catch }
            .minByOrNull { it.second }
            ?.first
    }
}
