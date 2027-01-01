package com.antoxa78.bitperfectplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOutputModesTest {
    @Test fun normalizesLegacyAndStrictModes() {
        assertEquals(AudioOutputModes.BITPERFECT_ANDROID, AudioOutputModes.normalize(0))
        assertEquals(AudioOutputModes.USB, AudioOutputModes.normalize(2))
        assertEquals(AudioOutputModes.STRICT_USB, AudioOutputModes.normalize(4))
        assertTrue(AudioOutputModes.usesUsbDriver(AudioOutputModes.USB))
        assertTrue(AudioOutputModes.usesUsbDriver(AudioOutputModes.STRICT_USB))
        assertFalse(AudioOutputModes.usesUsbDriver(AudioOutputModes.BITPERFECT_ANDROID))
        assertFalse(AudioOutputModes.usesUsbDriver(AudioOutputModes.STANDARD_ANDROID))
        assertTrue(AudioOutputModes.isStrict(AudioOutputModes.STRICT_USB))
    }

    @Test fun legacyBooleanMigratesOnceToTypedPreference() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putBoolean("usbdevfs_driver", false).apply()
        val settings = AppSettings(prefs)
        assertEquals(AudioOutputModes.BITPERFECT_ANDROID, settings.effectiveAudioOutputMode())
        assertEquals(AudioOutputModes.BITPERFECT_ANDROID, prefs.getInt("audio_output_mode", -1))
        // Later legacy flips cannot override the migrated typed value.
        prefs.edit().putBoolean("usbdevfs_driver", true).apply()
        assertEquals(AudioOutputModes.BITPERFECT_ANDROID, settings.effectiveAudioOutputMode())
    }

    @Test fun storedZeroIsRewrittenToAndroidBitPerfect() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putInt("audio_output_mode", 0).apply()
        assertEquals(AudioOutputModes.BITPERFECT_ANDROID, AppSettings(prefs).effectiveAudioOutputMode())
        assertEquals(AudioOutputModes.BITPERFECT_ANDROID, prefs.getInt("audio_output_mode", -1))
    }

    @Test fun permissionGateRunsWaitersOnlyAfterSettlement() {
        UsbPermissionGate.clear()
        try {
            assertTrue(UsbPermissionGate.begin())
            assertFalse(UsbPermissionGate.begin())
            val ran = mutableListOf<String>()
            UsbPermissionGate.runWhenSettled { ran += "waiting" }
            assertTrue(ran.isEmpty())
            assertTrue(UsbPermissionGate.pending)
            UsbPermissionGate.settleAndRun()
            assertEquals(listOf("waiting"), ran)
            assertFalse(UsbPermissionGate.pending)
            UsbPermissionGate.runWhenSettled { ran += "immediate" }
            assertEquals(listOf("waiting", "immediate"), ran)
        } finally {
            UsbPermissionGate.clear()
        }
    }
}
