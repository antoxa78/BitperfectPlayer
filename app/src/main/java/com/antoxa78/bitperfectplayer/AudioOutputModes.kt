package com.antoxa78.bitperfectplayer

/** Output-mode identifiers, migration and labels shared by settings and playback. */
internal object AudioOutputModes {
    const val BITPERFECT_ANDROID = 1
    const val USB = 2
    const val STANDARD_ANDROID = 3
    const val STRICT_USB = 4

    val UI_MODES = intArrayOf(BITPERFECT_ANDROID, USB, STRICT_USB, STANDARD_ANDROID)
    val UI_NAMES = arrayOf(
        "Bit-perfect via Android",
        "Bit-perfect (USB driver)",
        "Strict bit-perfect (USB only)",
        "Standard Android Output",
    )

    /** Legacy/default storage normalization (stored 0 meant Default Android). */
    fun normalize(stored: Int): Int =
        if (stored == 0) BITPERFECT_ANDROID else stored

    fun fromLegacyFlag(usbDriver: Boolean): Int =
        if (usbDriver) USB else BITPERFECT_ANDROID

    fun usesUsbDriver(mode: Int): Boolean = mode == USB || mode == STRICT_USB

    fun isStrict(mode: Int): Boolean = mode == STRICT_USB

    fun name(mode: Int): String = when (mode) {
        USB -> "USB Audio Driver"
        STRICT_USB -> "Strict USB"
        STANDARD_ANDROID -> "Standard Android"
        else -> "Bit-perfect Android"
    }

    fun iconRes(mode: Int): Int = when (mode) {
        USB, STRICT_USB -> R.drawable.ic_output_usb_driver
        STANDARD_ANDROID -> R.drawable.ic_output_standard
        else -> R.drawable.ic_output_bitperfect_android
    }
}
