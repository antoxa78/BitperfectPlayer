package com.decent.usbaudio.media3

import androidx.media3.common.C

/** Values from the selected USB alternate setting and the clock read at stream setup. */
data class UsbOutput(
    val rate: Int,
    val readbackHz: Int,
    val channels: Int,
    val containerBits: Int,
    val resolutionBits: Int
) {
    internal fun setupError(requestedChannels: Int): String? = when {
        readbackHz <= 0 -> "DAC clock readback unavailable"
        readbackHz != rate -> "DAC reported $readbackHz Hz instead of $rate Hz"
        channels <= 0 || resolutionBits !in 1..containerBits -> "Unknown DAC format"
        channels != requestedChannels -> "DAC requires $channels channels"
        else -> null
    }

    /** Native FLAC checks the actual FLAC depth in the decode engine. */
    internal fun pcmError(encoding: Int): String? = when {
        encoding == C.ENCODING_PCM_FLOAT -> null // checked sample by sample in strict mode
        !PcmUtils.isEncodingSupported(encoding) -> "Unsupported PCM encoding"
        PcmUtils.bytesPerSample(encoding) * 8 > resolutionBits ->
            "PCM exceeds the DAC’s $resolutionBits-bit resolution"
        else -> null
    }

    /** Float decoder output is bit-exact only when every sample is on an integer grid. */
    internal fun isExactFloat(sample: Float): Boolean {
        if (!sample.isFinite() || resolutionBits !in 1..32) return false
        val scale = 1L shl (resolutionBits - 1)
        val scaled = sample.toDouble() * scale.toDouble()
        if (scaled < -scale.toDouble() || scaled > (scale - 1).toDouble()) return false
        val integer = scaled.toLong()
        return integer.toDouble() == scaled &&
            (integer.toDouble() / scale.toDouble()).toFloat() == sample
    }
}
