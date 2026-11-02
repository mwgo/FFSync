package pl.mwgo.ffsync

import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Told by the system when the companion camera comes into range or goes, see
 * FujifilmCamera.observe. Unlike the app's own background scan this keeps
 * working while the app's process is frozen: the system scans and binds here,
 * which also lets the link start from the background.
 */
@RequiresApi(Build.VERSION_CODES.S)
class CameraPresenceService : CompanionDeviceService() {

    @Deprecated("Before Android 16")
    override fun onDeviceAppeared(address: String) = changed(address, nearby = true)

    @Deprecated("Before Android 16")
    override fun onDeviceDisappeared(address: String) = changed(address, nearby = false)

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val nearby = when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED -> true
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED, DevicePresenceEvent.EVENT_BT_DISCONNECTED -> false
            else -> return
        }
        val address = FujifilmCamera.companionAddress(this, event.associationId) ?: return
        changed(address, nearby)
    }

    private fun changed(address: String, nearby: Boolean) {
        val prefs = Prefs(this)
        if (!address.equals(prefs.cameraAddress, ignoreCase = true)) return
        Log.i(Prefs.TAG, "Camera ${prefs.cameraName} ${if (nearby) "in range" else "out of range"}, told by the system")
        prefs.cameraNearby = nearby
        prefs.cameraLastSeen = System.currentTimeMillis()
        FujifilmCamera.refresh(this)
    }
}
