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
