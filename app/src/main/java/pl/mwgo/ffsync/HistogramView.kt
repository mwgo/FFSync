package pl.mwgo.ffsync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.AttributeSet
import android.view.View
import kotlin.math.sqrt

/**
 * The picture's levels, darkest on the left: red, green and blue added over
 * each other, the luminance as a line across them.
 */
class HistogramView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var histogram: Exposure.Histogram? = null
    private val density = resources.displayMetrics.density
    private val path = Path()
    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x66, 0, 0, 0) }
    private val channel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.2f
        color = Color.WHITE
    }

    fun show(value: Exposure.Histogram) {
        histogram = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val radius = density * 6
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, background)
        val counts = histogram ?: return
        // Scaled to the highest level short of the ends, so clipped ones stand out, not flatten
        // the rest; the square root keeps the levels a shift of exposure thins out in sight.
        var peak = 1
        for (bins in listOf(counts.red, counts.green, counts.blue, counts.luma)) {
            for (i in 1 until 255) peak = maxOf(peak, bins[i])
        }
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        for ((bins, color) in listOf(counts.red to RED, counts.green to GREEN, counts.blue to BLUE)) {
            channel.color = color
            canvas.drawPath(outline(bins, peak, closed = true), channel)
        }
        canvas.restoreToCount(layer)
        canvas.drawPath(outline(counts.luma, peak, closed = false), line)
    }

    private fun outline(bins: IntArray, peak: Int, closed: Boolean): Path {
        val inset = density * 3
        val w = width - 2 * inset
        val h = height - 2 * inset
        val bottom = height - inset
        path.reset()
        if (closed) path.moveTo(inset, bottom)
        for (i in 0 until 256) {
            val x = inset + w * i / 255f
            val y = bottom - h * sqrt(minOf(1f, bins[i].toFloat() / peak))
            if (i == 0 && !closed) path.moveTo(x, y) else path.lineTo(x, y)
        }
        if (closed) {
            path.lineTo(inset + w, bottom)
            path.close()
        }
        return path
    }

    private companion object {
        val RED = Color.argb(0x99, 0xFF, 0, 0)
        val GREEN = Color.argb(0x99, 0, 0xFF, 0)
        val BLUE = Color.argb(0x99, 0x10, 0x30, 0xFF)
    }
}
