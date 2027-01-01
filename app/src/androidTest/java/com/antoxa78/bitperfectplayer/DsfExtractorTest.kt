package com.antoxa78.bitperfectplayer

import androidx.media3.common.DataReader
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DsfExtractorTest {
    private fun header(channels: Int, block: Int, samples: Long, payloadSize: Long): ByteArray =
        ByteBuffer.allocate(92).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("DSD ".toByteArray()); putLong(28); putLong(92 + payloadSize); putLong(0)
            put("fmt ".toByteArray()); putLong(52); putInt(1); putInt(0)
            putInt(channels); putInt(channels); putInt(2822400); putInt(1)
            putLong(samples); putInt(block); putInt(0)
            put("data".toByteArray()); putLong(12 + payloadSize)
        }.array()

    private fun parse(bytes: ByteArray): DsdStreamInfo {
        val input = ByteBuffer.wrap(bytes)
        return DsdParser.parse(object : DsdByteSource {
            override val position: Long get() = input.position().toLong()
            override fun readFully(buf: ByteArray, off: Int, len: Int) { input.get(buf, off, len) }
            override fun skipFully(len: Long) { input.position(input.position() + len.toInt()) }
        })
    }

    @Test fun checksGroupDimensionsBeforeAllocating() {
        for (channels in 1..2) {
            val block = 131072 / channels
            assertEquals(block, parse(header(channels, block, 16, 131072)).blockSize)
            for (bad in listOf(-2, 0, 1, block + 2, Int.MAX_VALUE - 1)) {
                assertThrows(DsdFormatException::class.java) {
                    parse(header(channels, bad, 16, 0x100000000L))
                }
            }
        }
        assertThrows(DsdFormatException::class.java) { parse(header(0, 4096, 16, 8192)) }
        assertThrows(DsdFormatException::class.java) { parse(header(3, 4096, 16, 12288)) }
        assertThrows(DsdFormatException::class.java) { parse(header(2, 4096, Long.MAX_VALUE, 8192)) }
        assertThrows(DsdFormatException::class.java) { parse(header(2, 4096, 16, 8191)) }
    }

    @Test fun paddedGroupsProduceExpectedPcmAndDop() {
        val block = 4096
        val valid = block + 38
        for (channels in 1..2) {
            val interleaved = ByteArray(channels * valid) { (it * 19 + it / 17).toByte() }
            val planar = ByteArray(block * channels * 2) { 0x69 }
            for (i in 0 until valid) for (ch in 0 until channels) {
                val sample = interleaved[i * channels + ch].toInt() and 255
                planar[(i / block * channels + ch) * block + i % block] =
                    (Integer.reverse(sample) ushr 24).toByte()
            }
            val dsf = header(channels, block, valid * 8L, planar.size.toLong()) + planar
            val converter = SacdBridge.nativeDsdConvCreate(channels, 2822400, 0)
            assertNotEquals(0L, converter)
            val expected = try {
                SacdBridge.nativeDsdConvProcess(converter, interleaved, valid)!!
            } finally {
                SacdBridge.nativeDsdConvClose(converter)
            }
            assertEquals(valid / 2 * channels * 4, expected.size)
            assertArrayEquals(expected, extract(dsf, dop = false))
            if (channels == 2) {
                val dop = ByteArrayOutputStream()
                for (i in 0 until valid step 2) for (ch in 0 until channels) {
                    dop.write(interleaved[(i + 1) * channels + ch].toInt())
                    dop.write(interleaved[i * channels + ch].toInt())
                    dop.write(if (i % 4 == 0) 0x05 else 0xfa)
                }
                assertArrayEquals(dop.toByteArray(), extract(dsf, dop = true))
            }
        }
    }

    private fun extract(file: ByteArray, dop: Boolean): ByteArray {
        val stream = file.inputStream()
        val input = DefaultExtractorInput(DataReader(stream::read), 0, file.size.toLong())
        val bytes = ByteArrayOutputStream()
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun sampleData(data: ParsableByteArray, length: Int) {
                bytes.write(data.data, data.position, length)
                data.skipBytes(length)
            }
        }
        val extractor = DsdFileExtractor(dop)
        try {
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = track
                override fun endTracks() {}
                override fun seekMap(seekMap: SeekMap) {}
            })
            val position = PositionHolder()
            while (extractor.read(input, position) == Extractor.RESULT_CONTINUE) {}
            return bytes.toByteArray()
        } finally {
            extractor.release()
        }
    }
}
