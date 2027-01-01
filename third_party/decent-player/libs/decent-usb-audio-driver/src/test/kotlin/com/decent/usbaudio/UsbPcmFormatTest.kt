package com.decent.usbaudio

import org.junit.Assert.*
import org.junit.Test

class UsbPcmFormatTest {
    private fun uac2(id: Int, format: Int = 1) = byteArrayOf(
        9, 4, id.toByte(), 2, 1, 1, 2, 0x20, 0,
        16, 0x24, 1, 1, 0, 1, format.toByte(), 0, 0, 0, 2, 3, 0, 0, 0, 0,
        6, 0x24, 2, 1, 4, 24
    )

    @Test fun readsOnlyIntegerPcmOnTheClaimedInterface() {
        val raw = uac2(1) + uac2(2) + uac2(2, 4)
        assertEquals(listOf(UsbPcmFormat(2, 32, 24, 2)), pcmFormats(raw, 2))
    }

    @Test fun uac1HasDifferentChannelAndSubframeOffsets() {
        val raw = byteArrayOf(9, 4, 1, 1, 1, 1, 2, 0, 0,
            7, 0x24, 1, 1, 1, 1, 0, 11, 0x24, 2, 1, 2, 3, 24, 1, 0, 0, 0)
        assertEquals(listOf(UsbPcmFormat(1, 24, 24, 2)), pcmFormats(raw, 1))
    }

    @Test fun malformedAndTruncatedFormatsNeverVerify() {
        val raw = uac2(1)
        for (size in raw.indices) assertTrue(pcmFormats(raw.copyOf(size), 1).isEmpty())
        raw[raw.lastIndex] = 33
        assertTrue(pcmFormats(raw, 1).isEmpty())
    }
}
