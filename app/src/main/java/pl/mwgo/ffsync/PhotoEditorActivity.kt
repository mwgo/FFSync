package pl.mwgo.ffsync

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import pl.mwgo.ffsync.databinding.ActivityPhotoEditorBinding
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Crops and straightens one picture: the picture moves and zooms under a fixed
 * frame whose sides, once let loose, drag to any proportions and catch on the
 * standard ones; the ruler turns it, the exposure slider
 * brightens or darkens it. Saved at the original's resolution with its EXIF,
 * either as a copy beside it or over it.
 */
class PhotoEditorActivity : ScreenActivity() {

    private lateinit var binding: ActivityPhotoEditorBinding
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var source: Uri
    /** Preview pixels to upright full size pixels. */
    private var previewFactor = 1f
    /** The picture as it is, upright; the frame shows it turned by [quarters]. */
    private var preview: Bitmap? = null
    /** Quarter turns clockwise from the buttons beside the ruler, 0 to 3. */
    private var quarters = 0
    private var turning = false
    private var landscape = false
    private var bar = Bar.RULER
    /** Exposure compensation in thirds of a stop, from the slider. */
    private var thirds = 0
    /** The preview turned as the frame shows it, before the exposure. */
    private var original: Bitmap? = null
    /** A bitmap of [original]'s size the next exposure is drawn into, not on screen. */
    private var spare: Bitmap? = null
    private val exposureWorker = Executors.newSingleThreadExecutor()
    private var exposing = false
    private var exposureStale = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPhotoEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        source = intent.data ?: return finish()

        // Upright, the bars have room of their own; on its side the picture takes
        // the screen and the controls float over it.
        landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val density = resources.displayMetrics.density
        binding.crop.insetTop = if (landscape) 0f else density * 64
        binding.crop.insetBottom = if (landscape) 0f else density * 130
        binding.ruler.onAngle = { angle, turning ->
            binding.crop.angle = angle
            binding.crop.showGrid = turning
        }
        // Out of the way while the picture is moved or zoomed, back once the finger lifts.
        binding.crop.onTouching = { touching ->
            val bars = listOfNotNull(binding.turnBar, binding.exposureBar, binding.orientBar.takeIf { !landscape })
            for (bar in bars) {
                bar.animate().cancel()
                bar.animate()
                    .alpha(if (touching) 0f else 1f)
                    .setStartDelay(if (touching) 0 else RULER_RETURN_DELAY_MS)
                    .setDuration(RULER_FADE_MS)
                    .start()
            }
        }
        binding.cancel.setOnClickListener { finish() }
        binding.cropMode.setOnClickListener { showBar(if (bar == Bar.CROP) Bar.RULER else Bar.CROP) }
        binding.exposure.setOnClickListener { showBar(if (bar == Bar.EXPOSURE) Bar.RULER else Bar.EXPOSURE) }
        binding.orientLandscape.setOnClickListener { binding.crop.orient(CropView.Orientation.LANDSCAPE) }
        binding.orientPortrait.setOnClickListener { binding.crop.orient(CropView.Orientation.PORTRAIT) }
        binding.orientSquare.setOnClickListener { binding.crop.orient(CropView.Orientation.SQUARE) }
        binding.crop.onRatio = ::markOrientation
        binding.exposureSlider.addOnChangeListener { _, value, _ ->
            thirds = value.roundToInt()
            binding.exposureValue.text = getString(R.string.editor_exposure_value, Exposure.label(thirds))
            requestExposure()
        }
        binding.exposureValue.text = getString(R.string.editor_exposure_value, Exposure.label(0))
        binding.exposureValue.setOnClickListener { binding.exposureSlider.value = 0f }
        binding.rotateLeft.setOnClickListener { turn(-1) }
        binding.rotateRight.setOnClickListener { turn(1) }
        binding.saveCopy.setOnClickListener { save(overwrite = false) }
        binding.save.setOnClickListener {
            // Over the original there is no way back on the phone.
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle(R.string.editor_overwrite_title)
                .setMessage(R.string.editor_overwrite_message)
                .setNegativeButton(R.string.photos_cancel, null)
                .setPositiveButton(R.string.editor_overwrite) { _, _ -> save(overwrite = true) }
                .show()
        }

