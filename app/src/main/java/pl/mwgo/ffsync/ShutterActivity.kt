package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import pl.mwgo.ffsync.databinding.ActivityShutterBinding

/**
 * A remote shutter button for the Fujifilm camera, the app's first screen and
 * the one its notification opens. Held down, it holds the camera's shutter
 * button down too. The camera settings are behind the gear in the bar.
 */
class ShutterActivity : ScreenActivity() {

    private lateinit var binding: ActivityShutterBinding
    private var pressed = false
    /** Leaving the camera's Wi-Fi asked for while an import still runs: done once it stops. */
    private var disconnecting = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShutterBinding.inflate(layoutInflater)
        setContentView(binding.root)
        useToolbar(binding.toolbar, showUp = false)
        // Clear of the navigation bar, which in landscape would cut into the shutter.
        padFromInsets(binding.root)
        val prefs = Prefs(this)

        // The same switch as on the camera settings screen: off, nothing runs at all.
        binding.linkCheck.isChecked = prefs.cameraEnabled
        binding.linkCheck.setOnCheckedChangeListener { _, checked ->
            prefs.cameraEnabled = checked
            FujifilmCamera.watch(this)
            update()
        }

        binding.shutterButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press(view, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press(view, false)
            }
            false
        }
        // Talkback and switch access use a click: one photo.
        binding.shutterButton.setOnClickListener {
            if (!pressed && it.isAccessibilityFocused) {
                CameraLinkService.instance?.run { shutter(true); shutter(false) }
            }
        }
        // While on the camera's Wi-Fi the button leaves it, stopping an import first.
        binding.downloadButton.setOnClickListener {
            if (CameraPhotos.active) disconnect() else importNew()
        }
        binding.browseButton.setOnClickListener {
            startActivity(
                Intent(this, PhotoViewerActivity::class.java).putExtra(PhotoViewerActivity.EXTRA_GRID, true)
            )
        }
        // Held, it also brings down at once what is still only on the camera.
        binding.browseButton.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            startActivity(
                Intent(this, PhotoViewerActivity::class.java)
                    .putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                    .putExtra(PhotoViewerActivity.EXTRA_SYNC, true)
            )
            true
        }
        binding.xappButton.setOnClickListener { FujifilmCamera.openXApp(this) }
        binding.cameraWifiButton.setOnClickListener { CameraPhotos.connect(this) { update() } }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            CameraPhotos.connect(this) { update() }
        }
        // Nothing to talk to yet: the first start goes straight to choosing the camera.
        if (savedInstanceState == null && prefs.cameraAddress.isEmpty()) openSettings()
        binding.xappButton.visibility =
            if (packageManager.getLaunchIntentForPackage("com.fujifilm.xapp") != null) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        CameraLinkService.onChange = { update() }
        CameraPhotos.onChange = { update() }
        val prefs = Prefs(this)
        supportActionBar?.title = prefs.cameraName.ifEmpty { getString(R.string.camera_default_name) }
        binding.linkCheck.isChecked = prefs.cameraEnabled
        if (!CameraLinkService.running) FujifilmCamera.refresh(this)
        ContextCompat.registerReceiver(
            this,
            wifiScanReceiver,
            IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_EXPORTED,
        )
        // A fresh scan, so the Wi-Fi button does not depend on one made minutes ago.
        @Suppress("DEPRECATION")
        if (FujifilmCamera.mayBeOnWifi(this)) runCatching { getSystemService(WifiManager::class.java)?.startScan() }
        update()
    }

    override fun onPause() {
        super.onPause()
        runCatching { unregisterReceiver(wifiScanReceiver) }
        if (pressed) press(binding.shutterButton, false)
        CameraLinkService.onChange = null
        CameraPhotos.onChange = null
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.shutter, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_settings -> {
            openSettings()
            true
        }
        R.id.action_trash -> {
            startActivity(Intent(this, TrashActivity::class.java))
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun openSettings() = startActivity(Intent(this, CameraActivity::class.java))

    private val wifiScanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = update()
    }

    private fun importNew() {
        CameraPhotos.importNew(this) { count, stopped ->
            val folder = Prefs(this).cameraName.ifEmpty { getString(R.string.camera_default_name) }
            val message = when {
                stopped -> getString(R.string.photos_stopped, count)
                count == 0 -> getString(R.string.photos_nothing_new)
                else -> getString(R.string.photos_downloaded, count, folder)
            }
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
            update()
        }
        update()
    }

    /** An import stops at the end of its chunk before the Wi-Fi is left: a cut mid-transfer upsets the camera. */
    private fun disconnect() {
        if (CameraPhotos.downloading) {
            disconnecting = true
            CameraPhotos.stopImport()
        } else {
            CameraPhotos.close()
        }
        update()
    }

    private fun press(view: View, down: Boolean) {
        if (down && CameraPhotos.active) return
        val link = CameraLinkService.instance?.takeIf { it.ready } ?: return
        if (down == pressed) return
        pressed = down
        view.performHapticFeedback(if (down) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
        link.shutter(down)
    }

    private fun update() {
        if (disconnecting && !CameraPhotos.downloading) {
            disconnecting = false
            CameraPhotos.close()
        }
        val ready = CameraLinkService.instance?.ready == true
        // On its Wi-Fi the camera takes no shutter.
        val joined = CameraPhotos.active
        binding.shutterButton.isEnabled = ready && !joined
        val importing = CameraPhotos.importing
        val photos = CameraPhotos.state
        val busy = photos is CameraPhotos.State.Busy && importing == null
        val downloading = CameraPhotos.downloading
        binding.downloadButton.isEnabled = ready || joined
        // From the tap on, the green button is a red one that leaves the camera's Wi-Fi, inside a ring of progress.
        val color = when {
            joined || downloading -> R.color.camera_stop
            !binding.downloadButton.isEnabled -> R.color.camera_off
            else -> R.color.camera_download
        }
        binding.downloadButton.backgroundTintList = androidx.core.content.ContextCompat.getColorStateList(this, color)
        binding.downloadButton.setIconResource(
            when {
                downloading -> R.drawable.ic_stop
                joined -> R.drawable.ic_wifi_off
                else -> R.drawable.ic_download
            }
        )
        binding.downloadButton.contentDescription = getString(
            when {
                downloading -> R.string.photos_download_stop
                joined -> R.string.photos_camera_disconnect
                else -> R.string.photos_download_new
            }
        )
        binding.downloadProgress.visibility = if (importing != null || busy) View.VISIBLE else View.INVISIBLE
        if (importing != null) {
            binding.downloadProgress.isIndeterminate = false
            binding.downloadProgress.setProgressCompat(importing.first * 100 / importing.second.coerceAtLeast(1), true)
        } else if (busy && !binding.downloadProgress.isIndeterminate) {
            binding.downloadProgress.visibility = View.INVISIBLE
            binding.downloadProgress.isIndeterminate = true
            binding.downloadProgress.visibility = View.VISIBLE
        }
        // A tint of its own hides the disabled look, so it is faded here.
        binding.shutterButton.alpha = if (binding.shutterButton.isEnabled) 1f else 0.38f
        binding.downloadText.text = when {
            importing != null -> getString(R.string.photos_progress, importing.first + 1, importing.second)
            busy -> getString((photos as CameraPhotos.State.Busy).step)
            joined -> getString(R.string.photos_disconnect_short)
            else -> getString(R.string.photos_download_short)
        }
        // Offered while the camera's Wi-Fi is in range and Bluetooth does not reach it.
        val offerWifi = !ready && photos !is CameraPhotos.State.Ready && !busy &&
            FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
        binding.cameraWifiButton.visibility = if (offerWifi) View.VISIBLE else View.GONE
        // The last failure stays readable above the button until the next try.
        binding.stateText.text = when {
            Prefs(this).cameraAddress.isEmpty() -> getString(R.string.camera_state_unchosen)
            !Prefs(this).cameraEnabled -> getString(R.string.shutter_link_off)
            photos is CameraPhotos.State.Failed -> photos.reason
            ready -> getString(R.string.shutter_ready)
            FujifilmCamera.isOn(this) -> getString(R.string.camera_sync_connecting)
            else -> getString(R.string.camera_state_disconnected)
        }
    }

    companion object {
        /** Opened to join the camera's Wi-Fi straight away. */
        const val EXTRA_CONNECT = "connect"
    }
}
