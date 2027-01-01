package com.antoxa78.bitperfectplayer

import android.content.Context

/** Typed settings access for the launcher screen, backed by [AppSettings]. */
internal class MainSettings(context: Context) {
    private val appContext = context.applicationContext
    private val settings = appContext.appSettings()

    val waveformTypeNames = arrayOf(
        "Mirrored Bars",
        "Single Bars",
        "Bars with level hold",
        "Dots bars",
        "Dots bars with level holds",
        "Disabled"
    )

    fun screensaverLabel(): String = when (val mins = settings.screensaverDelay) {
        0 -> "Never"
        in 1..Int.MAX_VALUE -> "Bouncing ($mins min)"
        else -> "Screen Off (${kotlin.math.abs(mins)} min)"
    }

    fun setScreensaverDelay(value: Int) {
        settings.screensaverDelay = value
    }

    fun isResumeEnabled(): Boolean = settings.resumePlayback
    fun toggleResumePlayback() { settings.resumePlayback = !settings.resumePlayback }

    fun isRecentEnabled(): Boolean = settings.recentFilesEnabled
    fun toggleRecentFiles() { settings.recentFilesEnabled = !settings.recentFilesEnabled }

    fun isAutoScanEnabled(): Boolean = settings.autoScan
    fun toggleAutoScan() { settings.autoScan = !settings.autoScan }

    fun waveformTypeName(): String {
        val index = settings.waveformType
        return if (index in waveformTypeNames.indices) waveformTypeNames[index] else waveformTypeNames[0]
    }

    fun setWaveformType(index: Int) { settings.waveformType = index }

    fun colorSchemeName(): String = ColorThemes.current(appContext).name

    fun audioOutputMode(): Int = settings.effectiveAudioOutputMode()
    fun setAudioOutputMode(mode: Int) { settings.audioOutputMode = mode }

    fun audioOutputSubtitle(): String {
        val index = AudioOutputModes.UI_MODES.indexOf(settings.effectiveAudioOutputMode())
        return if (index >= 0) AudioOutputModes.UI_NAMES[index] else AudioOutputModes.UI_NAMES[1]
    }

    fun usbResetSubtitle(): String =
        if (settings.usbResetOnRelease) "Enabled — DAC soft-replugged on hand-back"
        else "Disabled — other apps keep the DAC"

    fun toggleUsbResetOnRelease() {
        settings.usbResetOnRelease = !settings.usbResetOnRelease
    }

    fun isUsbResetOnRelease(): Boolean = settings.usbResetOnRelease

    fun recentList(): String = settings.recentList ?: "[]"
    fun clearRecentList() { settings.recentList = "[]" }
}
