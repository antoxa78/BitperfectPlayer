package com.antoxa78.bitperfectplayer

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.IOException

/**
 * Media3 [Extractor] for Monkey's Audio (`.ape` / `.mac`).
 *
 * Media3 has no APE extractor or decoder. The vendored Monkey's Audio SDK in
 * `third_party/mac` decodes through a [SacdRandomAccess], and this extractor
 * republishes its PCM as `audio/raw`, so APE follows the same audio pipeline as
 * FLAC/WAV and the bit-perfect sink.
 *
 * APE frames are independently seekable through the SDK's seek table. Like the
 * WavPack path, seeking is expressed as a block (sample-frame) offset; Media3's
 * byte position is deliberately ignored.
 */
@OptIn(UnstableApi::class)
internal class ApeExtractor(
    private val access: SacdRandomAccess,
    private val startBlock: Long = -1L,
    private val finishBlock: Long = -1L,
) : Extractor {

    private var output: ExtractorOutput? = null
    private var trackOutput: TrackOutput? = null
    private var decoder: ApeDecoder? = null
    private var info: ApeDecoder.Info? = null
    private var pcmBuf = ByteArray(0)
    private var tracksPublished = false

    /** Absolute block (sample-frame) that the next decoded sample belongs to. */
    private var nextBlock = 0L

    /** A seek requested before the decoder was open, in microseconds. */
    private var pendingSeekUs = -1L

    @Volatile
    private var lastReadBytes = 0

    override fun sniff(input: ExtractorInput): Boolean {
        val head = ByteArray(4)
        if (access.read(0L, head, 4) < 4) return false
        return head[0] == 'M'.code.toByte() &&
            head[1] == 'A'.code.toByte() &&
            head[2] == 'C'.code.toByte() &&
            (head[3] == ' '.code.toByte() || head[3] == 'F'.code.toByte())
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        lastReadBytes = 0
        if (decoder == null) openDecoder()
        if (!tracksPublished) publishTracks()
        val dec = decoder ?: return Extractor.RESULT_END_OF_INPUT
        val audio = info ?: return Extractor.RESULT_END_OF_INPUT
        val track = trackOutput ?: return Extractor.RESULT_END_OF_INPUT

        applyPendingSeek(dec, audio)

        val blocksRequested = pcmBuf.size / audio.blockAlign
        if (blocksRequested <= 0) return Extractor.RESULT_END_OF_INPUT
        val bytes = dec.readPcm(pcmBuf, blocksRequested)
        if (bytes < 0) throw IOException("Monkey's Audio decode failed")
        if (bytes == 0) return Extractor.RESULT_END_OF_INPUT

        val size = (bytes / audio.blockAlign) * audio.blockAlign
        if (size <= 0) return Extractor.RESULT_CONTINUE

        val timeUs = if (audio.sampleRate > 0) {
            nextBlock * 1_000_000L / audio.sampleRate
        } else {
            0L
        }
        track.sampleData(ParsableByteArray(pcmBuf, size), size)
        // Raw PCM is all-sync; without KEY_FRAME the sample queue drops it.
        track.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, size, 0, null)
        nextBlock += size / audio.blockAlign
        lastReadBytes = size
        return Extractor.RESULT_CONTINUE
    }

    override fun seek(position: Long, timeUs: Long) {
        // The byte position is meaningless here: all I/O goes through `access`.
        pendingSeekUs = timeUs.coerceAtLeast(0L)
    }

    override fun release() {
        decoder?.close()
        decoder = null
        info = null
        output = null
        trackOutput = null
        tracksPublished = false
        pendingSeekUs = -1L
        nextBlock = 0L
        pcmBuf = ByteArray(0)
        lastReadBytes = 0
    }

    /** Bytes produced by the most recent [read]; consumed by the media-extractor wrapper. */
    fun takeLastReadBytes(): Int {
        val produced = lastReadBytes
        lastReadBytes = 0
        return produced
    }

    private fun openDecoder() {
        val opened = ApeDecoder.open(access, startBlock, finishBlock)
        decoder = opened
        info = opened.info
        pcmBuf = ByteArray(CHUNK_BLOCKS * opened.info.blockAlign)
    }

    private fun applyPendingSeek(dec: ApeDecoder, audio: ApeDecoder.Info) {
        val timeUs = pendingSeekUs
        if (timeUs < 0) return
        val target = (timeUs * audio.sampleRate / 1_000_000L)
            .coerceIn(0L, audio.totalBlocks)
        dec.seekToBlock(target)
        nextBlock = target
        pendingSeekUs = -1L
    }

    private fun publishTracks() {
        val out = output ?: return
        val audio = info ?: return
        val track = out.track(0, C.TRACK_TYPE_AUDIO)
        val label = buildString {
            append("Monkey's Audio ")
            if (audio.isFloat) append("float") else append("${audio.bitsPerSample}-bit")
        }
        track.format(
            Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(audio.pcmEncoding)
                .setSampleRate(audio.sampleRate)
                .setChannelCount(audio.channels)
                .setAverageBitrate(if (audio.averageBitrate > 0) audio.averageBitrate * 1000 else Format.NO_VALUE)
                .setLabel(label)
                .build()
        )
        trackOutput = track
        out.seekMap(object : SeekMap {
            override fun isSeekable(): Boolean = audio.totalBlocks > 0
            override fun getDurationUs(): Long = audio.durationUs
            override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                // Position is irrelevant because the extractor owns its I/O.
                // Keep the requested time so Media3's timeline stays accurate.
                val clamped = timeUs.coerceIn(0L, audio.durationUs)
                return SeekMap.SeekPoints(SeekPoint(clamped, 0L))
            }
        })
        out.endTracks()
        tracksPublished = true
    }

    companion object {
        private const val CHUNK_BLOCKS = 4096

        fun isApeUri(uriString: String?): Boolean {
            val s = uriString?.substringBefore('?')?.lowercase() ?: return false
            return s.endsWith(".ape") || s.endsWith(".mac") || s.endsWith(".apl")
        }

        fun isApeLinkUri(uriString: String?): Boolean {
            val s = uriString?.substringBefore('?')?.lowercase() ?: return false
            return s.endsWith(".apl")
        }
    }
}

