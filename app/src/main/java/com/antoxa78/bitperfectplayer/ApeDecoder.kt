package com.antoxa78.bitperfectplayer

import androidx.media3.common.C
import java.io.IOException

/**
 * Kotlin facade over the native Monkey's Audio decoder.
 *
 * The caller owns [access]; closing this decoder releases the native SDK state
 * but leaves the reader open for Media3's retry/reload path. The owning
 * [ApeProgressiveMediaExtractor] closes the reader when the source is released.
 */
internal class ApeDecoder private constructor(
    private val handle: Long,
    val info: Info,
) {
    data class Info(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val blockAlign: Int,
        val totalBlocks: Long,
        val formatFlags: Int,
        val fileVersion: Int,
        val averageBitrate: Int,
        val lengthMs: Int,
        val bytesPerSample: Int,
    ) {
        val isFloat: Boolean
            get() = (formatFlags and FORMAT_FLAG_FLOATING_POINT) != 0

        val durationUs: Long
            get() = if (sampleRate > 0) totalBlocks * 1_000_000L / sampleRate else 0L

        /** Media3 raw-PCM encoding for the decoder's native sample layout. */
        val pcmEncoding: Int
            get() = when {
                isFloat && bytesPerSample == 4 -> C.ENCODING_PCM_FLOAT
                bytesPerSample == 1 -> C.ENCODING_PCM_8BIT
                bytesPerSample == 2 -> C.ENCODING_PCM_16BIT
                bytesPerSample == 3 -> C.ENCODING_PCM_24BIT
                bytesPerSample == 4 -> C.ENCODING_PCM_32BIT
                else -> throw IOException("Unsupported APE sample width: $bitsPerSample-bit")
            }
    }

    @Volatile
    private var closed = false

    fun readPcm(out: ByteArray, blocks: Int): Int =
        ApeBridge.nativeReadPcm(handle, out, blocks)

    fun seekToBlock(block: Long) {
        val result = ApeBridge.nativeSeek(handle, block)
        if (result != 0) throw IOException("APE seek failed ($result) at block $block")
    }

    fun readTagsJson(): String = ApeBridge.nativeReadTags(handle)

    fun readCoverArt(): ByteArray? = ApeBridge.nativeReadCoverArt(handle)

    fun close() {
        if (closed) return
        closed = true
        ApeBridge.nativeClose(handle)
    }

    companion object {
        /** APE_FORMAT_FLAG_FLOATING_POINT from the Monkey's Audio SDK. */
        private const val FORMAT_FLAG_FLOATING_POINT = 1 shl 12

        fun open(
            access: SacdRandomAccess,
            startBlock: Long = -1L,
            finishBlock: Long = -1L,
        ): ApeDecoder {
            val handle = ApeBridge.nativeOpen(access, startBlock, finishBlock)
            if (handle == 0L) throw IOException("Unsupported or invalid Monkey's Audio file")

            val raw = ApeBridge.nativeInfo(handle)
            if (raw.size < 10) {
                ApeBridge.nativeClose(handle)
                throw IOException("APE decoder returned incomplete information")
            }
            val info = Info(
                sampleRate = raw[0].toInt(),
                channels = raw[1].toInt(),
                bitsPerSample = raw[2].toInt(),
                blockAlign = raw[3].toInt(),
                totalBlocks = raw[4],
                formatFlags = raw[5].toInt(),
                fileVersion = raw[6].toInt(),
                averageBitrate = raw[7].toInt(),
                lengthMs = raw[8].toInt(),
                bytesPerSample = raw[9].toInt(),
            )
            if (info.sampleRate <= 0 || info.channels <= 0 ||
                info.blockAlign <= 0 || info.totalBlocks <= 0
            ) {
                ApeBridge.nativeClose(handle)
                throw IOException("APE header is incomplete")
            }
            return ApeDecoder(handle, info)
        }
    }
}
