package pl.mwgo.ffsync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * Across the tiles where an import ended: a wavy line with when it was.
 * The older the import, the fainter.
 */
class SyncLineView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private var label = ""
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT
        textSize = density * 12
    }
    private val wave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT
        style = Paint.Style.STROKE
        strokeWidth = density * 1.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()

    init {
        layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, (density * HEIGHT_DP).toInt())
    }

    fun show(label: String, age: Int) {
        this.label = label
        alpha = when (age) {
            0 -> 1f
            1 -> 0.65f
            else -> 0.4f
        }
        contentDescription = label
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val side = density * 12
        val mid = height / 2f
        val metrics = text.fontMetrics
        canvas.drawText(label, side, mid - (metrics.ascent + metrics.descent) / 2, text)
        val start = side + text.measureText(label) + density * 8
        val end = width - side
        if (end <= start) return
        val amplitude = density * 2.5f
        val length = density * 10
        path.reset()
        path.moveTo(start, mid)
        var x = start
        while (x < end) {
            x = minOf(x + density, end)
            path.lineTo(x, mid + amplitude * sin(2 * PI * (x - start) / length).toFloat())
        }
        canvas.drawPath(path, wave)
    }

    private companion object {
        const val HEIGHT_DP = 22
        val ACCENT = Color.rgb(0xFF, 0xC1, 0x07)
    }
}