/**
 * [ProgressiveMediaExtractor] wrapper for [ApeExtractor].
 *
 * The extractor decodes through its own seekable [SacdRandomAccess] and never
 * consumes the pass-through [androidx.media3.datasource.DataSource]. Media3's
 * loader only closes its throttle once `currentInputPosition` advances, so this
 * wrapper reports the produced bytes just like the WavPack/SACD wrappers.
 */
@OptIn(UnstableApi::class)
internal class ApeProgressiveMediaExtractor(
    private val openInput: () -> ApeInput,
) : ProgressiveMediaExtractor {

    private var source: ApeInput? = null
    private var extractor: ApeExtractor? = null
    private var input: ExtractorInput? = null
    private var inputPosition = 0L
    private var released = false

    override fun init(
        dataReader: DataReader,
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        position: Long,
        length: Long,
        output: ExtractorOutput,
    ) {
        check(!released)
        input = DefaultExtractorInput(dataReader, position, length)
        inputPosition = position
        if (extractor == null) {
            val opened = source ?: openInput().also { source = it }
            extractor = ApeExtractor(
                opened.access,
                opened.startBlock,
                opened.finishBlock,
            ).also { it.init(output) }
        }
    }

    override fun release() {
        if (released) return
        released = true
        extractor?.release()
        extractor = null
        input = null
        try {
            source?.access?.close()
        } catch (_: Exception) {
        }
        source = null
    }

    override fun disableSeekingOnMp3Streams() {
        // Not applicable: APE output is decoded PCM, not demuxed MP3.
    }

    override fun getCurrentInputPosition(): Long = inputPosition

    override fun seek(position: Long, seekTimeUs: Long) {
        inputPosition = position
        extractor?.seek(position, seekTimeUs)
    }

    override fun read(positionHolder: PositionHolder): Int {
        val e = extractor ?: return Extractor.RESULT_END_OF_INPUT
        val i = input ?: return Extractor.RESULT_END_OF_INPUT
        val result = e.read(i, positionHolder)
        val produced = e.takeLastReadBytes()
        if (produced > 0) inputPosition += produced
        return result
    }
}
