package com.decent.usbaudio

/** Advertised Type I integer PCM format. A 32-bit USB slot can carry only 24 valid bits. */
internal data class UsbPcmFormat(
    val alt: Int, val containerBits: Int, val resolution: Int, val channels: Int
)

/** Only consider the claimed playback interface. Capture interfaces often reuse its alt numbers. */
internal fun pcmFormats(raw: ByteArray, interfaceId: Int): List<UsbPcmFormat> {
    val formats = mutableListOf<UsbPcmFormat>()
    var alt = 0
    var uac2 = false
    var channels = 0
    var pcm = false
    var i = 0
    fun byte(offset: Int) = raw[i + offset].toInt() and 255
    while (i + 1 < raw.size) {
        val size = byte(0)
        if (size < 2 || i + size > raw.size) break
        if (byte(1) == 4) {
            alt = if (size >= 9 && byte(2) == interfaceId && byte(5) == 1 && byte(6) == 2)
                byte(3) else 0
            uac2 = alt != 0 && byte(7) == 0x20
            channels = 0
            pcm = false
        } else if (alt != 0 && byte(1) == 0x24 && size >= 3) {
            when (byte(2)) {
                1 -> { // AS_GENERAL: bmFormats (UAC2) or wFormatTag (UAC1)
                    if (uac2 && size >= 16) {
                        pcm = byte(5) == 1 && (byte(6) and 1) != 0
                        channels = byte(10)
                    } else if (!uac2 && size >= 7) {
                        pcm = byte(5) == 1 && byte(6) == 0
                    }
                }
                2 -> if (pcm && size >= (if (uac2) 6 else 8) && byte(3) == 1) {
                    if (!uac2) channels = byte(4)
                    val bits = byte(if (uac2) 4 else 5) * 8
                    val resolution = byte(if (uac2) 5 else 6)
                    if (bits in 16..32 && resolution in 1..bits && channels > 0) {
                        formats.add(UsbPcmFormat(alt, bits, resolution, channels))
                    }
                }
            }
        }
        i += size
    }
    return formats
}
