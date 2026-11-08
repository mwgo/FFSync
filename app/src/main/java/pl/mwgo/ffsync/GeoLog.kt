package pl.mwgo.ffsync

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The camera link's comings and goings and every location sent to it, kept
 * in a file: the system log is gone within hours, long before a photo with
 * the wrong place is noticed.
 */
object GeoLog {
    private const val FILE = "geo.log"
    private const val KEEP_LINES = 2000

    fun add(context: Context, text: String) {
        Log.i(Prefs.TAG, text)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        runCatching {
            synchronized(this) {
                val file = File(context.filesDir, FILE)
                file.appendText("$time $text\n")
                // Cut back to half once it doubles, so it is not rewritten at every line.
                if (file.length() > KEEP_LINES * 2 * 80L) {
                    val lines = file.readLines()
                    if (lines.size > KEEP_LINES * 2) file.writeText(lines.takeLast(KEEP_LINES).joinToString("\n", postfix = "\n"))
                }
            }
        }
    }
}
