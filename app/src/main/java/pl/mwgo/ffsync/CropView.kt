package pl.mwgo.ffsync

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * A picture under a fixed thin frame. Pinching and dragging the picture choose
 * what the frame keeps; [angle] turns it under the frame. The picture always
 * covers the frame, growing as much as a turn needs. The frame takes the
 * picture's proportions or chosen ones, or, while [free], its edges are dragged,
 * catching on the standard proportions on the way.
 */
class CropView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Orientation { LANDSCAPE, PORTRAIT, SQUARE }

    /** What the frame keeps, in the picture's own pixels, for the full size render. */
    data class Crop(val center: PointF, val width: Float, val height: Float, val angle: Float)

    var bitmap: Bitmap? = null
        private set

    /** Width to height of the frame; null for the picture's own. */
    private var ratio: Float? = null

    /** Degrees, clockwise; set by the ruler. */
    var angle = 0f
        set(value) {
            field = value
            fit()
            invalidate()
        }

    /** The fine grid, shown while the picture is being turned. */
    var showGrid = false
        set(value) {
            field = value
            editing = value
            invalidate()
        }

    /**
     * The frame's edges and corners can be dragged to any proportions. The frame
     * then keeps well away from the screen's sides, where the system's swipes start.
     */
    var free = false
        set(value) {
            if (field == value) return
            field = value
            if (bitmap != null && width > 0) settle()
            invalidate()
        }

    /**
     * While a finger moves the picture, what lies outside the frame shows
     * through, so the rest of the picture can be seen; at rest it is dimmed.
     */
    private var editing = false
        set(value) {
            if (field == value) return
            field = value
            shadeFade?.cancel()
            shadeFade = ValueAnimator.ofInt(shadePaint.alpha, if (value) SHADE_EDITING else SHADE_RESTING).apply {
                duration = 180
                addUpdateListener {
                    shadePaint.alpha = it.animatedValue as Int
                    invalidate()
                }
                start()
            }
        }
    private var shadeFade: ValueAnimator? = null
    private var frameMove: ValueAnimator? = null

    /** A finger on the picture itself, moving or zooming it, or lifted again. */
    var onTouching: ((Boolean) -> Unit)? = null

    /** The frame's proportions, width to height, each time they are set. */
    var onRatio: ((Float) -> Unit)? = null

    /** Room the bars above and below the frame need, in pixels. */
    var insetTop = 0f
    var insetBottom = 0f
    /** Room controls on the right take over the picture, in pixels. */
    var insetEnd = 0f

    private val frame = RectF()
    private var scale = 1f
    private val offset = PointF()
    private val drawMatrix = Matrix()
    private val density = resources.displayMetrics.density
    /** Which of the frame's edges a finger holds, [LEFT] to [BOTTOM]; 0 for none. */
    private var edges = 0
    private val last = PointF()
    /** Where the held edges would be without the standard proportions pulling them. */
    private val raw = RectF()
    /** The standard proportions the dragged frame holds to, if any. */
    private var held: Proportions.Standard? = null
    /** The longer side to the shorter of the last frame that was not square. */
    private var oblong: Float? = null

    /** The proportions' name, shown in the frame while it holds to them, then faded. */
    private var label: String? = null
    private var labelFade: ValueAnimator? = null
    private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = density * 18
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val labelBack = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 0, 0, 0) }
    private var labelAlpha = 0f

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(150, 255, 255, 255)
        strokeWidth = density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = density * 3
        strokeCap = Paint.Cap.SQUARE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = density * 0.6f
    }
    private val shadePaint = Paint().apply { color = Color.argb(SHADE_RESTING, 0, 0, 0) }
    private val shade = Path().apply { fillType = Path.FillType.EVEN_ODD }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val before = scale
            scale = (scale * detector.scaleFactor).coerceAtMost(minScale() * MAX_ZOOM)
            // Around the fingers: the point under them stays under them.
            val ratio = scale / before
            offset.x = (offset.x + frame.centerX() - detector.focusX) * ratio + detector.focusX - frame.centerX()
            offset.y = (offset.y + frame.centerY() - detector.focusY) * ratio + detector.focusY - frame.centerY()
            fit()
            invalidate()
            return true
        }
    })

    /**
     * The picture follows the fingers' midpoint, taken afresh whenever a finger
     * lands or lifts, so it never jumps when a pinch begins or ends.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                finishFrameMove()
                edges = if (free) edgesAt(event.x, event.y) else 0
                if (edges != 0) {
                    raw.set(frame)
                    held = Proportions.named(frame.width() / frame.height())
                    held?.let { showLabel(it.name) }
                }
                last.set(event.x, event.y)
                editing = true
                onTouching?.invoke(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                scaler.onTouchEvent(event)
                if (edges != 0) {
                    edges = 0
                    settle()
                    held = null
                    hideLabel(LABEL_LINGER_MS)
                }
                editing = false
                onTouching?.invoke(false)
                return true
            }
        }
        if (edges != 0) {
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                drag(event.x - last.x, event.y - last.y)
                last.set(event.x, event.y)
            }
            return true
        }
        scaler.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> last.set(focus(event))
            MotionEvent.ACTION_MOVE -> {
                val now = focus(event)
                offset.x += now.x - last.x
                offset.y += now.y - last.y
                last.set(now)
                fit()
                invalidate()
            }
        }
        return true
    }

    /** The midpoint of the fingers staying down. */
    private fun focus(event: MotionEvent): PointF {
        val lifting = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        var x = 0f
        var y = 0f
        var count = 0
        for (i in 0 until event.pointerCount) {
            if (i == lifting) continue
            x += event.getX(i)
            y += event.getY(i)
            count++
        }
        return PointF(x / count, y / count)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutFrame()
        fit()
    }

    /** A new picture, whole and straight in a frame of its own proportions. */
    fun show(image: Bitmap) {
        bitmap = image
        ratio = null
        layoutFrame()
        angle = 0f
        scale = minScale()
        offset.set(0f, 0f)
        fit()
        invalidate()
        onRatio?.invoke(proportions())
    }

    /** The same picture, its pixels changed: what the frame holds stays as it is. */
    fun replace(image: Bitmap) {
        val current = bitmap ?: return
        require(image.width == current.width && image.height == current.height)
        bitmap = image
        invalidate()
    }

    /**
     * Frame proportions, width to height, or null for the picture's own. The
     * frame eases into them, the picture as zoomed into it as it was before.
     */
    fun setRatio(value: Float?) {
        val image = bitmap ?: return
        ratio = value
        val zoom = scale / minScale()
        val startScale = scale
        val start = PointF(offset.x, offset.y)
        moveFrame(target(value ?: (image.width.toFloat() / image.height))) {
            scale = zoom * minScale()
            offset.set(start.x * scale / startScale, start.y * scale / startScale)
        }
        onRatio?.invoke(proportions())
    }

    /**
     * Landscape or portrait keep the frame's long side to short side, turning it
     * if need be; from a square they go back to the last such, or the picture's.
     */
    fun orient(to: Orientation) {
        val image = bitmap ?: return
        finishFrameMove()
        val now = proportions()
        if (abs(now - 1) > 0.01f) oblong = max(now, 1 / now)
        val long = oblong ?: max(image.width.toFloat() / image.height, image.height.toFloat() / image.width)
        val next = when (to) {
            Orientation.SQUARE -> 1f
            Orientation.LANDSCAPE -> long
            Orientation.PORTRAIT -> 1 / long
        }
        setRatio(next)
        Proportions.named(next)?.let {
            showLabel(it.name)
            hideLabel(LABEL_LINGER_MS)
        }
    }

    /** Width to height of the frame as it was last set, not partway through a move. */
    private fun proportions(): Float {
        val image = bitmap ?: return 1f
        return ratio ?: (image.width.toFloat() / image.height)
    }

    val frameCenter get() = PointF(frame.centerX(), frame.centerY())

    /** How much bigger the frame shows once turned a quarter, the room being what it is. */
    fun turnScale(): Float = target(frame.height() / frame.width()).width() / frame.height()

    /**
     * The same picture a quarter turn on: what the frame held, it holds turned,
     * at the scale [turnScale] gives, its straightening kept.
     */
    fun turn(turned: Bitmap, clockwise: Boolean) {
        finishFrameMove()
        val k = turnScale()
        bitmap = turned
        ratio = ratio?.let { 1 / it }
        layoutFrame()
        val x = if (clockwise) -offset.y else offset.y
        val y = if (clockwise) offset.x else -offset.x
        scale *= k
        offset.set(x * k, y * k)
        fit()
        invalidate()
        onRatio?.invoke(proportions())
    }

    /** The room the frame may take. */
    private fun room(): RectF {
        val margin = density * if (insetTop == 0f && insetBottom == 0f) 8 else 20
        val side = if (free) density * FREE_SIDE else margin
        return RectF(side, insetTop + margin, width - max(side, insetEnd), height - insetBottom - margin)
    }

    /** The largest frame of these proportions, centred in the room. */
    private fun target(ratio: Float): RectF {
        val room = room()
        val w = minOf(room.width(), room.height() * ratio)
        val h = w / ratio
        return RectF(room.centerX() - w / 2, room.centerY() - h / 2, room.centerX() + w / 2, room.centerY() + h / 2)
    }

    private fun layoutFrame() {
        val image = bitmap ?: return
        if (width == 0) return
        frame.set(target(ratio ?: (image.width.toFloat() / image.height)))
    }

    /**
     * Jumps a running frame move to its end. A finished one is left alone:
     * ending it again would replay its last step, putting the picture back
     * where that move left it.
     */
    private fun finishFrameMove() {
        frameMove?.takeIf { it.isRunning }?.end()
        frameMove = null
    }

    /** The frame eased to [to], [step] keeping the picture in step with it. */
    private fun moveFrame(to: RectF, step: () -> Unit) {
        finishFrameMove()
        val from = RectF(frame)
        frameMove = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FRAME_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                frame.set(
                    from.left + (to.left - from.left) * t,
                    from.top + (to.top - from.top) * t,
                    from.right + (to.right - from.right) * t,
                    from.bottom + (to.bottom - from.bottom) * t,
                )
                step()
                fit()
                invalidate()
            }
            start()
        }
    }

    /** After the edges let go: the new frame grows back to fill the room, the picture with it. */
    private fun settle() {
        val proportions = held?.ratio ?: (frame.width() / frame.height())
        ratio = proportions
        val startWidth = frame.width()
        val startScale = scale
        val start = PointF(offset.x, offset.y)
        moveFrame(target(proportions)) {
            val k = frame.width() / startWidth
            scale = startScale * k
            offset.set(start.x * k, start.y * k)
        }
        onRatio?.invoke(proportions)
    }

    private fun edgesAt(x: Float, y: Float): Int {
        val reach = density * 24
        if (x < frame.left - reach || x > frame.right + reach || y < frame.top - reach || y > frame.bottom + reach) return 0
        var found = 0
        if (abs(x - frame.left) < reach) found = found or LEFT else if (abs(x - frame.right) < reach) found = found or RIGHT
        if (abs(y - frame.top) < reach) found = found or TOP else if (abs(y - frame.bottom) < reach) found = found or BOTTOM
        return found
    }

    /**
     * The held edges moved as far as the picture reaches; the picture stays put.
     * An edge pulled out past the room shrinks the frame and the picture together
     * about the opposite side, so more of the picture comes in. Near standard
     * proportions the frame takes them, with a tick and their name, and keeps
     * them until the finger pulls well past.
     */
    private fun drag(dx: Float, dy: Float) {
        val room = room()
        val least = density * 80
        val next = RectF(raw)
        if (edges and LEFT != 0) next.left = minOf(next.left + dx, next.right - least)
        if (edges and RIGHT != 0) next.right = max(next.right + dx, next.left + least)
        if (edges and TOP != 0) next.top = minOf(next.top + dy, next.bottom - least)
        if (edges and BOTTOM != 0) next.bottom = max(next.bottom + dy, next.top + least)
        val inRoom = next.left >= room.left && next.right <= room.right && next.top >= room.top && next.bottom <= room.bottom
        if (!inRoom) {
            next.set(shrinkTo(next, room) ?: next.apply {
                left = left.coerceAtLeast(room.left)
                right = right.coerceAtMost(room.right)
                top = top.coerceAtLeast(room.top)
                bottom = bottom.coerceAtMost(room.bottom)
            })
        }
        // Each direction on its own too, so a corner at the picture's edge slides along it.
        val tries = listOf(next, RectF(next.left, raw.top, next.right, raw.bottom), RectF(raw.left, next.top, raw.right, next.bottom))
        tries.firstOrNull { covered(it) }?.let { raw.set(it) }

        val widthFree = edges and (LEFT or RIGHT) != 0
        val heightFree = edges and (TOP or BOTTOM) != 0
        var shown = RectF(raw)
        var snap = Proportions.snap(raw.width(), raw.height(), widthFree, heightFree, held, density * CATCH_DP, density * RELEASE_DP)
        if (snap != null) {
            val taken = taking(raw, snap.ratio, widthFree, heightFree)
            val inRoom = taken.left >= room.left - 1 && taken.right <= room.right + 1 &&
                taken.top >= room.top - 1 && taken.bottom <= room.bottom + 1
            if (inRoom && taken.width() >= least && taken.height() >= least && covered(taken)) shown = taken else snap = null
        }
        if (snap != null && snap !== held) {
            performHapticFeedback(
                if (android.os.Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                else HapticFeedbackConstants.CLOCK_TICK,
            )
            showLabel(snap.name)
        } else if (snap == null && held != null) {
            hideLabel(0)
        }
        held = snap

        offset.x += frame.centerX() - shown.centerX()
        offset.y += frame.centerY() - shown.centerY()
        frame.set(shown)
        invalidate()
    }

    /**
     * The frame, the picture and [next] shrunk about the held edges' opposite sides
     * until [next] fits the room, if the picture then still fills it; [next] as it
     * now lies, or null, nothing changed, when the picture ends first.
     */
    private fun shrinkTo(next: RectF, room: RectF): RectF? {
        val ax = when {
            edges and LEFT != 0 -> raw.right
            edges and RIGHT != 0 -> raw.left
            else -> raw.centerX()
        }
        val ay = when {
            edges and TOP != 0 -> raw.bottom
            edges and BOTTOM != 0 -> raw.top
            else -> raw.centerY()
        }
        var f = 1f
        if (next.left < room.left) f = minOf(f, (ax - room.left) / (ax - next.left))
        if (next.right > room.right) f = minOf(f, (room.right - ax) / (next.right - ax))
        if (next.top < room.top) f = minOf(f, (ay - room.top) / (ay - next.top))
        if (next.bottom > room.bottom) f = minOf(f, (room.bottom - ay) / (next.bottom - ay))
        if (f >= 1f || f <= 0f) return null
        fun shrunk(rect: RectF) = RectF(ax + (rect.left - ax) * f, ay + (rect.top - ay) * f, ax + (rect.right - ax) * f, ay + (rect.bottom - ay) * f)
        val target = shrunk(next)
        val centerX = ax + (frame.centerX() + offset.x - ax) * f
        val centerY = ay + (frame.centerY() + offset.y - ay) * f
        if (!covers(target, scale * f, centerX, centerY)) return null
        scale *= f
        frame.set(shrunk(frame))
        raw.set(shrunk(raw))
        offset.set(centerX - frame.centerX(), centerY - frame.centerY())
        return target
    }

    /** [rect] with the held side that moves least moved so it has [ratio]. */
    private fun taking(rect: RectF, ratio: Float, widthFree: Boolean, heightFree: Boolean): RectF {
        val out = RectF(rect)
        if (Proportions.byWidth(rect.width(), rect.height(), ratio, widthFree, heightFree)) {
            val w = rect.height() * ratio
            if (edges and LEFT != 0) out.left = out.right - w else out.right = out.left + w
        } else {
            val h = rect.width() / ratio
            if (edges and TOP != 0) out.top = out.bottom - h else out.bottom = out.top + h
        }
        return out
    }

    private fun showLabel(text: String) {
        label = text
        fadeLabel(1f, 0)
    }

    private fun hideLabel(delay: Long) = fadeLabel(0f, delay)

    private fun fadeLabel(to: Float, delay: Long) {
        labelFade?.cancel()
        labelFade = ValueAnimator.ofFloat(labelAlpha, to).apply {
            duration = if (to > 0) 90 else 220
            startDelay = delay
            addUpdateListener {
                labelAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** Whether the picture, as it lies now, fills [rect]. */
    private fun covered(rect: RectF): Boolean = covers(rect, scale, frame.centerX() + offset.x, frame.centerY() + offset.y)

    /** Whether the picture, at [atScale] and centred on ([x], [y]), fills [rect]. */
    private fun covers(rect: RectF, atScale: Float, x: Float, y: Float): Boolean {
        val image = bitmap ?: return false
        val inverse = Matrix().also { placing(atScale, x, y).invert(it) }
        val corners = floatArrayOf(rect.left, rect.top, rect.right, rect.top, rect.right, rect.bottom, rect.left, rect.bottom)
        inverse.mapPoints(corners)
        val slack = 0.5f
        for (i in corners.indices step 2) {
            if (corners[i] < -slack || corners[i] > image.width + slack) return false
            if (corners[i + 1] < -slack || corners[i + 1] > image.height + slack) return false
        }
        return true
    }

    /** Small enough and the turned frame would reach past the picture's edges. */
    private fun minScale(): Float {
        val image = bitmap ?: return 1f
        val r = Math.toRadians(angle.toDouble())
        val c = abs(cos(r)).toFloat()
        val s = abs(sin(r)).toFloat()
        val needW = frame.width() * c + frame.height() * s
        val needH = frame.width() * s + frame.height() * c
        return max(needW / image.width, needH / image.height)
    }

    /** Keeps the frame covered: scale first, then the offset, in the picture's own axes. */
    private fun fit() {
        val image = bitmap ?: return
        scale = scale.coerceAtLeast(minScale())
        // Each frame corner, in picture pixels; any that falls outside pulls the picture along.
        repeat(2) {
            val inverse = Matrix().also { buildMatrix().invert(it) }
            val corners = floatArrayOf(frame.left, frame.top, frame.right, frame.top, frame.right, frame.bottom, frame.left, frame.bottom)
            inverse.mapPoints(corners)
            var dx = 0f
            var dy = 0f
            for (i in corners.indices step 2) {
                val x = corners[i]
                val y = corners[i + 1]
                if (x < 0) dx = minOf(dx, x) else if (x > image.width) dx = max(dx, x - image.width)
                if (y < 0) dy = minOf(dy, y) else if (y > image.height) dy = max(dy, y - image.height)
            }
            if (dx == 0f && dy == 0f) return
            // A shift of the picture by (dx, dy) of its own pixels, as seen on screen.
            val shift = floatArrayOf(dx * scale, dy * scale)
            Matrix().apply { setRotate(angle) }.mapVectors(shift)
            offset.x += shift[0]
            offset.y += shift[1]
        }
    }

    /** Picture pixels to the screen: centred on the frame plus the offset, turned, scaled. */
    private fun buildMatrix(): Matrix = drawMatrix.apply {
        set(placing(scale, frame.centerX() + offset.x, frame.centerY() + offset.y))
    }

    private fun placing(atScale: Float, x: Float, y: Float): Matrix = Matrix().apply {
        val image = bitmap ?: return@apply
        postTranslate(-image.width / 2f, -image.height / 2f)
        postScale(atScale, atScale)
        postRotate(angle)
        postTranslate(x, y)
    }

    /** What the frame holds now, for the render at full size. */
    fun crop(): Crop? {
        bitmap ?: return null
        val inverse = Matrix().also { buildMatrix().invert(it) }
        val center = floatArrayOf(frame.centerX(), frame.centerY())
        inverse.mapPoints(center)
        return Crop(PointF(center[0], center[1]), frame.width() / scale, frame.height() / scale, angle)
    }

    override fun onDraw(canvas: Canvas) {
        val image = bitmap ?: return
        canvas.drawBitmap(image, buildMatrix(), null)

        shade.reset()
        shade.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        shade.addRect(frame, Path.Direction.CW)
        canvas.drawPath(shade, shadePaint)

        if (showGrid || edges != 0) {
            for (i in 1 until GRID) {
                val x = frame.left + frame.width() * i / GRID
                val y = frame.top + frame.height() * i / GRID
                canvas.drawLine(x, frame.top, x, frame.bottom, gridPaint)
                canvas.drawLine(frame.left, y, frame.right, y, gridPaint)
            }
        }
        canvas.drawRect(frame, framePaint)
        if (free) drawHandles(canvas)
        drawLabel(canvas)
        keepBackGestureOff()
    }

    private fun drawLabel(canvas: Canvas) {
        val text = label ?: return
        if (labelAlpha <= 0f) return
        val padX = density * 14
        val padY = density * 8
        val textWidth = labelText.measureText(text)
        val metrics = labelText.fontMetrics
        val textHeight = metrics.descent - metrics.ascent
        val cx = frame.centerX()
        val cy = frame.centerY()
        labelBack.alpha = (170 * labelAlpha).toInt()
        labelText.alpha = (255 * labelAlpha).toInt()
        val half = textHeight / 2 + padY
        canvas.drawRoundRect(cx - textWidth / 2 - padX, cy - half, cx + textWidth / 2 + padX, cy + half, half, half, labelBack)
        canvas.drawText(text, cx, cy - (metrics.ascent + metrics.descent) / 2, labelText)
    }

    /**
     * The frame's sides lie where the system's back swipe starts; while they
     * can be dragged, the middle of each side is kept for the frame.
     */
    private fun keepBackGestureOff() {
        val rects = if (!free) emptyList() else {
            val half = (density * 100).toInt()
            val reach = (density * 24).toInt()
            val y = frame.centerY().toInt()
            listOf(
                Rect(0, y - half, frame.left.toInt() + reach, y + half),
                Rect(frame.right.toInt() - reach, y - half, width, y + half),
            )
        }
        if (rects == excluded || android.os.Build.VERSION.SDK_INT < 29) return
        excluded = rects
        systemGestureExclusionRects = rects
    }
    private var excluded = emptyList<Rect>()

    /** Corners to take hold of, just outside the frame. */
    private fun drawHandles(canvas: Canvas) {
        val arm = density * 18
        val out = handlePaint.strokeWidth / 2
        val l = frame.left - out
        val t = frame.top - out
        val r = frame.right + out
        val b = frame.bottom + out
        canvas.drawLines(floatArrayOf(
            l, t, l + arm, t, l, t, l, t + arm,
            r, t, r - arm, t, r, t, r, t + arm,
            r, b, r - arm, b, r, b, r, b - arm,
            l, b, l + arm, b, l, b, l, b - arm,
        ), handlePaint)
    }

    private companion object {
        const val MAX_ZOOM = 8f
        const val GRID = 8
        const val SHADE_RESTING = 190
        const val SHADE_EDITING = 90
        const val FRAME_MS = 260L
        /** How near standard proportions catch the dragged frame, and how far past they let it go, in dp. */
        const val CATCH_DP = 6
        const val RELEASE_DP = 14
        const val LABEL_LINGER_MS = 900L
        /** Clear of the back swipe at the screen's sides, in dp. */
        const val FREE_SIDE = 56
        const val LEFT = 1
        const val TOP = 2
        const val RIGHT = 4
        const val BOTTOM = 8
    }
}
