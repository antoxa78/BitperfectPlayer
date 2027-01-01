package com.antoxa78.bitperfectplayer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

class HttpSacdRandomAccessTest {

    private fun payload(size: Int = 10_000): ByteArray =
        ByteArray(size) { ((it * 37 + 11) % 251).toByte() }

    private fun serveRange(exchange: HttpExchange, data: ByteArray) {
        val range = exchange.requestHeaders.getFirst("Range")
        val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").matchEntire(it) }
        if (match == null) {
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
            return
        }
        val start = match.groupValues[1].toInt()
        val end = match.groupValues[2].toIntOrNull()?.coerceAtMost(data.lastIndex) ?: data.lastIndex
        if (start > data.lastIndex || end < start) {
            exchange.responseHeaders.add("Content-Range", "bytes */${data.size}")
            exchange.sendResponseHeaders(416, -1)
            exchange.close()
            return
        }
        val length = end - start + 1
        exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        exchange.sendResponseHeaders(206, length.toLong())
        exchange.responseBody.use { it.write(data, start, length) }
    }

    private fun withServer(
        rejectHead: Boolean,
        block: (String) -> Unit,
    ) {
        val data = payload()
        val headCalled = AtomicBoolean(false)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/track/album.ape") { exchange ->
            if (exchange.requestMethod == "HEAD") {
                headCalled.set(true)
                if (rejectHead) {
                    exchange.sendResponseHeaders(405, -1)
                    exchange.close()
                    return@createContext
                }
                exchange.responseHeaders.set("Content-Length", data.size.toString())
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            serveRange(exchange, data)
        }
        server.createContext("/redirect.ape") { exchange ->
            exchange.responseHeaders.add("Location", "/track/album.ape")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        try {
            block("$base/redirect.ape")
            assertTrue("HEAD should be attempted before range fallback", headCalled.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun readsByRangesAcrossCacheBoundariesAndFollowsRedirects() {
        val data = payload()
        withServer(rejectHead = false) { url ->
            val reader = HttpSacdRandomAccess(
                url, readAheadBytes = 64,
                connectTimeoutMs = 2_000, readTimeoutMs = 2_000,
            )
            try {
                assertEquals(data.size.toLong(), reader.length())

                val small = ByteArray(17)
                assertEquals(17, reader.read(5, small, small.size))
                assertArrayEquals(data.copyOfRange(5, 22), small)

                val large = ByteArray(200)
                assertEquals(200, reader.read(70, large, large.size))
                assertArrayEquals(data.copyOfRange(70, 270), large)

                val tail = ByteArray(10)
                assertEquals(5, reader.read(data.size - 5L, tail, tail.size))
                assertArrayEquals(data.copyOfRange(data.size - 5, data.size), tail.copyOf(5))

                assertEquals(0, reader.read(data.size.toLong(), tail, tail.size))
                assertEquals(0, reader.read(data.size + 500L, tail, tail.size))
            } finally {
                reader.close()
            }
        }
    }

    @Test
    fun fallsBackToRangeProbeWhenHeadIsRejected() {
        val data = payload()
        withServer(rejectHead = true) { url ->
            val reader = HttpSacdRandomAccess(
                url, readAheadBytes = 32,
                connectTimeoutMs = 2_000, readTimeoutMs = 2_000,
            )
            try {
                assertEquals(data.size.toLong(), reader.length())
                val head = ByteArray(16)
                assertEquals(16, reader.read(1_000, head, head.size))
                assertArrayEquals(data.copyOfRange(1_000, 1_016), head)
            } finally {
                reader.close()
            }
        }
    }
}
