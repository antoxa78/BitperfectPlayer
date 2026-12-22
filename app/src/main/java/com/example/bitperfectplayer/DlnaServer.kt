package com.example.bitperfectplayer

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Stable UPnP identity (persisted UDN) and friendly name derived from the TV model. */
object DlnaIdentity {
    private const val PREFS = "AppSettings"
    private const val KEY_UDN = "dlna_udn"

    @Synchronized
    fun udn(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_UDN, null)?.takeIf { it.startsWith("uuid:") }?.let { return it }
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) {
            null
        }
        val uuid = if (!androidId.isNullOrBlank()) {
            UUID.nameUUIDFromBytes("bitperfect-player:${context.packageName}:$androidId".toByteArray(Charsets.UTF_8))
        } else {
            UUID.randomUUID()
        }
        val value = "uuid:$uuid"
        prefs.edit().putString(KEY_UDN, value).apply()
        return value
    }

    fun friendlyName(context: Context): String {
        val model = try { Build.MODEL?.trim().orEmpty() } catch (_: Exception) { "" }
        val base = if (model.isEmpty() || model.equals("unknown", ignoreCase = true)) {
            "Bitperfect Player"
        } else {
            "Bitperfect Player (${model.take(32)})"
        }
        return base.take(64)
    }
}

/**
 * Embedded DLNA/UPnP MediaRenderer (DMR).
 *
 * Serves the device/service descriptions and SOAP control endpoints over HTTP,
 * answers SSDP M-SEARCH / sends alive+byebye NOTIFY packets so phones and PCs
 * (BubbleUPnP, VLC, mconnect, Windows cast, ...) discover the player, and
 * delivers GENA LastChange events so their now-playing screens track playback.
 *
 * All player access goes through [DlnaTransport], which hops to the main thread
 * in PlaybackService; no request handler touches ExoPlayer or the audio chain
 * directly.
 */
class DlnaServer(context: Context, private val transport: DlnaTransport) {

    companion object {
        private const val TAG = "DlnaServer"
        const val KEY_ENABLED = "dlna_enabled"
        const val KEY_PORT = "dlna_port"
        const val DEFAULT_PORT = 49494

        private const val XML_CONTENT_TYPE = "text/xml; charset=\"utf-8\""
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 1024 * 1024
        private const val CLIENT_TIMEOUT_MS = 5_000
        private const val EVENT_DEBOUNCE_MS = 80L
        private const val MAX_SUBSCRIPTIONS = 64
        private const val SUBSCRIPTION_TIMEOUT_SECONDS = 1800

        private val MUTATING_ACTIONS = setOf(
            "SetAVTransportURI", "SetNextAVTransportURI", "Play", "Pause", "Stop", "Seek", "SetPlayMode",
            "SetMute", "SetVolume", "SelectPreset"
        )

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true)

