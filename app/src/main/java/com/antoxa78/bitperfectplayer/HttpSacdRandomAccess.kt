package com.antoxa78.bitperfectplayer

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * [SacdRandomAccess] backed by an HTTP(S) URL using byte-range requests.
 *
 * DLNA casts and internet-hosted images arrive as http(s) URLs, while the
 * Monkey's Audio and WavPack extractors need random byte access. Reads are
 * served from a read-ahead buffer, so sequential decoding of a large image
 * does not turn every small native read into a separate HTTP request.
 */
internal class HttpSacdRandomAccess(
    uri: String,
    private val readAheadBytes: Int = DEFAULT_READ_AHEAD_BYTES,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) : SacdRandomAccess {

    private val initialUrl: URL = try {
        URL(uri)
    } catch (e: Exception) {
        throw IOException("Invalid HTTP source: $uri", e)
    }

    private val cache = ByteArray(readAheadBytes.coerceAtLeast(1))
    private var cacheStart = 0L
    private var cacheLength = 0
    private var totalLength = -1L
    private var closed = false

    @Synchronized
    override fun length(): Long {
        if (closed) throw IOException("HTTP reader is closed")
        if (totalLength < 0L) totalLength = fetchLength()
        return totalLength
    }

    @Synchronized
    override fun read(offset: Long, buffer: ByteArray, length: Int): Int {
        if (closed) throw IOException("HTTP reader is closed")
        if (offset < 0L || length < 0) {
            throw IOException("Invalid HTTP read offset/length: $offset/$length")
        }
        if (length == 0 || buffer.isEmpty()) return 0
        val total = length()
        if (offset >= total) return 0
        val remaining = (total - offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val wanted = minOf(length, buffer.size, remaining)
        if (wanted <= 0) return 0

        var done = 0
        while (done < wanted) {
            val position = offset + done
            if (cacheLength <= 0 || position < cacheStart ||
                position >= cacheStart + cacheLength
            ) {
                val fetch = minOf(readAheadBytes.toLong(), total - position)
                if (fetch <= 0L) break
                loadCache(position, fetch.toInt())
                if (cacheLength <= 0) break
            }
            val cacheOffset = (position - cacheStart).toInt()
            if (cacheOffset < 0 || cacheOffset >= cacheLength) break
            val copy = minOf(cacheLength - cacheOffset, wanted - done)
            System.arraycopy(cache, cacheOffset, buffer, done, copy)
            done += copy
        }
        return done
    }

    @Synchronized
    override fun close() {
        closed = true
        cacheStart = 0L
        cacheLength = 0
    }

    private fun fetchLength(): Long {
        // HEAD avoids transferring a body, but some simple HTTP servers reject
        // it; fall back to a one-byte range GET and read Content-Range.
        val head = open("HEAD", null)
        try {
            val code = head.responseCode
            if (code in 200..299) {
                val len = head.contentLengthLong
                if (len >= 0L) return len
            }
        } finally {
            head.disconnect()
        }
        val ranged = open("GET", "bytes=0-0")
        try {
            val code = ranged.responseCode
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                val total = parseContentRange(ranged.getHeaderField("Content-Range")).third
                if (total >= 0L) return total
            } else if (code == HttpURLConnection.HTTP_OK) {
                val len = ranged.contentLengthLong
                if (len >= 0L) return len
            } else if (code == 416) {
                return 0L
            } else {
                throw IOException("HTTP $code while probing $initialUrl")
            }
        } finally {
            try {
                ranged.inputStream.close()
            } catch (_: Exception) {
            }
            ranged.disconnect()
        }
        throw IOException("HTTP source has no Content-Length: $initialUrl")
    }

    private fun loadCache(offset: Long, want: Int) {
        if (want <= 0) {
            cacheStart = offset
            cacheLength = 0
            return
        }
        val fetch = minOf(want, cache.size)
        val conn = open("GET", "bytes=$offset-${offset + fetch - 1}")
        try {
            val code = conn.responseCode
            var skip = 0L
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                val range = parseContentRange(conn.getHeaderField("Content-Range"))
                val start = if (range.first >= 0L) range.first else offset
                if (start > offset) {
                    throw IOException("HTTP range starts at $start, wanted $offset")
                }
                skip = offset - start
                if (range.third >= 0L) totalLength = range.third
            } else if (code == HttpURLConnection.HTTP_OK) {
                if (offset > 0L) {
                    throw IOException("HTTP source does not support byte ranges: $initialUrl")
                }
            } else if (code == 416) {
                cacheStart = offset
                cacheLength = 0
                return
            } else {
                throw IOException("HTTP $code while reading $offset from $initialUrl")
            }

            val input = conn.inputStream
            try {
                if (skip > 0L) {
                    val scratch = ByteArray(8192)
                    var skipped = 0L
                    while (skipped < skip) {
                        val n = input.read(
                            scratch, 0,
                            minOf(scratch.size.toLong(), skip - skipped).toInt(),
                        )
                        if (n <= 0) break
                        skipped += n
                    }
                }
                var read = 0
                while (read < fetch) {
                    val n = input.read(cache, read, fetch - read)
                    if (n <= 0) break
                    read += n
                }
                cacheStart = offset
                cacheLength = read
            } finally {
                try {
                    input.close()
                } catch (_: Exception) {
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(method: String, range: String?): HttpURLConnection {
        var current = initialUrl
        var hop = 0
        while (hop <= MAX_REDIRECTS) {
            val conn = current.openConnection() as? HttpURLConnection
                ?: throw IOException("Unsupported HTTP URL: $current")
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.useCaches = false
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) conn.setRequestProperty("Range", range)
            conn.connect()
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 ||
                code == 307 || code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("HTTP $code redirect without Location")
                }
                val next = URL(current, location)
                val scheme = next.protocol.lowercase()
                if (scheme != "http" && scheme != "https") {
                    throw IOException("Unsupported redirect scheme: $next")
                }
                current = next
                hop++
                continue
            }
            return conn
        }
        throw IOException("Too many HTTP redirects for $initialUrl")
    }

    private fun parseContentRange(value: String?): Triple<Long, Long, Long> {
        val match = CONTENT_RANGE.matchEntire(value?.trim().orEmpty())
            ?: return Triple(-1L, -1L, -1L)
        val start = match.groupValues[1].toLongOrNull() ?: -1L
        val end = match.groupValues[2].toLongOrNull() ?: -1L
        val total = if (match.groupValues[3] == "*") {
            -1L
        } else {
            match.groupValues[3].toLongOrNull() ?: -1L
        }
        return Triple(start, end, total)
    }

    companion object {
        private const val DEFAULT_READ_AHEAD_BYTES = 256 * 1024
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        private const val DEFAULT_READ_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 5
        private val CONTENT_RANGE = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""")
    }
}
