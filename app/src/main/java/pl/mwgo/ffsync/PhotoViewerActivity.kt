package pl.mwgo.ffsync

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import com.google.android.material.snackbar.Snackbar
import pl.mwgo.ffsync.databinding.ActivityPhotoViewerBinding
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * The camera's pictures, newest first, one per screen: swipe for older ones,
 * pinch or double tap to zoom, drag down to throw one away, drag up for its
 * details. Pinched in past its
 * whole size, a picture gives way to tiles under their dates, two, four or six
 * to a row.
 * A picture not imported yet is imported as soon as it is shown, its small
 * preview standing in meanwhile.
 */
class PhotoViewerActivity : ScreenActivity() {

    private lateinit var binding: ActivityPhotoViewerBinding
    private val pages = Pages()
    private val tiles = Tiles()
    private val decoder = Executors.newFixedThreadPool(2)
    private val lister = Executors.newSingleThreadExecutor()
    private var listing = false
    private var listAgain = false
    /** Tiles' pictures by key, counted in kilobytes: the camera's previews are larger than the gallery's. */
    private val thumbs = object : LruCache<String, Bitmap>(THUMB_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }
    private val pageLayout by lazy { LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false) }
    private val gridLayout by lazy { GridLayoutManager(this, if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) LANDSCAPE_TILES else TILES) }
    private var photos: List<CameraPhotos.Photo> = emptyList()
    private var syncs: List<CameraPhotos.Sync> = emptyList()
    private var syncOnOpen = false
    /** Thrown away but still undoable; out of every list meanwhile. */
    private var pendingTrash: CameraPhotos.Photo? = null
    private var undo: Snackbar? = null
    private var captionShown = true
    /** A picture the editor wrote over: shown again from its file, not from memory. */
    private var stale: String? = null

    /** The film being brought down from the camera to be played, so a redraw does not offer to play it again. */
    private var fetchingVideo: String? = null
    private val editor = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val written = result.data?.data ?: return@registerForActivityResult
        photos.firstOrNull { it.uri == written }?.let { overwritten ->
            stale = overwritten.key
            thumbs.remove(overwritten.key)
            thumbs.remove(overwritten.key + LARGE_SUFFIX)
            overwritten.uri?.let { tileFile(it).delete() }
            pages.notifyDataSetChanged()
            tiles.notifyDataSetChanged()
        }
    }
    /** Keys of the tiles picked by a long press and taps after it; empty when not selecting. */
    private val selected = linkedSetOf<String>()
    private var selecting = false
    private var downloadingSelection: Pair<Int, Int>? = null
    /** A long press that keeps moving selects every tile it passes, from where it began. */
    private var dragAnchor = RecyclerView.NO_POSITION
    private var dragLast = RecyclerView.NO_POSITION
    private var dragSelects = true
    private var dragBase: Set<String> = emptySet()
    private val leaveSelection = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = endSelection()
    }
    /** Which way the picture under the finger is being dragged: up for details, down to the trash, 0 not at all. */
    private var dragWay = 0
    /** How far the details are pulled up, 0 to 1, and the picture they are of. */
    private var infoProgress = 0f
    private var infoImage: ZoomImageView? = null
    private var infoAnimator: android.animation.ValueAnimator? = null
    /** On its way into the trash: a redraw meanwhile must not stop it there. */
    private var droppingImage: View? = null
    private var trashArmed: CameraPhotos.Photo? = null
    private var trashTint: android.content.res.ColorStateList? = null
    /** A refresh put off while a picture was being dragged, done once it is let go. */
    private var refreshWaiting = false
    private val leaveInfo = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeInfo()
    }
    /** Opened on the tiles: they go back to where they were left, once the pictures are in. */
    private var restoreTiles = false

    /** Back from one picture goes to the tiles; only from those does it leave. */
    private val leavePicture = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = showGrid()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPhotoViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideStatusBar()
        // Room for the photos to be lit past plain white, as the phone's gallery does.
        if (Build.VERSION.SDK_INT >= 34) window.colorMode = ActivityInfo.COLOR_MODE_HDR
        if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = LIFT

        binding.pager.layoutManager = pageLayout
        binding.pager.adapter = pages
        PagerSnapHelper().attachToRecyclerView(binding.pager)
        binding.pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(view: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) updateCaption()
            }
        })

        gridLayout.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (tiles.isFullWidth(position)) gridLayout.spanCount else 1
        }
        binding.grid.layoutManager = gridLayout
        binding.grid.adapter = tiles
        binding.grid.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean {
                if (dragAnchor == RecyclerView.NO_POSITION) return false
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    dragAnchor = RecyclerView.NO_POSITION
                    return false
                }
                return event.actionMasked == MotionEvent.ACTION_MOVE
            }

            override fun onTouchEvent(view: RecyclerView, event: MotionEvent) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> dragTo(event.x, event.y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragAnchor = RecyclerView.NO_POSITION
                }
            }
        })
        onBackPressedDispatcher.addCallback(this, leavePicture)
        onBackPressedDispatcher.addCallback(this, leaveSelection)
        onBackPressedDispatcher.addCallback(this, leaveInfo)
        binding.infoScrim.setOnClickListener { closeInfo() }
        binding.selectionClose.setOnClickListener { endSelection() }
        binding.selectionDownload.setOnClickListener { downloadSelection() }
        binding.selectionShare.setOnClickListener { shareSelection() }
        binding.selectionDelete.setOnClickListener { confirmDeleteSelection() }
        syncOnOpen = savedInstanceState == null && intent.getBooleanExtra(EXTRA_SYNC, false)
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_GRID, false)) {
            binding.grid.visibility = View.VISIBLE
            binding.pager.visibility = View.INVISIBLE
            binding.pager.alpha = 0f
            leavePicture.isEnabled = false
            restoreTiles = true
        }
        binding.grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) = updateToNewest()
        })
        binding.toNewest.setOnClickListener { scrollToNewest() }
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var total = 1f
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                total = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                total *= detector.scaleFactor
                // Pinching in makes the tiles smaller, one step at a time; spreading, larger.
                val step = TILE_SIZES.indexOf(gridLayout.spanCount)
                when {
                    total < PINCH_SMALLER && step < TILE_SIZES.lastIndex -> setSpan(TILE_SIZES[step + 1])
                    total > PINCH_LARGER && step > 0 -> setSpan(TILE_SIZES[step - 1])
                    else -> return true
                }
                total = 1f
                return true
            }
        })
        binding.grid.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean {
                pinch.onTouchEvent(event)
                return event.pointerCount > 1
            }

            override fun onTouchEvent(view: RecyclerView, event: MotionEvent) {
                pinch.onTouchEvent(event)
            }
        })

    }

    override fun onResume() {
        super.onResume()
        CameraPhotos.onChange = { refresh() }
        CameraLinkService.onChange = { updateCameraLink() }
        main.post(linkCheck)
        CameraPhotos.held = true
        refresh()
        // Held open from the shutter window: what is still only on the camera comes down at once.
        if (syncOnOpen) {
            syncOnOpen = false
            importRemaining()
        }
    }

    override fun onPause() {
        super.onPause()
        CameraPhotos.onChange = null
        CameraLinkService.onChange = null
        main.removeCallbacks(linkCheck)
        CameraPhotos.held = false
        // Leaving is not undoing.
        undo?.dismiss()
        commitTrash()
        rememberTiles()
    }

    /** Where the tiles are, for the next time the gallery opens on them. */
    private fun rememberTiles() {
        val first = gridLayout.findFirstVisibleItemPosition().takeIf { it != RecyclerView.NO_POSITION } ?: return
        val day = tiles.isDay(first)
        val anchor = if (day) first + 1 else first
        val photo = tiles.photoAt(anchor) ?: return
        val top = gridLayout.findViewByPosition(first)?.top ?: 0
        Prefs(this).galleryTop = Triple(photo.key, top - binding.grid.paddingTop, day)
    }

    private fun restoreTilesPlace() {
        val (key, offset, day) = Prefs(this).galleryTop ?: return
        val position = tiles.positionOf(key) ?: return
        gridLayout.scrollToPositionWithOffset(if (day && tiles.isDay(position - 1)) position - 1 else position, offset)
        binding.grid.post { updateToNewest() }
    }

    /** Shown once the tiles are a screen or more away from the newest. */
    private fun updateToNewest() {
        val away = binding.grid.visibility == View.VISIBLE && binding.grid.computeVerticalScrollOffset() > binding.grid.height
        val button = binding.toNewest
        if (away == (button.visibility == View.VISIBLE && button.tag != HIDING)) return
        button.animate().cancel()
        if (away) {
            button.tag = null
            button.visibility = View.VISIBLE
            button.animate().alpha(1f).setDuration(ANIMATION_MS).start()
        } else {
            button.tag = HIDING
            button.animate().alpha(0f).setDuration(ANIMATION_MS).withEndAction {
                button.visibility = View.GONE
                button.tag = null
            }.start()
        }
    }

    private fun scrollToNewest() {
        // From far down a jump first, so the glide up takes no longer than from a few screens.
        val near = gridLayout.spanCount * NEWEST_GLIDE_ROWS
        if (gridLayout.findFirstVisibleItemPosition() > near) gridLayout.scrollToPosition(near)
        binding.grid.smoothScrollToPosition(0)
    }

    override fun onDestroy() {
        super.onDestroy()
        decoder.shutdownNow()
        lister.shutdown()
    }

    /** The picture is the whole screen; the status bar comes back with a swipe from the top. */
    private fun hideStatusBar() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /**
     * The list is read off the main thread: on a full card it takes a good part
     * of a second, and an import asks for it after every picture. Asked again
     * while it is read, it is read once more when that is done.
     */
    private fun refresh() {
        if (listing) {
            listAgain = true
            return
        }
        listing = true
        val app = applicationContext
        lister.execute {
            val all = runCatching { CameraPhotos.photos(app) }
                .onFailure { android.util.Log.w(Prefs.TAG, "Could not list the pictures", it) }.getOrNull()
            val syncs = CameraPhotos.syncs(app)
            main.post {
                listing = false
                if (isDestroyed) return@post
                all?.let { show(it, syncs) }
                if (listAgain) {
                    listAgain = false
                    refresh()
                }
            }
        }
    }

    private fun show(all: List<CameraPhotos.Photo>, syncs: List<CameraPhotos.Sync> = this.syncs) {
        // A redraw would take the picture from under the finger, or from the corner over its details.
        if (dragWay != 0 || droppingImage != null || infoImage != null) {
            refreshWaiting = true
            return
        }
        refreshWaiting = false
        val current = currentPhoto()?.key
        val fresh = all.filter { it.key != pendingTrash?.key }
        // Unchanged, the pages are left alone: rebinding one shows its spinner again while it decodes.
        if (fresh != photos || syncs != this.syncs) {
            if (fresh != photos) pages.notifyDataSetChanged()
            photos = fresh
            this.syncs = syncs
            tiles.build(photos, syncs)
            if (restoreTiles && photos.isNotEmpty()) {
                restoreTiles = false
                restoreTilesPlace()
            }
        }
        current?.let { key -> photos.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let(pageLayout::scrollToPosition) }
        val note = when (val state = CameraPhotos.state) {
            is CameraPhotos.State.Busy -> state.detail ?: getString(state.step)
            is CameraPhotos.State.Failed -> state.reason
            else -> null
        }
        binding.emptyText.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
        binding.emptyText.text = note ?: getString(R.string.photos_none)
        binding.stateText.visibility = if (note != null && photos.isNotEmpty()) View.VISIBLE else View.GONE
        binding.stateText.text = note
        if (selecting) {
            selected.retainAll(photos.map { it.key }.toSet())
            updateSelectionBar()
        }
        updateCameraLink()
        // Which picture shows is known only once the list is laid out.
        binding.pager.post { updateCaption() }
    }

    /**
     * The camera's Wi-Fi joined or left by hand, since while joined the phone
     * is off its own Wi-Fi. Shown only with the camera on.
     */
    private fun importRemaining() {
        if (CameraPhotos.downloading) return
        CameraPhotos.importNew(this, previewsFirst = true) { _, stopped ->
            if (stopped) CameraPhotos.close()
            refresh()
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** The camera notification comes and goes with no word to this screen; looked at now and then. */
    private val linkCheck: Runnable = object : Runnable {
        override fun run() {
            updateCameraLink()
            main.postDelayed(this, LINK_CHECK_MS)
        }
    }

    private fun updateCameraLink() {
        val state = CameraPhotos.state
        // On as the camera notification says, though Bluetooth may lag after a session on Wi-Fi.
        val on = CameraLinkService.instance?.ready == true || CameraPhotos.active ||
            (FujifilmCamera.isWatched(this) && FujifilmCamera.isOn(this))
        binding.cameraLinkBox.visibility = if (on) View.VISIBLE else View.GONE
        val joined = state is CameraPhotos.State.Ready || state is CameraPhotos.State.Busy
        binding.cameraLink.setImageResource(if (joined) R.drawable.ic_wifi else R.drawable.ic_wifi_off)
        binding.cameraLink.imageTintList = android.content.res.ColorStateList.valueOf(
            if (state is CameraPhotos.State.Ready) LINK_ACCENT else android.graphics.Color.WHITE,
        )
        binding.cameraLink.contentDescription = getString(if (joined) R.string.photos_camera_disconnect else R.string.photos_camera_connect)
        // Joining brings down everything still only on the camera; leaving stops that.
        binding.cameraLink.setOnClickListener {
            when {
                // Stopped at the end of the chunk being read, then left; a cut mid-transfer upsets the camera.
                CameraPhotos.downloading -> CameraPhotos.stopImport()
                // Joined when the viewer opened, with pictures still to bring down: those first.
                joined && photos.none { it.uri == null } -> CameraPhotos.close()
                else -> importRemaining()
            }
            refresh()
        }

        val ring = binding.cameraLinkProgress
        val transfer = (downloadingSelection ?: CameraPhotos.importing)?.takeIf { it.second > 1 }
        when {
            transfer != null -> {
                if (ring.isIndeterminate) {
                    ring.visibility = View.INVISIBLE
                    ring.isIndeterminate = false
                }
                ring.visibility = View.VISIBLE
                ring.setProgressCompat(transfer.first * 100 / transfer.second, true)
            }
            state is CameraPhotos.State.Busy -> {
                if (!ring.isIndeterminate) {
                    ring.visibility = View.INVISIBLE
                    ring.isIndeterminate = true
                }
                ring.visibility = View.VISIBLE
            }
            else -> ring.visibility = View.INVISIBLE
        }
    }

    private fun currentPhoto(): CameraPhotos.Photo? {
        val position = pageLayout.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 }
            ?: pageLayout.findFirstVisibleItemPosition()
        return photos.getOrNull(position)
    }

    private fun updateCaption() {
        val photo = currentPhoto()
        val date = photo?.takeIf { it.taken > 0 }?.let {
            DateUtils.formatDateTime(this, it.taken, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
        }
        binding.caption.text = listOfNotNull(photo?.filename?.substringBeforeLast('.'), date).joinToString(" · ")
        val single = binding.grid.visibility != View.VISIBLE
        binding.caption.visibility = if (photo == null || !captionShown || !single) View.GONE else View.VISIBLE
    }

    fun toggleCaption() {
        captionShown = !captionShown
        updateCaption()
    }

    // region Trash

    /** Out of sight at once; gone for real only once the undo has passed. */
    private fun throwAway(photo: CameraPhotos.Photo) {
        commitTrash()
        pendingTrash = photo
        val reload = refreshWaiting
        show(photos)
        if (reload) refresh()
        undo = Snackbar.make(binding.root, R.string.photos_trashed, Snackbar.LENGTH_LONG)
            .setAction(R.string.photos_undo) {
                pendingTrash = null
                show((photos + photo).sortedByDescending { it.taken })
                refresh()
                photos.indexOfFirst { it.key == photo.key }.takeIf { it >= 0 }?.let(pageLayout::scrollToPosition)
            }
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(bar: Snackbar, event: Int) {
                    if (event != DISMISS_EVENT_ACTION) commitTrash()
                }
            })
            .also { it.show() }
    }

    private fun commitTrash() {
        val photo = pendingTrash ?: return
        pendingTrash = null
        CameraPhotos.trash(this, photo)
    }

    // endregion

    // region Dragging a picture

    /** The picture follows the finger, up into the corner over its details or down towards the trash. */
    private fun dragPicture(image: ZoomImageView, photo: CameraPhotos.Photo?, dy: Float): Boolean {
        if (photo == null || infoAnimator?.isRunning == true) return false
        if (dragWay == 0) {
            dragWay = if (dy < 0) UP else DOWN
            if (dragWay == UP) prepareInfo(image, photo)
        }
        if (dragWay == UP) {
            setInfoProgress(image, (-dy / infoDistance()).coerceIn(0f, 1f))
            return true
        }
        return pullToTrash(image, photo, maxOf(0f, dy))
    }

    private fun releasePicture(image: ZoomImageView, dy: Float, velocity: Float, cancelled: Boolean) {
        val way = dragWay
        dragWay = 0
        val toTrash = trashArmed.takeUnless { cancelled }
        setTrashArmed(null)
        if (way == UP) {
            animateInfo(image, if (infoProgress > INFO_OPEN_AT || velocity < -INFO_FLING) 1f else 0f)
        } else if (way == DOWN && toTrash != null) {
            dropIntoTrash(image, toTrash)
        } else if (way == DOWN) {
            if (refreshWaiting) refresh()
            // Not over the trash: back into place, without carrying on the finger's speed.
            image.animate().translationY(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(ANIMATION_MS).start()
            binding.trashTarget.animate().alpha(0f).scaleX(TRASH_TARGET_SMALL).scaleY(TRASH_TARGET_SMALL).setDuration(ANIMATION_MS).start()
        }
    }

    /**
     * The further the picture goes, the harder it pulls back, until it is over
     * the trash; it drops in only when the finger lifts there, and dragged back
     * out it is kept.
     */
    private fun pullToTrash(image: ZoomImageView, photo: CameraPhotos.Photo, dy: Float): Boolean {
        val snapAt = binding.root.height * TRASH_SNAP
        val progress = (dy / snapAt).coerceIn(0f, 1f)
        val travel = snapAt * TRASH_TRAVEL
        image.translationY = travel * (1f - kotlin.math.exp(-dy / travel))
        val shrink = 1f - TRASH_SHRINK * progress
        image.scaleX = shrink
        image.scaleY = shrink
        binding.trashTarget.apply {
            alpha = progress
            val grow = TRASH_TARGET_SMALL + (1f - TRASH_TARGET_SMALL) * progress
            scaleX = grow
            scaleY = grow
        }
        // A little way back before it lets go, so a finger resting at the edge does not flicker.
        val over = progress >= 1f || trashArmed != null && progress > TRASH_LEAVE
        if (over != (trashArmed != null)) {
            setTrashArmed(photo.takeIf { over })
            image.performHapticFeedback(
                if (over) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.CLOCK_TICK,
            )
        }
        image.alpha = if (over) TRASH_OVER_ALPHA else 1f
        return true
    }

    /** The picture to drop in when the finger lifts, the trash red while there is one. */
    private fun setTrashArmed(photo: CameraPhotos.Photo?) {
        val target = binding.trashTarget
        if (trashTint == null) trashTint = target.backgroundTintList
        trashArmed = photo
        target.backgroundTintList = if (photo != null) android.content.res.ColorStateList.valueOf(TRASH_RED) else trashTint
    }

    private fun dropIntoTrash(image: ZoomImageView, photo: CameraPhotos.Photo) {
        droppingImage = image
        val target = binding.trashTarget
        target.backgroundTintList = android.content.res.ColorStateList.valueOf(TRASH_RED)
        val targetX = target.left + target.width / 2f - image.width / 2f
        val targetY = target.top + target.height / 2f - image.height / 2f
        image.animate()
            .translationX(targetX).translationY(targetY)
            .scaleX(TRASH_GONE).scaleY(TRASH_GONE).alpha(0.4f)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .setDuration(TRASH_DROP_MS)
            .withEndAction {
                image.animate().setInterpolator(null)
                droppingImage = null
                resetPicture(image)
                target.animate().scaleX(TRASH_TARGET_BUMP).scaleY(TRASH_TARGET_BUMP).setDuration(TRASH_DROP_MS / 2).withEndAction {
                    target.animate().alpha(0f).scaleX(TRASH_TARGET_SMALL).scaleY(TRASH_TARGET_SMALL).setDuration(ANIMATION_MS)
                        .withEndAction { if (trashArmed == null) target.backgroundTintList = trashTint }.start()
                }.start()
                throwAway(photo)
            }
            .start()
    }

    private fun resetPicture(image: View) {
        image.animate().cancel()
        image.translationX = 0f
        image.translationY = 0f
        image.scaleX = 1f
        image.scaleY = 1f
        image.alpha = 1f
    }

    private fun infoDistance() = binding.root.height * INFO_DISTANCE

    /** The details read, the sheet laid out below the screen ready to come up. */
    private fun prepareInfo(image: ZoomImageView, photo: CameraPhotos.Photo) {
        infoImage = image
        binding.infoRows.removeAllViews()
        addInfoRow(getString(R.string.info_name), photo.filename)
        photo.takeIf { it.taken > 0 }?.let {
            addInfoRow(getString(R.string.info_taken), DateUtils.formatDateTime(this, it.taken, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME))
        }
        val uri = photo.uri
        if (uri == null) {
            addInfoRow(getString(R.string.info_where), getString(R.string.info_on_camera))
        } else {
            runCatching {
                decoder.execute {
                    val details = runCatching { PhotoDetails.read(this, uri) }.getOrNull()
                    binding.root.post { if (infoImage === image && details != null) showDetails(photo, details) }
                }
            }
        }
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        binding.infoRows.updatePadding(bottom = dp(12) + (insets?.bottom ?: 0))
        binding.infoLayer.visibility = View.VISIBLE
        fitInfoPanel(image)
        binding.infoPanel.translationY = binding.root.height.toFloat()
    }

    private fun showDetails(photo: CameraPhotos.Photo, details: PhotoDetails) {
        details.camera?.let { addInfoRow(getString(R.string.info_camera), it) }
        details.lens?.let { addInfoRow(getString(R.string.info_lens), it) }
        details.exposure?.let { addInfoRow(getString(R.string.info_exposure), it) }
        details.focal?.let { focal ->
            addInfoRow(getString(R.string.info_focal), details.focal35?.let { getString(R.string.info_focal_equivalent, focal, it) } ?: focal)
        }
        details.size?.let { addInfoRow(getString(R.string.info_size), it) }
        details.location?.let { (lat, lon) ->
            val text = String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon)
            addInfoRow(getString(R.string.info_location), text, R.drawable.ic_place) { openMap(lat, lon, photo.filename) }
        }
        infoImage?.let(::fitInfoPanel)
        // Grown by the rows read later: kept at the same place in its travel.
        binding.infoPanel.post { infoImage?.let { setInfoProgress(it, infoProgress) } }
    }

    private fun addInfoRow(label: String, value: String, icon: Int? = null, onClick: (() -> Unit)? = null) {
        val row = layoutInflater.inflate(R.layout.item_info, binding.infoRows, false)
        row.findViewById<TextView>(R.id.label).text = label
        row.findViewById<TextView>(R.id.value).apply {
            text = value
            if (onClick != null) setTextColor(LINK_BLUE)
        }
        row.findViewById<ImageView>(R.id.icon).apply {
            visibility = if (icon != null) View.VISIBLE else View.GONE
            icon?.let(::setImageResource)
        }
        if (onClick != null) {
            row.isClickable = true
            row.isFocusable = true
            row.contentDescription = getString(R.string.info_location_open)
            row.setOnClickListener { onClick() }
        } else {
            row.background = null
        }
        binding.infoRows.addView(row)
    }

    /** The sheet no taller than the room below the small picture in the corner. */
    private fun fitInfoPanel(image: ZoomImageView) {
        val room = binding.root.height - miniBottom(image) - dp(12)
        binding.infoPanel.layoutParams = binding.infoPanel.layoutParams.apply {
            binding.infoRows.measure(
                View.MeasureSpec.makeMeasureSpec(binding.root.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            height = if (binding.infoRows.measuredHeight > room) room.toInt() else ViewGroup.LayoutParams.WRAP_CONTENT
        }
    }

    private fun miniScale(bounds: android.graphics.RectF) = dp(INFO_MINI_DP) / maxOf(bounds.width(), bounds.height(), 1f)

    private fun miniTop(): Float {
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.displayCutout())
        return (insets?.top ?: 0) + dp(16).toFloat()
    }

    private fun miniBottom(image: ZoomImageView): Float {
        val bounds = image.shownBounds() ?: return miniTop()
        return miniTop() + bounds.height() * miniScale(bounds)
    }

    /**
     * Partway between the whole picture and a small one in the top right
     * corner, with the details coming up from the bottom as far.
     */
    private fun setInfoProgress(image: ZoomImageView, progress: Float) {
        infoProgress = progress
        val bounds = image.shownBounds() ?: android.graphics.RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())
        val mini = miniScale(bounds)
        val scale = 1f + (mini - 1f) * progress
        val width = image.width / 2f
        val height = image.height / 2f
        val toX = image.width - dp(16) - bounds.width() * mini / 2
        val toY = miniTop() + bounds.height() * mini / 2
        val x = bounds.centerX() + (toX - bounds.centerX()) * progress
        val y = bounds.centerY() + (toY - bounds.centerY()) * progress
        image.pivotX = width
        image.pivotY = height
        image.scaleX = scale
        image.scaleY = scale
        image.translationX = x - width - (bounds.centerX() - width) * scale
        image.translationY = y - height - (bounds.centerY() - height) * scale
        val panel = binding.infoPanel
        panel.translationY = (1f - progress) * (panel.height.takeIf { it > 0 } ?: binding.root.height)
        listOf(binding.caption, binding.cameraLinkBox).forEach { it.alpha = 1f - progress }
    }

    private fun animateInfo(image: ZoomImageView, to: Float) {
        infoAnimator?.cancel()
        infoAnimator = android.animation.ValueAnimator.ofFloat(infoProgress, to).apply {
            duration = (INFO_ANIMATION_MS * kotlin.math.abs(to - infoProgress)).toLong().coerceAtLeast(1)
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setInfoProgress(image, it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (to == 0f) {
                        binding.infoLayer.visibility = View.GONE
                        resetPicture(image)
                        infoImage = null
                        if (refreshWaiting) refresh()
                    }
                    leaveInfo.isEnabled = to == 1f
                }
            })
            start()
        }
    }

    private fun closeInfo() {
        infoImage?.let { animateInfo(it, 0f) } ?: run { binding.infoLayer.visibility = View.GONE }
    }

    /** The place on the phone's map app, or on the web map without one. */
    private fun openMap(lat: Double, lon: Double, label: String) {
        val point = String.format(java.util.Locale.US, "%.6f,%.6f", lat, lon)
        val geo = Uri.parse("geo:$point?q=$point(${Uri.encode(label)})")
        runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, geo)) }.onFailure {
            runCatching {
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=$point")))
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    // endregion

    // region Selection

    private fun startSelection(photo: CameraPhotos.Photo) {
        selecting = true
        leaveSelection.isEnabled = true
        binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        toggle(photo)
    }

    private fun toggle(photo: CameraPhotos.Photo) {
        if (!selected.remove(photo.key)) selected.add(photo.key)
        if (selected.isEmpty() && downloadingSelection == null) {
            endSelection()
            return
        }
        tiles.notifyItemRangeChanged(0, tiles.itemCount, SELECTION)
        updateSelectionBar()
    }

    /** Begins a drag selection from the tile at [position], selecting or deselecting as it did. */
    private fun startDrag(position: Int, photo: CameraPhotos.Photo) {
        dragAnchor = position
        dragLast = position
        dragSelects = photo.key in selected
        dragBase = selected.toSet()
    }

    private fun dragTo(x: Float, y: Float) {
        // Near the top or bottom edge the grid scrolls on by itself.
        val edge = resources.displayMetrics.density * 64
        when {
            y < edge -> binding.grid.scrollBy(0, -(edge - y).toInt() / 3)
            y > binding.grid.height - edge -> binding.grid.scrollBy(0, (y - binding.grid.height + edge).toInt() / 3)
        }
        val child = binding.grid.findChildViewUnder(x, y) ?: return
        val position = binding.grid.getChildAdapterPosition(child)
        if (position == RecyclerView.NO_POSITION || position == dragLast) return
        dragLast = position
        val range = (minOf(dragAnchor, position)..maxOf(dragAnchor, position)).mapNotNull { tiles.photoAt(it)?.key }
        selected.clear()
        selected.addAll(if (dragSelects) dragBase + range else dragBase - range.toSet())
        tiles.notifyItemRangeChanged(0, tiles.itemCount, SELECTION)
        updateSelectionBar()
    }

    private fun endSelection() {
        selecting = false
        selected.clear()
        leaveSelection.isEnabled = false
        tiles.notifyItemRangeChanged(0, tiles.itemCount, SELECTION)
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        binding.selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        // The last tiles can still be scrolled out from under the bar.
        binding.selectionBar.post { binding.grid.updatePadding(bottom = if (selecting) binding.selectionBar.height else 0) }
        val progress = downloadingSelection
        binding.selectionCount.text = if (progress != null) {
            getString(R.string.photos_selection_downloading, progress.first + 1, progress.second)
        } else {
            getString(R.string.photos_selected, selected.size)
        }
        val chosen = selectedPhotos()
        binding.selectionDownload.isEnabled = progress == null && CameraPhotos.reachable && chosen.any { it.uri == null }
        binding.selectionShare.isEnabled = progress == null && chosen.any { it.uri != null || CameraPhotos.reachable }
        binding.selectionDelete.isEnabled = progress == null && chosen.isNotEmpty()
        listOf(binding.selectionDownload, binding.selectionShare, binding.selectionDelete).forEach { it.alpha = if (it.isEnabled) 1f else 0.38f }
    }

    private fun selectedPhotos() = photos.filter { it.key in selected }

    /** The selected pictures not on the phone yet, one after the other. */
    private fun downloadSelection(then: (() -> Unit)? = null) {
        val wanted = selectedPhotos().filter { it.uri == null }
        if (wanted.isEmpty()) {
            then?.invoke()
            return
        }
        downloadingSelection = 0 to wanted.size
        updateSelectionBar()
        updateCameraLink()
        wanted.forEachIndexed { index, photo ->
            CameraPhotos.fetch(this, photo) {
                downloadingSelection = (index + 1) to wanted.size
                updateCameraLink()
                if (index == wanted.lastIndex) {
                    downloadingSelection = null
                    updateCameraLink()
                    endSelection()
                    then?.invoke()
                } else {
                    updateSelectionBar()
                }
            }
        }
    }

    /**
     * The selected pictures to another app. Those still only on the camera
     * come down first while it is reachable; otherwise they are left out.
     */
    private fun shareSelection() {
        val keys = selected.toList()
        val share = {
            // Read again: the ones just brought down have their files only now.
            val chosen = CameraPhotos.photos(this).filter { it.key in keys }
            val uris = chosen.mapNotNull { it.uri }
            if (uris.size < chosen.size) {
                Snackbar.make(binding.root, getString(R.string.photos_share_skipped, chosen.size - uris.size), Snackbar.LENGTH_LONG).show()
            }
            if (uris.isNotEmpty()) share(uris, chosen.filter { it.uri != null })
        }
        if (CameraPhotos.reachable) downloadSelection(share) else share()
    }

    private fun share(uris: List<Uri>, shared: List<CameraPhotos.Photo>) {
        val type = when {
            shared.all { it.isVideo } -> "video/*"
            shared.none { it.isVideo } -> "image/jpeg"
            else -> "*/*"
        }
        val intent = if (uris.size == 1) {
            android.content.Intent(android.content.Intent.ACTION_SEND).putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
        } else {
            android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(uris))
        }
        intent.type = type
        // Each picture readable by the app chosen, which the clip data carries for a list of them.
        intent.clipData = android.content.ClipData.newRawUri(null, uris[0]).apply {
            uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) }
        }
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(android.content.Intent.createChooser(intent, null))
    }

    /** Asked first: off the camera's card there is no undo. */
    private fun confirmDeleteSelection() {
        val chosen = selectedPhotos()
        if (chosen.isEmpty()) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.photos_delete_title, chosen.size))
            .setMessage(R.string.photos_delete_message)
            .setNegativeButton(R.string.photos_cancel, null)
            .setPositiveButton(R.string.photos_delete) { _, _ ->
                endSelection()
                chosen.forEach { CameraPhotos.trash(this, it) }
            }
            .show()
    }

    // endregion

    // region Single picture and grid

    /** From the picture to the tiles, the tiles growing into place around it. */
    private fun showGrid() {
        if (binding.grid.visibility == View.VISIBLE) return
        val key = currentPhoto()?.key
        // On its side the screen is wide enough for four tiles from the start.
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && gridLayout.spanCount != LANDSCAPE_TILES) {
            gridLayout.spanCount = LANDSCAPE_TILES
            tiles.notifyItemRangeChanged(0, tiles.itemCount)
        }
        leavePicture.isEnabled = false
        // Where the tiles were left, unless the picture shown now is out of sight there.
        tiles.positionOf(key)?.takeUnless { it in gridLayout.findFirstCompletelyVisibleItemPosition()..gridLayout.findLastCompletelyVisibleItemPosition() }
            ?.let { gridLayout.scrollToPositionWithOffset(it, binding.root.height / 3) }
        binding.grid.apply {
            alpha = 0f
            scaleX = 1.3f
            scaleY = 1.3f
            visibility = View.VISIBLE
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(ANIMATION_MS).start()
        }
        binding.pager.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(ANIMATION_MS)
            .withEndAction { binding.pager.visibility = View.INVISIBLE }.start()
        updateCaption()
        binding.grid.post { updateToNewest() }
    }

    /** Back to one picture, [photo] or the one the grid was opened from. */
    private fun showPage(photo: CameraPhotos.Photo?) {
        photo?.let { chosen ->
            val index = photos.indexOfFirst { it.key == chosen.key }.takeIf { it >= 0 } ?: return@let
            pageLayout.scrollToPosition(index)
            // Chosen again, a picture not on the phone yet is asked for again.
            if (chosen.uri == null) {
                stale = chosen.key
                pages.notifyItemChanged(index)
            }
        }
        leavePicture.isEnabled = true
        binding.pager.apply {
            visibility = View.VISIBLE
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(ANIMATION_MS).start()
        }
        binding.grid.animate().alpha(0f).scaleX(1.3f).scaleY(1.3f).setDuration(ANIMATION_MS)
            .withEndAction {
                binding.grid.visibility = View.GONE
                updateToNewest()
            }.start()
        binding.pager.post { updateCaption() }
    }

    private fun setSpan(columns: Int) {
        TransitionManager.beginDelayedTransition(binding.grid, ChangeBounds().setDuration(ANIMATION_MS))
        gridLayout.spanCount = columns
        tiles.notifyItemRangeChanged(0, tiles.itemCount)
    }

    // endregion

    private inner class Pages : RecyclerView.Adapter<Page>() {
        override fun getItemCount() = photos.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Page =
            Page(LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false))

        override fun onBindViewHolder(holder: Page, position: Int) = holder.bind(photos[position])
    }

    private inner class Page(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ZoomImageView = view.findViewById(R.id.image)
        private val progress: ProgressBar = view.findViewById(R.id.progress)
        private val note: TextView = view.findViewById(R.id.note)
        private val onCamera: View = view.findViewById(R.id.onCamera)
        private val play: View = view.findViewById(R.id.play)
        private var key: String? = null
        private var full = false
        /** The full picture was asked for; a refresh need not ask again. */
        private var requested = false
        /** The full picture could not be had; shown so until asked again. */
        private var failed = false

        init {
            image.onTap = { toggleCaption() }
            image.onPinchOut = { showGrid() }
            // Held, a picture on the phone opens in the editor; a film does not.
            image.onLongPress = {
                photos.firstOrNull { it.key == key }?.takeUnless { it.isVideo }?.uri?.let { uri ->
                    image.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    editor.launch(PhotoEditorActivity.intent(this@PhotoViewerActivity, uri))
                }
            }
            image.onVerticalDrag = { dy -> dragPicture(image, photos.firstOrNull { it.key == key }, dy) }
            image.onVerticalRelease = { dy, velocity, cancelled -> releasePicture(image, dy, velocity, cancelled) }
        }

        fun bind(photo: CameraPhotos.Photo) {
            if (photo.key == stale) {
                stale = null
                key = null
            }
            if (key == photo.key && (full || (requested || failed) && photo.uri == null)) return
            if (key != photo.key) image.setImageDrawable(null)
            key = photo.key
            full = false
            requested = false
            failed = false
            if (infoImage !== image && droppingImage !== image) resetPicture(image)
            note.visibility = View.GONE
            progress.visibility = View.VISIBLE
            onCamera.visibility = if (photo.uri == null) View.VISIBLE else View.GONE
            play.visibility = View.GONE
            if (photo.isVideo) {
                bindVideo(photo)
                return
            }
            val uri = photo.uri
            if (uri != null) {
                show(photo.key, uri)
                return
            }
            CameraPhotos.thumbnail(this@PhotoViewerActivity, photo, urgent = true) { bytes ->
                if (key == photo.key && image.drawable == null && bytes != null) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let(image::setImageBitmap)
                }
            }
            // Behind the grid the page is laid out too; it is fetched once shown, see showPage.
            if (binding.pager.visibility != View.VISIBLE) return
            if (!CameraPhotos.reachable) {
                progress.visibility = View.GONE
                note.visibility = View.VISIBLE
                note.setText(R.string.photos_switch_camera_on)
                return
            }
            requested = true
            CameraPhotos.fetch(this@PhotoViewerActivity, photo) { fetched ->
                if (key != photo.key) return@fetch
                requested = false
                if (fetched != null) {
                    show(photo.key, fetched)
                } else {
                    failed = true
                    progress.visibility = View.GONE
                    note.visibility = View.VISIBLE
                    note.setText(if (CameraPhotos.reachable) R.string.photos_download_failed else R.string.photos_switch_camera_on)
                }
            }
        }

        /** A film shows its preview under a play button, and is brought down only when asked to play, here in the app. */
        private fun bindVideo(photo: CameraPhotos.Photo) {
            full = photo.uri != null
            val fetching = fetchingVideo == photo.key
            progress.visibility = if (fetching) View.VISIBLE else View.GONE
            play.visibility = if (fetching) View.GONE else View.VISIBLE
            play.setOnClickListener { playVideo(photo) }
            val uri = photo.uri
            if (uri != null) {
                runCatching {
                    decoder.execute {
                        val bitmap = runCatching { videoFrame(uri, MAX_SIDE) }.getOrNull()
                        image.post { if (key == photo.key && bitmap != null) image.setImageBitmap(bitmap) }
                    }
                }
            } else {
                CameraPhotos.thumbnail(this@PhotoViewerActivity, photo, urgent = true) { bytes ->
                    if (key == photo.key && image.drawable == null && bytes != null) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let(image::setImageBitmap)
                    }
                }
            }
        }

        private fun playVideo(photo: CameraPhotos.Photo) {
            val uri = photos.firstOrNull { it.key == photo.key }?.uri ?: photo.uri
            if (uri != null) {
                openVideo(uri)
                return
            }
            if (!CameraPhotos.reachable) {
                note.visibility = View.VISIBLE
                note.setText(R.string.photos_switch_camera_on)
                return
            }
            note.visibility = View.GONE
            play.visibility = View.GONE
            progress.visibility = View.VISIBLE
            fetchingVideo = photo.key
            CameraPhotos.fetch(this@PhotoViewerActivity, photo) { fetched ->
                fetchingVideo = null
                if (key != photo.key) return@fetch
                progress.visibility = View.GONE
                play.visibility = View.VISIBLE
                if (fetched != null) {
                    openVideo(fetched)
                } else {
                    note.visibility = View.VISIBLE
                    note.setText(if (CameraPhotos.reachable) R.string.photos_download_failed else R.string.photos_switch_camera_on)
                }
            }
        }

        private fun show(forKey: String, uri: Uri) {
            runCatching {
                decoder.execute {
                    val bitmap = decode(uri, MAX_SIDE)
                    image.post {
                        if (key != forKey) return@post
                        progress.visibility = View.GONE
                        if (bitmap != null) {
                            full = true
                            onCamera.visibility = View.GONE
                            image.setImageBitmap(lifted(bitmap))
                        } else {
                            note.visibility = View.VISIBLE
                            note.setText(R.string.photos_download_failed)
                        }
                    }
                }
            }
        }
    }

    /** Under what an import brought down, over what was there before; [age] 0 for the latest. */
    private class SyncMark(val sync: CameraPhotos.Sync, val age: Int)

    /**
     * Day headers and the pictures under them, newest day first, with a line
     * under the oldest picture of each of the last imports.
     */
    private inner class Tiles : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Any> = emptyList()

        fun build(photos: List<CameraPhotos.Photo>, syncs: List<CameraPhotos.Sync>) {
            val list = mutableListOf<Any>()
            var day: Long? = null
            var marks = syncs.mapIndexed { age, sync -> SyncMark(sync, age) }.sortedByDescending { it.sync.oldest }
            photos.forEach { photo ->
                // Over the day's header when the mark falls on its first picture, so the day stays whole.
                val start = startOfDay(photo.taken)
                val due = marks.takeWhile { photo.taken < it.sync.oldest }
                marks = marks.drop(due.size)
                if (start != day) {
                    list.addAll(due)
                    day = start
                    list.add(start)
                } else {
                    list.addAll(due)
                }
                list.add(photo)
            }
            rows = list
            notifyDataSetChanged()
        }

        fun isDay(position: Int) = rows.getOrNull(position) is Long

        fun isFullWidth(position: Int) = rows.getOrNull(position) !is CameraPhotos.Photo

        fun photoAt(position: Int) = rows.getOrNull(position) as? CameraPhotos.Photo

        fun positionOf(key: String?): Int? =
            rows.indexOfFirst { (it as? CameraPhotos.Photo)?.key == key }.takeIf { it >= 0 }

        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Long -> DAY
            is SyncMark -> SYNC
            else -> TILE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                DAY -> object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_day, parent, false)) {}
                SYNC -> object : RecyclerView.ViewHolder(SyncLineView(parent.context)) {}
                else -> Tile(inflater.inflate(R.layout.item_tile, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            val row = rows[position]
            if (payloads.contains(SELECTION) && holder is Tile && row is CameraPhotos.Photo) {
                holder.showSelection(row)
            } else {
                onBindViewHolder(holder, position)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Long -> (holder.itemView as TextView).text = dayLabel(row)
                is SyncMark -> (holder.itemView as SyncLineView).show(syncLabel(row.sync.at), row.age)
                is CameraPhotos.Photo -> (holder as Tile).bind(row)
            }
        }
    }

    private inner class Tile(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.tile)
        private val onCamera: View = view.findViewById(R.id.onCamera)
        private val video: View = view.findViewById(R.id.video)
        private val check: View = view.findViewById(R.id.check)
        private val dim: View = view.findViewById(R.id.dim)
        private var key: String? = null

        fun showSelection(photo: CameraPhotos.Photo) {
            val chosen = photo.key in selected
            check.visibility = if (chosen) View.VISIBLE else View.GONE
            dim.visibility = if (chosen) View.VISIBLE else View.GONE
        }

        fun bind(photo: CameraPhotos.Photo) {
            key = photo.key
            onCamera.visibility = if (photo.uri == null) View.VISIBLE else View.GONE
            video.visibility = if (photo.isVideo) View.VISIBLE else View.GONE
            showSelection(photo)
            itemView.setOnClickListener { if (selecting) toggle(photo) else showPage(photo) }
            itemView.setOnLongClickListener {
                if (selecting) toggle(photo) else startSelection(photo)
                @Suppress("DEPRECATION") if (selecting) startDrag(adapterPosition, photo)
                true
            }
            val uri = photo.uri
            // The gallery's small copy would be blown up on a big tile: those get the photo itself, scaled down.
            val large = uri != null && gridLayout.spanCount <= LARGE_TILES
            val cacheKey = if (large) photo.key + LARGE_SUFFIX else photo.key
            val cached = thumbs.get(cacheKey)
            image.setImageBitmap(cached ?: thumbs.get(photo.key))
            if (cached != null) return
            if (uri != null) {
                // Before the grid is laid out its width is 0; a decoder asked for nothing would never stop halving.
                val side = (binding.grid.width / gridLayout.spanCount).coerceAtLeast(THUMB_SIDE)
                runCatching {
                    decoder.execute {
                        val bitmap = runCatching {
                            when {
                                photo.isVideo -> videoFrame(uri, if (large) side else THUMB_SIDE)
                                large -> largeTile(uri, side)
                                else -> thumbnail(uri)
                            }
                        }.getOrNull()
                        image.post { if (bitmap != null) deliver(cacheKey, bitmap, photo.key) }
                    }
                }
            } else {
                CameraPhotos.thumbnail(this@PhotoViewerActivity, photo) { bytes ->
                    bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { deliver(photo.key, it) }
                }
            }
        }

        private fun deliver(cacheKey: String, bitmap: Bitmap, forKey: String = cacheKey) {
            thumbs.put(cacheKey, bitmap)
            if (key == forKey) image.setImageBitmap(bitmap)
        }
    }

    /** A frame of a film on the phone, as the gallery shows it; the decoder cannot read films. */
    private fun videoFrame(uri: Uri, side: Int): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) contentResolver.loadThumbnail(uri, Size(side, side), null) else null

    private fun openVideo(uri: Uri) = startActivity(VideoPlayerActivity.intent(this, uri))

    /**
     * A big tile's picture, cut down from the photo once and kept on disk:
     * decoding every whole photo again makes the grid slow to show.
     */
    private fun largeTile(uri: Uri, side: Int): Bitmap? {
        val file = tileFile(uri)
        if (file.exists()) {
            BitmapFactory.decodeFile(file.path)?.takeIf { minOf(it.width, it.height) >= side }?.let { return it }
        }
        val bitmap = decode(uri, side * LARGE_DECODE) ?: return null
        runCatching { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, TILE_QUALITY, it) } }
        return bitmap
    }

    private fun tileFile(uri: Uri) = java.io.File(java.io.File(cacheDir, TILES_DIR).apply { mkdirs() }, "${uri.toString().hashCode()}.jpg")

    /** The gallery's own small copy, quick to load for a grid of them. */
    private fun thumbnail(uri: Uri): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentResolver.loadThumbnail(uri, Size(THUMB_SIDE, THUMB_SIDE), null)
        } else {
            decode(uri, THUMB_SIDE)
        }

    private fun startOfDay(time: Long): Long = Calendar.getInstance().apply {
        timeInMillis = time
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun syncLabel(at: Long): String {
        val today = startOfDay(at) == startOfDay(System.currentTimeMillis())
        val flags = DateUtils.FORMAT_SHOW_TIME or (if (today) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
        return getString(R.string.photos_synced, DateUtils.formatDateTime(this, at, flags))
    }

    private fun dayLabel(day: Long): String =
        DateUtils.formatDateTime(this, day, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_YEAR)

    /**
     * Large enough to zoom into, small enough to draw: a 40 MP original would
     * take 160 MB, past what a canvas accepts.
     */
    private fun decode(uri: Uri, longest: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > longest) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        bitmap?.let { rotate(uri, it) }
    }.getOrNull()

    /**
     * The camera's JPEGs carry no HDR of their own. An even gain map over the
     * whole picture lets the screen light it brighter, as far as its headroom
     * allows at the moment; a screen without any shows it as it is.
     */
    private fun lifted(bitmap: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < 34) return bitmap
        val gain = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        bitmap.gainmap = android.graphics.Gainmap(gain).apply {
            setRatioMax(LIFT, LIFT, LIFT)
            displayRatioForFullHdr = LIFT
        }
        return bitmap
    }

    /** The camera stores the orientation in EXIF; the pixels are always landscape. */
    private fun rotate(uri: Uri, bitmap: Bitmap): Bitmap {
        val degrees = contentResolver.openInputStream(uri)?.use {
            when (android.media.ExifInterface(it).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION, 1,
            )) {
                6 -> 90f
                3 -> 180f
                8 -> 270f
                else -> 0f
            }
        } ?: 0f
        if (degrees == 0f) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    companion object {
        /** Opened onto the tiles rather than the newest picture. */
        const val EXTRA_GRID = "grid"
        private const val HIDING = "hiding"
        private const val NEWEST_GLIDE_ROWS = 30
        const val EXTRA_SYNC = "sync"

        private const val MAX_SIDE = 4096
        /** How much brighter than plain white a photo may be lit. */
        private const val LIFT = 1.8f
        private const val LINK_CHECK_MS = 3_000L
        private val LINK_ACCENT = android.graphics.Color.rgb(0xFF, 0xC1, 0x07)
        private const val THUMB_SIDE = 384
        private const val THUMB_CACHE_KB = 96 * 1024
        /** Up to this many columns a tile is big enough to show the gallery's copy blurred. */
        private const val LARGE_TILES = 3
        private const val LARGE_SUFFIX = "#large"
        private const val TILES_DIR = "tiles"
        private const val TILE_QUALITY = 85
        /**
         * The longest side asked of the decoder, in tiles: halved by powers of
         * two it comes out between 1.5 and 3, so the short side of a 3:2 photo
         * still fills a square tile.
         */
        private const val LARGE_DECODE = 3
        /** Columns of the grid, from the largest tiles to the smallest. */
        private val TILE_SIZES = listOf(2, 3, 4, 6)
        /** Columns the grid opens with from a picture in landscape. */
        private const val LANDSCAPE_TILES = 4
        private const val TILES = 3
        /** How far the fingers must close or open to change the tile size. */
        private const val PINCH_SMALLER = 0.65f
        private const val PINCH_LARGER = 1.55f
        private const val ANIMATION_MS = 220L
        private const val SELECTION = "selection"
        private const val UP = -1
        private const val DOWN = 1
        /** How far down, as part of the screen, the finger goes before the picture drops into the trash. */
        private const val TRASH_SNAP = 0.3f
        /** How far the picture itself goes at most, as part of the finger's way: the pull back. */
        private const val TRASH_TRAVEL = 0.5f
        private const val TRASH_SHRINK = 0.15f
        private const val TRASH_GONE = 0.05f
        private const val TRASH_LEAVE = 0.9f
        private const val TRASH_OVER_ALPHA = 0.7f
        private const val TRASH_TARGET_SMALL = 0.6f
        private const val TRASH_TARGET_BUMP = 1.2f
        private const val TRASH_DROP_MS = 200L
        private val TRASH_RED = android.graphics.Color.rgb(0xD9, 0x30, 0x25)
        private val LINK_BLUE = android.graphics.Color.rgb(0x8A, 0xB4, 0xF8)
        /** How far up, as part of the screen, brings the details all the way. */
        private const val INFO_DISTANCE = 0.4f
        private const val INFO_OPEN_AT = 0.3f
        private const val INFO_FLING = 1500f
        private const val INFO_ANIMATION_MS = 300L
        private const val INFO_MINI_DP = 120
        private const val DAY = 0
        private const val TILE = 1
        private const val SYNC = 2
    }
}
