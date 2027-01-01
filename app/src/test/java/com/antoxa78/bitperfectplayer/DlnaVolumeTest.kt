package com.antoxa78.bitperfectplayer

import org.junit.Assert.*
import org.junit.Test

class DlnaVolumeTest {
    @Test fun fixedUsbRejectsAttenuationAndReportsActualLevel() {
        val volume = DlnaVolume()
        volume.set(35, fixed = false)
        assertEquals(100, volume.reported(fixed = true))
        for (level in listOf(1, 35, 99)) {
            val fault = assertThrows(DlnaProtocol.DlnaFault::class.java) {
                volume.set(level, fixed = true)
            }
            assertEquals(501, fault.code)
        }
        assertEquals(35, volume.reported(fixed = false))
        volume.muted = true
        assertEquals(0f, volume.gain, 0f)
        volume.muted = false
        assertEquals(0.35f, volume.gain, 0f)
    }

    @Test fun zeroGainAndMuteRemainIndependent() {
        val volume = DlnaVolume()
        volume.set(0, fixed = true)
        assertEquals(0, volume.reported(fixed = true))
        assertEquals(0f, volume.gain, 0f)
        volume.muted = true
        volume.set(100, fixed = true)
        assertEquals(0f, volume.gain, 0f)
        volume.muted = false
        assertEquals(1f, volume.gain, 0f)
    }
}
