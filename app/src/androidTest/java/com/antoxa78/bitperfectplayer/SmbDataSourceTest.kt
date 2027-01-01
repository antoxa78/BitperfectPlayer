package com.antoxa78.bitperfectplayer

import androidx.media3.common.C
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import jcifs.SmbRandomAccess
import jcifs.smb.SmbException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class SmbDataSourceTest {
    private class FileHandle(val bytes: ByteArray) {
        var failLength = false
        var failSeek = false
        var earlyEnd = false
        var closes = 0
        private var position = 0
        val raf = Proxy.newProxyInstance(
            SmbRandomAccess::class.java.classLoader, arrayOf(SmbRandomAccess::class.java)
        ) { _, method, args ->
            check(closes == 0) { "Used a closed handle" }
            when (method.name) {
                "length" -> if (failLength) throw SmbException("length failed") else bytes.size.toLong()
                "seek" -> {
                    if (failSeek) throw IllegalStateException("seek failed")
                    position = (args[0] as Long).toInt()
                    null
                }
                "read" -> {
                    val count = minOf(args[2] as Int, bytes.size - position)
                    if (earlyEnd || count <= 0) -1 else {
                        bytes.copyInto(args[0] as ByteArray, args[1] as Int, position, position + count)
                        position += count
                        count
                    }
                }
                "close" -> { closes++; null }
                else -> error("Unexpected operation: ${method.name}")
            }
        } as SmbRandomAccess
    }

    private fun spec(key: String, position: Long = 0, length: Long = C.LENGTH_UNSET.toLong()) =
        DataSpec.Builder().setUri(key).setPosition(position).setLength(length).build()

    @Test fun prematureEofDiscardsTheHandleAndAllowsResume() {
        val key = "smb://fixture/share/truncated"
        val broken = FileHandle(byteArrayOf(10, 11, 12)).apply { earlyEnd = true }
        val fresh = FileHandle(byteArrayOf(10, 11, 12))
        val handles = listOf(broken, fresh).iterator()
        val source = SmbDataSource { handles.next().raf }
        val buf = ByteArray(2)
        try {
            source.open(spec(key, 1))
            assertThrows(java.io.EOFException::class.java) { source.read(buf, 0, 2) }
            source.close()
            assertEquals(1, broken.closes)
            source.open(spec(key, 1))
            assertEquals(2, source.read(buf, 0, 2))
            assertArrayEquals(byteArrayOf(11, 12), buf)
        } finally {
            source.close()
            SmbHandleCache.take(key)?.raf?.close()
        }
    }

    @Test fun failedLengthClosesBeforeOpenReturns() {
        val key = "smb://fixture/share/length"
        val file = FileHandle(byteArrayOf()).apply { failLength = true }
        val source = SmbDataSource { file.raf }
        assertThrows(IOException::class.java) { source.open(spec(key)) }
        assertEquals(1, file.closes)
        assertNull(source.uri)
        source.close()
        assertNull(SmbHandleCache.take(key))
    }

    @Test fun failedCachedSeekAndFailedReplacementCloseBothHandles() {
        val key = "smb://fixture/share/retry"
        val first = FileHandle(byteArrayOf(1))
        val second = FileHandle(byteArrayOf(1)).apply { failSeek = true }
        val handles = listOf(first, second).iterator()
        val source = SmbDataSource { handles.next().raf }
        source.open(spec(key))
        source.close()
        first.failSeek = true
        assertThrows(IOException::class.java) { source.open(spec(key)) }
        assertEquals(1, first.closes)
        assertEquals(1, second.closes)
        source.close()
        assertNull(SmbHandleCache.take(key))
    }

    @Test fun emptyAndPastEndAreDistinct() {
        val key = "smb://fixture/share/empty"
        val source = SmbDataSource { FileHandle(byteArrayOf()).raf }
        assertEquals(0L, source.open(spec(key)))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
        source.close()
        for (length in listOf(C.LENGTH_UNSET.toLong(), 1L)) {
            val error = assertThrows(IOException::class.java) { source.open(spec(key, 1, length)) }
            assertTrue(DataSourceException.isCausedByPositionOutOfRange(error))
            source.close()
        }
    }

    @Test fun boundedRequestsReportRequestedLengthAndReadAvailableBytes() {
        val key = "smb://fixture/share/audio"
        val file = FileHandle(byteArrayOf(10, 11, 12, 13))
        var opens = 0
        val source = SmbDataSource { opens++; file.raf }
        val buf = ByteArray(8)
        try {
            assertEquals(7L, source.open(spec(key, 2, 7)))
            assertEquals(1, source.read(buf, 0, 1))
            assertEquals(1, source.read(buf, 1, 7))
            assertArrayEquals(byteArrayOf(12, 13), buf.copyOf(2))
            assertEquals(C.RESULT_END_OF_INPUT, source.read(buf, 0, 1))
            source.close()
            assertEquals(0L, source.open(spec(key, 4)))
            assertEquals(C.RESULT_END_OF_INPUT, source.read(buf, 0, 1))
            source.close()
            assertEquals(3L, source.open(spec(key, 1)))
            assertEquals(3, source.read(buf, 0, buf.size))
            assertArrayEquals(byteArrayOf(11, 12, 13), buf.copyOf(3))
            assertEquals(1, opens)
        } finally {
            source.close()
            SmbHandleCache.take(key)?.raf?.close()
        }
        assertEquals(1, file.closes)
    }
}
