package pl.mwgo.ffsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The background scan for the camera ends with a reboot or an update of this app; this starts it again. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        FujifilmCamera.watch(context)
    }
}
