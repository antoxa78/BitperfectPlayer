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

    @Test fun signalPathReportsMissingResolverAsUnavailable() {
        val empty = androidx.media3.common.Tracks.EMPTY
        assertNull(SignalPath.selectedAudio(empty))
    }
}
