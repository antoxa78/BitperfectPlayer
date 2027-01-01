package com.antoxa78.bitperfectplayer

/**
 * JNI bridge to the vendored Monkey's Audio decoder (libbitperfectplayer.so).
 *
 * The decoder reads through a [SacdRandomAccess], so [nativeOpen] receives the
 * same reader used by the local, SMB and content:// backends.
 */
internal object ApeBridge {
    init {
        System.loadLibrary("bitperfectplayer")
    }

    external fun nativeOpen(reader: SacdRandomAccess, startBlock: Long, finishBlock: Long): Long

    /** Returns [sampleRate, channels, bitsPerSample, blockAlign, totalBlocks,
     *  formatFlags, fileVersion, averageBitrate, lengthMs, bytesPerSample]. */
    external fun nativeInfo(handle: Long): LongArray

    /** Decodes up to [blocks] interleaved PCM blocks into [out]. Returns bytes
     *  written, 0 at end of stream, or -1 on a decode/read error. */
    external fun nativeReadPcm(handle: Long, out: ByteArray, blocks: Int): Int

    /** Seeks to an absolute block (sample frame). Returns 0 on success. */
    external fun nativeSeek(handle: Long, block: Long): Int

    external fun nativeClose(handle: Long)

    /** APEv2/ID3 fields as a small JSON object, or "{}" when untagged. */
    external fun nativeReadTags(handle: Long): String

    /** Embedded APEv2 "Cover Art (front)" image bytes, or null. */
    external fun nativeReadCoverArt(handle: Long): ByteArray?
}