        fun getConfiguredPort(context: Context): Int =
            context.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
                .getInt(KEY_PORT, DEFAULT_PORT)
                .coerceIn(1024, 65535)
    }

    private val appContext = context.applicationContext
    val requestedPort = getConfiguredPort(appContext)
    private val udn = DlnaIdentity.udn(appContext)
    private val friendlyName = DlnaIdentity.friendlyName(appContext)
    private val modelName = "Bitperfect Player"
    private val modelNumber = BuildConfig.VERSION_NAME.take(32)
    private val serverString = "Android/${Build.VERSION.RELEASE} UPnP/1.0 BitperfectPlayer/${BuildConfig.VERSION_NAME}"
    private val bootId = ((System.currentTimeMillis() / 1000L) and 0x7fffffffL).toInt()
    private val dispatcher = DlnaSoapDispatcher(transport)

    private val deviceXml = DlnaProtocol.deviceDescriptionXml(
        udn = udn,
        friendlyName = friendlyName,
        modelName = modelName,
        modelNumber = modelNumber
    )
    private val scpdXml = DlnaProtocol.DlnaService.values().associateWith { DlnaProtocol.scpdXml(it) }

    private val stateLock = Any()
    private val subLock = Any()
    @Volatile private var running = false
    @Volatile private var boundPort = 0
    @Volatile var bindFailed = false
        private set

    private var serverSocket: ServerSocket? = null
    private var ssdp: SsdpEngine? = null

    private val clients = ThreadPoolExecutor(
        0, 16, 30L, TimeUnit.SECONDS, SynchronousQueue(),
        daemonThreadFactory("dlna-http-client")
    )
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(daemonThreadFactory("dlna-events"))
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val subscriptions = HashMap<String, Subscription>()
    private val eventDispatchScheduled = AtomicBoolean(false)
    // Touched only on the single scheduler thread.
    private var lastAvtEvent: String? = null
    private var lastRcsEvent: String? = null

    fun getPort(): Int = boundPort

    fun getSubscriptionCount(): Int = synchronized(subLock) {
        pruneExpiredLocked()
        subscriptions.size
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    fun start() {
        synchronized(stateLock) {
            if (running) return
            running = true
            bindFailed = false
        }
        Thread({ runHttpServer() }, "dlna-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val engine: SsdpEngine?
        val socket: ServerSocket?
        synchronized(stateLock) {
            running = false
            socket = serverSocket
            serverSocket = null
            engine = ssdp
            ssdp = null
            boundPort = 0
            bindFailed = false
        }
        try { engine?.stop() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        clients.shutdownNow()
        synchronized(subLock) { subscriptions.clear() }
        scheduler.shutdownNow()
        try { okHttp.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        try { okHttp.connectionPool.evictAll() } catch (_: Exception) {}
        Log.i(TAG, "DLNA renderer stopped")
    }

    private fun runHttpServer() {
        val port = requestedPort
        var ss: ServerSocket? = null
        for (attempt in 1..3) {
            if (!running) return
            val candidate = ServerSocket()
            try {
                candidate.reuseAddress = true
                candidate.bind(InetSocketAddress(port), 16)
                ss = candidate
                break
            } catch (e: Exception) {
                try { candidate.close() } catch (_: Exception) {}
                Log.w(TAG, "HTTP bind attempt $attempt failed on $port: ${e.message}")
                if (attempt < 3) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { return }
                }
            }
        }
        if (ss == null) {
            synchronized(stateLock) {
                if (running) {
                    running = false
                    bindFailed = true
                }
            }
            Log.e(TAG, "DLNA renderer disabled: cannot bind port $port")
            return
        }

        val engine = synchronized(stateLock) {
            if (!running) {
                try { ss.close() } catch (_: Exception) {}
                null
            } else {
                serverSocket = ss
                boundPort = port
                SsdpEngine(port).also { ssdp = it }
            }
        } ?: return

        Log.i(TAG, "DLNA renderer \"$friendlyName\" listening on $port ($udn)")
        try {
            engine.start()
        } catch (e: Exception) {
            Log.w(TAG, "SSDP start failed: ${e.message}")
        }

        try {
            while (running) {
                val client = try { ss.accept() } catch (_: Exception) { break }
                try {
                    clients.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    closeQuietly(client)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "HTTP accept loop ended: ${e.message}")
        }
    }

    // ── Events ───────────────────────────────────────────────────────────────

    /** Called whenever playback state, item, volume, mute or play mode changes. */
    fun notifyTransportChanged() {
        if (!running) return
        if (eventDispatchScheduled.compareAndSet(false, true)) {
            try {
                scheduler.schedule({
                    eventDispatchScheduled.set(false)
                    dispatchChangedEvents()
                }, EVENT_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                eventDispatchScheduled.set(false)
            }
        }
    }

    private class Subscription(
        val sid: String,
        val service: DlnaProtocol.DlnaService,
        val callback: String,
        @Volatile var expiresAtMs: Long,
        val timeoutSeconds: Int,
        var seq: Int = 0
    )

    private fun pruneExpiredLocked(now: Long = System.currentTimeMillis()) {
        val iterator = subscriptions.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMs <= now) iterator.remove()
        }
    }

    private fun subscribersFor(service: DlnaProtocol.DlnaService): List<Subscription> = synchronized(subLock) {
        pruneExpiredLocked()
        subscriptions.values.filter { it.service == service }
    }

    private fun dispatchChangedEvents() {
        if (!running || boundPort == 0) return
        val avtSubs = subscribersFor(DlnaProtocol.DlnaService.AV_TRANSPORT)
        val rcsSubs = subscribersFor(DlnaProtocol.DlnaService.RENDERING_CONTROL)
        if (avtSubs.isEmpty() && rcsSubs.isEmpty()) return
        val snapshot = try {
            transport.snapshot()
        } catch (t: Throwable) {
            Log.w(TAG, "Event snapshot failed: ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        if (avtSubs.isNotEmpty()) {
            val lastChange = DlnaProtocol.avTransportLastChange(snapshot)
            if (lastChange != lastAvtEvent) {
                lastAvtEvent = lastChange
                for (sub in avtSubs) {
                    sendEventNotification(sub, mapOf("LastChange" to lastChange))
                }
            }
        }
        if (rcsSubs.isNotEmpty()) {
            val lastChange = DlnaProtocol.renderingControlLastChange(snapshot)
            if (lastChange != lastRcsEvent) {
                lastRcsEvent = lastChange
                for (sub in rcsSubs) {
                    sendEventNotification(sub, mapOf("LastChange" to lastChange))
                }
            }
        }
    }

    private fun buildEventProperties(service: DlnaProtocol.DlnaService): Map<String, String>? =
        when (service) {
            DlnaProtocol.DlnaService.CONNECTION_MANAGER -> DlnaProtocol.connectionManagerProperties()
            DlnaProtocol.DlnaService.AV_TRANSPORT -> {
                val snapshot = transport.snapshot()
                mapOf("LastChange" to DlnaProtocol.avTransportLastChange(snapshot))
            }
            DlnaProtocol.DlnaService.RENDERING_CONTROL -> {
                val snapshot = transport.snapshot()
                mapOf("LastChange" to DlnaProtocol.renderingControlLastChange(snapshot))
            }
        }

    private fun sendEventNotification(sub: Subscription, properties: Map<String, String>) {
        val seq = synchronized(subLock) {
            if (subscriptions[sub.sid] !== sub) return
            val current = sub.seq
            sub.seq = current + 1
            current
        }
        val body = DlnaProtocol.propertysetXml(properties).toByteArray(Charsets.UTF_8)
        val request = try {
            Request.Builder()
                .url(sub.callback)
                .header("NT", "upnp:event")
                .header("NTS", "upnp:propchange")
                .header("SID", sub.sid)
                .header("SEQ", seq.toString())
                .header("CACHE-CONTROL", "max-age=${DlnaProtocol.MAX_AGE_SECONDS}")
                .header("USER-AGENT", serverString)
                .method("NOTIFY", body.toRequestBody("text/xml; charset=utf-8".toMediaType()))
                .build()
        } catch (e: Exception) {
            Log.d(TAG, "Event request invalid: ${e.message}")
            return
        }
        try {
            okHttp.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    Log.d(TAG, "Event NOTIFY failed: ${e.message}")
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (it.code == 412 || it.code == 400) removeSubscription(sub.sid)
                    }
                }
            })
        } catch (e: Exception) {
            Log.d(TAG, "Event NOTIFY failed to start: ${e.message}")
        }
    }

    private fun removeSubscription(sid: String) {
        synchronized(subLock) { subscriptions.remove(sid) }
    }

    private fun scheduleEvent(block: () -> Unit) {
        try {
            scheduler.execute(block)
        } catch (_: RejectedExecutionException) {
        }
    }

    // ── HTTP requests ────────────────────────────────────────────────────────

    private class HttpError(val status: Int, val reason: String) : Exception(reason)

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private data class HttpResponse(
        val status: Int,
        val reason: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        val sendBody: Boolean = true
    )

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = CLIENT_TIMEOUT_MS
            try { socket.tcpNoDelay = true } catch (_: Exception) {}
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val request = readRequest(input) ?: return
            val response = try {
                route(request)
            } catch (e: HttpError) {
                plainResponse(e.status, e.reason)
            } catch (e: Exception) {
                Log.w(TAG, "Request failed: ${e.javaClass.simpleName}: ${e.message}")
                plainResponse(500, "Internal Server Error")
            }
            writeResponse(output, request.method, response)
        } catch (e: HttpError) {
            try {
                val output = BufferedOutputStream(socket.getOutputStream())
                writeResponse(output, "GET", plainResponse(e.status, e.reason))
            } catch (_: Exception) {}
        } catch (_: Exception) {
        } finally {
            closeQuietly(socket)
        }
    }

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readHttpLine(input, 8192) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 2) throw HttpError(400, "Bad Request")
        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]
        val path = if (target.startsWith("/")) target.substringBefore('?') else "/"
        val headers = LinkedHashMap<String, String>()
        var headerBytes = requestLine.length + 2
        while (true) {
            val line = readHttpLine(input, 8192) ?: throw HttpError(400, "Bad Request")
            headerBytes += line.length + 2
            if (headerBytes > MAX_HEADER_BYTES) throw HttpError(431, "Request Header Fields Too Large")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().uppercase(Locale.US)
            val value = line.substring(colon + 1).trim()
            headers[name] = value
        }
        val body = readBody(input, headers)
        return HttpRequest(method, path, headers, body)
    }

    private fun readHttpLine(input: InputStream, maxLength: Int): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else String(out.toByteArray(), Charsets.ISO_8859_1)
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            if (out.size() >= maxLength) throw HttpError(400, "Bad Request")
            out.write(b)
        }
    }

    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray {
        val encoding = headers["TRANSFER-ENCODING"]?.lowercase(Locale.US).orEmpty()
        if (encoding.contains("chunked")) return readChunkedBody(input)
        val rawLength = headers["CONTENT-LENGTH"]?.trim()
        if (rawLength.isNullOrEmpty()) return ByteArray(0)
        val length = rawLength.toLongOrNull() ?: throw HttpError(400, "Bad Request")
        if (length < 0) throw HttpError(400, "Bad Request")
        if (length > MAX_BODY_BYTES) throw HttpError(413, "Payload Too Large")
        val body = ByteArray(length.toInt())
        var offset = 0
        while (offset < body.size) {
            val read = input.read(body, offset, body.size - offset)
            if (read < 0) throw HttpError(400, "Bad Request")
            offset += read
        }
        return body
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readHttpLine(input, 128) ?: throw HttpError(400, "Bad Request")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw HttpError(400, "Bad Request")
            if (size == 0) {
                while (true) {
                    val trailer = readHttpLine(input, 4096) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (size < 0 || out.size() + size > MAX_BODY_BYTES) throw HttpError(413, "Payload Too Large")
            val chunk = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val read = input.read(chunk, offset, size - offset)
                if (read < 0) throw HttpError(400, "Bad Request")
                offset += read
            }
            out.write(chunk)
            readHttpLine(input, 8)
        }
        return out.toByteArray()
    }

    private fun route(req: HttpRequest): HttpResponse {
        val path = req.path
        return when (req.method) {
            "GET", "HEAD" -> {
                val body: String
                val contentType: String
                when {
                    path == DlnaProtocol.DEVICE_DESCRIPTION_PATH || path == "/description.xml" -> {
                        body = deviceXml
                        contentType = XML_CONTENT_TYPE
                    }
                    path == "/" -> {
                        body = "Bitperfect Player DLNA renderer\n${DlnaProtocol.DEVICE_DESCRIPTION_PATH}\n"
                        contentType = "text/plain; charset=utf-8"
                    }
                    else -> {
                        val service = DlnaProtocol.DlnaService.forScpdPath(path) ?: return notFound()
                        body = scpdXml[service] ?: return notFound()
                        contentType = XML_CONTENT_TYPE
                    }
                }
                HttpResponse(
                    200, "OK",
                    mapOf("CONTENT-TYPE" to contentType),
                    body.toByteArray(Charsets.UTF_8),
                    sendBody = req.method != "HEAD"
                )
            }
            "POST" -> {
                val service = DlnaProtocol.DlnaService.forControlPath(path) ?: return notFound()
                handleSoap(service, req)
            }
            "SUBSCRIBE" -> {
                val service = DlnaProtocol.DlnaService.forEventPath(path) ?: return notFound()
                handleSubscribe(service, req)
            }
            "UNSUBSCRIBE" -> {
                val service = DlnaProtocol.DlnaService.forEventPath(path) ?: return notFound()
                handleUnsubscribe(service, req)
            }
            else -> plainResponse(405, "Method Not Allowed")
        }
    }

    private fun handleSoap(service: DlnaProtocol.DlnaService, req: HttpRequest): HttpResponse {
        val bodyText = String(req.body, Charsets.UTF_8)
        val soap = DlnaProtocol.parseSoapRequest(bodyText, req.headers["SOAPACTION"])
            ?: return soapFaultResponse(DlnaProtocol.fault(401, "Malformed SOAP request"))
        return try {
            val out = dispatcher.dispatch(service, soap.action, soap.args)
            if (soap.action in MUTATING_ACTIONS) notifyTransportChanged()
            val xml = DlnaProtocol.soapResponse(service, soap.action, out)
            HttpResponse(
                200, "OK",
                mapOf("CONTENT-TYPE" to XML_CONTENT_TYPE, "EXT" to ""),
                xml.toByteArray(Charsets.UTF_8)
            )
        } catch (e: DlnaProtocol.DlnaFault) {
            Log.d(TAG, "${service.name} ${soap.action} -> UPnP ${e.code} ${e.description} (${e.detail ?: ""})")
            soapFaultResponse(e)
        } catch (e: Exception) {
            Log.w(TAG, "SOAP ${service.name}#${soap.action} failed: ${e.javaClass.simpleName}", e)
            soapFaultResponse(DlnaProtocol.fault(501, e.javaClass.simpleName))
        }
    }

    private fun soapFaultResponse(fault: DlnaProtocol.DlnaFault): HttpResponse {
        val xml = DlnaProtocol.soapFaultXml(fault)
        return HttpResponse(
            500, "Internal Server Error",
            mapOf("CONTENT-TYPE" to XML_CONTENT_TYPE, "EXT" to ""),
            xml.toByteArray(Charsets.UTF_8)
        )
    }

    private fun handleSubscribe(service: DlnaProtocol.DlnaService, req: HttpRequest): HttpResponse {
        val timeoutSeconds = DlnaProtocol.parseSubscriptionTimeout(
            req.headers["TIMEOUT"], SUBSCRIPTION_TIMEOUT_SECONDS
        )
        val renewalSid = req.headers["SID"]?.trim()
        if (!renewalSid.isNullOrEmpty()) {
            val sub = synchronized(subLock) {
                pruneExpiredLocked()
                subscriptions[renewalSid]?.takeIf { it.service == service }
            } ?: return preconditionFailed()
            sub.expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1000L
            return HttpResponse(
                200, "OK",
                mapOf("SID" to sub.sid, "TIMEOUT" to "Second-$timeoutSeconds")
            )
        }

        val nt = req.headers["NT"]?.trim()
        if (!nt.equals("upnp:event", ignoreCase = true)) return preconditionFailed()
        val callback = DlnaProtocol.extractCallbackUrl(req.headers["CALLBACK"]) ?: return preconditionFailed()
        val sid = "uuid:${UUID.randomUUID()}"
        val sub = Subscription(
            sid = sid,
            service = service,
            callback = callback,
            expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1000L,
            timeoutSeconds = timeoutSeconds
        )
        val accepted = synchronized(subLock) {
            pruneExpiredLocked()
            if (subscriptions.size >= MAX_SUBSCRIPTIONS) {
                false
            } else {
                subscriptions[sid] = sub
                true
            }
        }
        if (!accepted) return plainResponse(503, "Service Unavailable")

        scheduleEvent {
            try {
                val properties = buildEventProperties(service) ?: return@scheduleEvent
                sendEventNotification(sub, properties)
            } catch (t: Throwable) {
                Log.d(TAG, "Initial event failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return HttpResponse(
            200, "OK",
            mapOf("SID" to sid, "TIMEOUT" to "Second-$timeoutSeconds")
        )
    }

    private fun handleUnsubscribe(service: DlnaProtocol.DlnaService, req: HttpRequest): HttpResponse {
        val sid = req.headers["SID"]?.trim()
        if (sid.isNullOrEmpty()) return preconditionFailed()
        val removed = synchronized(subLock) {
            pruneExpiredLocked()
            val existing = subscriptions[sid]
            if (existing != null && existing.service == service) {
                subscriptions.remove(sid)
                true
            } else {
                false
            }
        }
        return if (removed) HttpResponse(200, "OK") else preconditionFailed()
    }

    private fun preconditionFailed() = plainResponse(412, "Precondition Failed")

    private fun notFound() = plainResponse(404, "Not Found")

    private fun plainResponse(status: Int, reason: String): HttpResponse = HttpResponse(
        status, reason,
        mapOf("CONTENT-TYPE" to "text/plain; charset=utf-8"),
        "$status $reason\n".toByteArray(Charsets.UTF_8)
    )

    private fun writeResponse(output: BufferedOutputStream, requestMethod: String, response: HttpResponse) {
        val headers = LinkedHashMap<String, String>()
        headers["SERVER"] = serverString
        headers["DATE"] = DlnaProtocol.httpDate()
        headers["CONTENT-LENGTH"] = response.body.size.toString()
        headers["CONNECTION"] = "close"
        headers.putAll(response.headers)
        val head = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason).append("\r\n")
            for ((name, value) in headers) {
                append(name).append(": ").append(value).append("\r\n")
            }
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        if (response.sendBody && requestMethod != "HEAD") output.write(response.body)
        output.flush()
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (_: Exception) {}
    }

    // ── SSDP discovery/announcements ─────────────────────────────────────────

    private inner class SsdpEngine(private val httpPort: Int) {
        private val engineLock = Any()
        private val sendLock = Any()
        private val group: InetAddress = InetAddress.getByName(DlnaProtocol.SSDP_ADDRESS)
        private val joinedInterfaces = HashSet<String>()
        @Volatile private var active = false
        private var socket: MulticastSocket? = null
        private var rxThread: Thread? = null
        private var multicastLock: WifiManager.MulticastLock? = null
        private val scheduler: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor(daemonThreadFactory("dlna-ssdp"))

        fun start() {
            synchronized(engineLock) {
                if (active) return
                active = true
            }
            acquireMulticastLock()
            try {
                val s = MulticastSocket(null as SocketAddress?)
                s.reuseAddress = true
                s.bind(InetSocketAddress(DlnaProtocol.SSDP_PORT))
                s.timeToLive = 4
                synchronized(engineLock) {
                    if (!active) {
                        try { s.close() } catch (_: Exception) {}
                        return
                    }
                    socket = s
                }
                refreshInterfaces(s, announce = false)
                sendAlive(s)
                // One immediate retransmission covers UDP loss at startup.
                scheduler.schedule({
                    if (active) try { sendAlive(s) } catch (_: Exception) {}
                }, 900L, TimeUnit.MILLISECONDS)
                scheduler.scheduleWithFixedDelay({
                    if (active) try { refreshInterfaces(s, announce = true) } catch (_: Exception) {}
                }, 30L, 30L, TimeUnit.SECONDS)
                scheduler.scheduleWithFixedDelay({
                    if (active) try { sendAlive(s) } catch (_: Exception) {}
                }, 900L, 900L, TimeUnit.SECONDS)
                rxThread = Thread({ receiveLoop(s) }, "dlna-ssdp-rx").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "SSDP unavailable: ${e.message}")
                synchronized(engineLock) { active = false }
                try { socket?.close() } catch (_: Exception) {}
                socket = null
                scheduler.shutdownNow()
                releaseMulticastLock()
            }
        }

        fun stop() {
            val s = synchronized(engineLock) {
                if (!active) return
                active = false
                val current = socket
                socket = null
                current
            }
            if (s != null) {
                try { sendByeBye(s) } catch (_: Exception) {}
                try { s.close() } catch (_: Exception) {}
            }
            rxThread?.interrupt()
            rxThread = null
            scheduler.shutdownNow()
            releaseMulticastLock()
        }

        private fun acquireMulticastLock() {
            try {
                val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val lock = wifi.createMulticastLock("bitperfect-dlna")
                lock.setReferenceCounted(false)
                lock.acquire()
                multicastLock = lock
            } catch (t: Throwable) {
                Log.w(TAG, "Multicast lock unavailable: ${t.message}")
            }
        }

        private fun releaseMulticastLock() {
            val lock = multicastLock
            multicastLock = null
            try {
                if (lock != null && lock.isHeld) lock.release()
            } catch (_: Exception) {
            }
        }

        private fun refreshInterfaces(s: MulticastSocket, announce: Boolean) {
            val interfaces = activeIpv4Interfaces()
            val activeNames = interfaces.map { it.name }.toSet()
            // An interface that went away is dropped from the set so a link
            // flap joins its multicast group again when it comes back.
            synchronized(engineLock) { joinedInterfaces.retainAll(activeNames) }
            var joinedNew = false
            for (iface in interfaces) {
                val name = iface.name
                val already = synchronized(engineLock) { name in joinedInterfaces }
                if (already) continue
                try {
                    s.joinGroup(InetSocketAddress(group, DlnaProtocol.SSDP_PORT), iface)
                    synchronized(engineLock) { joinedInterfaces.add(name) }
                    joinedNew = true
                    Log.d(TAG, "SSDP joined ${iface.name}")
                } catch (e: Exception) {
                    Log.d(TAG, "SSDP join failed on ${iface.name}: ${e.message}")
                }
            }
            if (joinedNew && announce) sendAlive(s)
        }

        private fun receiveLoop(s: MulticastSocket) {
            val buffer = ByteArray(4096)
            while (active && !s.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    s.receive(packet)
                } catch (e: Exception) {
                    if (!active || s.isClosed) break
                    try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                    continue
                }
                val message = String(packet.data, packet.offset, packet.length, Charsets.ISO_8859_1)
                val parsed = DlnaProtocol.parseSsdpHeaders(message) ?: continue
                if (!parsed.startLine.startsWith("M-SEARCH", ignoreCase = true)) continue
                val man = parsed.headers["MAN"]?.trim()?.trim('"')
                if (man != null && !man.equals("ssdp:discover", ignoreCase = true)) continue
                val st = parsed.headers["ST"]?.trim().orEmpty()
                val targets = DlnaProtocol.ssdpSearchTargets(st, udn)
                if (targets.isEmpty()) continue
                val mx = parsed.headers["MX"]?.trim()?.toIntOrNull()?.coerceIn(1, 5) ?: 1
                val maxDelay = (mx * 1000L).coerceAtMost(900L).coerceAtLeast(20L)
                val delay = ThreadLocalRandom.current().nextLong(10L, maxDelay)
                val peer = packet.address ?: continue
                val peerPort = packet.port
                if (peerPort <= 0) continue
                try {
                    scheduler.schedule({
                        if (active) sendSearchResponses(s, peer, peerPort, targets)
                    }, delay, TimeUnit.MILLISECONDS)
                } catch (_: RejectedExecutionException) {
                }
            }
        }

        private fun sendSearchResponses(
            s: MulticastSocket,
            peer: InetAddress,
            peerPort: Int,
            targets: List<DlnaProtocol.SsdpTarget>
        ) {
            val ip = addressForPeer(peer) ?: primaryIpv4Address() ?: return
            val location = "http://$ip:$httpPort${DlnaProtocol.DEVICE_DESCRIPTION_PATH}"
            val date = DlnaProtocol.httpDate()
            for (target in targets) {
                val message = DlnaProtocol.ssdpSearchResponse(date, location, target, serverString, bootId)
                val bytes = message.toByteArray(Charsets.UTF_8)
                synchronized(sendLock) {
                    try {
                        s.send(DatagramPacket(bytes, bytes.size, peer, peerPort))
                    } catch (e: Exception) {
                        Log.d(TAG, "SSDP reply failed: ${e.message}")
                    }
                }
            }
        }

        private fun sendAlive(s: MulticastSocket) {
            val targets = DlnaProtocol.ssdpTargets(udn)
            for (iface in activeIpv4Interfaces()) {
                val ip = interfaceIpv4Address(iface) ?: continue
                val location = "http://${ip.hostAddress}:$httpPort${DlnaProtocol.DEVICE_DESCRIPTION_PATH}"
                synchronized(sendLock) {
                    val configured = try {
                        s.networkInterface = iface
                        true
                    } catch (_: Exception) {
                        false
                    }
                    if (configured) {
                        for (target in targets) {
                            val message = DlnaProtocol.ssdpNotifyMessage(
                                target, location, alive = true, server = serverString, bootId = bootId
                            )
                            sendMulticast(s, message)
                        }
                    }
                }
            }
        }

        private fun sendByeBye(s: MulticastSocket) {
            val targets = DlnaProtocol.ssdpTargets(udn)
            for (iface in activeIpv4Interfaces()) {
                synchronized(sendLock) {
                    val configured = try {
                        s.networkInterface = iface
                        true
                    } catch (_: Exception) {
                        false
                    }
                    if (configured) {
                        for (target in targets) {
                            val message = DlnaProtocol.ssdpNotifyMessage(
                                target, "", alive = false, server = serverString, bootId = bootId
                            )
                            sendMulticast(s, message)
                        }
                    }
                }
            }
        }

        private fun sendMulticast(s: MulticastSocket, message: String) {
            try {
                val bytes = message.toByteArray(Charsets.UTF_8)
                s.send(DatagramPacket(bytes, bytes.size, group, DlnaProtocol.SSDP_PORT))
            } catch (e: Exception) {
                Log.d(TAG, "SSDP send failed: ${e.message}")
            }
        }
    }
}

