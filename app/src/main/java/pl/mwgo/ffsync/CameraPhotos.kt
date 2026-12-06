package pl.mwgo.ffsync

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * The pictures on the Fujifilm camera: lists them over the camera's own Wi-Fi,
 * imports those never imported before into Pictures/<camera>, and fetches one
 * on request for the viewer.
 *
 * Joining the camera's Wi-Fi takes its link over Bluetooth to start the access
 * point first. The session stays open while the viewer is open or a transfer
 * runs, and ends soon after, which is what returns the camera to normal.
 */
object CameraPhotos {

    /** A picture on the camera, in this phone's gallery, or both. */
    data class Photo(val key: String, val handle: Int?, val filename: String, val taken: Long, val uri: Uri?) {
        val isVideo: Boolean get() = FujiPtp.isVideoName(filename)
    }

    sealed class State {
        object Idle : State()
        /** [detail], when there is one, says more than [step], as how far the list has got. */
        data class Busy(val step: Int, val detail: String? = null) : State()
        object Ready : State()
        data class Failed(val reason: String) : State()
    }

    @Volatile var state: State = State.Idle
        private set

    /** Called on the main thread whenever [state] changes or an import progresses. */
    var onChange: (() -> Unit)? = null

    var importing: Pair<Int, Int>? = null
        private set

    /** Whether the camera's Wi-Fi is in use, which keeps the camera counted as on. */
    val active: Boolean
        get() = importing != null || state is State.Busy || state is State.Ready