        binding.progress.visibility = View.VISIBLE
        worker.execute {
            val preview = runCatching { decodeUpright(source, PREVIEW_SIDE) }.getOrNull()
            runOnUiThread {
                binding.progress.visibility = View.GONE
                if (preview == null) {
                    Toast.makeText(this, R.string.editor_failed, Toast.LENGTH_LONG).show()
                    finish()
                } else {
                    previewFactor = uprightSize(source).let { it.first.toFloat() / preview.width }
                    this.preview = preview
                    original = preview
                    binding.crop.show(preview)
                    requestExposure()
                }
            }
        }
    }

    /** A quarter turn, shown turning: the frame and what it holds turn with the picture. */
    private fun turn(by: Int) {
        val upright = preview ?: return
        if (turning) return
        turning = true
        quarters = (quarters + by + 4) % 4
        val turned = if (quarters == 0) upright else Bitmap.createBitmap(
            upright, 0, 0, upright.width, upright.height, Matrix().apply { setRotate(quarters * 90f) }, true,
        )
        // What is on screen turns as it is, its exposure kept.
        val shown = binding.crop.bitmap?.takeIf { it !== original }?.let {
            Bitmap.createBitmap(it, 0, 0, it.width, it.height, Matrix().apply { setRotate(by * 90f) }, true)
        } ?: turned
        original = turned
        spare = null
        val crop = binding.crop
        val k = crop.turnScale()
        crop.frameCenter.let {
            crop.pivotX = it.x
            crop.pivotY = it.y
        }
        crop.animate()
            .rotation(by * 90f)
            .scaleX(k)
            .scaleY(k)
            .setDuration(TURN_MS)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                crop.rotation = 0f
                crop.scaleX = 1f
                crop.scaleY = 1f
                crop.turn(shown, clockwise = by > 0)
                turning = false
                if (exposureStale) requestExposure()
            }
            .start()
    }

    private enum class Bar { RULER, CROP, EXPOSURE }

    /**
     * The ruler, or in its place the exposure, or the frame's sides let loose with
     * its orientation to choose. On its side the loose frame keeps clear of the
     * screen's edges, so dragging its sides never starts a system swipe.
     */
    private fun showBar(next: Bar) {
        bar = next
        val crop = binding.crop
        val free = next == Bar.CROP
        if (landscape) {
            val density = resources.displayMetrics.density
            crop.insetTop = if (free) density * 24 else 0f
            crop.insetBottom = if (free) density * 32 else 0f
            crop.insetEnd = if (free) (binding.actions?.width ?: 0) + density * 24 else 0f
        }
        crop.free = free
        binding.turnBar.visibility = if (next == Bar.RULER) View.VISIBLE else View.GONE
        binding.orientBar.visibility = if (free) View.VISIBLE else View.GONE
        binding.exposureBar.visibility = if (next == Bar.EXPOSURE) View.VISIBLE else View.GONE
        binding.cropMode.imageTintList = ColorStateList.valueOf(if (free) ACCENT else Color.WHITE)
        binding.exposure.imageTintList = ColorStateList.valueOf(if (next == Bar.EXPOSURE) ACCENT else Color.WHITE)
    }

    private fun markOrientation(ratio: Float) {
        val now = when {
            abs(ratio - 1) < 0.01f -> binding.orientSquare
            ratio > 1 -> binding.orientLandscape
            else -> binding.orientPortrait
        }
        for (button in listOf(binding.orientLandscape, binding.orientPortrait, binding.orientSquare)) {
            button.imageTintList = ColorStateList.valueOf(if (button === now) ACCENT else Color.WHITE)
        }
    }

    /**
     * The preview brightened or darkened off the main thread, into a bitmap
     * not on screen, then swapped in. One at a time: a slider moved meanwhile
     * is caught up with once the one under way is in.
     */
    private fun requestExposure() {
        val base = original ?: return
        if (exposing || turning) {
            exposureStale = true
            return
        }
        exposing = true
        exposureStale = false
        val steps = thirds
        val target = if (steps == 0) null else spare?.takeIf { it.width == base.width && it.height == base.height }
            ?: Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        exposureWorker.execute {
            val counts = runCatching { Exposure.apply(base, target, steps) }
                .onFailure { Log.w(Prefs.TAG, "Exposure preview failed", it) }
                .getOrNull()
            runOnUiThread {
                exposing = false
                if (isDestroyed) return@runOnUiThread
                if (counts != null && base === original && !turning) {
                    val previous = binding.crop.bitmap
                    binding.crop.replace(target ?: base)
                    spare = previous?.takeIf { it !== base && it !== target && it.isMutable } ?: spare.takeIf { it !== target }
                    binding.histogram.show(counts)
                } else if (base !== original) {
                    exposureStale = true
                }
                if (exposureStale) requestExposure()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        exposureWorker.shutdown()
    }

    private fun save(overwrite: Boolean) {
        val crop = binding.crop.crop() ?: return
        val steps = thirds
        spare = null
        binding.save.isEnabled = false
        binding.saveCopy.isEnabled = false
        binding.progress.visibility = View.VISIBLE
        worker.execute {
            val saved = runCatching { render(crop, steps, overwrite) }
                .onFailure { Log.w(Prefs.TAG, "Saving the edit failed", it) }
                .getOrNull()
            runOnUiThread {
                binding.progress.visibility = View.GONE
                if (saved == null) {
                    binding.save.isEnabled = true
                    binding.saveCopy.isEnabled = true
                    Toast.makeText(this, R.string.editor_failed, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, if (overwrite) R.string.editor_overwritten else R.string.editor_saved, Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK, Intent().setData(saved))
                    finish()
                }
            }
        }
    }

    /**
     * The frame's content at the original's own resolution: the picture decoded
     * whole, set upright, turned and cut in one draw, then its exposure changed
     * by [steps] thirds of a stop. Halved only when the memory would not hold
     * the original and the result together.
     */
    private fun render(crop: CropView.Crop, steps: Int, overwrite: Boolean): Uri {
        val (uprightW, uprightH) = uprightSize(source)
        val outW = (crop.width * previewFactor).roundToInt()
        val outH = (crop.height * previewFactor).roundToInt()
        var sample = 1
        val runtime = Runtime.getRuntime()
        val budget = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())) * 0.85
        while ((uprightW.toLong() * uprightH / (sample * sample) + outW.toLong() * outH / (sample * sample)) * 4 > budget) sample *= 2

        val raw = contentResolver.openInputStream(source)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("could not decode")
        val f = previewFactor / sample
        val output = Bitmap.createBitmap(outW / sample, outH / sample, Bitmap.Config.ARGB_8888)
        val matrix = uprightMatrix(raw.width, raw.height, orientation(source)).apply {
            // Then the quarter turns, the result moved back to the origin.
            if (quarters != 0) {
                val bounds = RectF(0f, 0f, raw.width.toFloat(), raw.height.toFloat()).also { mapRect(it) }
                postRotate(quarters * 90f)
                val turned = RectF(bounds).also { Matrix().apply { setRotate(quarters * 90f) }.mapRect(it) }
                postTranslate(-turned.left, -turned.top)
            }
            // Upright pixels to the output: the crop's centre to the output's,
            // turned as the picture was turned under the frame.
            postTranslate(-crop.center.x * f, -crop.center.y * f)
            postRotate(crop.angle)
            postTranslate(output.width / 2f, output.height / 2f)
        }
        Canvas(output).drawBitmap(raw, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        raw.recycle()
        if (steps != 0) Exposure.apply(output, output, steps)
        return (if (overwrite) overwrite(output) else store(output)).also { output.recycle() }
    }

    /** Into the original's own file, its EXIF read before it is replaced. */
    private fun overwrite(bitmap: Bitmap): Uri {
        val exif = readExif(source)
        contentResolver.openOutputStream(source, "wt")!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
        writeExif(exif, source, bitmap.width, bitmap.height)
        return source
    }

    /** Next to the original, named after it, with its EXIF and now upright. */
    private fun store(bitmap: Bitmap): Uri {
        val (name, folder, taken) = describe(source)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, editName(name))
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, folder)
            put(MediaStore.Images.Media.IS_PENDING, 1)
            if (taken > 0) put(MediaStore.Images.Media.DATE_TAKEN, taken)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IllegalStateException("MediaStore refused the edit")
        try {
            contentResolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
            writeExif(readExif(source), uri, bitmap.width, bitmap.height)
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (error: Exception) {
            contentResolver.delete(uri, null, null)
            throw error
        }
        CameraPhotos.addEdit(this, uri, editName(name), taken)
        return uri
    }

    private fun readExif(from: Uri): Map<String, String> {
        val original = contentResolver.openInputStream(from)?.use { ExifInterface(it) } ?: return emptyMap()
        return EXIF_TAGS.mapNotNull { tag -> original.getAttribute(tag)?.let { tag to it } }.toMap()
    }

    private fun writeExif(exif: Map<String, String>, to: Uri, width: Int, height: Int) {
        contentResolver.openFileDescriptor(to, "rw")?.use { descriptor ->
            val edited = ExifInterface(descriptor.fileDescriptor)
            exif.forEach { (tag, value) -> edited.setAttribute(tag, value) }
            edited.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            edited.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
            edited.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
            edited.setAttribute(ExifInterface.TAG_SOFTWARE, getString(R.string.app_name))
            edited.saveAttributes()
        }
    }

    private fun editName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) + "_edit" + name.substring(dot) else name + "_edit.jpg"
    }

    private fun describe(uri: Uri): Triple<String, String, Long> {
        val columns = arrayOf(
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_TAKEN,
        )
        contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                return Triple(cursor.getString(0) ?: "edit.jpg", cursor.getString(1) ?: "Pictures/", cursor.getLong(2))
            }
        }
        return Triple("edit.jpg", "Pictures/", 0L)
    }

    private fun orientation(uri: Uri): Int = contentResolver.openInputStream(uri)?.use {
        ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } ?: ExifInterface.ORIENTATION_NORMAL

    private fun degrees(orientation: Int) = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }

    /** The picture's size once its EXIF orientation is applied. */
    private fun uprightSize(uri: Uri): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val turned = degrees(orientation(uri)) % 180 != 0f
        return if (turned) bounds.outHeight to bounds.outWidth else bounds.outWidth to bounds.outHeight
    }

    /** Raw pixels to upright ones, the turned picture moved back to the origin. */
    private fun uprightMatrix(width: Int, height: Int, orientation: Int): Matrix {
        val matrix = Matrix().apply { setRotate(degrees(orientation)) }
        val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        matrix.mapRect(bounds)
        matrix.postTranslate(-bounds.left, -bounds.top)
        return matrix
    }

    /** A smaller upright copy to edit on screen. */
    private fun decodeUpright(uri: Uri, longest: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > longest) sample *= 2
        val raw = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val matrix = uprightMatrix(raw.width, raw.height, orientation(uri))
        if (matrix.isIdentity) return raw
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { setRotate(degrees(orientation(uri))) }, true)
    }

    companion object {
        private const val PREVIEW_SIDE = 3000
        private const val RULER_FADE_MS = 220L
        private const val RULER_RETURN_DELAY_MS = 350L
        private const val QUALITY = 95
        private const val TURN_MS = 300L
        private val ACCENT = Color.rgb(0xFF, 0xC1, 0x07)
        /** What the copy keeps of the original's EXIF: when, with what, and where. */
        private val EXIF_TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_LENS_SPECIFICATION,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_SENSITIVITY_TYPE,
            ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        )

        fun intent(context: Context, uri: Uri): Intent = Intent(context, PhotoEditorActivity::class.java).setData(uri)
    }
}