private fun daemonThreadFactory(prefix: String): ThreadFactory = ThreadFactory { runnable ->
    Thread(runnable, prefix).apply { isDaemon = true }
}

private fun activeIpv4Interfaces(): List<NetworkInterface> {
    val result = ArrayList<NetworkInterface>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            try {
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                var hasIpv4 = false
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        hasIpv4 = true
                        break
                    }
                }
                if (hasIpv4) result.add(iface)
            } catch (_: Exception) {
            }
        }
    } catch (_: Exception) {
    }
    return result
}

private fun interfaceIpv4Address(iface: NetworkInterface): Inet4Address? {
    return try {
        iface.interfaceAddresses
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
    } catch (_: Exception) {
        null
    }
}

private fun primaryIpv4Address(): String? {
    var fallback: String? = null
    for (iface in activeIpv4Interfaces()) {
        val address = interfaceIpv4Address(iface) ?: continue
        val host = address.hostAddress ?: continue
        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) return host
        if (fallback == null) fallback = host
    }
    return fallback
}

private fun addressForPeer(peer: InetAddress): String? {
    if (peer is Inet4Address) {
        val peerBytes = peer.address
        for (iface in activeIpv4Interfaces()) {
            try {
                for (interfaceAddress in iface.interfaceAddresses) {
                    val local = interfaceAddress.address as? Inet4Address ?: continue
                    if (local.isLoopbackAddress || local.isLinkLocalAddress) continue
                    if (sameIpv4Prefix(local.address, peerBytes, interfaceAddress.networkPrefixLength.toInt())) {
                        return local.hostAddress
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
    return primaryIpv4Address()
}

private fun sameIpv4Prefix(a: ByteArray?, b: ByteArray?, prefixLength: Int): Boolean {
    if (a == null || b == null || a.size < 4 || b.size < 4) return false
    val bits = prefixLength.coerceIn(0, 32)
    val fullBytes = bits / 8
    val remainingBits = bits % 8
    for (i in 0 until fullBytes) {
        if (a[i] != b[i]) return false
    }
    if (remainingBits > 0) {
        val mask = (0xFF shl (8 - remainingBits)) and 0xFF
        if ((a[fullBytes].toInt() and mask) != (b[fullBytes].toInt() and mask)) return false
    }
    return true
}
