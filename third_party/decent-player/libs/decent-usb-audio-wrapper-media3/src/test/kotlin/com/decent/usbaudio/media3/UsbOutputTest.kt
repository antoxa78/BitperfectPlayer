package com.decent.usbaudio.media3

import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test

class UsbOutputTest {
    private val usb = UsbOutput(176400, 176400, 2, 32, 24)

    @Test fun strictModeRequiresReadbackAndMatchingChannels() {
        assertNull(usb.setupError(2))
        assertNotNull(usb.setupError(1))
        assertNotNull(usb.copy(readbackHz = 0).setupError(2))
        assertNotNull(usb.copy(readbackHz = 192000).setupError(2))
        assertNotNull(usb.copy(resolutionBits = 0).setupError(2))
    }

    @Test fun strictModeAllowsPaddingButNeverDropsBits() {
        assertNull(usb.pcmError(C.ENCODING_PCM_16BIT))
        assertNull(usb.pcmError(C.ENCODING_PCM_24BIT))
        assertNotNull(usb.pcmError(C.ENCODING_PCM_32BIT))
        assertNull(usb.pcmError(C.ENCODING_PCM_FLOAT))
        assertNotNull(usb.pcmError(C.ENCODING_INVALID))
        assertNotNull(usb.copy(resolutionBits = 16).pcmError(C.ENCODING_PCM_24BIT))
    }

    @Test fun floatDecodersAreAcceptedOnlyOnTheIntegerGrid() {
        assertTrue(usb.isExactFloat(-1f))
        assertTrue(usb.isExactFloat(0f))
        assertTrue(usb.isExactFloat(8388607f / 8388608f))
        assertFalse(usb.isExactFloat(1f))
        assertTrue(usb.isExactFloat(1f / 8388608f))
        assertFalse(usb.isExactFloat(0.1f))
        assertFalse(usb.isExactFloat(Float.NaN))
        assertFalse(usb.isExactFloat(Float.POSITIVE_INFINITY))
        val dac16 = usb.copy(resolutionBits = 16)
        assertTrue(dac16.isExactFloat(32767f / 32768f))
        assertFalse(dac16.isExactFloat(8388607f / 8388608f))
    }
}
