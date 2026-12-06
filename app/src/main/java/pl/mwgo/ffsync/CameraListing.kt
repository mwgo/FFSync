package pl.mwgo.ffsync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What the camera told of each picture at the last look. Asking it about every
 * picture takes a minute or more on a full card, so the next look asks only
 * about the pictures it has not told of yet, once a few it has told of still
 * answer the same: a card deleted from or swapped in the camera does not.
 */
internal object CameraListing {

    /** The first, middle and last of the pictures known before that the camera still lists. */
    fun probes(handles: List<Int>, known: Map<Int, FujiPtp.ObjectInfo>): List<Int> {
        val listed = handles.filter { it in known }
        if (listed.isEmpty()) return emptyList()
        return listOf(listed.first(), listed[listed.size / 2], listed.last()).distinct()
    }

    fun trusted(checked: Map<Int, FujiPtp.ObjectInfo?>, known: Map<Int, FujiPtp.ObjectInfo>): Boolean =
        checked.isNotEmpty() && checked.all { (handle, info) -> info != null && info == known[handle] }

    fun load(context: Context, address: String): Map<Int, FujiPtp.ObjectInfo> =
        runCatching { decode(File(context.filesDir, FILE).readText(), address) }.getOrDefault(emptyMap())

    fun save(context: Context, address: String, infos: Collection<FujiPtp.ObjectInfo>) {
        runCatching { File(context.filesDir, FILE).writeText(encode(address, infos)) }
    }

    fun encode(address: String, infos: Collection<FujiPtp.ObjectInfo>): String {
        val objects = JSONArray()
        infos.forEach {
            objects.put(JSONArray().put(it.handle).put(it.format).put(it.size).put(it.width).put(it.height).put(it.filename).put(it.captureDate))
        }
        return JSONObject().put("address", address).put("objects", objects).toString()
    }

    fun decode(text: String, address: String): Map<Int, FujiPtp.ObjectInfo> {
        val json = JSONObject(text)
        if (json.optString("address") != address) return emptyMap()
        val objects = json.getJSONArray("objects")
        return (0 until objects.length()).associate { index ->
            val o = objects.getJSONArray(index)
            val info = FujiPtp.ObjectInfo(o.getInt(0), o.getInt(1), o.getLong(2), o.getInt(3), o.getInt(4), o.getString(5), o.getString(6))
            info.handle to info
        }
    }

    private const val FILE = "camera-objects.json"
}
