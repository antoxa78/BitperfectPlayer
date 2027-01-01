package com.antoxa78.bitperfectplayer

import android.app.Application
import android.util.Log

/**
 * Starts the in-app debug log at process start, before any activity, service or
 * boot receiver runs, so the capture covers app startup too.
 *
 * See [DebugLog] for why this exists: on Xiaomi TV boxes, enabling USB
 * debugging switches the shared USB port to device mode and disconnects the
 * USB DAC, so logcat over adb is unavailable while the DAC is in use.
 */
class BitperfectApp : Application() {
    companion object {
        internal lateinit var smbShares: android.content.SharedPreferences
            private set
    }

    override fun onCreate() {
        super.onCreate()
        smbShares = getSharedPreferences("SmbShares", MODE_PRIVATE)
        val isMainProcess = android.app.Application.getProcessName() == packageName
        if (isMainProcess) {
            try { PrivateCredentials.migrate(this) }
            catch (e: Exception) { Log.w("BitperfectApp", "Credential migration pending: ${e.javaClass.simpleName}") }
            try {
                DebugLog.install(this)
                DebugLogServer.apply(this)
            } catch (t: Throwable) {
                Log.w("BitperfectApp", "Debug log init failed", t)
            }
        }
        // Main process only: the monitor service runs in :usbmonitor. Starting it
        // here covers app launches (including after an update) when the setting
        // was enabled in a previous session; it is a no-op when the setting is off.
        try {
            if (isMainProcess) {
                UsbRecoveryService.sync(this)
            }
        } catch (t: Throwable) {
            Log.w("BitperfectApp", "USB recovery monitor init failed", t)
        }
    }
}
