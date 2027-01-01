package com.antoxa78.bitperfectplayer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // If the app died while it had Android TV's inattentive-sleep timer
        // suspended for playback, put the user's setting back now.
        PlaybackService.restoreAttentiveSleep(context, "boot")
        // Restart the USB DAC monitor if the Host Rebind setting is on. This is
        // independent of MPD autostart and must run before the early return below.
        UsbRecoveryService.sync(context)
        val prefs = context.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
        val autostart = prefs.getBoolean("mpd_autostart", false)
        val enabled = prefs.getBoolean("mpd_enabled", true)
        if (!autostart || !enabled) {
            Log.i("BootReceiver", "MPD autostart disabled (autostart=$autostart enabled=$enabled)")
            return
        }
        if (Build.VERSION.SDK_INT >= 35) {
            Log.i("BootReceiver", "MPD startup deferred until the player is opened")
            return
        }
        Log.i("BootReceiver", "Starting PlaybackService for MPD autostart")
        val svc = Intent(context, PlaybackService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (e: Exception) {
            Log.e("BootReceiver", "Failed to start PlaybackService", e)
        }
    }
}
