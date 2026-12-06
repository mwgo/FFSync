package pl.mwgo.ffsync

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import pl.mwgo.ffsync.FilmHint.Film

/**
 * A film simulation drawn as the face of its film box, in the box's colours:
 * a band with a white corner on top, the name on the middle, an accent below.
 */
class FilmBoxDrawable(film: Film) : Drawable() {

    private class Box(
        val name: String,
        val face: Int,
        val ink: Int,
        val bottom: Int,
        /** The top band; null where the face fills the box down to the accent. */
        val top: Int? = GREEN,
        val corner: Int = WHITE,
        val sub: String? = null,
        /** A thin line between the face and the accent. */
        val line: Int? = null,
        /** A thin line between the top band and the face. */
        val topLine: Int? = null,
        /** A cross over the face, as on Classic Chrome. */
        val cross: Int? = null,
        val italic: Boolean = false,
    )

    private val box = when (film) {
        Film.PROVIA -> Box("PROVIA", 0xFF2433A8.toInt(), WHITE, 0xFF2A2A2A.toInt(), line = GREEN)
        Film.VELVIA -> Box("Velvia", WHITE, DARK, GREEN)
        Film.ASTIA -> Box("ASTIA", 0xFFB39A68.toInt(), DARK, 0xFF2341B5.toInt(), line = DARK)
        Film.CLASSIC_CHROME -> Box(
            "CLASSIC", 0xFFF5B946.toInt(), 0xFF3A2A1A.toInt(), 0xFFF5B946.toInt(),
            top = null, sub = "CHROME", cross = 0xFFE8642A.toInt(),
        )
        Film.REALA_ACE -> Box(
            "REALA", GREEN, 0xFFF2E640.toInt(), GREEN,
            top = DARK, corner = 0xFFE8C422.toInt(), sub = "ACE", italic = true,
        )
        Film.PRO_NEG_HI -> Box("PRO", 0xFF2B2B2B.toInt(), 0xFFCDB57E.toInt(), 0xFF2B2B2B.toInt(), sub = "Hi", line = PURPLE)
        Film.PRO_NEG_STD -> Box("PRO", 0xFF2B2B2B.toInt(), WHITE, 0xFF2B2B2B.toInt(), sub = "Std", line = PURPLE)
        Film.CLASSIC_NEG -> Box("CLASSIC", 0xFF3DB83D.toInt(), 0xFFEAE24A.toInt(), 0xFF2A7FD0.toInt(), top = null, sub = "Neg.")
        Film.NOSTALGIC_NEG -> Box("NOSTALGIC", GREEN, WHITE, 0xFFF08A1E.toInt(), sub = "Neg.", line = 0xFFD62020.toInt())
        Film.ETERNA -> Box(
            "ETERNA", 0xFF111111.toInt(), 0xFFC8A86A.toInt(), 0xFF9C7A3C.toInt(),
            top = 0xFF111111.toInt(), corner = 0xFF111111.toInt(), line = 0xFFD04020.toInt(), topLine = 0xFFD04020.toInt(),
        )
        Film.ACROS -> acros(null)
        Film.ACROS_YE -> acros("Ye")
        Film.ACROS_R -> acros("R")
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-condensed", if (box.italic) Typeface.BOLD_ITALIC else Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    override fun draw(canvas: Canvas) {
        val b = RectF(bounds)
        val w = b.width()
        val h = b.height()
        val clip = android.graphics.Path().apply { addRoundRect(b, h * 0.06f, h * 0.06f, android.graphics.Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clip)

        val topEnd = if (box.top != null) b.top + h * 0.28f else b.top
        val faceEnd = b.top + h * 0.76f
        fill(canvas, box.face, b.left, b.top, b.right, faceEnd)
        box.top?.let {
            fill(canvas, it, b.left, b.top, b.right, topEnd)
            fill(canvas, box.corner, b.left, b.top, b.left + w * 0.38f, topEnd)
        }
        box.topLine?.let { fill(canvas, it, b.left, topEnd, b.right, topEnd + h * 0.05f) }
        box.cross?.let {
            fill(canvas, it, b.left + w * 0.44f, b.top, b.left + w * 0.56f, b.bottom)
            fill(canvas, it, b.left, b.top + h * 0.12f, b.right, b.top + h * 0.2f)
        }
        fill(canvas, box.bottom, b.left, faceEnd, b.right, b.bottom)
        box.line?.let { fill(canvas, it, b.left, faceEnd, b.right, faceEnd + h * 0.05f) }

        text.color = box.ink
        val faceTop = topEnd + (box.topLine?.let { h * 0.05f } ?: 0f)
        val faceHeight = faceEnd - faceTop
        if (box.sub != null && box.top == null) {
            // Two lines where the face has the room: the name above, the rest below.
            write(canvas, box.name, b.centerX(), faceTop + faceHeight * 0.48f, faceHeight * 0.38f, w * 0.88f)
            write(canvas, box.sub, b.centerX(), faceTop + faceHeight * 0.88f, faceHeight * 0.3f, w * 0.88f)
        } else if (box.sub != null) {
            val name = "${box.name} ${box.sub}"
            write(canvas, name, b.centerX(), faceTop + faceHeight * 0.8f, faceHeight * 0.72f, w * 0.9f)
        } else {
            write(canvas, box.name, b.centerX(), faceTop + faceHeight * 0.8f, faceHeight * 0.72f, w * 0.9f)
        }
        canvas.restore()
    }

    private fun fill(canvas: Canvas, color: Int, left: Float, top: Float, right: Float, bottom: Float) {
        paint.color = color
        canvas.drawRect(left, top, right, bottom, paint)
    }

    /** The text at [size], smaller if it would not fit [width]. */
    private fun write(canvas: Canvas, value: String, x: Float, baseline: Float, size: Float, width: Float) {
        text.textSize = size
        val measured = text.measureText(value)
        if (measured > width) text.textSize = size * width / measured
        canvas.drawText(value, x, baseline, text)
    }

    override fun getIntrinsicWidth() = -1

    override fun getIntrinsicHeight() = -1

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        text.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        text.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    override fun onBoundsChange(bounds: Rect) = invalidateSelf()

    private companion object {
        const val WHITE = 0xFFF4F4F4.toInt()
        const val DARK = 0xFF1A1A1A.toInt()
        const val GREEN = 0xFF2EB82E.toInt()
        const val PURPLE = 0xFF8E3FA8.toInt()

        fun acros(sub: String?) = Box(
            "ACROS", 0xFFA6A6A6.toInt(), DARK, 0xFFA6A6A6.toInt(), sub = sub, topLine = DARK,
        )
    }
}
