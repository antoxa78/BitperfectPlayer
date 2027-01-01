package com.antoxa78.bitperfectplayer

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.decent.usbaudio.media3.UsbOutput

/** Keep decoder input, USB transfer format and hardware readback distinct. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object SignalPath {
    fun pcm(rate: Int, encoding: Int, channels: Int): String = listOfNotNull(
        rate.takeIf { it > 0 }?.let { "$it Hz" },
        when (encoding) {
            C.ENCODING_PCM_16BIT -> "16-bit"
            C.ENCODING_PCM_24BIT -> "24-bit"
            C.ENCODING_PCM_32BIT -> "32-bit"
            C.ENCODING_PCM_FLOAT -> "Float"
            else -> null
        },
        channels.takeIf { it > 0 }?.let { "$it ch" }
    ).joinToString(" · ")

    fun source(format: Format): String = listOfNotNull(
        format.label?.takeIf { it.isNotBlank() }
            ?: format.sampleMimeType?.substringAfter('/')?.uppercase(),
        pcm(format.sampleRate, format.pcmEncoding, format.channelCount).ifEmpty { null },
        format.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" }
    ).joinToString(" · ").ifBlank { "Unknown format" }

    fun usb(output: UsbOutput): String = buildString {
        append("USB: ${output.rate} Hz · ${output.containerBits}-bit slots")
        if (output.channels > 0) append(" · ${output.channels} ch")
        append("\nDAC resolution: ")
        append(if (output.resolutionBits > 0) "${output.resolutionBits}-bit (advertised)" else "Unknown")
        append("\nClock at setup: ")
        append(when {
            output.readbackHz <= 0 -> "Readback unavailable"
            output.readbackHz == output.rate -> "${output.readbackHz} Hz confirmed"
            else -> "${output.readbackHz} Hz (mismatch)"
        })
    }

    /** Honesty badge for Now Playing; null = do not show one. */
    enum class Badge { BIT_PERFECT, RESAMPLED }

    /**
     * Decides the badge from the same facts [PlaybackService.signalPath] reports —
     * never from the selected mode alone, because the USB driver can fall back to
     * the Android mixer and the Android bit-perfect preference can be refused.
     *
     * BIT_PERFECT only when the path is verified: the USB driver actually holds
     * the DAC, or Android accepted the bit-perfect preference for this track.
     * RESAMPLED when playback is known to go through the standard mixer: Standard
     * Android mode, a USB mode that fell back, or a refused bit-perfect preference.
     * Null while inactive, reconnecting, strict-USB is still verifying/stopped, or
     * the mixer state is not known yet — an absent badge beats a guessed one.
     */
    fun badge(
        mode: Int,
        active: Boolean,
        usbDriverActive: Boolean,
        androidBitPerfect: Boolean?,
        strictFailure: Boolean,
        reconnecting: Boolean,
    ): Badge? {
        if (!active || reconnecting || strictFailure) return null
        return when (mode) {
            AudioOutputModes.USB, AudioOutputModes.STRICT_USB ->
                if (usbDriverActive) Badge.BIT_PERFECT
                // Strict mode never falls back: no driver yet means still verifying.
                else if (mode == AudioOutputModes.STRICT_USB) null
                else Badge.RESAMPLED
            AudioOutputModes.BITPERFECT_ANDROID -> when (androidBitPerfect) {
                true -> Badge.BIT_PERFECT
                false -> Badge.RESAMPLED
                null -> null
            }
            AudioOutputModes.STANDARD_ANDROID -> Badge.RESAMPLED
            else -> null
        }
    }

    fun selectedAudio(tracks: Tracks): Format? {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO || !group.isSelected) continue
            for (index in 0 until group.length) {
                if (group.isTrackSelected(index)) return group.getTrackFormat(index)
            }
        }
        return null
    }
}
