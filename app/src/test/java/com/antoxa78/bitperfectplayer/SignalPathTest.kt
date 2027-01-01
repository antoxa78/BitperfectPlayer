package com.antoxa78.bitperfectplayer

import androidx.media3.common.C
import com.decent.usbaudio.media3.UsbOutput
import org.junit.Assert.*
import org.junit.Test

class SignalPathTest {
    @Test fun distinguishesContainerResolutionAndReadback() {
        val output = UsbOutput(44100, -1, 2, 32, 24)
        val path = SignalPath.usb(output)
        assertTrue(path.contains("32-bit slots"))
        assertTrue(path.contains("24-bit (advertised)"))
        assertTrue(path.contains("Readback unavailable"))
        assertFalse(path.contains("confirmed"))
        assertTrue(SignalPath.usb(output.copy(readbackHz = 44100)).contains("44100 Hz confirmed"))
        assertTrue(SignalPath.usb(output.copy(readbackHz = 48000)).contains("mismatch"))
    }

    @Test fun missingFormatFieldsAreNotGuessed() {
        assertEquals("48000 Hz", SignalPath.pcm(48000, C.ENCODING_INVALID, -1))
        assertEquals("192000 Hz · 24-bit · 2 ch", SignalPath.pcm(192000, C.ENCODING_PCM_24BIT, 2))
        val dsD = androidx.media3.common.Format.Builder()
            .setLabel("DSD64 DoP").setSampleRate(176400).setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_24BIT)
            .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_RAW).build()
        assertEquals("DSD64 DoP · 176400 Hz · 24-bit · 2 ch", SignalPath.source(dsD))
    }

    @Test fun badgeOnlyClaimsWhatIsVerified() {
        fun badge(mode: Int, usb: Boolean = false, android: Boolean? = null,
                  active: Boolean = true, strictFailure: Boolean = false,
                  reconnecting: Boolean = false) =
            SignalPath.badge(mode, active, usb, android, strictFailure, reconnecting)

        // USB driver actually holding the DAC is bit-perfect; falling back is not.
        assertEquals(SignalPath.Badge.BIT_PERFECT, badge(AudioOutputModes.USB, usb = true))
        assertEquals(SignalPath.Badge.RESAMPLED, badge(AudioOutputModes.USB, usb = false))
        // Strict USB never falls back: no driver yet means still verifying, no badge.
        assertEquals(SignalPath.Badge.BIT_PERFECT, badge(AudioOutputModes.STRICT_USB, usb = true))
        assertNull(badge(AudioOutputModes.STRICT_USB, usb = false))
        // Android preference: accepted / refused / not known yet.
        assertEquals(SignalPath.Badge.BIT_PERFECT,
            badge(AudioOutputModes.BITPERFECT_ANDROID, android = true))
        assertEquals(SignalPath.Badge.RESAMPLED,
            badge(AudioOutputModes.BITPERFECT_ANDROID, android = false))
        assertNull(badge(AudioOutputModes.BITPERFECT_ANDROID, android = null))
        // Standard Android always goes through the mixer.
        assertEquals(SignalPath.Badge.RESAMPLED, badge(AudioOutputModes.STANDARD_ANDROID))
        // Inactive, stopped-strict and reconnecting states show nothing.
        assertNull(badge(AudioOutputModes.USB, usb = true, active = false))
        assertNull(badge(AudioOutputModes.STRICT_USB, usb = true, strictFailure = true))
        assertNull(badge(AudioOutputModes.USB, usb = true, reconnecting = true))
    }

    @Test fun signalPathReportsMissingResolverAsUnavailable() {
        val empty = androidx.media3.common.Tracks.EMPTY
        assertNull(SignalPath.selectedAudio(empty))
    }
}
