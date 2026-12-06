package pl.mwgo.ffsync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** The grants the camera link takes, checked in one place. */
object Permissions {

    /**
     * Seeing paired devices and their connections; a runtime permission from
     * Android 12 on, implied by BLUETOOTH before it.
     */
    fun hasBluetoothConnect(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            granted(context, Manifest.permission.BLUETOOTH_CONNECT)

    /**
     * Noticing the camera switched on, by its advertising, without any app
     * connected to it. Only from Android 12: before it a scan needs the location.
     */
    fun hasBluetoothScan(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            granted(context, Manifest.permission.BLUETOOTH_SCAN)

    /**
     * The location sent to the camera. It is read while no screen of this app
     * is open, which takes the "all the time" grant from Android 10 on.
     */
    fun hasCameraLocation(context: Context): Boolean =
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    fun hasForegroundLocation(context: Context): Boolean =
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

    /** Runtime permission from Android 13 on; before that notifications just work. */
    fun hasNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            granted(context, Manifest.permission.POST_NOTIFICATIONS)

    /** What reading the phone's other pictures takes: the camera's copies another app saved. */
    val mediaRead: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun hasMediaRead(context: Context): Boolean = mediaRead.all { granted(context, it) }

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
