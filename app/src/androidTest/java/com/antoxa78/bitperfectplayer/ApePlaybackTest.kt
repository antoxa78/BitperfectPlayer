package com.antoxa78.bitperfectplayer

import android.net.Uri
import androidx.media3.common.DataReader
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class ApePlaybackTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun copyAsset(name: String): File {
        val context = InstrumentationRegistry.getInstrumentation().context
        val file = folder.newFile(name)
        context.assets.open("ape/$name").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        return file
    }

    @Test
    fun decodesMonkeysAudioBitExactlyAndSeeksToBlocks() {
        val file = copyAsset("test16.ape")
        val reader = LocalSacdRandomAccess(file)
        val decoder = ApeDecoder.open(reader)
        try {
            assertEquals(44100, decoder.info.sampleRate)
            assertEquals(2, decoder.info.channels)
            assertEquals(16, decoder.info.bitsPerSample)
            assertEquals(4, decoder.info.blockAlign)
            assertEquals(88_200L, decoder.info.totalBlocks)

            val pcm = readAll(decoder)
            assertEquals(PCM_SHA256, sha256(pcm))
            assertEquals((decoder.info.totalBlocks * 4).toInt(), pcm.size)

            val collect = ByteArray(4096 * decoder.info.blockAlign)
            for (block in longArrayOf(0, 1, 999, 0, 70_000, 44_100, 88_199)) {
                decoder.seekToBlock(block)
                val bytes = decoder.readPcm(collect, 4096)
                assertTrue("no PCM after seeking to $block", bytes > 0)
                val expectedOffset = (block * decoder.info.blockAlign).toInt()
                val compareBytes = minOf(4096, bytes / decoder.info.blockAlign) * decoder.info.blockAlign
                assertArrayEquals(
                    pcm.copyOfRange(expectedOffset, expectedOffset + compareBytes),
                    collect.copyOfRange(0, compareBytes),
                )
            }
        } finally {
            decoder.close()
            reader.close()
        }
    }

    @Test
    fun repeatedRandomSeeksStayExact() {
        val file = copyAsset("test16.ape")
        val reader = LocalSacdRandomAccess(file)
        val decoder = ApeDecoder.open(reader)
        try {
            val pcm = readAll(decoder)
            val random = java.util.Random(424242L)
            val chunk = ByteArray(256 * decoder.info.blockAlign)
            repeat(40) {
                val block = random.nextInt(decoder.info.totalBlocks.toInt()).toLong()
                decoder.seekToBlock(block)
                val bytes = decoder.readPcm(chunk, 256)
                assertTrue("no PCM after random seek to $block", bytes > 0)
                val offset = (block * decoder.info.blockAlign).toInt()
                val compare = minOf(256, bytes / decoder.info.blockAlign) * decoder.info.blockAlign
                assertArrayEquals(
                    pcm.copyOfRange(offset, offset + compare),
                    chunk.copyOfRange(0, compare),
                )
            }
        } finally {
            decoder.close()
            reader.close()
        }
    }

    @Test
    fun decodes24BitAndReportsPackedPcm() {
        val file = copyAsset("test24.ape")
        val reader = LocalSacdRandomAccess(file)
        val decoder = ApeDecoder.open(reader)
        try {
            assertEquals(24, decoder.info.bitsPerSample)
            assertEquals(6, decoder.info.blockAlign)
            assertEquals(androidx.media3.common.C.ENCODING_PCM_24BIT, decoder.info.pcmEncoding)
            assertEquals(BIT_24_SHA256, sha256(readAll(decoder)))
        } finally {
            decoder.close()
            reader.close()
        }
    }

    @Test
    fun decodesMonoAndFloatApe() {
        val monoFile = copyAsset("mono16.ape")
        val monoReader = LocalSacdRandomAccess(monoFile)
        val mono = ApeDecoder.open(monoReader)
        try {
            assertEquals(1, mono.info.channels)
            assertEquals(2, mono.info.blockAlign)
            assertEquals(MONO_16_SHA256, sha256(readAll(mono)))
        } finally {
            mono.close()
            monoReader.close()
        }

        val floatFile = copyAsset("float32.ape")
        val floatReader = LocalSacdRandomAccess(floatFile)
        val float = ApeDecoder.open(floatReader)
        try {
            assertTrue(float.info.isFloat)
            assertEquals(32, float.info.bitsPerSample)
            assertEquals(androidx.media3.common.C.ENCODING_PCM_FLOAT, float.info.pcmEncoding)
            assertEquals(FLOAT_32_SHA256, sha256(readAll(float)))
        } finally {
            float.close()
            floatReader.close()
        }
    }

    @Test
    fun readsEmbeddedCoverArtWithoutChangingAudio() {
        val file = copyAsset("cover.ape")
        val reader = LocalSacdRandomAccess(file)
        val decoder = ApeDecoder.open(reader)
        try {
            val art = decoder.readCoverArt()
            assertNotNull("cover art was not exposed", art)
            assertEquals(MONO_16_SHA256, sha256(readAll(decoder)))
            assertArrayEquals(
                byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(), 0x0D, 0x0A, 0x1A, 0x0A),
                art!!.copyOfRange(0, 8),
            )
        } finally {
            decoder.close()
            reader.close()
        }
    }

    @Test
    fun aplLinkDecodesItsBlockRange() {
        val apeFile = copyAsset("test16.ape")
        val aplFile = copyAsset("test16.apl")
        val fullReader = LocalSacdRandomAccess(apeFile)
        val fullDecoder = ApeDecoder.open(fullReader)
        val fullPcm = try {
            readAll(fullDecoder)
        } finally {
            fullDecoder.close()
            fullReader.close()
        }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = ApeSupport.openInput(Uri.fromFile(aplFile).toString(), context)
        val rangeDecoder = ApeDecoder.open(input.access, input.startBlock, input.finishBlock)
        try {
            assertEquals(1_000L, rangeDecoder.info.totalBlocks)
            val rangePcm = readAll(rangeDecoder)
            assertArrayEquals(
                fullPcm.copyOfRange(1_000 * 4, 2_000 * 4),
                rangePcm,
            )
        } finally {
            rangeDecoder.close()
            input.access.close()
        }
    }

    @Test
    fun truncatedApeIsRejectedCleanly() {
        val source = copyAsset("test16.ape")
        val truncated = folder.newFile("truncated.ape")
        source.inputStream().use { input ->
            truncated.outputStream().use { output ->
                val head = ByteArray(64)
                val read = input.read(head)
                if (read > 0) output.write(head, 0, read)
            }
        }
        val reader = LocalSacdRandomAccess(truncated)
        try {
            try {
                ApeDecoder.open(reader).close()
                throw AssertionError("truncated APE was accepted")
            } catch (_: java.io.IOException) {
                // Expected: the SDK rejects a truncated header/seek table.
            }
        } finally {
            reader.close()
        }
    }

    @Test
    fun readsApeTagsThroughTheSameDecoder() {
        val file = copyAsset("test16.ape")
        val reader = LocalSacdRandomAccess(file)
        val decoder = ApeDecoder.open(reader)
        try {
            val tags = org.json.JSONObject(decoder.readTagsJson())
            assertEquals("Ape Test", tags.getString("title"))
            assertEquals("Test Artist", tags.getString("artist"))
            assertEquals("Test Album", tags.getString("album"))
            assertEquals(3, tags.getInt("track"))
            assertEquals(1, tags.getInt("disc"))
        } finally {
            decoder.close()
            reader.close()
        }
    }

    @Test
    fun extractorPublishesRawPcmAndSeeksByTime() {
        val file = copyAsset("test16.ape")
        val reader = LocalSacdRandomAccess(file)
        val extractor = ApeExtractor(reader)
        val output = PcmOutput()
        extractor.init(output)
        try {
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(NoOpInput, PositionHolder()))
            assertEquals(MimeTypes.AUDIO_RAW, output.mimeType)
            assertEquals(16, output.bitsPerSample)
            assertEquals(44100, output.sampleRate)
            assertEquals(2, output.channelCount)
            assertTrue(output.bytes.isNotEmpty())
            assertEquals(0L, output.timeUs)

            extractor.seek(0, 1_000_000L)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(NoOpInput, PositionHolder()))
            assertEquals(1_000_000L, output.timeUs)
            assertTrue(output.bytes.isNotEmpty())
        } finally {
            extractor.release()
            reader.close()
        }
    }

    @Test
    fun sourceFactoryRoutesAndClipsApeLikeCueTracks() {
        val file = copyAsset("test16.ape")
        val ds = androidx.media3.datasource.DataSource.Factory { PassthroughDataSource() }
        val factory = SacdMediaSourceFactory(
            DefaultMediaSourceFactory(ds),
            dataSourceFactory = ds,
        )
        val item = androidx.media3.common.MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setClippingConfiguration(
                androidx.media3.common.MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(100)
                    .setEndPositionMs(500)
                    .build()
            )
            .build()
        assertTrue(factory.createMediaSource(item) is
            androidx.media3.exoplayer.source.ClippingMediaSource)
    }

    private fun readAll(decoder: ApeDecoder): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(4096 * decoder.info.blockAlign)
        while (true) {
            val bytes = decoder.readPcm(chunk, 4096)
            assertTrue("decoder error", bytes >= 0)
            if (bytes == 0) break
            out.write(chunk, 0, bytes)
        }
        return out.toByteArray()
    }

    private fun sha256(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private class PcmOutput : ExtractorOutput, TrackOutput by DiscardingTrackOutput() {
        var bytes = ByteArray(0)
        var timeUs = -1L
        var mimeType: String? = null
        var sampleRate = 0
        var channelCount = 0
        var bitsPerSample = 0

        override fun track(id: Int, type: Int): TrackOutput = this
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
        override fun format(format: androidx.media3.common.Format) {
            mimeType = format.sampleMimeType
            sampleRate = format.sampleRate
            channelCount = format.channelCount
            bitsPerSample = when (format.pcmEncoding) {
                androidx.media3.common.C.ENCODING_PCM_8BIT -> 8
                androidx.media3.common.C.ENCODING_PCM_16BIT -> 16
                androidx.media3.common.C.ENCODING_PCM_24BIT -> 24
                else -> 32
            }
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            bytes = ByteArray(length).also { data.readBytes(it, 0, length) }
        }

        override fun sampleData(data: ParsableByteArray, length: Int) = sampleData(data, length, 0)

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            this.timeUs = timeUs
        }
    }

    private companion object {
        const val PCM_SHA256 = "3c1a04e34d8c1bc9ae320d070cbbd93b418e731e45a26c594454407f1dc87cbf"
        const val MONO_16_SHA256 = "eef05c701d3fdff3cd23f92927ed5bcbfbbe959c5eb350ff83b41edfdf42d3c6"
        const val BIT_24_SHA256 = "42c9c3e355fb91a3c8233a6a2676224298f5a5b9b84a617159fe0862fa8dead9"
        const val FLOAT_32_SHA256 = "ad1ecce887d4b4038e00a61bf8ae1676c6bbdc5f370d854bdfc35284ae649419"

        val NoOpInput = DefaultExtractorInput(
            DataReader { _, _, _ -> -1 },
            0,
            -1,
        )
    }
}
