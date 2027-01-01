package com.antoxa78.bitperfectplayer

import android.content.Context

/** Waveform type values and persistence shared by the settings, Now Playing and screensaver. */
object WaveformSettings {

    /** Value stored in the type list; no waveform view is shown. */
    const val TYPE_DISABLED = 5

    fun type(context: Context): Int = context.appSettings().waveformType

    fun isDisabled(context: Context): Boolean = type(context) == TYPE_DISABLED
}
