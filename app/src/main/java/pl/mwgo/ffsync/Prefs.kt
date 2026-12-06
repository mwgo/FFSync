package pl.mwgo.ffsync

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Settings storage. The camera's Wi-Fi passphrase is kept here, so preferences
 * are encrypted; if the keystore is unavailable the app falls back to private
 * preferences instead of refusing to start.
 */
class Prefs(context: Context) {

    private val prefs: SharedPreferences = createStore(context)

    /** Whether the notification follows the Fujifilm camera's Bluetooth link. */
    var cameraEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_ENABLED, value).apply()

    /** The paired camera watched, by its Bluetooth address; empty until one is chosen. */
    var cameraAddress: String
        get() = prefs.getString(KEY_CAMERA_ADDRESS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CAMERA_ADDRESS, value).apply()

    var cameraName: String
        get() = prefs.getString(KEY_CAMERA_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CAMERA_NAME, value).apply()

    /** Whether the camera is sent the phone's location and the time while it is on. */
    var cameraGeoEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_GEO, true)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_GEO, value).apply()

    /** Seconds between two rounds of location and time. */
    var cameraGeoInterval: Int
        get() = prefs.getInt(KEY_CAMERA_GEO_INTERVAL, FujifilmGeo.DEFAULT_INTERVAL)
        set(value) = prefs.edit().putInt(KEY_CAMERA_GEO_INTERVAL, value).apply()

    /** The camera's Wi-Fi as "ssid\npassphrase\nbssid", to rejoin it when Bluetooth is gone. */
    var cameraWifi: String
        get() = prefs.getString(KEY_CAMERA_WIFI, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CAMERA_WIFI, value).apply()

    /** When the camera was last seen or heard over Bluetooth, in wall clock milliseconds. */
    var cameraLastSeen: Long
        get() = prefs.getLong(KEY_CAMERA_LAST_SEEN, 0L)
        set(value) = prefs.edit().putLong(KEY_CAMERA_LAST_SEEN, value).apply()

    /** Whether the background scan last saw the camera advertising, that is switched on. */
    var cameraNearby: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_NEARBY, false)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_NEARBY, value).apply()

    /**
     * Where the gallery's tiles were left: the first picture in sight, its
     * distance from the top, and whether its day's heading was in sight above it.
     */
    var galleryTop: Triple<String, Int, Boolean>?
        get() = prefs.getString(KEY_GALLERY_TOP, null)?.let { Triple(it, prefs.getInt(KEY_GALLERY_TOP_OFFSET, 0), prefs.getBoolean(KEY_GALLERY_TOP_DAY, false)) }
        set(value) = prefs.edit().apply {
            if (value == null) remove(KEY_GALLERY_TOP) else {
                putString(KEY_GALLERY_TOP, value.first)
                putInt(KEY_GALLERY_TOP_OFFSET, value.second)
                putBoolean(KEY_GALLERY_TOP_DAY, value.third)
            }
        }.apply()

    /** Whether reading the phone's other pictures was asked for once already. */
    var mediaReadAsked: Boolean
        get() = prefs.getBoolean(KEY_MEDIA_READ_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_MEDIA_READ_ASKED, value).apply()

    private fun createStore(context: Context): SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "ffsync-secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (error: Exception) {
        Log.w(TAG, "Encrypted preferences unavailable, using private preferences", error)
        context.getSharedPreferences("ffsync", Context.MODE_PRIVATE)
    }

    companion object {
        const val TAG = "FFSync"
        private const val KEY_CAMERA_ENABLED = "cameraEnabled"
        private const val KEY_MEDIA_READ_ASKED = "mediaReadAsked"
        private const val KEY_CAMERA_ADDRESS = "cameraAddress"
        private const val KEY_CAMERA_NAME = "cameraName"
        private const val KEY_CAMERA_NEARBY = "cameraNearby"
        private const val KEY_CAMERA_WIFI = "cameraWifi"
        private const val KEY_CAMERA_LAST_SEEN = "cameraLastSeen"
        private const val KEY_CAMERA_GEO = "cameraGeo"
        private const val KEY_CAMERA_GEO_INTERVAL = "cameraGeoInterval"
        private const val KEY_GALLERY_TOP = "galleryTop"
        private const val KEY_GALLERY_TOP_OFFSET = "galleryTopOffset"
        private const val KEY_GALLERY_TOP_DAY = "galleryTopDay"
    }
}
