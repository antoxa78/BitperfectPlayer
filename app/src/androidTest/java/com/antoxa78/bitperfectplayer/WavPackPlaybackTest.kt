package com.antoxa78.bitperfectplayer

import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.common.DataReader
import androidx.media3.common.MediaItem
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.beatofthedrum.wvcodec.WavpackConfig
import com.beatofthedrum.wvcodec.WavpackContext
import com.beatofthedrum.wvcodec.WavpackUtils
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavPackPlaybackTest {
    @get:Rule val folder = TemporaryFolder()

    private fun slice(file: File, offset: Long, size: Long): ContentResolverRandomAccess =
        ContentResolverRandomAccess(AssetFileDescriptor(
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), offset, size
        ))

    @Test fun documentReadsStayWithinTheAsset() {
        val file = folder.newFile()
        file.writeBytes(byteArrayOf(99, 10, 20, 30, 88, 77))
        val reader = slice(file, 1, 3)
        try {
            val buffer = ByteArray(7)
            assertEquals(3L, reader.length())
            assertEquals(2, reader.read(1, buffer, buffer.size))
            assertArrayEquals(byteArrayOf(20, 30, 0, 0, 0, 0, 0), buffer)
            assertEquals(0, reader.read(3, buffer, 2))
            assertEquals(0, reader.read(Long.MAX_VALUE, buffer, 1))
            assertEquals(1, reader.read(0, buffer, 1))
            assertEquals(10, buffer[0].toInt())
        } finally {
            reader.close()
        }
        val wholeFile = slice(file, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        try {
            val byte = ByteArray(1)
            assertEquals(1, wholeFile.read(5, byte, 1))
            assertEquals(77, byte[0].toInt())
            assertEquals(0, wholeFile.read(6, byte, 1))
        } finally {
            wholeFile.close()
        }
    }

    @Test fun queuingSourcesDoesNotRetainDescriptors() {
        val file = folder.newFile("queued.wv")
        val ds = DataSource.Factory { WavPackPassthroughDataSource() }
        val factory = SacdMediaSourceFactory(DefaultMediaSourceFactory(ds), dataSourceFactory = ds)
        val item = MediaItem.fromUri(Uri.fromFile(file))
        fun descriptors() = File("/proc/self/fd").listFiles()!!.count {
            val target = runCatching { android.system.Os.readlink(it.path) }.getOrNull()
            target != null && runCatching {
                // /proc/self/fd may resolve /data/user/0/... to /data/data/...
                File(target).canonicalPath == file.canonicalPath
            }.getOrDefault(false)
        }
        file.inputStream().use { assertEquals(1, descriptors()) }
        val sources = List(128) { factory.createMediaSource(item) }
        assertEquals(0, descriptors())
        assertEquals(128, sources.size)
    }

    @Test fun loaderRetriesOpenReusesReaderAndSeeksToExactPcm() {
        val frames = 24000
        val samples = LongArray(frames) { ((it * 257) % 65536 - 32768).toLong() }
        val packed = ByteArrayOutputStream()
        val encoder = WavpackContext().apply { outfile = packed }
        val config = WavpackConfig().apply {
            bits_per_sample = 16
            bytes_per_sample = 2
            num_channels = 1
            sample_rate = 8000
        }
        check(WavpackUtils.WavpackSetConfiguration(encoder, config, frames.toLong()) != 0)
        check(WavpackUtils.WavpackPackInit(encoder) != 0)
        check(WavpackUtils.WavpackPackSamples(encoder, samples.copyOf(), frames.toLong()) != 0)
        check(WavpackUtils.WavpackFlushSamples(encoder) != 0)
        val file = folder.newFile()
        file.outputStream().use { it.write(ByteArray(17)); packed.writeTo(it); it.write(ByteArray(90)) }
        var attempts = 0
        var closes = 0
        val loader = WavPackProgressiveMediaExtractor {
            if (++attempts == 1) throw IOException("provider unavailable")
            val reader = slice(file, 17, packed.size().toLong())
            object : SacdRandomAccess by reader {
                override fun close() { closes++; reader.close() }
            }
        }
        val output = PcmOutput()
        fun init() = loader.init(DataReader { _, _, _ -> -1 }, Uri.fromFile(file), emptyMap(), 0, -1, output)
        try {
            assertEquals(0, attempts)
            try { init(); fail("Expected the first open to fail") } catch (_: IOException) {}
            init()
            for (frame in listOf(5, 16403, 0, 23789, 8192)) {
                init() // Media3 calls init again when a seek starts a new load.
                val timeUs = frame * 125L
                loader.seek(0, timeUs)
                assertEquals(Extractor.RESULT_CONTINUE, loader.read(PositionHolder()))
                assertEquals(timeUs, output.timeUs)
                val pcm = ByteBuffer.wrap(output.bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                assertTrue(pcm.remaining() > 0)
                for (i in 0 until pcm.remaining()) assertEquals(samples[frame + i], pcm[i].toLong())
            }
            assertEquals(2, attempts)
        } finally {
            loader.release()
            loader.release()
        }
        assertEquals(1, closes)
    }

    private class PcmOutput : ExtractorOutput, TrackOutput by DiscardingTrackOutput() {
        var bytes = ByteArray(0)
        var timeUs = -1L
        override fun track(id: Int, type: Int): TrackOutput = this
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            bytes = ByteArray(length).also { data.readBytes(it, 0, length) }
        }
        override fun sampleData(data: ParsableByteArray, length: Int) = sampleData(data, length, 0)
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            this.timeUs = timeUs
        }
    }
}
