package pl.mwgo.ffsync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import pl.mwgo.ffsync.databinding.ActivityTrashBinding
import java.util.concurrent.Executors

/**
 * The pictures thrown away in the viewer that the phone's trash still holds.
 * Tapped ones are picked; picked ones go back among the photos.
 */
class TrashActivity : ScreenActivity() {

    private lateinit var binding: ActivityTrashBinding
    private var photos: List<CameraPhotos.Photo> = emptyList()
    private val selected = linkedSetOf<String>()
    private val tiles = Tiles()
    private val decoder = Executors.newFixedThreadPool(2)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTrashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        useToolbar(binding.toolbar, showUp = true)
        padFromInsets(binding.root)
        binding.grid.layoutManager = GridLayoutManager(this, TILES)
        binding.grid.adapter = tiles
        binding.restore.setOnClickListener { restoreSelected() }
        binding.selectAll.setOnClickListener {
            if (selected.size == photos.size) selected.clear() else selected.addAll(photos.map { it.key })
            tiles.notifyItemRangeChanged(0, photos.size)
            updateBar()
        }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onDestroy() {
        super.onDestroy()
        decoder.shutdownNow()
    }

    /** Read off the main thread: each one is looked up in the phone's trash. */
    private fun load() {
        runCatching {
            decoder.execute {
                val found = CameraPhotos.trashed(this)
                main.post {
                    if (isDestroyed) return@post
                    photos = found
                    selected.retainAll(found.map { it.key }.toSet())
                    tiles.notifyDataSetChanged()
                    updateBar()
                }
            }
        }
    }

    private fun updateBar() {
        binding.emptyText.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
        binding.bar.visibility = if (photos.isEmpty()) View.GONE else View.VISIBLE
        binding.restore.isEnabled = selected.isNotEmpty()
        binding.restore.text = if (selected.isEmpty()) getString(R.string.trash_restore) else getString(R.string.trash_restore_count, selected.size)
    }

    private fun restoreSelected() {
        val chosen = photos.filter { it.key in selected }
        if (chosen.isEmpty()) return
        binding.restore.isEnabled = false
        runCatching {
            decoder.execute {
                chosen.forEach { CameraPhotos.restore(this, it) }
                main.post {
                    if (isDestroyed) return@post
                    Toast.makeText(this, getString(R.string.trash_restored, chosen.size), Toast.LENGTH_SHORT).show()
                    selected.clear()
                    load()
                }
            }
        }
    }

    private inner class Tiles : RecyclerView.Adapter<Tile>() {
        override fun getItemCount() = photos.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Tile(LayoutInflater.from(parent.context).inflate(R.layout.item_tile, parent, false))

        override fun onBindViewHolder(holder: Tile, position: Int) = holder.bind(photos[position])
    }

    private inner class Tile(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.tile)
        private val video: View = view.findViewById(R.id.video)
        private val check: View = view.findViewById(R.id.check)
        private val dim: View = view.findViewById(R.id.dim)
        private var key: String? = null

        fun bind(photo: CameraPhotos.Photo) {
            val chosen = photo.key in selected
            check.visibility = if (chosen) View.VISIBLE else View.GONE
            dim.visibility = if (chosen) View.VISIBLE else View.GONE
            video.visibility = if (photo.isVideo) View.VISIBLE else View.GONE
            itemView.setOnClickListener {
                if (!selected.remove(photo.key)) selected.add(photo.key)
                tiles.notifyItemChanged(bindingAdapterPosition)
                updateBar()
            }
            if (key == photo.key && image.drawable != null) return
            key = photo.key
            image.setImageDrawable(null)
            val uri = photo.uri ?: return
            runCatching {
                decoder.execute {
                    val bitmap = runCatching { thumbnail(uri) }.getOrNull()
                    image.post { if (key == photo.key && bitmap != null) image.setImageBitmap(bitmap) }
                }
            }
        }
    }

    private fun thumbnail(uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { return contentResolver.loadThumbnail(uri, Size(THUMB_SIDE, THUMB_SIDE), null) }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > THUMB_SIDE * 2) sample *= 2
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }

    private companion object {
        const val TILES = 3
        const val THUMB_SIDE = 384
    }
}