    private val main = Handler(Looper.getMainLooper())
    /**
     * One PTP transaction at a time, on this thread. The picture on screen goes
     * first, then the previews of the grid around it, then the import of
     * everything still only on the camera: a preview is a small read, an
     * import minutes of them, and tiles left waiting behind it stay empty.
     */
    private val worker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.PriorityBlockingQueue(),
    ) { Thread(it, "camera-photos") }
    private val order = java.util.concurrent.atomic.AtomicLong()

    private class Job(val priority: Int, val number: Long, val block: () -> Unit) : Runnable, Comparable<Job> {
        override fun run() = block()
        override fun compareTo(other: Job): Int =
            compareValuesBy(this, other, { it.priority }, { if (it.priority == PREVIEW) -it.number else it.number })
    }

    /** Previews newest first: the ones just scrolled to matter most. */
    private fun onWorker(priority: Int = URGENT, block: () -> Unit) {
        worker.execute(Job(priority, order.incrementAndGet()) {
            try {
                block()
            } catch (error: java.net.SocketTimeoutException) {
                // A reply that never came leaves the stream out of step: start over next time.
                Log.w(Prefs.TAG, "The camera stopped answering", error)
                main.post { fail(appContext?.getString(R.string.photos_camera_silent) ?: "") }
            }
        })
    }
    private var ptp: FujiPtp? = null
    private var network: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var appContext: Context? = null
    @Volatile private var cameraPhotos: List<FujiPtp.ObjectInfo> = emptyList()
    /** Told by the camera in this session that it deletes nothing: not asked again until the next. */
    @Volatile private var deleteRefused = false
    /** What to do once the session is ready, and what instead if it never is. */
    private var waiting = mutableListOf<Pair<() -> Unit, () -> Unit>>()
    private val rest = Runnable { close() }
    /** Counts the sessions ended, so an answer meant for an earlier one is dropped. */
    @Volatile
    private var generation = 0

    // region Session

    /**
     * Opens the session if needed, then runs [then] on the main thread, or
     * [otherwise] when the session fails or is ended before it is ready.
     */
    fun connect(context: Context, otherwise: () -> Unit = {}, then: () -> Unit = {}) {
        val app = context.applicationContext
        appContext = app
        main.removeCallbacks(rest)
        when (state) {
            is State.Ready -> {
                then()
                return
            }
            is State.Busy -> {
                waiting.add(then to otherwise)
                return
            }
            else -> Unit
        }
        waiting.add(then to otherwise)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            fail(app.getString(R.string.photos_needs_android_10))
            return
        }
        val link = CameraLinkService.instance?.takeIf { it.ready }
        val saved = Prefs(app).cameraWifi.split('\n').takeIf { it.size == 3 }
            ?.let { (ssid, passphrase, bssid) -> CameraLinkService.Wifi(ssid, passphrase, bssid) }
        if (link == null && saved == null) {
            fail(app.getString(R.string.photos_camera_off))
            return
        }
        if (link == null) {
            // Without Bluetooth the camera may still be waiting on its Wi-Fi, as after a session cut short.
            Log.i(Prefs.TAG, "No Bluetooth link, trying the camera's Wi-Fi as it was last")
            join(app, saved!!, SAVED_JOIN_TIMEOUT_MS)
            return
        }
        update(State.Busy(R.string.photos_step_wifi))
        val attempt = generation
        link.startWifi { wifi ->
            // Ended by hand while the camera was still starting its Wi-Fi.
            if (attempt != generation) return@startWifi
            if (wifi == null) {
                fail(app.getString(R.string.photos_wifi_failed))
            } else {
                Prefs(app).cameraWifi = "${wifi.ssid}\n${wifi.passphrase}\n${wifi.bssid}"
                join(app, wifi)
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun join(context: Context, wifi: CameraLinkService.Wifi, timeoutMs: Int = JOIN_TIMEOUT_MS) {
        update(State.Busy(R.string.photos_step_join))
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(wifi.ssid)
            .setWpa2Passphrase(wifi.passphrase)
            .apply { runCatching { setBssid(MacAddress.fromString(wifi.bssid)) } }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(available: Network) {
                Log.i(Prefs.TAG, "Joined the camera's Wi-Fi")
                network = available
                onWorker { open(context, available) }
            }

            override fun onUnavailable() {
                main.post { fail(context.getString(R.string.photos_join_failed)) }
            }

            override fun onLost(lost: Network) {
                if (lost == network) main.post { close() }
            }
        }
        networkCallback = callback
        runCatching { manager.requestNetwork(request, callback, timeoutMs) }.onFailure {
            Log.w(Prefs.TAG, "Could not ask for the camera's Wi-Fi", it)
            networkCallback = null
            fail(context.getString(R.string.photos_join_failed))
        }
    }

    /** On the worker: the PTP session, set up as XApp does for viewing pictures, then the list. */
    private fun open(context: Context, available: Network) {
        val attempt = generation
        val session = try {
            connectWithRetries(context, available)
        } catch (error: Exception) {
            Log.w(Prefs.TAG, "Camera session failed", error)
            main.post { fail(context.getString(R.string.photos_session_failed, error.message ?: "")) }
            return
        }
        ptp = session
        deleteRefused = false
        session.trace = { Log.d(Prefs.TAG, "PTP $it") }
        try {
            Log.i(Prefs.TAG, "Camera events ${session.events()}")
            // The camera may ask on its screen whether to accept this phone, and
            // keeps the next answer until someone does.
            main.post { update(State.Busy(R.string.photos_step_accept)) }
            session.timeoutMs = ACCEPT_TIMEOUT_MS
            session.setProperty16(FujiPtp.DPC_CLIENT_STATE, FujiPtp.CLIENT_IMAGE_VIEW_XAPP)
            Log.i(Prefs.TAG, "Camera events ${session.events()}")
            val version = session.getProperty(FujiPtp.DPC_PHOTO_VIEW_VERSION)
            Log.i(Prefs.TAG, "Camera photo view version ${version.joinToString(" ") { "%02x".format(it) }}")
            session.setProperty(FujiPtp.DPC_PHOTO_VIEW_VERSION, version)
            main.post { update(State.Busy(R.string.photos_step_list)) }
            session.setProperty16(FujiPtp.DPC_COMPRESS, 0)
            session.setProperty16(FujiPtp.DPC_CORRECT_SIZE, 0)
            Log.i(Prefs.TAG, "Camera events ${session.events()}")
            session.timeoutMs = REPLY_TIMEOUT_MS
            list(context, session, attempt)
            deleteTrashed(context, session)
            adoptCopies(context)
            remember(context)
        } catch (error: Exception) {
            // Ended meanwhile, by hand or for taking too long: that has been told already.
            if (attempt != generation) return
            Log.w(Prefs.TAG, "Listing the camera's pictures failed", error)
            main.post { fail(context.getString(R.string.photos_session_failed, error.message ?: "")) }
            return
        }
        main.post { if (attempt == generation) ready(context) }
    }

    private fun connectWithRetries(context: Context, available: Network): FujiPtp {
        val name = FujifilmCamera.phoneName(context)
        val deadline = System.currentTimeMillis() + CONNECT_WINDOW_MS
        var last: Exception? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                return FujiPtp.open(available.socketFactory, name)
            } catch (error: Exception) {
                last = error
                Thread.sleep(if (error is FujiPtp.PtpException) 500 else 1_000)
            }
        }
        throw last ?: IllegalStateException("no connection")
    }

    private fun list(context: Context, session: FujiPtp, attempt: Int) {
        // XApp's way into the gallery, as Fudge replays it; the camera builds the
        // list the count and handles come from only after these.
        session.transact(FujiPtp.OC_FUJI_EXTENSION_INFO, FujiPtp.LATEST)
        session.transact(FujiPtp.OC_FUJI_EXTENSION_THUMB, FujiPtp.LATEST)
        session.transact(FujiPtp.OC_FUJI_IMPORT_FOLDERS)
        session.transact(FujiPtp.OC_GET_DEVICE_PROP_VALUE, FujiPtp.DPC_UNKNOWN_D22B)
        session.transact(FujiPtp.OC_FUJI_IMPORT_DATES, 0, 30_000)
        val count = session.getPropertyInt(FujiPtp.DPC_OBJECT_COUNT)
        val raw = session.getProperty(FujiPtp.DPC_OBJECT_HANDLES)
        var handles = FujiPtp.parseHandles(raw)
        Log.i(Prefs.TAG, "Camera has $count pictures, handle list ${raw.size} bytes, ${handles.size} handles")
        if (handles.isEmpty() && count > 0) handles = (1..count).toList()
        val info = { handle: Int ->
            if (attempt != generation) throw java.util.concurrent.CancellationException("session ended")
            try {
                session.objectInfo(handle)
            } catch (error: FujiPtp.PtpException) {
                Log.w(Prefs.TAG, "No info for picture $handle: ${error.message}")
                null
            } catch (error: java.io.IOException) {
                // The connection is gone: no other picture would answer either.
                throw error
            } catch (error: Exception) {
                Log.w(Prefs.TAG, "No info for picture $handle: ${error.message}")
                null
            }
        }
        val address = Prefs(context).cameraAddress
        val cached = CameraListing.load(context, address)
        val checked = CameraListing.probes(handles, cached).associateWith(info)
        val known = if (CameraListing.trusted(checked, cached)) cached else emptyMap()
        val unread = handles.filter { it !in known && it !in checked }
        Log.i(Prefs.TAG, "Camera pictures known from the last look: ${handles.size - unread.size}, to ask about: ${unread.size}")
        // A full card takes minutes to read: each step forward is told, which also keeps the session from counting as stalled.
        val read = unread.mapIndexedNotNull { index, handle ->
            if (index % LIST_PROGRESS_EVERY == 0) {
                val detail = context.getString(R.string.photos_step_list_count, index, unread.size)
                main.post { if (attempt == generation) update(State.Busy(R.string.photos_step_list, detail)) }
            }
            info(handle)?.let { handle to it }
        }.toMap()
        val answered = known + checked.mapNotNull { (handle, it) -> it?.let { handle to it } } + read
        val all = handles.mapNotNull { answered[it] }
        CameraListing.save(context, address, all)
        cameraPhotos = all.filter { it.isJpeg || it.isVideo }
        Log.i(
            Prefs.TAG,
            "Camera JPEGs and films: ${cameraPhotos.size}, of them films ${cameraPhotos.count { it.isVideo }}, " +
                "newest ${cameraPhotos.maxByOrNull { it.captureDate }}",
        )
    }

    /**
     * The camera's list as it was, so the next look shows what is still only
     * on the camera at once, before any session: name and date, with the
     * previews already cached.
     */
    private fun remember(context: Context) {
        val address = Prefs(context).cameraAddress
        val json = JSONObject()
        cameraPhotos.forEach { info ->
            json.put(key(address, info), JSONObject().put("name", info.filename).put("taken", taken(info.captureDate)))
        }
        runCatching { File(context.filesDir, LISTING_FILE).writeText(json.toString()) }
    }

    private fun remembered(context: Context): List<Photo> {
        val json = runCatching { JSONObject(File(context.filesDir, LISTING_FILE).readText()) }.getOrNull() ?: return emptyList()
        return json.keys().asSequence().map { key ->
            val entry = json.getJSONObject(key)
            Photo(key, null, entry.optString("name"), takenOf(key, entry), null)
        }.toList()
    }

    /**
     * The phone's gallery has the last word on what was brought down before,
     * by this app or another, as after the app's data was cleared or with XApp.
     * A picture found there, by name and time, edited copies included, is not
     * brought down again; one missing there yet older than the newest found
     * was deleted from the phone on purpose, and is not brought back either.
     * Only what is newer is new.
     */
    private fun adoptCopies(context: Context) {
        val history = History(context)
        val address = Prefs(context).cameraAddress
        val unknown = cameraPhotos.filter { !history.knows(key(address, it)) }
        if (unknown.isEmpty()) return
        val onPhone = HashMap<String, MutableList<Copy>>()
        listOf(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ).forEach { collection ->
            runCatching {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_TAKEN),
                    null, null, null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: continue
                        val uri = android.content.ContentUris.withAppendedId(collection, cursor.getLong(0))
                        onPhone.getOrPut(stem(name)) { mutableListOf() } += Copy(uri, name, cursor.getLong(2))
                    }
                }
            }.onFailure { Log.w(Prefs.TAG, "Could not look for the camera's pictures on the phone", it) }
        }
        val found = unknown.mapNotNull { info ->
            val taken = taken(info.captureDate)
            val copy = onPhone[stem(info.filename)]
                ?.filter { it.taken > 0 && kotlin.math.abs(it.taken - taken) <= SAME_PICTURE_MS }
                // The original ahead of an edited copy, then the nearest in time.
                ?.minWithOrNull(compareBy<Copy> { !it.name.equals(info.filename, ignoreCase = true) }.thenBy { kotlin.math.abs(it.taken - taken) })
                ?: return@mapNotNull null
            History.Entry(key(address, info), copy.uri, info.filename, taken)
        }
        history.addAll(found)
        val newestOnPhone = found.maxOfOrNull { it.taken } ?: 0L
        val foundKeys = found.map { it.key }.toSet()
        val deletedHere = unknown
            .filter { key(address, it) !in foundKeys && taken(it.captureDate) <= newestOnPhone }
            .map { History.Entry(key(address, it), null, it.filename, taken(it.captureDate)) }
        history.skipAll(deletedHere)
        Log.i(
            Prefs.TAG,
            "Of ${unknown.size} pictures unknown: ${found.size} on the phone already, " +
                "${deletedHere.size} deleted from it, ${unknown.size - found.size - deletedHere.size} new",
        )
    }

    private class Copy(val uri: Uri, val name: String, val taken: Long)

    /** "DSCF2255" of "DSCF2255.JPG", "DSCF2255(1).jpg" or "DSCF2255_edited.jpg". */
    internal fun stem(name: String): String = name.uppercase(Locale.US).takeWhile { it.isLetterOrDigit() }

    /** Whether a picture on the camera can be fetched now, without waiting on a camera that is off. */
    val reachable: Boolean
        get() = state is State.Ready || state is State.Busy || CameraLinkService.instance?.ready == true

    /** What was thrown away while the camera was off goes off its card now. */
    private fun deleteTrashed(context: Context, session: FujiPtp) {
        val history = History(context)
        val trashed = history.trashed()
        if (trashed.isEmpty()) return
        val address = Prefs(context).cameraAddress
        val gone = cameraPhotos.filter { key(address, it) in trashed }
        for ((index, info) in gone.withIndex()) {
            if (index % LIST_PROGRESS_EVERY == 0) {
                val detail = context.getString(R.string.photos_step_delete_count, index, gone.size)
                main.post { if (state is State.Busy) update(State.Busy(R.string.photos_step_list, detail)) }
            }
            val code = runCatching { session.transact(FujiPtp.OC_DELETE_OBJECT, info.handle).code }.getOrNull()
            Log.i(Prefs.TAG, "Deleted ${info.filename} on the camera, thrown away before: ${code?.let { "0x%04X".format(it) }}")
            if (code == FujiPtp.RC_OK) history.offCard(key(address, info))
            if (code == FujiPtp.RC_OPERATION_NOT_SUPPORTED) {
                deleteRefused = true
                Log.i(Prefs.TAG, "The camera deletes nothing in this mode; ${gone.size - index - 1} more left on its card")
                break
            }
        }
        cameraPhotos = cameraPhotos - gone.toSet()
    }

    private fun ready(context: Context) {
        update(State.Ready)
        val run = waiting
        waiting = mutableListOf()
        run.forEach { it.first() }
        scheduleRest()
    }

    private fun fail(reason: String) {
        Log.w(Prefs.TAG, "Camera pictures: $reason")
        val dropped = waiting
        waiting = mutableListOf()
        release()
        update(State.Failed(reason))
        if (downloading) finishImport(0)
        dropped.forEach { it.second() }
    }

    /** A failure is old news once the camera is back over Bluetooth. */
    fun forgetFailure() {
        if (state is State.Failed) update(State.Idle)
    }

    fun close() {
        if (state is State.Idle) return
        val dropped = waiting
        waiting = mutableListOf()
        release()
        update(State.Idle)
        dropped.forEach { it.second() }
    }

    private val stalled = Runnable { fail(appContext?.getString(R.string.photos_wifi_failed) ?: "") }

    private fun release() {
        generation++
        main.removeCallbacks(rest)
        val session = ptp
        ptp = null
        onWorker { session?.close() }
        networkCallback?.let { callback ->
            runCatching { appContext?.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        network = null
        cameraPhotos = emptyList()
    }

    /** Set while the viewer is open: the camera stays on its Wi-Fi a while longer for the next picture. */
    var held = false
        set(value) {
            field = value
            if (state is State.Ready) scheduleRest()
        }

    /**
     * The camera stays black on its Wi-Fi until the session ends, and the phone
     * leaves its own Wi-Fi, and with it the internet, to join the camera's. So the
     * session ends soon after the last use, even with the viewer still open.
     */
    private fun scheduleRest() {
        main.removeCallbacks(rest)
        if (importing == null) main.postDelayed(rest, if (held) HELD_REST_MS else REST_MS)
    }

    private fun update(new: State) {
        state = new
        // No step of getting connected takes this long; a silent camera is not waited for forever.
        main.removeCallbacks(stalled)
        if (new is State.Busy) main.postDelayed(stalled, CONNECT_LIMIT_MS)
        changed()
        // Over, the camera counts as on only for what Bluetooth says about it.
        if (!active) appContext?.let { FujifilmCamera.refresh(it) }
    }

    private fun changed() {
        onChange?.invoke()
        CameraLinkService.instance?.photosChanged()
    }

    // endregion

    // region Pictures

    /** The camera's pictures with what was imported before, newest first. */
    fun photos(context: Context): List<Photo> {
        val store = History(context)
        val address = Prefs(context).cameraAddress
        val listed = if (state is State.Ready) {
            cameraPhotos.map { info ->
                val key = key(address, info)
                Photo(key, info.handle, info.filename, taken(info.captureDate), store.uri(key))
            }
        } else {
            remembered(context).map { it.copy(uri = store.uri(it.key)) }
        }
        val trashed = store.trashed()
        val onCamera = listed
            .filter { it.key !in trashed }
        val keys = onCamera.map { it.key }.toSet()
        val onlyHere = store.all().filterKeys { it !in keys }.map { (key, entry) ->
            Photo(key, null, entry.optString("name"), takenOf(key, entry), Uri.parse(entry.optString("uri")))
        }
        return (onCamera + onlyHere).sortedByDescending { it.taken }
    }

    /**
     * Imports every picture on the camera that was never imported, newest first.
     * [previewsFirst] for the gallery, which shows the previews while the
     * pictures come down; the shutter window's download wants only the pictures.
     */
    fun importNew(context: Context, previewsFirst: Boolean = false, done: (imported: Int, stopped: Boolean) -> Unit) {
        val app = context.applicationContext
        stopping = false
        downloading = true
        importDone = done
        connect(app, otherwise = { if (downloading) finishImport(0) }) {
            val deletedHere = History(app).skipped()
            val fresh = photos(app).filter { it.handle != null && it.uri == null && it.key !in deletedHere }
            // Nothing left to bring down: the camera's Wi-Fi is left at once, giving the phone its own back,
            // unless the gallery still wants the previews of what is only on the camera; it leaves at rest.
            if (fresh.isEmpty() || stopping) {
                finishImport(0)
                if (!previewsFirst || stopping) close()
                return@connect
            }
            // Asked for here, the previews go ahead of the first picture; the grid asks only once laid out again.
            if (previewsFirst) fresh.forEach { thumbnail(app, it) {} }
            importing = 0 to fresh.size
            main.removeCallbacks(rest)
            changed()
            var imported = 0
            var newest = 0L
            var oldest = Long.MAX_VALUE
            fresh.forEachIndexed { index, photo ->
                fetchOnWorker(app, photo, stoppable = true, priority = IMPORT) { uri ->
                    if (uri != null) {
                        imported++
                        newest = maxOf(newest, photo.taken)
                        oldest = minOf(oldest, photo.taken)
                    }
                    importing = (index + 1) to fresh.size
                    if (index == fresh.lastIndex) {
                        if (imported > 0) rememberSync(app, newest, oldest)
                        importing = null
                        finishImport(imported)
                        close()
                    } else {
                        changed()
                    }
                }
            }
        }
    }

    /**
     * Ends an import at the next 1 MiB chunk; the picture being read then is
     * dropped, those finished stay. The camera keeps the session in step,
     * since no transfer is cut in the middle.
     */
    fun stopImport() {
        if (!downloading) return
        stopping = true
        if (importing == null) {
            // Still starting the camera's Wi-Fi or joining it: nothing to finish, end it all.
            close()
            finishImport(0)
        }
    }

    /** From the tap on Download until the import is over, stopped or failed. */
    var downloading = false
        private set
    private var importDone: ((Int, Boolean) -> Unit)? = null

    private fun finishImport(imported: Int) {
        val done = importDone
        importDone = null
        downloading = false
        importing = null
        changed()
        done?.invoke(imported, stopping)
    }

    @Volatile
    private var stopping = false

    /** An import that brought pictures down: when, and when the newest and the oldest of them were taken. */
    data class Sync(val at: Long, val newest: Long, val oldest: Long)

    /** The last few imports, the latest first. */
    fun syncs(context: Context): List<Sync> {
        val json = runCatching { org.json.JSONArray(File(context.filesDir, SYNCS_FILE).readText()) }.getOrNull() ?: return emptyList()
        return (0 until json.length()).mapNotNull { i ->
            json.optJSONObject(i)?.let { Sync(it.optLong("at"), it.optLong("newest"), it.optLong("oldest", it.optLong("newest"))) }
        }
    }

    private fun rememberSync(context: Context, newest: Long, oldest: Long) {
        val all = listOf(Sync(System.currentTimeMillis(), newest, oldest)) + syncs(context)
        val json = org.json.JSONArray()
        all.take(SYNCS_KEPT).forEach { json.put(JSONObject().put("at", it.at).put("newest", it.newest).put("oldest", it.oldest)) }
        runCatching { File(context.filesDir, SYNCS_FILE).writeText(json.toString()) }
    }

    /** The full picture into the gallery, unless it is there already; the result on the main thread. */
    fun fetch(context: Context, photo: Photo, done: (Uri?) -> Unit) {
        if (photo.uri != null) {
            done(photo.uri)
            return
        }
        val app = context.applicationContext
        if (!reachable) {
            done(null)
            return
        }
        connect(app, otherwise = { done(null) }) {
            // Remembered from an earlier session, it gets its handle from this one.
            val current = photo.takeIf { it.handle != null } ?: photos(app).firstOrNull { it.key == photo.key }
                ?: return@connect done(null)
            fetchOnWorker(app, current) { uri ->
                if (importing == null) update(State.Ready)
                scheduleRest()
                done(uri)
            }
        }
    }

    /**
     * Into the phone's trash, from which the gallery can still bring it back,
     * and off the camera's card for good. The camera's copy goes only while the
     * session is open; with the camera off just the phone's is thrown away.
     */
    fun trash(context: Context, photo: Photo) {
        val app = context.applicationContext
        // Below Android 11 there is no trash: the copy is deleted and cannot come back.
        val kept = photo.uri?.takeIf { uri ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
                    app.contentResolver.update(uri, values, null, null)
                    true
                } else {
                    app.contentResolver.delete(uri, null, null)
                    false
                }
            }.onFailure { Log.w(Prefs.TAG, "Could not trash ${photo.filename}", it) }.getOrDefault(false)
        }
        val handle = photo.handle
        // Remembered either way: not imported again, and off the card at the next session.
        History(app).trash(photo.key, photo.filename, photo.taken, kept)
        if (handle != null && state is State.Ready) {
            cameraPhotos = cameraPhotos.filter { it.handle != handle }
            if (!deleteRefused) onWorker {
                val answer = runCatching { ptp?.transact(FujiPtp.OC_DELETE_OBJECT, handle)?.code }
                Log.i(Prefs.TAG, "Deleted ${photo.filename} on the camera: ${answer.getOrNull()?.let { "0x%04X".format(it) } ?: answer.exceptionOrNull()}")
                if (answer.getOrNull() == FujiPtp.RC_OK) History(app).offCard(photo.key)
                if (answer.getOrNull() == FujiPtp.RC_OPERATION_NOT_SUPPORTED) deleteRefused = true
            }
            scheduleRest()
        }
        update(state)
    }

    /** The pictures in the phone's trash that the app put there, newest first; ones the trash has emptied are forgotten. */
    fun trashed(context: Context): List<Photo> {
        val history = History(context)
        return history.trashedCopies().mapNotNull { (key, entry) ->
            val uri = Uri.parse(entry.optString("uri"))
            if (!inTrash(context, uri)) {
                history.remove(key)
                return@mapNotNull null
            }
            Photo(key, null, entry.optString("name"), takenOf(key, entry), uri)
        }.sortedByDescending { it.taken }
    }

    private fun inTrash(context: Context, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val args = android.os.Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        return runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }

    /**
     * Out of the phone's trash and back among the pictures. The camera's copy
     * comes back only if it was still on the card; then it is simply not deleted.
     */
    fun restore(context: Context, photo: Photo) {
        val app = context.applicationContext
        val uri = photo.uri ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val done = runCatching {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 0) }
            app.contentResolver.update(uri, values, null, null) > 0
        }.onFailure { Log.w(Prefs.TAG, "Could not restore ${photo.filename}", it) }.getOrDefault(false)
        if (!done) return
        History(app).add(photo.key, uri, photo.filename, photo.taken)
        main.post { if (state is State.Ready) update(State.Ready) else changed() }
    }

    /**
     * An edited copy saved by the editor, listed with the camera's pictures
     * just ahead of its original.
     */
    fun addEdit(context: Context, uri: Uri, name: String, taken: Long) {
        History(context).add("edit|$uri", uri, name, taken + 1)
        main.post { if (state is State.Ready) update(State.Ready) else changed() }
    }

    /**
     * The camera's preview, cached, or null; the result on the main thread.
     * One cached the old way, small and lying on its side, stands in until the
     * camera can be asked for the larger one.
     */
    fun thumbnail(context: Context, photo: Photo, urgent: Boolean = false, done: (ByteArray?) -> Unit) {
        val name = "${photo.key.hashCode()}.jpg"
        val file = File(File(context.cacheDir, PREVIEWS_DIR).apply { mkdirs() }, name)
        if (file.exists()) {
            done(file.readBytes())
            return
        }
        val old = File(File(context.cacheDir, OLD_PREVIEWS_DIR), name)
        val handle = photo.handle
        if (handle == null || state !is State.Ready) return done(old.takeIf { it.exists() }?.readBytes())
        // Every change during an import binds the grid again; a tile already asked for waits for that answer.
        val waiters = previewWaiters[photo.key]
        if (waiters != null && !urgent) {
            waiters.add(done)
            return
        }
        previewWaiters.getOrPut(photo.key) { mutableListOf() }.add(done)
        onWorker(if (urgent) URGENT else PREVIEW) {
            // An urgent request may come after a grid one for the same picture had it written.
            val bytes = runCatching { if (file.exists()) file.readBytes() else ptp?.let { exifThumbnail(it, handle) } }
                .onFailure { if (it is java.net.SocketTimeoutException) throw it }
                .getOrNull()
            if (bytes != null && !file.exists()) runCatching { file.writeBytes(bytes) }
            main.post {
                if (state is State.Ready && importing == null) scheduleRest()
                previewWaiters.remove(photo.key)?.forEach { it(bytes) }
            }
        }
    }

    /** Main thread only: who waits for the preview of each picture asked for. */
    private val previewWaiters = HashMap<String, MutableList<(ByteArray?) -> Unit>>()

    /**
     * A preview from the head of the file. While the camera serves XApp's
     * gallery, GetThumb gets no answer and Fuji's own thumbnail operation takes
     * only the newest picture.
     */
    private fun exifThumbnail(session: FujiPtp, handle: Int): ByteArray? {
        // Not in the download's mode: the camera answers about half a second sooner. It serves
        // a file only once asked for its info, and leaves a read without it to time out.
        val info = session.objectInfo(handle)
        val head = session.partial(handle, 0, THUMBNAIL_HEAD)
        // A film's object info gives the sensor's size, not the frame's: nothing to cut to.
        return runCatching { if (info.isVideo) null else upright(head, info) }.getOrNull() ?: FujiPtp.embeddedJpeg(head)
    }

    /**
     * The largest preview in the head, fit for a big tile: next to the EXIF
     * thumbnail of 160×120 the camera keeps one of 640×480. Both are 4:3 with
     * black bars around a picture of other proportions, and lie as the sensor
     * saw them; cut to the picture and set upright as its EXIF says.
     */
    private fun upright(head: ByteArray, info: FujiPtp.ObjectInfo): ByteArray? {
        val preview = FujiPtp.embeddedJpegs(head)
            .mapNotNull { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
            .maxByOrNull { it.width } ?: return null
        var crop = android.graphics.Rect(0, 0, preview.width, preview.height)
        if (info.width > 0 && info.height > 0) {
            val ratio = info.width.toFloat() / info.height
            if (preview.width.toFloat() / preview.height < ratio) {
                val h = (preview.width / ratio).toInt()
                crop = android.graphics.Rect(0, (preview.height - h) / 2, preview.width, (preview.height + h) / 2)
            } else {
                val w = (preview.height * ratio).toInt()
                crop = android.graphics.Rect((preview.width - w) / 2, 0, (preview.width + w) / 2, preview.height)
            }
        }
        val degrees = runCatching {
            androidx.exifinterface.media.ExifInterface(java.io.ByteArrayInputStream(head)).rotationDegrees
        }.getOrDefault(0)
        val turned = android.graphics.Bitmap.createBitmap(
            preview, crop.left, crop.top, crop.width(), crop.height(),
            android.graphics.Matrix().apply { setRotate(degrees.toFloat()) }, true,
        )
        return java.io.ByteArrayOutputStream().use {
            turned.compress(android.graphics.Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, it)
            it.toByteArray()
        }
    }

    private fun fetchOnWorker(
        context: Context,
        photo: Photo,
        stoppable: Boolean = false,
        priority: Int = URGENT,
        done: (Uri?) -> Unit,
    ) {
        val handle = photo.handle ?: return done(null)
        onWorker(priority) {
            // Brought down meanwhile, as a picture opened during an import is.
            History(context).uri(photo.key)?.let { uri ->
                main.post { done(uri) }
                return@onWorker
            }
            // Thrown away while it waited: not brought down at all.
            if (photo.key in History(context).trashed()) {
                main.post { done(null) }
                return@onWorker
            }
            val uri = if (stoppable && stopping) null else runCatching { download(context, handle, stoppable) }
                .onFailure {
                    Log.w(Prefs.TAG, "Download of ${photo.filename} failed", it)
                    if (it is java.net.SocketTimeoutException) throw it
                }
                .getOrNull()
            main.post { done(uri) }
        }
    }

    /** On the worker: the original, chunk by chunk, straight into MediaStore. */
    private fun download(context: Context, handle: Int, stoppable: Boolean): Uri {
        val session = ptp ?: throw IllegalStateException("no session")
        session.setProperty16(FujiPtp.DPC_COMPRESS, 2)
        try {
            val info = session.objectInfo(handle)
            val prefs = Prefs(context)
            val taken = taken(info.captureDate)
            // Films into the same folder as the photos, the camera's own, as the video collection allows.
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, info.filename)
                put(MediaStore.MediaColumns.MIME_TYPE, FujiPtp.mimeType(info.filename))
                put(MediaStore.MediaColumns.RELATIVE_PATH, FujifilmCamera.picturesFolder(context))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (taken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, taken)
            }
            val resolver = context.contentResolver
            val collection = if (info.isVideo) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore refused ${info.filename}")
            try {
                resolver.openOutputStream(uri)!!.use { out ->
                    var offset = 0L
                    while (true) {
                        if (stoppable && stopping) throw java.util.concurrent.CancellationException("stopped")
                        val chunk = session.partial(handle, offset, FujiPtp.CHUNK)
                        out.write(chunk)
                        offset += chunk.size
                        // A photo's size in the object info is not to be trusted; a short chunk is its end.
                        // A film's is, and the camera cuts a film's chunks short now and then.
                        if (if (info.isVideo) chunk.isEmpty() || offset >= info.size else chunk.size < FujiPtp.CHUNK) break
                    }
                    Log.i(Prefs.TAG, "Imported ${info.filename}, $offset bytes")
                }
                // Before the gallery sees it: its place put right where the camera's was stale.
                if (!info.isVideo) PhotoPlace.correct(context, uri, info.filename)
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (error: Exception) {
                resolver.delete(uri, null, null)
                throw error
            }
            val key = key(prefs.cameraAddress, info)
            val history = History(context)
            if (key in history.trashed()) {
                // Thrown away while it came down: its copy goes to the trash too, not back among the pictures.
                val kept = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null)
                        true
                    } else {
                        resolver.delete(uri, null, null)
                        false
                    }
                }.getOrDefault(false)
                history.trash(key, info.filename, taken, uri.takeIf { kept })
            } else {
                history.add(key, uri, info.filename, taken)
            }
            return uri
        } finally {
            runCatching { session.setProperty16(FujiPtp.DPC_COMPRESS, 0) }
        }
    }

    /** What makes a picture the same one again, as XApp keys it: date and file name, per camera. */
    private fun key(address: String, info: FujiPtp.ObjectInfo) = "$address|${info.captureDate}|${info.filename}"

    /**
     * "20261101T105400" in UTC: the camera's EXIF has the same moment in its
     * local time, with the offset beside it.
     */
    internal fun taken(captureDate: String): Long {
        // Read for every picture at every redraw of the gallery: no formatter made each time.
        if (captureDate.length < 15 || captureDate[8] != 'T') return 0L
        fun part(from: Int, to: Int) = captureDate.substring(from, to).toIntOrNull()
        val (year, month, day) = listOf(part(0, 4), part(4, 6), part(6, 8))
        val (hour, minute, second) = listOf(part(9, 11), part(11, 13), part(13, 15))
        if (listOf(year, month, day, hour, minute, second).any { it == null }) return 0L
        return runCatching {
            java.time.LocalDateTime.of(year!!, month!!, day!!, hour!!, minute!!, second!!).toEpochSecond(java.time.ZoneOffset.UTC) * 1000
        }.getOrDefault(0L)
    }

    /** From the camera's own date in the key where there is one: what was stored before was read as local time. */
    private fun takenOf(key: String, entry: JSONObject): Long =
        key.split('|').takeIf { it.size == 3 }?.get(1)?.let(::taken)?.takeIf { it > 0 } ?: entry.optLong("taken")

    /** What was imported, and where it went, so nothing is imported twice. */
    private class History(context: Context) {
        private val file = File(context.filesDir, "camera-photos.json")
        // Read off the main thread for the gallery too, never halfway through a write.
        private val json = runCatching { JSONObject(synchronized(CameraPhotos) { file.readText() }) }.getOrDefault(JSONObject())

        fun uri(key: String): Uri? =
            json.optJSONObject(key)?.takeUnless { it.optBoolean("trashed") }?.takeIf { it.has("uri") }?.optString("uri")?.let(Uri::parse)

        /** The copies on the phone. */
        fun all(): Map<String, JSONObject> = json.keys().asSequence().associateWith { json.getJSONObject(it) }
            .filterValues { !it.optBoolean("trashed") && it.has("uri") }

        /** Brought down once and deleted from the phone since: not brought down again by an import. */
        fun skipped(): Set<String> = json.keys().asSequence().filter { json.getJSONObject(it).optBoolean("skipped") }.toSet()

        fun skipAll(entries: List<Entry>) {
            if (entries.isEmpty()) return
            entries.forEach { json.put(it.key, JSONObject().put("skipped", true).put("name", it.name).put("taken", it.taken)) }
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        fun trashed(): Set<String> = json.keys().asSequence().filter { json.getJSONObject(it).optBoolean("trashed") }.toSet()

        /** [uri] is the copy in the phone's trash, kept so it can be restored. */
        fun trash(key: String, name: String, taken: Long, uri: Uri?) {
            val entry = JSONObject().put("trashed", true).put("name", name).put("taken", taken)
            uri?.let { entry.put("uri", it.toString()) }
            json.put(key, entry)
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        fun trashedCopies(): Map<String, JSONObject> = json.keys().asSequence().associateWith { json.getJSONObject(it) }
            .filterValues { it.optBoolean("trashed") && it.has("uri") }

        /** Deleted from the camera's card: still remembered while its copy is in the phone's trash. */
        fun offCard(key: String) {
            if (json.optJSONObject(key)?.has("uri") == true) return
            remove(key)
        }

        fun remove(key: String) {
            if (json.remove(key) != null) synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        class Entry(val key: String, val uri: Uri?, val name: String, val taken: Long)

        /** Imported, or thrown away: either way it is not imported again. */
        fun knows(key: String): Boolean = json.has(key)

        fun addAll(entries: List<Entry>) {
            if (entries.isEmpty()) return
            entries.forEach { json.put(it.key, JSONObject().put("uri", it.uri.toString()).put("name", it.name).put("taken", it.taken)) }
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        fun add(key: String, uri: Uri, name: String, taken: Long) {
            json.put(key, JSONObject().put("uri", uri.toString()).put("name", name).put("taken", taken))
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }
    }

    // endregion

    /** Worker priorities, lowest first. */
    private const val URGENT = 0
    private const val PREVIEW = 1
    private const val IMPORT = 2

    private const val JOIN_TIMEOUT_MS = 60_000
    private const val SAVED_JOIN_TIMEOUT_MS = 60_000
    private const val CONNECT_WINDOW_MS = 30_000L
    private const val REST_MS = 10_000L
    private const val HELD_REST_MS = 30_000L
    private const val LISTING_FILE = "camera-listing.json"
    private const val SYNCS_FILE = "camera-syncs.json"
    private const val SYNCS_KEPT = 3
    private const val THUMBNAIL_HEAD = 128 * 1024
    private const val PREVIEWS_DIR = "camera-previews"
    private const val OLD_PREVIEWS_DIR = "camera-thumbs"
    private const val PREVIEW_QUALITY = 88
    private const val CONNECT_LIMIT_MS = 90_000L
    private const val ACCEPT_TIMEOUT_MS = 60_000
    private const val REPLY_TIMEOUT_MS = 15_000
    private const val LIST_PROGRESS_EVERY = 25
    /**
     * A copy on the phone with the camera's file name taken this close to the
     * camera's picture is that picture: wide enough for a copy whose time was
     * read in another zone, narrow enough for the camera's numbers coming round again.
     */
    private const val SAME_PICTURE_MS = 36 * 3600_000L
}
