package com.antoxa78.bitperfectplayer

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import jcifs.smb.SmbFile

/**
 * Embedded MPD-protocol server. Drives playback **only** through a
 * MediaController bound to PlaybackService — never touches the
 * bit-perfect audio chain (AudioSink / BitPerfectManager).
 */
@OptIn(UnstableApi::class)
class MpdServer(private val context: Context, private val beforeStop: () -> Unit) {

    companion object {
        private const val TAG = "MpdServer"
        const val PORT = 6600
        const val KEY_MDNS = "mpd_mdns"
        const val REPORTED_VERSION = "0.24.0"
        fun getConfiguredPort(ctx: Context): Int = ctx.appSettings().mpdPort
        fun isMdnsEnabled(ctx: Context): Boolean = ctx.appSettings().mpdMdns
        private const val HOP_TIMEOUT_MS = 3000L
        private const val IDLE_MAX_MS = 60_000L
        /** Settling window that coalesces burst queue edits into one version change. */
        private const val VERSION_SETTLE_MS = 3000L

        // ACK codes
        const val ACK_NOT_LIST = 1
        const val ACK_ARG = 2
        const val ACK_PASSWORD = 3
        const val ACK_PERMISSION = 4
        const val ACK_UNKNOWN = 5
        const val ACK_NO_EXIST = 50
        const val ACK_SYSTEM = 52
        const val ACK_UPDATE_ALREADY = 54
        const val ACK_ERROR = 56

        val SUPPORTED_COMMANDS = listOf(
            "close", "kill", "ping", "password", "commands", "notcommands",
            "tagtypes", "urlhandlers", "decoders",
            "status", "currentsong", "playlistinfo", "playlistid", "plchanges", "plchangesposid",
            "play", "playid", "pause", "stop", "next", "previous",
            "seek", "seekid", "seekcur", "random", "repeat", "single", "setvol", "volume", "crossfade",
            "clear", "add", "addid", "delete", "deleteid", "move", "moveid", "swap", "swapid", "shuffle", "prio", "prioid",
            "lsinfo", "listall", "listallinfo", "update", "rescan",
            "list", "find", "search", "searchadd", "findadd", "count",
            "outputs", "enableoutput", "disableoutput", "toggleoutput", "outputset",
            "mixrampdb", "mixrampdelay", "replay_gain_status", "replay_gain_mode",
            "stats", "idle", "noidle",
            "partition", "partitions", "listpartitions",
            "listplaylists", "listplaylist", "listplaylistinfo", "load", "save", "rm", "rename",
            "command_list_begin", "command_list_ok_begin", "command_list_end"
        )
        val SUPPORTED_TAGS = listOf("Artist", "AlbumArtist", "Album", "Title", "Track", "Genre")

        /**
         * Resolves a client-supplied stored-playlist name against [playlists], which
         * is keyed by name without extension (as reported by `listplaylists`).
         *
         * Clients may also address the real playlist file by filename: ymuse strips
         * only `.m3u` when queueing a library playlist, so selecting a `.m3u8` (or
         * `.pls`/`.cue`) sends `load "Mix.m3u8"`. Accept both the listed base name
         * and the actual filename, case-insensitively.
         */
        internal fun resolveStoredPlaylist(name: String, playlists: Map<String, File>): File? {
            val trimmed = name.trim()
            if (trimmed.isBlank()) return null
            val base = trimmed.substringAfterLast('/').substringAfterLast('\\')
            playlists[trimmed]?.let { return it }
            playlists[base]?.let { return it }
            playlists.entries.firstOrNull {
                it.key.equals(trimmed, ignoreCase = true) || it.key.equals(base, ignoreCase = true)
            }?.let { return it.value }
            return playlists.values.firstOrNull { it.name.equals(base, ignoreCase = true) }
        }
    }

    class MpdAck(val code: Int, msg: String) : Exception(msg)
    private object CloseSignal : Exception()

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mdns = MpdAdvertiser(appContext)
    val library = MpdLibrary(appContext)

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val sockets = mutableSetOf<Socket>()
    private val clients = java.util.concurrent.ThreadPoolExecutor(0, 12, 30, TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(), { r -> Thread(r, "mpd-client").apply { isDaemon = true } })
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mpd-poll").apply { isDaemon = true } }

    @Volatile private var controller: MediaController? = null
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var startedAtMs = System.currentTimeMillis()
    private val clientCount = AtomicInteger(0)
    fun getClientCount(): Int = clientCount.get()
    /** Port actually bound, or the configured port if not yet bound. */
    @Volatile private var boundPort = 0
    @Volatile var bindFailed = false
        private set
    val requestedPort = getConfiguredPort(appContext)
    fun getPort(): Int = boundPort

    /** Re-applies the mDNS preference after it (or the password) changes. */
    fun refreshMdns() = updateMdns()

    private fun updateMdns() {
        if (!running || !isMdnsEnabled(appContext)) {
            mdns.stop()
        } else if (boundPort > 0) {
            mdns.start(boundPort, PrivateCredentials.hasMpdPassword(settings))
        }
    }

    // Queue bookkeeping. songIds/songMediaIds are parallel lists: entry i of the
    // player queue has id songIds[i] and mediaId songMediaIds[i].
    private val qLock = Any()
    private var songIds: List<Int> = emptyList()
    private var songMediaIds: List<String> = emptyList()
    private var nextSongId = 1
    private var queueVersion = 1
    private var lastFingerprint = ""
    private var firstSyncDone = false
    private var syncedTimeline: androidx.media3.common.Timeline? = null
    private var idsDirty = false
    private var pendingBumpToken = 0
    private var settledFingerprint: String? = null

    init {
        // Persist the queue version + fingerprint across app restarts so a
        // restart with the same restored queue keeps the same version — clients
        // like MALP don't clear/refetch their playlist view (BUG).
        try {
            val p = appContext.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
            queueVersion = p.getInt("mpd_queue_version", 1)
            lastFingerprint = p.getString("mpd_queue_fingerprint", "") ?: ""
            settledFingerprint = lastFingerprint
        } catch (_: Exception) {}
    }

    // Idle
    private inner class IdleWaiter(val wanted: Set<String>) {
        val latch = CountDownLatch(1)
        @Volatile var fired: Set<String> = emptySet()
    }
    private val idleWaiters = CopyOnWriteArrayList<IdleWaiter>()
    private var pollerStarted = false
    private var updateJobId = 0

    // Stored playlists dir
    private val playlistDir: File get() = File(Environment.getExternalStorageDirectory(), "Playlists")

    fun start() {
        if (running) return
        running = true
        startedAtMs = System.currentTimeMillis()
        connectController(0)
        library.onScanFinished = { fireIdle(setOf("database", "update")) }
        Thread({ acceptLoop() }, "mpd-accept").apply { isDaemon = true; start() }
        ensurePoller()
        Log.i(TAG, "MPD server starting on port ${getConfiguredPort(appContext)}")
    }

    @Synchronized fun stop() {
        running = false
        boundPort = 0
        mdns.stop()
        try { serverSocket?.close() } catch (_: Exception) {}
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        clients.shutdownNow()
        scheduler.shutdownNow()
        library.cancel()
        mainHandler.post {
            controllerFuture?.let { MediaController.releaseFuture(it) }
            controllerFuture = null; controller = null
        }
    }

    private fun connectController(attempt: Int) {
        if (!running) return
        try {
            val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
            val future = MediaController.Builder(appContext, token).buildAsync()
            controllerFuture = future
            future.addListener({
                try {
                    val connected = future.get()
                    if (!running) return@addListener
                    controller = connected
                    connected.addListener(object : Player.Listener {
                        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                            if (running) syncIdsIfNeeded(connected)
                        }
                    })
                    Log.i(TAG, "MPD bridge connected to PlaybackService")
                } catch (e: Exception) {
                    Log.w(TAG, "MediaController connect failed attempt $attempt: ${e.message}")
                    if (attempt < 5 && running) mainHandler.postDelayed({ connectController(attempt + 1) }, 3000)
                }
            }, MoreExecutors.directExecutor())
        } catch (e: Exception) {
            Log.e(TAG, "connectController failed", e)
            if (attempt < 5 && running) mainHandler.postDelayed({ connectController(attempt + 1) }, 3000)
        }
    }

    private fun acceptLoop() {
        val port = requestedPort
        var ss: ServerSocket? = null
        for (i in 1..3) {
            if (!running) return
            val s = ServerSocket()
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(port))
                ss = s; break
            } catch (e: Exception) {
                s.close()
                Log.e(TAG, "MPD bind attempt $i failed on $port", e)
                if (i < 3) try { Thread.sleep(8000) } catch (_: InterruptedException) { return }
            }
        }
        if (ss == null) {
            bindFailed = true
            Log.e(TAG, "MPD disabled: cannot bind $port")
            return
        }
        synchronized(this) {
            if (!running) { ss.close(); return }
            serverSocket = ss
            boundPort = port
            updateMdns()
        }
        val pwdInfo = if (PrivateCredentials.hasMpdPassword(settings)) " (password set)" else ""
        Log.i(TAG, "MPD server listening on $port — configure MALP host=<shield-ip> port=$port$pwdInfo")
        while (running) {
            val sock = try { ss.accept() } catch (_: Exception) { break }
            synchronized(this) {
                if (!running) { sock.close(); return }
                sockets.add(sock)
                try { clients.execute(Client(sock)) } catch (_: java.util.concurrent.RejectedExecutionException) {
                    sockets.remove(sock)
                    sock.close()
                }
            }
        }
    }

    // ── Idle poller ──────────────────────────────────────────────────────────

    private fun ensurePoller() {
        if (pollerStarted) return
        pollerStarted = true
        scheduler.scheduleWithFixedDelay({
            if (idleWaiters.isEmpty() || !running) return@scheduleWithFixedDelay
            val changed = pollChanges() ?: return@scheduleWithFixedDelay
            if (changed.isEmpty()) return@scheduleWithFixedDelay
            for (w in idleWaiters) {
                val fired = if (w.wanted.isEmpty()) changed else changed.intersect(w.wanted)
                if (fired.isNotEmpty()) { w.fired = fired; w.latch.countDown() }
            }
            idleWaiters.removeIf { it.latch.count == 0L }
        }, 500, 500, TimeUnit.MILLISECONDS)
    }

    private var lastSnap: Snapshot? = null

    private data class Snapshot(
        val state: Int, val playing: Boolean, val index: Int, val count: Int,
        val mediaId: String?, val repeat: Int, val random: Boolean, val queueFp: String,
        val icyFp: String
    )

    private fun pollChanges(): Set<String>? {
        val snap = lightSnapshot() ?: return null
        val prev = lastSnap
        lastSnap = snap
        if (prev == null) return emptySet()
        val out = mutableSetOf<String>()
        if (snap.state != prev.state || snap.playing != prev.playing || snap.index != prev.index || snap.mediaId != prev.mediaId) out.add("player")
        if (snap.count != prev.count || snap.queueFp != prev.queueFp) out.add("playlist")
        if (snap.repeat != prev.repeat || snap.random != prev.random) out.add("options")
        // A radio stream's song title (ICY) changes without any player event —
        // notify idle clients so MALP re-queries and shows it promptly (BUG).
        if (snap.icyFp != prev.icyFp) out.add("player")
        return out
    }

    fun fireIdle(subsystems: Set<String>) {
        for (w in idleWaiters) {
            val fired = if (w.wanted.isEmpty()) subsystems else subsystems.intersect(w.wanted)
            if (fired.isNotEmpty()) { w.fired = fired; w.latch.countDown() }
        }
        idleWaiters.removeIf { it.latch.count == 0L }
    }

    // ── Main-thread hop ─────────────────────────────────────────────────────
    // MediaController in this Media3 version must be used from the thread it
    // was created on (the app main thread), so every command routes through
    // mainHandler. The 3s timeout guards against a stalled main thread.

    private fun <T> hop(block: (MediaController) -> T): T {
        val c = controller ?: throw MpdAck(ACK_SYSTEM, "player not connected")
        if (Looper.myLooper() == Looper.getMainLooper()) return block(c)
        var res: T? = null; var err: Throwable? = null
        val latch = CountDownLatch(1)
        val pending = java.util.concurrent.atomic.AtomicBoolean(true)
        mainHandler.post {
            if (pending.compareAndSet(true, false)) {
                try { if (running) res = block(c) else throw MpdAck(ACK_SYSTEM, "server stopped") }
                catch (t: Throwable) { err = t } finally { latch.countDown() }
            }
        }
        try {
            if (!latch.await(HOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                if (pending.compareAndSet(true, false)) throw MpdAck(ACK_SYSTEM, "player busy")
                latch.await()
            }
        } finally { pending.set(false) }
        err?.let { e ->
            if (e is MpdAck) throw e
            // Without this the client only sees "ACK 52 error"; the real cause (a listener
            // throwing during the player call, for example) would be swallowed.
            Log.w(TAG, "MPD command failed on the main thread: ${e.javaClass.simpleName}")
            throw MpdAck(ACK_SYSTEM, e.javaClass.simpleName)
        }
        @Suppress("UNCHECKED_CAST") return res as T
    }

    private fun hopVoid(block: (MediaController) -> Unit) = hop(block)

    // ── Snapshot helpers ────────────────────────────────────────────────────

    private data class ItemInfo(val mediaId: String, val title: String, val artist: String, val album: String, val durationMs: Long)

    private fun lightSnapshot(): Snapshot? = try {
        hop { c ->
            val fp = buildFingerprint(c)
            val icy = PlaybackService.icyInfo
            val icyFp = if (icy != null) "${icy.mediaId}|${icy.title ?: ""}|${icy.station ?: ""}" else ""
            Snapshot(c.playbackState, c.isPlaying, c.currentMediaItemIndex, c.mediaItemCount,
                c.currentMediaItem?.mediaId, c.repeatMode, c.shuffleModeEnabled, fp, icyFp)
        }
    } catch (_: Exception) { null }

    private var fingerprintTimeline: androidx.media3.common.Timeline? = null
    private var timelineFingerprint = ""
    private fun buildFingerprint(c: MediaController): String {
        val timeline = c.currentTimeline
        if (timeline === fingerprintTimeline) return timelineFingerprint
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val length = java.nio.ByteBuffer.allocate(4)
        for (i in 0 until c.mediaItemCount) {
            val bytes = c.getMediaItemAt(i).mediaId.toByteArray()
            length.putInt(0, bytes.size)
            digest.update(length.array())
            digest.update(bytes)
        }
        fingerprintTimeline = timeline
        timelineFingerprint = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
        return timelineFingerprint
    }

    private fun syncIdsIfNeeded(c: MediaController) {
        synchronized(qLock) {
            val timeline = c.currentTimeline
            // A Media3 timeline is immutable and gets a new identity for every
            // queue edit. Repeated status polls on an unchanged queue can skip
            // rebuilding the complete mediaId list.
            if (firstSyncDone && !idsDirty && timeline === syncedTimeline) return
            val count = c.mediaItemCount
            val currentMediaIds = ArrayList<String>(count)
            for (i in 0 until count) currentMediaIds.add(c.getMediaItemAt(i).mediaId)
            val fp = buildFingerprint(c)
            if (currentMediaIds == songMediaIds) {
                if (fp != lastFingerprint) {
                    // order changed — ids stay attached to their songs; bump version
                    lastFingerprint = fp
                    scheduleVersionBump(fp)
                }
                syncedTimeline = timeline
                idsDirty = false
                return
            }
            // Queue changed. Keep every id whose song is still in the queue
            // (FIFO when the same mediaId appears more than once) instead of
            // recycling ids by position: a deleted entry's id must not silently
            // become another song's id (clients address songs by id).
            val available = HashMap<String, ArrayDeque<Int>>()
            for (i in songMediaIds.indices) {
                available.getOrPut(songMediaIds[i]) { ArrayDeque() }.addLast(songIds[i])
            }
            val newIds = ArrayList<Int>(count)
            for (mid in currentMediaIds) {
                newIds.add(available[mid]?.removeFirstOrNull() ?: nextSongId++)
            }
            if (firstSyncDone) {
                val idsChanged = newIds != songIds
                songIds = newIds
                if (idsChanged || fp != lastFingerprint) scheduleVersionBump(fp)
            } else {
                // Fresh server after an app restart: keep the persisted version
                // when the queue is unchanged (restored), so clients don't see a
                // version change and don't clear/refetch their playlist view.
                firstSyncDone = true
                songIds = newIds
                if (fp != lastFingerprint) scheduleVersionBump(fp)
            }
            songMediaIds = currentMediaIds
            lastFingerprint = fp
            syncedTimeline = timeline
            idsDirty = false
        }
    }

    /**
     * Records [items] as inserted at [at] in the local id bookkeeping and returns
     * the id of the first inserted item. MediaController timeline changes are
     * applied asynchronously, so [syncIdsIfNeeded] reconciles this on the next
     * read command if the optimistic record ever drifts from the player.
     */
    private fun noteItemsInserted(at: Int, items: List<MediaItem>): Int = synchronized(qLock) {
        val pos = at.coerceIn(0, songMediaIds.size)
        val ids = ArrayList<Int>(items.size)
        for (i in items.indices) ids.add(nextSongId++)
        songMediaIds = songMediaIds.toMutableList().also { it.addAll(pos, items.map { item -> item.mediaId }) }
        songIds = songIds.toMutableList().also { it.addAll(pos, ids) }
        idsDirty = true
        ids.firstOrNull() ?: -1
    }

    /**
     * Coalesces rapid queue edits into a single version change: the version bumps
     * once, ~3s after the queue settles, instead of once per edit. Clients like
     * MALP clear + refetch their playlist view on every version change, so bursts
     * of adds/moves/deletes used to flash the playlist empty repeatedly (BUG).
     */
    private fun scheduleVersionBump(fp: String) {
        val token = synchronized(qLock) { ++pendingBumpToken }
        mainHandler.postDelayed({
            if (!running) return@postDelayed
            synchronized(qLock) {
                if (token != pendingBumpToken) return@synchronized
                pendingBumpToken = 0
                if (lastFingerprint != fp) return@synchronized
                if (settledFingerprint == fp) return@synchronized
                settledFingerprint = fp
                queueVersion++
                persistQueueVersion(fp)
                Log.w(TAG, "SYNC settle-bump v=$queueVersion fp=${fp.take(40)}")
            }
        }, VERSION_SETTLE_MS)
    }

    private fun persistQueueVersion(fp: String) {
        try {
            appContext.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
                .edit().putInt("mpd_queue_version", queueVersion)
                .putString("mpd_queue_fingerprint", fp)
                .apply()
        } catch (_: Exception) {}
    }

    private fun posOfId(id: Int): Int = synchronized(qLock) { songIds.indexOf(id) }

    private fun idOfPos(pos: Int): Int = synchronized(qLock) { songIds.getOrNull(pos) ?: -1 }

    // ── Client ──────────────────────────────────────────────────────────────

    private inner class Client(private val sock: Socket) : Runnable {
        override fun run() {
            binaryLimit.set(8192)
            // Reset per-connection auth (pooled threads reuse ThreadLocal)
            clientSocket.set(sock)
            clientCount.incrementAndGet()
            try {
                clientAuth.set(!PrivateCredentials.hasMpdPassword(settings))
                sock.tcpNoDelay = true
                // Keep the connection alive through brief network hiccups (the
                // Shield's Wi-Fi is prone to drops) — helps prevent client-side
                // "Connection reset" + playlist refetch cycles.
                try { sock.setKeepAlive(true) } catch (_: Exception) {}
                val reader = CommandReader(sock)
                val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
                send(writer, "OK MPD $REPORTED_VERSION")
                while (running && !sock.isClosed) {
                    val raw = reader.readLine() ?: break
                    if (raw.isBlank()) continue
                    val t = raw.trim()
                    if (t == "command_list_begin" || t == "command_list_ok_begin") {
                        val okEach = t == "command_list_ok_begin"
                        val lines = mutableListOf<String>()
                        var chars = 0
                        while (true) {
                            val l = reader.readLine() ?: return
                            if (l.trim() == "command_list_end") break
                            chars += l.length
                            if (lines.size >= 1024 || chars > 262144) return
                            lines.add(l)
                        }
                        var hadError = false
                        for ((idx, line) in lines.withIndex()) {
                            if (hadError) break
                            binaryResponseSent.set(false)
                            try {
                                execLine(line, writer, reader)
                                // MPD acknowledges each command in an OK list with
                                // "list_OK" (not "OK") and terminates the whole list
                                // with "OK". gompd (used by ymuse) parses "list_OK"
                                // strictly, so a bare "OK" made bulk adds fail with
                                // "unexpected response: OK" (BUG).
                                if (okEach && binaryResponseSent.get() != true) send(writer, "list_OK")
                            }
                            catch (_: CloseSignal) { sock.close(); return }
                            catch (e: MpdAck) { sendAck(writer, idx, lineToken(line), e); hadError = true }
                            catch (e: Exception) { sendAck(writer, idx, lineToken(line), MpdAck(ACK_ERROR, e.javaClass.simpleName)); hadError = true }
                        }
                        // command_list_begin → single "OK"; command_list_ok_begin →
                        // final "OK" after the per-command "list_OK" responses.
                        if (!hadError && binaryResponseSent.get() != true) send(writer, "OK")
                        continue
                    }
                    binaryResponseSent.set(false)
                    try {
                        execLine(raw, writer, reader)
                        if (idleConsumedCommand.get() == true) idleConsumedCommand.set(false)
                        else if (binaryResponseSent.get() != true) send(writer, "OK")
                    }
                    catch (_: CloseSignal) { break }
                    catch (e: MpdAck) { sendAck(writer, 0, lineToken(raw), e) }
                    catch (e: Exception) { sendAck(writer, 0, lineToken(raw), MpdAck(ACK_ERROR, e.javaClass.simpleName)) }
                }
            } catch (e: Exception) { if (running) Log.d(TAG, "client: ${e.javaClass.simpleName}") }
            finally {
                cachedArt.remove()
                binaryLimit.remove()
                clientSocket.remove()
                synchronized(this@MpdServer) { sockets.remove(sock) }
                clientCount.decrementAndGet(); try { sock.close() } catch (_: Exception) {}
            }
        }
        private fun lineToken(line: String): String = try { tokenize(line).firstOrNull() ?: "" } catch (_: Exception) { "" }
    }

    private class CommandReader(private val socket: Socket) {
        private val input = socket.getInputStream().buffered()
        fun ready() = input.available() > 0

        fun readLine(): String? {
            val line = java.io.ByteArrayOutputStream()
            var ch = input.read()
            if (ch == -1) return null
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000L
            socket.soTimeout = 5000
            try {
                while (ch != '\n'.code) {
                    if (ch == -1 || line.size() >= 8192 || android.os.SystemClock.elapsedRealtime() >= deadline) {
                        throw java.io.IOException("Incomplete or oversized MPD command")
                    }
                    line.write(ch)
                    ch = input.read()
                }
                return line.toString("UTF-8").trimEnd('\r')
            } catch (e: java.io.IOException) {
                socket.close()
                throw e
            } finally { if (!socket.isClosed) socket.soTimeout = 0 }
        }
    }

    private fun send(w: BufferedWriter, s: String) { w.write(s); w.write("\n"); w.flush() }
    private fun sendAck(w: BufferedWriter, pos: Int, cmd: String, e: MpdAck) {
        w.write("ACK [${e.code}@$pos] {$cmd} ${e.message}\n"); w.flush()
    }

    // ── Tokenize ────────────────────────────────────────────────────────────

    fun tokenize(line: String): List<String> {
        val out = ArrayList<String>(); val cur = StringBuilder()
        var i = 0; var inQ = false; var had = false
        while (i < line.length) {
            val ch = line[i]
            when {
                inQ -> when {
                    ch == '\\' && i + 1 < line.length && (line[i + 1] == '"' || line[i + 1] == '\\') -> { cur.append(line[i + 1]); i++ }
                    ch == '"' -> inQ = false
                    else -> cur.append(ch)
                }
                ch == '"' -> { inQ = true; had = true }
                ch.isWhitespace() -> { if (cur.isNotEmpty() || had) { out.add(cur.toString()); cur.setLength(0); had = false } }
                else -> cur.append(ch)
            }
            i++
        }
        if (inQ) throw MpdAck(ACK_ARG, "unterminated quote")
        if (cur.isNotEmpty() || had) out.add(cur.toString())
        return out
    }

    // ── Dispatch ───────────────────────────────────────────────────────────

    private val settings = appContext.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)

    // Per-connection auth flag is stored in Client; execLine checks it via helper below.
    // We pass authenticated state via ThreadLocal for simplicity (each Client thread has its own).
    private val clientAuth: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    private val clientSocket = ThreadLocal<Socket>()
    private val binaryResponseSent: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    // Set when an idle session consumed a command sent on the same connection;
    // the client loop must then skip its trailing "OK" so the client never sees
    // a double response (BUG: corrupted response stream).
    private val idleConsumedCommand: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    @Throws(MpdAck::class, CloseSignal::class)
    private fun execLine(line: String, writer: BufferedWriter, reader: CommandReader? = null) {
        val toks = tokenize(line)
        if (toks.isEmpty()) return
        val cmd = toks[0].lowercase()
        // Both passwords and ordinary command arguments can contain credentials.
        val logCommand = cmd.takeIf { it in SUPPORTED_COMMANDS } ?: "unknown"
        Log.d(TAG, "MPD <- $logCommand")
        val args = toks.drop(1)
        // Password handling: always allow password/close/ping even when auth required
        val needAuth = PrivateCredentials.hasMpdPassword(settings) && !(clientAuth.get() ?: false)
        if (needAuth && cmd !in setOf("password", "close", "ping")) {
            throw MpdAck(ACK_PASSWORD, "password required")
        }
        // idle needs special handling — it blocks; pass reader so noidle can interrupt
        if (cmd == "idle") { handleIdle(args, writer, reader); return }
        if (cmd == "albumart" || cmd == "readpicture") {
            handleAlbumArt(args, writer)
            return
        }
        if (cmd == "noidle") {
            // If we are inside idle, this will be consumed by handleIdle's reader poll; otherwise just ack
            return
        }
        if (cmd == "password") {
            val pwd = PrivateCredentials.mpdPassword(settings)
            val supplied = args.firstOrNull() ?: ""
            if (pwd.isEmpty() || supplied == pwd) {
                clientAuth.set(true)
                return
            } else throw MpdAck(ACK_PASSWORD, "incorrect password")
        }
        val sb = StringBuilder()
        try {
            dispatch(cmd, args, sb, writer)
            if (sb.isNotEmpty()) { writer.write(sb.toString()); writer.flush() }
            Log.d(TAG, "MPD -> $logCommand OK (${sb.length} bytes)")
        } catch (e: MpdAck) {
            Log.w(TAG, "MPD -> $logCommand ACK ${e.code}")
            throw e
        }
    }

    private fun handleIdle(args: List<String>, writer: BufferedWriter, reader: CommandReader?) {
        val wanted: Set<String> = if (args.isEmpty()) emptySet() else args.flatMap { it.split(" ") }.filter { it.isNotBlank() }.map { it.lowercase() }.toSet()
        val waiter = IdleWaiter(wanted)
        idleWaiters.add(waiter)
        ensurePoller()
        // Wait up to IDLE_MAX_MS but wake early if client sends noidle
        var remaining = IDLE_MAX_MS
        val step = 100L
        try {
            while (remaining > 0 && running) {
                if (waiter.latch.await(step, TimeUnit.MILLISECONDS)) break
                remaining -= step
                if (reader == null || !reader.ready()) continue
                val line = reader.readLine() ?: throw CloseSignal
                val cmd = tokenize(line).firstOrNull().orEmpty().lowercase()
                if (cmd == "noidle") break
                // Some clients send the next command instead of an explicit noidle.
                try {
                    if (cmd == "idle") throw MpdAck(ACK_ARG, "already idle")
                    execLine(line, writer, reader)
                    if (binaryResponseSent.get() != true) send(writer, "OK")
                } catch (e: MpdAck) { sendAck(writer, 0, cmd, e) }
                idleConsumedCommand.set(true)
                return
            }
        } finally { idleWaiters.remove(waiter) }
        val fired = waiter.fired
        for (sub in fired) { writer.write("changed: $sub\n") }
        writer.flush()
    }

    @Throws(MpdAck::class, CloseSignal::class)
    private fun dispatch(cmd: String, args: List<String>, out: StringBuilder, writer: BufferedWriter) {
        when (cmd) {
            "ping" -> {}
            "password" -> {} // no auth
            "kill" -> {} // ignore — don't kill service
            "close" -> throw CloseSignal
            "commands" -> SUPPORTED_COMMANDS.forEach { out.append("command: ").append(it).append('\n') }
            "notcommands" -> {}
            "tagtypes" -> SUPPORTED_TAGS.forEach { out.append("tagtype: ").append(it).append('\n') }
            "urlhandlers" -> { out.append("handler: http://\n"); out.append("handler: https://\n") }
            "decoders" -> {}
            "binarylimit" -> {
                val size = args.firstOrNull()?.toIntOrNull() ?: throw MpdAck(ACK_ARG, "invalid binary limit")
                if (size <= 0) throw MpdAck(ACK_ARG, "invalid binary limit")
                binaryLimit.set(size.coerceAtMost(65536))
            }
            "getvol" -> out.append("volume: -1\n")
            "partition" -> out.append("partition: default\n")
            "partitions", "listpartitions" -> out.append("partition: default\n")
            "outputs" -> out.append("outputid: 0\noutputname: bitperfect\noutputenabled: 1\n")
            "enableoutput", "disableoutput", "toggleoutput", "outputset" -> {}
            "mixrampdb", "mixrampdelay" -> {}
            "replay_gain_status" -> out.append("replay_gain_mode: off\n")
            "replay_gain_mode" -> {} // ignore, stay off for bit-perfect
            "config" -> throw MpdAck(ACK_PERMISSION, "command config requires admin")
            "stats" -> writeStats(out)
            "status" -> writeStatus(out)
            "currentsong" -> writeCurrentsong(out)
            "playlistinfo" -> writePlaylistInfo(args, out)
            "playlistid" -> writePlaylistId(args, out)
            "plchanges", "plchangesposid" -> writePlChanges(args, out, posOnly = cmd == "plchangesposid")
            "play" -> { val p = args.firstOrNull()?.toIntOrNull(); hop { c -> if (p != null) { if (c.playbackState == Player.STATE_IDLE) c.prepare(); c.seekTo(p, 0); c.play() } else { if (c.playbackState == Player.STATE_IDLE) c.prepare(); c.play() } } }
            "playid" -> {
                val id = args.firstOrNull()?.toIntOrNull() ?: throw MpdAck(ACK_ARG, "need id")
                // Sync inside the hop: songIds is only reconciled with the player's
                // timeline there, and a stale list resolves the id to another song.
                hop { c ->
                    syncIdsIfNeeded(c)
                    val pos = posOfId(id)
                    if (pos < 0) throw MpdAck(ACK_NO_EXIST, "No such song")
                    if (c.playbackState == Player.STATE_IDLE) c.prepare()
                    c.seekTo(pos, 0)
                    c.play()
                }
            }
            "pause" -> {
                val v = args.firstOrNull()
                hop { c -> when (v) { null -> if (c.isPlaying) c.pause() else { if (c.playbackState == Player.STATE_IDLE) c.prepare(); c.play() }; "0" -> { if (c.playbackState == Player.STATE_IDLE) c.prepare(); c.play() }; "1" -> c.pause(); else -> throw MpdAck(ACK_ARG, "bad pause arg") } }
            }
            "stop" -> hopVoid { beforeStop(); it.stop() }
            "next" -> hopVoid { it.seekToNext() }
            "previous" -> hopVoid { it.seekToPrevious() }
            "seek" -> {
                if (args.size < 2) throw MpdAck(ACK_ARG, "need pos and time")
                val pos = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad pos")
                val secs = args[1].toDoubleOrNull() ?: throw MpdAck(ACK_ARG, "bad time")
                hop { it.seekTo(pos, (secs * 1000).toLong()) }
            }
            "seekid" -> {
                if (args.size < 2) throw MpdAck(ACK_ARG, "need id and time")
                val id = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad id")
                val secs = args[1].toDoubleOrNull() ?: throw MpdAck(ACK_ARG, "bad time")
                hop { c ->
                    syncIdsIfNeeded(c)
                    val pos = posOfId(id)
                    if (pos < 0) throw MpdAck(ACK_NO_EXIST, "No such song")
                    c.seekTo(pos, (secs * 1000).toLong())
                }
            }
            "seekcur" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need time")
                val raw = args[0]
                val rel = raw.startsWith("+") || raw.startsWith("-")
                val secs = raw.toDoubleOrNull() ?: throw MpdAck(ACK_ARG, "bad time")
                hop { c -> if (rel) c.seekTo(c.currentPosition + (secs * 1000).toLong()) else c.seekTo((secs * 1000).toLong()) }
            }
            "random" -> { val v = args.firstOrNull()?.toIntOrNull() ?: throw MpdAck(ACK_ARG, "need 0/1"); hop { it.shuffleModeEnabled = v != 0 } }
            "repeat" -> { val v = args.firstOrNull()?.toIntOrNull() ?: throw MpdAck(ACK_ARG, "need 0/1"); hop { it.repeatMode = if (v != 0) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF } }
            "single" -> { val v = args.firstOrNull()?.toIntOrNull() ?: throw MpdAck(ACK_ARG, "need 0/1"); hop { it.repeatMode = if (v != 0) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF } }
            "setvol", "volume" -> throw MpdAck(ACK_SYSTEM, "no mixer (bit-perfect output)")
            "crossfade" -> {} // ignore
            "clear" -> hopVoid { it.clearMediaItems() }
            "add" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need uri")
                val items = expandUri(args[0])
                if (items.isEmpty()) throw MpdAck(ACK_NO_EXIST, "No such directory or no playable files")
                hop { it.addMediaItems(items) }
            }
            "addid" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need uri")
                val uri = args[0]
                val posArg = args.getOrNull(1)?.toIntOrNull()
                val items = expandUri(uri)
                if (items.isEmpty()) throw MpdAck(ACK_NO_EXIST, "No such directory")
                val insertedPos = hop { c ->
                    val at = posArg?.coerceIn(0, c.mediaItemCount) ?: c.mediaItemCount
                    c.addMediaItems(at, items)
                    at
                }
                // Return the id of the first inserted track. The controller timeline
                // may not have caught up yet, so record the insertion locally now.
                out.append("Id: ").append(noteItemsInserted(insertedPos, items)).append('\n')
            }
            "delete" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need pos")
                val (from, until) = parseRange(args[0])
                hop { c ->
                    val f = from.coerceIn(0, c.mediaItemCount)
                    val u = until.coerceIn(f, c.mediaItemCount)
                    // Player.removeMediaItems(fromIndex, toIndex) is an exclusive range,
                    // not (index, count): passing u - f removed the wrong span (or threw
                    // for any range not starting at 0).
                    if (f < u) c.removeMediaItems(f, u)
                }
            }
            "deleteid" -> {
                val id = args.firstOrNull()?.toIntOrNull() ?: throw MpdAck(ACK_ARG, "need id")
                hop { c ->
                    syncIdsIfNeeded(c)
                    val pos = posOfId(id)
                    if (pos < 0) throw MpdAck(ACK_NO_EXIST, "No such song")
                    // Exclusive range: (pos, 1) meant "from 22 to 1" and threw for any
                    // entry past the first position.
                    c.removeMediaItems(pos, pos + 1)
                }
            }
            "move" -> {
                if (args.size < 2) throw MpdAck(ACK_ARG, "need from and to")
                val (from, until) = parseRange(args[0])
                val to = args[1].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad to")
                hop { c -> c.moveMediaItems(from, until, to) }
            }
            "moveid" -> {
                if (args.size < 2) throw MpdAck(ACK_ARG, "need id and to")
                val id = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad id")
                val to = args[1].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad to")
                hop { c ->
                    syncIdsIfNeeded(c)
                    val pos = posOfId(id)
                    if (pos < 0) throw MpdAck(ACK_NO_EXIST, "No such song")
                    c.moveMediaItems(pos, pos + 1, to)
                }
            }
            "swap" -> {
                if (args.size < 2) throw MpdAck(ACK_ARG, "need two positions")
                val a = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad pos")
                val b = args[1].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad pos")
                hop { c ->
                    if (a == b) return@hop
                    // Swap via two moves. Media3 moveMediaItems(from, to, newIndex) removes
                    // [from, to) then inserts at newIndex in the post-removal list.
                    // a < b: move a-item to position b (shifts b-item left to b-1), then move
                    //        the b-item (now at b-1) back to position a.
                    // a > b: move a-item to position b (shifts b-item right to b+1), then move
                    //        the b-item (now at b+1) to position a in the post-removal list.
                    //        The post-removal list has one fewer item before index a, so the
                    //        target position is a (not a+1).
                    if (a < b) { c.moveMediaItems(a, a + 1, b); c.moveMediaItems(b - 1, b, a) }
                    else       { c.moveMediaItems(a, a + 1, b); c.moveMediaItems(b + 1, b + 2, a) }
                }
            }
            "swapid" -> {
                if (args.size < 2) throw MpdAck(ACK_ARG, "need two ids")
                val idA = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad id")
                val idB = args[1].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad id")
                hop { c ->
                    syncIdsIfNeeded(c)
                    val a = posOfId(idA)
                    val b = posOfId(idB)
                    if (a < 0 || b < 0) throw MpdAck(ACK_NO_EXIST, "No such song")
                    if (a == b) return@hop
                    if (a < b) { c.moveMediaItems(a, a + 1, b); c.moveMediaItems(b - 1, b, a) }
                    else       { c.moveMediaItems(a, a + 1, b); c.moveMediaItems(b + 1, b + 2, a) }
                }
            }
            "shuffle" -> {
                // MPD shuffle [range] — we just toggle shuffle mode for now
                if (args.isEmpty()) hop { it.shuffleModeEnabled = true } else {
                    val (f, u) = parseRange(args[0]); hop { c -> c.moveMediaItems(f, u, f) } // no-op placeholder
                    hop { it.shuffleModeEnabled = true }
                }
            }
            "prio", "prioid" -> {} // ignore priority
            "lsinfo" -> writeLsInfo(args.firstOrNull(), out)
            "listall", "listallinfo" -> writeListAll(args.firstOrNull(), out, withInfo = cmd == "listallinfo")
            "update", "rescan" -> {
                val job = try { library.startUpdate() } catch (e: MpdAck) { throw e }
                updateJobId = job
                out.append("updating_db: ").append(job).append('\n')
                fireIdle(setOf("update"))
            }
            "list" -> writeList(args, out)
            "find", "search", "findadd", "searchadd" -> writeFindSearch(cmd, args, out)
            "count" -> writeCount(args, out)
            "listplaylists" -> writeListPlaylists(out)
            "listplaylist" -> writeListPlaylist(args, out, withInfo = false)
            "listplaylistinfo" -> writeListPlaylist(args, out, withInfo = true)
            "load" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need playlist name")
                val items = loadStoredPlaylist(args[0])
                if (items.isEmpty()) throw MpdAck(ACK_NO_EXIST, "No such playlist")
                // Loading a stored playlist replaces the current queue (MALP expects this)
                hop { it.setMediaItems(items) }
            }
            "save" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need name")
                saveStoredPlaylist(args[0])
            }
            "rm" -> {
                if (args.isEmpty()) throw MpdAck(ACK_ARG, "need name")
                val f = playlistFile(args[0]); if (!f.exists() || !f.delete()) throw MpdAck(ACK_NO_EXIST, "No such playlist")
                invalidatePlaylistCache()
            }
             "rename" -> {
                 if (args.size < 2) throw MpdAck(ACK_ARG, "need old and new")
                 val a = playlistFile(args[0]); val b = playlistFile(args[1])
                 if (!a.exists()) throw MpdAck(ACK_NO_EXIST, "No such playlist")
                 if (b.exists()) throw MpdAck(ACK_SYSTEM, "playlist already exists")
                 if (!a.renameTo(b)) throw MpdAck(ACK_SYSTEM, "rename failed")
                 invalidatePlaylistCache()
             }
             else -> throw MpdAck(ACK_UNKNOWN, "unknown command \"$cmd\"")
         }
     }

    private val cachedArt = ThreadLocal<Pair<String, ByteArray>>()
    private val binaryLimit = ThreadLocal<Int>()

    private fun handleAlbumArt(args: List<String>, writer: BufferedWriter) {
        if (args.isEmpty()) throw MpdAck(ACK_ARG, "need uri")
        val uri = args[0]
        val offset = args.getOrNull(1)?.let { it.toIntOrNull() ?: throw MpdAck(ACK_ARG, "invalid offset") } ?: 0
        val artBytes = cachedArt.get()?.takeIf { offset > 0 && it.first == uri }?.second
            ?: getArtworkBytes(uri) ?: throw MpdAck(ACK_NO_EXIST, "no album art")
        if (offset !in 0..artBytes.size) throw MpdAck(ACK_ARG, "invalid offset")
        val count = minOf(artBytes.size - offset, binaryLimit.get() ?: 8192)
        if (offset + count < artBytes.size) cachedArt.set(uri to artBytes) else cachedArt.remove()

        writer.flush()
        val sock = clientSocket.get() ?: throw MpdAck(ACK_SYSTEM, "not connected")
        val os = sock.getOutputStream()
        os.write("size: ${artBytes.size}\nbinary: $count\n".toByteArray(Charsets.UTF_8))
        os.write(artBytes, offset, count)
        os.write("\nOK\n".toByteArray(Charsets.UTF_8))
        os.flush()
        // Mark that this command already emitted its own OK so Client doesn't append another.
        binaryResponseSent.set(true)
    }

    private fun getArtworkBytes(uri: String): ByteArray? {
        // SACD track mediaIds carry their source ISO/share after the encoded fields:
        // folder art lives beside that file, and a local path must be the real path for
        // the storage-root containment check in resolveLocalPath().
        val artUri = SacdSupport.parseTrackInfo(uri)?.srcUri ?: uri
        // 1. For the currently playing track, use ExoPlayer's already-parsed embedded
        //    artworkData (same source the player's own Now Playing screen uses). This is
        //    the most reliable path and matches exactly what the on-device UI shows.
        try {
            val current = hop { c ->
                val idx = c.currentMediaItemIndex
                if (idx < 0 || idx >= c.mediaItemCount) null
                else {
                    val item = c.getMediaItemAt(idx)
                    val path = mpdPath(item.mediaId)
                    // Use the player's merged metadata (same source as the Now Playing
                    // UI) — ExoPlayer populates it with embedded artwork during playback,
                    // while the static media item's artworkData is usually empty.
                    val art = c.mediaMetadata?.artworkData ?: item.mediaMetadata?.artworkData
                    if (path == uri && art != null && art.size in 1..Artwork.MAX_BYTES) art else null
                }
            }
            if (current != null && current.isNotEmpty()) return current
        } catch (_: Exception) {}

        var artist: String? = null
        var album: String? = null
        var title: String? = null

        try {
            // Network-share files: look for common cover images in the SMB folder
            // beside the track, mirroring the local folder-art behavior below.
            if (artUri.trim().startsWith("smb://") || artUri.trim().startsWith("/smb://")) {
                // Percent-escapes arrive from clients and from our own lsinfo output;
                // jcifs does not decode them, so decode before the lookup.
                val trackUri = decSmbUri(artUri.trim().removePrefix("/"))
                try {
                    val trackFile = SmbFile(trackUri, SmbContext.getContextForUri(trackUri))
                    if (trackFile.exists() && !trackFile.isDirectory()) {
                        val parent = SmbFile(trackFile.parent!! + "/", SmbContext.getContextForUri(trackUri))
                        val artNames = arrayOf("cover.jpg", "folder.jpg", "cover.png", "folder.png", "album.jpg", "artwork.jpg")
                        for (name in artNames) {
                            val artFile = SmbFile(trackFile.parent!! + "/" + name, SmbContext.getContextForUri(trackUri))
                            if (artFile.exists() && artFile.isFile) {
                                val bytes = artFile.inputStream.use { Artwork.read(it) }
                                if (bytes != null && bytes.isNotEmpty()) return bytes
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "No SMB folder art for ${sanitizeSmbUri(trackUri)}: ${e.javaClass.simpleName}")
                }
            } else {
            val file = resolveLocalPath(artUri)
            if (file.exists() && file.isFile) {
                // 2. Local folder artwork — the player's own UI goes straight from
                //    embedded artworkData to folder art, so match it exactly (no
                //    separate MediaMetadataRetriever pass, which could surface an
                //    embedded image the player's UI doesn't show).
                val parent = file.parentFile
                if (parent != null && parent.exists()) {
                    val artNames = arrayOf("cover.jpg", "folder.jpg", "cover.png", "folder.png", "album.jpg", "artwork.jpg")
                    for (name in artNames) {
                        val artFile = java.io.File(parent, name)
                        if (artFile.exists()) {
                            val bytes = artFile.inputStream().use { Artwork.read(it) }
                            if (bytes != null && bytes.isNotEmpty()) return bytes
                        }
                    }
                }

                // Remember metadata for online fallback (local files)
                library.lookup(file.absolutePath)?.let {
                    artist = it.artist.ifBlank { null }
                    album = it.album.ifBlank { null }
                    title = it.title.ifBlank { null }
                }
            }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting artwork: ${e.javaClass.simpleName}")
        }

        // 4. Online fallback (mirrors the player's own UI) — for files/streams
        //    that have no local artwork. Uses the current track's metadata when
        //    the library has no entry (e.g. internet radio streams), but only when
        //    the client asked for the track that is actually playing: otherwise a
        //    different queue entry without local art was answered with this song's
        //    cover.
        if (artist.isNullOrBlank()) {
            try {
                hop { c ->
                    val idx = c.currentMediaItemIndex
                    if (idx >= 0 && idx < c.mediaItemCount) {
                        val item = c.getMediaItemAt(idx)
                        val itemUri = SacdSupport.parseTrackInfo(item.mediaId)?.srcUri ?: item.mediaId
                        if (itemUri != artUri) return@hop
                        val isStream = item.mediaId.startsWith("http://") || item.mediaId.startsWith("https://")
                        if (isStream) {
                            // Streams: use the live track info (icyInfo) so the search
                            // finds the actual song's artwork, not the stream's own name.
                            val info = TrackInfoResolver.resolve(c, PlaybackService.icyInfo)
                            val station = PlaybackService.icyInfo?.station?.takeIf { it.isNotBlank() }
                            // If the only "artist" is the station name, drop it so the
                            // search keys off the actual track title instead of a generic
                            // station name (which rarely matches any album).
                            artist = info.artist.takeIf { it.isNotBlank() && it != "Unknown Artist" && it != station }
                            title = info.track.takeIf { it.isNotBlank() && it != "Unknown Title" }
                            album = info.album.takeIf { it.isNotBlank() }
                        } else {
                            val mm = item.mediaMetadata
                            artist = mm?.artist?.toString()?.takeIf { it.isNotBlank() }
                            album = mm?.albumTitle?.toString()?.takeIf { it.isNotBlank() }
                            title = mm?.title?.toString()?.takeIf { it.isNotBlank() }
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        if (!artist.isNullOrBlank() || !title.isNullOrBlank()) {
            return fetchOnlineArt(artist, album, title)
        }
        return null
    }

    private fun fetchOnlineArt(artist: String?, album: String?, title: String?): ByteArray? {
        return try {
            val parts = listOfNotNull(
                artist?.takeIf { it.isNotBlank() },
                album?.takeIf { it.isNotBlank() },
                title?.takeIf { it.isNotBlank() }
            )
            if (parts.isEmpty()) return null
            val term = Uri.encode(parts.joinToString(" "))

            // MusicBrainz release search -> Cover Art Archive. Tried FIRST to match
            // the player's own Now Playing UI, so both surfaces show the same art.
            val query = if (!album.isNullOrBlank() && !artist.isNullOrBlank())
                "release:\"${mbEscape(album)}\" AND artist:\"${mbEscape(artist)}\""
            else if (!artist.isNullOrBlank())
                "recording:\"${mbEscape(title ?: "")}\" AND artist:\"${mbEscape(artist)}\""
            else
                "recording:\"${mbEscape(title ?: "")}\""
            val mbUrl = "https://musicbrainz.org/ws/2/release/?query=${Uri.encode(query)}&limit=5&fmt=json"
            val mbJson = httpGetString(mbUrl)
            if (mbJson != null) {
                val releases = JSONObject(mbJson).optJSONArray("releases")
                if (releases != null && releases.length() > 0) {
                    var bestMbid: String? = null
                    var bestScore = -1
                    for (i in 0 until releases.length()) {
                        val rel = releases.getJSONObject(i)
                        val score = rel.optInt("score", 0)
                        if (score > bestScore) { bestScore = score; bestMbid = rel.optString("id").takeIf { it.isNotBlank() } }
                    }
                    if (!bestMbid.isNullOrBlank()) {
                        val b = httpGetBytes("https://coverartarchive.org/release/$bestMbid/front-250")
                        if (b != null && b.isNotEmpty()) return b
                    }
                }
            }

            // Fallback: iTunes Search API (mirrors the player's own fallback order).
            val itunes = httpGetString("https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=5")
            if (itunes != null) {
                val results = JSONObject(itunes).optJSONArray("results")
                if (results != null && results.length() > 0) {
                    val artUrl = results.getJSONObject(0)
                        .optString("artworkUrl100").takeIf { it.isNotBlank() }
                        ?.replace("100x100bb", "600x600bb")
                    if (artUrl != null) {
                        val b = httpGetBytes(artUrl)
                        if (b != null && b.isNotEmpty()) return b
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.d(TAG, "Online artwork lookup failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun mbEscape(s: String): String = s.replace("\"", "\\\"").take(100)

    private val artHttpClient: OkHttpClient by lazy {
        // The worst-case lookup path is 3 sequential HTTP calls:
        //   MusicBrainz query → Cover Art Archive download → iTunes fallback.
        // Each call must fit within a budget that keeps the total response time
        // under the Remote client's 10 s socket read timeout (MpdClient.kt:45).
        // Budget: 3 × (1 s connect + 1.5 s read) = 7.5 s — leaves ≥2 s margin
        // for network RTT and response streaming.
        OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun httpGetString(url: String): String? {
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", "BitperfectPlayer/2.3 (https://github.com/antoxa78/BitperfectPlayer)")
                .header("Accept", "application/json")
                .build()
            artHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.byteStream()?.let { Artwork.read(it, 256 * 1024)?.decodeToString() } else null
            }
        } catch (e: Exception) {
            Log.d(TAG, "Artwork HTTP GET failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun httpGetBytes(url: String): ByteArray? {
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", "BitperfectPlayer/2.3 (https://github.com/antoxa78/BitperfectPlayer)")
                .build()
            artHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.byteStream()?.let { Artwork.read(it) } else null
            }
        } catch (e: Exception) {
            Log.d(TAG, "Artwork HTTP GET bytes failed: ${e.javaClass.simpleName}")
            null
        }
    }

    // ── Status helpers ──────────────────────────────────────────────────────

    private fun writeStats(out: StringBuilder) {
        val (artists, albums, songs) = library.counts()
        val playtime = library.totalPlaytimeSec()
        val uptime = (System.currentTimeMillis() - startedAtMs) / 1000
        out.append("artists: ").append(artists).append('\n')
        out.append("albums: ").append(albums).append('\n')
        out.append("songs: ").append(songs).append('\n')
        out.append("uptime: ").append(uptime).append('\n')
        out.append("playtime: ").append(playtime).append('\n')
        out.append("db_playtime: ").append(playtime).append('\n')
        out.append("db_update: ").append(library.lastUpdated()).append('\n')
    }

    private data class StatusSnap(
        val state: String, val vol: Int, val repeat: Int, val random: Int, val single: Int,
        val qv: Int, val count: Int, val index: Int, val songId: Int, val nextSong: Int, val nextId: Int,
        val posSec: Long, val durMs: Long, val playbackState: Int, val posMs: Long,
        val bitrate: Int, val sr: Int, val ch: Int, val bits: Int, val hasAudio: Boolean, val updating: Int?
    )

    private fun writeStatus(out: StringBuilder) {
        val s = hop { c ->
            syncIdsIfNeeded(c)
            // Use playWhenReady for buffering: isPlaying is false while buffering even though user wants play
            val state = when (c.playbackState) {
                Player.STATE_READY -> if (c.isPlaying) "play" else "pause"
                Player.STATE_BUFFERING -> if (c.playWhenReady) "play" else "pause"
                // With a USB DAC connected, pause() releases the AudioTrack
                // (direct-only usb_audio HAL pins the DAC otherwise), so the
                // player sits at STATE_IDLE with the queue and position intact —
                // that is a pause, not a stop, to MPD clients.
                Player.STATE_IDLE -> if (!c.playWhenReady && c.mediaItemCount > 0) "pause" else "stop"
                else -> "stop"
            }
            val fmt = findAudioFormat(c)
            StatusSnap(
                state = state, vol = -1,
                repeat = if (c.repeatMode == Player.REPEAT_MODE_ALL || c.repeatMode == Player.REPEAT_MODE_ONE) 1 else 0,
                random = if (c.shuffleModeEnabled) 1 else 0,
                single = if (c.repeatMode == Player.REPEAT_MODE_ONE) 1 else 0,
                qv = synchronized(qLock) { queueVersion },
                count = c.mediaItemCount, index = c.currentMediaItemIndex,
                songId = if (c.currentMediaItemIndex >= 0) idOfPos(c.currentMediaItemIndex) else -1,
                nextSong = if (c.mediaItemCount > c.currentMediaItemIndex + 1) c.currentMediaItemIndex + 1 else -1,
                nextId = if (c.mediaItemCount > c.currentMediaItemIndex + 1) idOfPos(c.currentMediaItemIndex + 1) else -1,
                posSec = c.currentPosition / 1000, durMs = c.duration, playbackState = c.playbackState, posMs = c.currentPosition,
                bitrate = fmt?.bitrate ?: 0, sr = fmt?.sampleRate ?: 0, ch = fmt?.channelCount ?: 0, bits = fmt?.let { pcmBits(it) } ?: 0,
                hasAudio = fmt != null, updating = if (library.scanning) updateJobId else null
            )
        }
        out.append("volume: ").append(s.vol).append('\n')
        out.append("repeat: ").append(s.repeat).append('\n')
        out.append("random: ").append(s.random).append('\n')
        out.append("single: ").append(s.single).append('\n')
        out.append("consume: 0\n")
        out.append("partition: default\n")
        out.append("playlist: ").append(s.qv).append('\n')
        out.append("playlistlength: ").append(s.count).append('\n')
        if (s.count > 0 && s.index >= 0) {
            out.append("song: ").append(s.index).append('\n')
            out.append("songid: ").append(s.songId).append('\n')
            if (s.nextSong >= 0) {
                out.append("nextsong: ").append(s.nextSong).append('\n')
                out.append("nextsongid: ").append(s.nextId).append('\n')
            }
        }
        if (s.durMs != C.TIME_UNSET && s.durMs > 0) {
            val durSec = s.durMs / 1000
            out.append("time: ").append(s.posSec).append(":").append(durSec).append('\n')
            out.append("elapsed: ").append(String.format(Locale.US, "%.3f", s.posMs / 1000.0)).append('\n')
            out.append("duration: ").append(String.format(Locale.US, "%.3f", s.durMs / 1000.0)).append('\n')
        } else if (s.playbackState != Player.STATE_IDLE) {
            out.append("time: ").append(s.posSec).append('\n')
            out.append("elapsed: ").append(String.format(Locale.US, "%.3f", s.posMs / 1000.0)).append('\n')
        }
        if (s.hasAudio) {
            if (s.bitrate > 0) out.append("bitrate: ").append(s.bitrate / 1000).append('\n')
            val sr = if (s.sr > 0) s.sr else 44100
            val ch = if (s.ch > 0) s.ch else 2
            val bits = if (s.bits != 0) s.bits else 16
            out.append("audio: ").append(sr).append(":").append(bits).append(":").append(ch).append('\n')
        }
        s.updating?.let { out.append("updating_db: ").append(it).append('\n') }
        out.append("xfade: 0\n")
        out.append("mixrampdb: 0.000000\n")
        out.append("mixrampdelay: nan\n")
        out.append("state: ").append(s.state).append('\n')
    }

    private fun writeCurrentsong(out: StringBuilder) {
        hop { c ->
            syncIdsIfNeeded(c)
            val idx = c.currentMediaItemIndex
            if (idx < 0 || idx >= c.mediaItemCount) return@hop
            appendSong(c, idx, out, useLiveCurrent = true)
        }
    }

    private fun writePlaylistInfo(args: List<String>, out: StringBuilder) {
        hop { c ->
            syncIdsIfNeeded(c)
            if (args.isEmpty()) {
                for (i in 0 until c.mediaItemCount) appendSong(c, i, out)
            } else {
                val (from, until) = parseRange(args[0])
                for (i in from until minOf(until, c.mediaItemCount)) appendSong(c, i, out)
            }
        }
    }

    private fun writePlaylistId(args: List<String>, out: StringBuilder) {
        hop { c ->
            syncIdsIfNeeded(c)
            if (args.isEmpty()) {
                for (i in 0 until c.mediaItemCount) appendSong(c, i, out)
            } else {
                val id = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad id")
                val pos = posOfId(id); if (pos < 0) throw MpdAck(ACK_NO_EXIST, "No such song")
                appendSong(c, pos, out)
            }
        }
    }

    private fun writePlChanges(args: List<String>, out: StringBuilder, posOnly: Boolean) {
        if (args.isEmpty()) throw MpdAck(ACK_ARG, "need version")
        val ver = args[0].toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad version")
        val qv = synchronized(qLock) { queueVersion }
        if (ver >= qv) return
        // For simplicity return full playlist (MALP handles it)
        hop { c ->
            syncIdsIfNeeded(c)
            val range = if (args.size >= 2) parseRange(args[1]) else 0 to c.mediaItemCount
            for (i in range.first until minOf(range.second, c.mediaItemCount)) {
                if (posOnly) { out.append("cpos: ").append(i).append('\n'); out.append("Id: ").append(idOfPos(i)).append('\n') }
                else appendSong(c, i, out)
            }
        }
    }

    private fun appendSong(c: MediaController, pos: Int, out: StringBuilder, useLiveCurrent: Boolean = false) {
        val item = c.getMediaItemAt(pos)
        val uri = item.mediaId
        val filePath = mpdPath(uri)
        val id = idOfPos(pos)
        out.append("file: ").append(filePath).append('\n')
        val lastMod = try {
            val f = File(Uri.decode(uri.removePrefix("file://")))
            if (f.exists()) iso8601(f.lastModified()) else iso8601(System.currentTimeMillis())
        } catch (_: Exception) { iso8601(System.currentTimeMillis()) }
        out.append("Last-Modified: ").append(lastMod).append('\n')
        // duration
        val durMs = c.duration.takeIf { pos == c.currentMediaItemIndex && it != C.TIME_UNSET } ?: C.TIME_UNSET
        val lib = try { library.lookup(File(Uri.decode(uri.removePrefix("file://"))).absolutePath) } catch (_: Exception) { null }
        val secs = when {
            durMs != C.TIME_UNSET && pos == c.currentMediaItemIndex -> (durMs / 1000).toInt()
            lib != null && lib.durationSec > 0 -> lib.durationSec
            else -> -1
        }
        if (secs >= 0) { out.append("Time: ").append(secs).append('\n'); out.append("duration: ").append(String.format(Locale.US, "%.3f", secs.toDouble())).append('\n') }
        // The current song reports the same resolved track/artist as the app's own
        // UI (live tags for local files, ICY StreamTitle for radio streams), so
        // MALP shows the same info as the Now Playing screen.
        var title: String? = null
        var artist = ""
        var album = ""
        var albumArtist = ""
        var genre = ""
        var trackNo = 0
        var discNo = 0
        val isStream = uri.startsWith("http://") || uri.startsWith("https://")
        // Use live tags for the current song only when showing it as "now playing"
        // (currentsong). In the playlist listing, keep the stream's stored name so
        // the live ICY track title doesn't overwrite the stream's own tag.
        if (pos == c.currentMediaItemIndex && (useLiveCurrent || !isStream)) {
            val info = TrackInfoResolver.resolve(c, PlaybackService.icyInfo)
            if (info.track != "Unknown Title") title = info.track
            if (info.artist != "Unknown Artist") artist = info.artist
            album = info.album
            // Live tags (extracted from the file during playback) are richer than
            // the static item metadata — e.g. external-drive files carry album,
            // track and disc tags that the MPD library never scanned.
            val live = if (isStream) null else c.mediaMetadata
            albumArtist = live?.albumArtist?.toString()?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.albumArtist?.toString()?.takeIf { it.isNotBlank() } ?: ""
            genre = live?.genre?.toString()?.takeIf { it.isNotBlank() } ?: ""
            trackNo = live?.trackNumber ?: 0
            discNo = live?.discNumber ?: 0
        } else {
            // In the playlist listing the queue item's title is the original stream
            // name (it is never overwritten with the live track), so use it directly.
            title = item.mediaMetadata.title?.toString()
            artist = item.mediaMetadata.artist?.toString()?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.albumArtist?.toString()?.takeIf { it.isNotBlank() } ?: ""
            album = item.mediaMetadata.albumTitle?.toString() ?: ""
            albumArtist = item.mediaMetadata.albumArtist?.toString()?.takeIf { it.isNotBlank() } ?: ""
        }
        val finalTitle = title?.takeIf { it.isNotBlank() } ?: lib?.title ?: File(filePath).nameWithoutExtension
        val finalArtist = artist.takeIf { it.isNotBlank() } ?: lib?.artist ?: ""
        album = album.takeIf { it.isNotBlank() } ?: lib?.album ?: ""
        albumArtist = albumArtist.takeIf { it.isNotBlank() } ?: lib?.albumArtist ?: ""
        genre = genre.takeIf { it.isNotBlank() } ?: lib?.genre ?: ""
        trackNo = trackNo.takeIf { it > 0 } ?: lib?.trackNo ?: 0
        if (finalArtist.isNotBlank()) out.append("Artist: ").append(finalArtist).append('\n')
        if (albumArtist.isNotBlank() && albumArtist != finalArtist) out.append("AlbumArtist: ").append(albumArtist).append('\n')
        if (album.isNotBlank()) out.append("Album: ").append(album).append('\n')
        out.append("Title: ").append(finalTitle).append('\n')
        if (trackNo > 0) out.append("Track: ").append(trackNo).append('\n')
        if (discNo > 0) out.append("Disc: ").append(discNo).append('\n')
        if (genre.isNotBlank()) out.append("Genre: ").append(genre).append('\n')
        // Format line per song (optional)
        val fmt = findAudioFormat(c).takeIf { pos == c.currentMediaItemIndex }
        if (fmt != null) {
            val sr = if (fmt.sampleRate > 0) fmt.sampleRate else null
            val ch = if (fmt.channelCount > 0) fmt.channelCount else null
            val bits = pcmBits(fmt)
            if (sr != null && ch != null && bits != null) out.append("Format: ").append(sr).append(":").append(bits).append(":").append(ch).append('\n')
        }
        out.append("Pos: ").append(pos).append('\n')
        out.append("Id: ").append(id).append('\n')
    }

    // ── Filesystem browsing ────────────────────────────────────────────────

    private fun storageRoots(): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        val seen = HashSet<String>()

        fun tryAdd(f: File, label: String) {
            val p = f.absolutePath.trimEnd('/')
            if (p.isEmpty() || !f.exists() || !f.isDirectory || seen.contains(p)) return
            // canRead() is unreliable on Android TV / Shield mounts; listing is the real test.
            val readable = try { f.list() != null } catch (e: Exception) { false }
            if (!readable) return
            seen.add(p)
            out.add(f to label)
        }

        val primary = Environment.getExternalStorageDirectory()
        if (primary != null && primary.isDirectory) tryAdd(primary, "Internal Storage")
        try {
            File("/storage").listFiles()?.forEach { f ->
                val n = f.name
                if (n == "emulated" || n == "self" || n.startsWith("private") || n.startsWith("enc_")) return@forEach
                tryAdd(f, n)
            }
        } catch (_: Exception) {}

        // Some Android TV builds expose removable volumes (USB SSD / flash) only via
        // /mnt/media_rw or lack a readable /storage/<vol> FUSE view. Sweep /proc/mounts
        // as a fallback, mirroring MainFragment.detectExternalDrives().
        try {
            val removableFs = setOf("vfat", "exfat", "ntfs", "ntfs3", "ext4", "ext3", "ext2", "f2fs", "sdfat", "fuse", "fuseblk")
            val skipPrefixes = listOf("/mnt/runtime", "/mnt/installer", "/mnt/androidwritable", "/mnt/user",
                "/mnt/pass_through", "/mnt/appfuse", "/mnt/asec", "/mnt/obb", "/mnt/expand", "/mnt/secure")
            java.io.BufferedReader(java.io.FileReader("/proc/mounts")).use { reader ->
                reader.lineSequence().forEach { line ->
                    val parts = line.split(" ")
                    if (parts.size < 3) return@forEach
                    val mount = parts[1]
                    val fsType = parts[2]
                    if (fsType !in removableFs) return@forEach
                    if (!mount.startsWith("/storage/") && !mount.startsWith("/mnt/media_rw/")) return@forEach
                    if (skipPrefixes.any { mount.startsWith(it) }) return@forEach
                    val name = mount.substringAfterLast('/')
                    // Skip if a /storage view of the same volume exists — it was already
                    // handled (or is gated the same way by the FUSE daemon).
                    if (mount.startsWith("/mnt/media_rw/") && File("/storage/$name").isDirectory) return@forEach
                    tryAdd(File(mount), name)
                }
            }
        } catch (_: Exception) {}

        return out
    }

    /** Canonical root directories a local path is allowed to live in. */
    private fun storageRootPaths(): List<String> =
        storageRoots().map { it.first.absolutePath.trimEnd('/') } + "/storage"

    private fun canonicalPath(f: File): String =
        try { f.canonicalPath } catch (_: Exception) { f.absolutePath }

    private fun isUnderRoots(canonPath: String, roots: List<String>): Boolean =
        roots.any { canonPath == it || canonPath.startsWith("$it/") }

    /** True when [f] resolves inside one of the browsable storage roots (or /storage). */
    private fun isUnderStorageRoots(f: File): Boolean = isUnderRoots(canonicalPath(f), storageRootPaths())

    private fun resolveLocalPath(mpdUri: String): File {
        val trimmed = mpdUri.trim()
        if (trimmed.isEmpty() || trimmed == "/") throw MpdAck(ACK_NO_EXIST, "use lsinfo with empty uri for roots")
        // Special case: /storage itself → treat as roots listing
        if (trimmed == "/storage" || trimmed == "storage") {
            return File("/storage")
        }
        val decoded = Uri.decode(trimmed)
        val f = File(decoded)
        if (!f.isAbsolute) throw MpdAck(ACK_ARG, "relative paths not supported")
        // /storage is the parent of all roots — allow it
        if (f.absolutePath == "/storage") return f
        if (!isUnderStorageRoots(f)) throw MpdAck(ACK_NO_EXIST, "No such directory")
        return f
    }

    // ── SMB share browsing (virtual smb:// roots) ─────────────────────────

    private fun isSmbPath(p: String): Boolean = SmbUris.isSmb(p.trim())

    /**
     * Decodes percent-escapes in an incoming smb:// URI. jcifs does not do this
     * itself, so without it a client that percent-encodes a path containing a space
     * (`%20`) finds nothing on the share.
     *
     * Note this is tolerance on the *receive* side only, deliberately not applied
     * when emitting: per the MPD protocol, arguments containing spaces are to be
     * wrapped in double quotation marks (which tokenize() already handles), and
     * response values are raw text after `NAME: `, where a literal space is
     * unambiguous. Percent-encoding outgoing URIs would just surface `%20` in
     * clients instead of a readable path.
     */
    private fun decSmbUri(raw: String): String {
        return SmbUris.decodeMpdPath(raw.trim())
    }

    /** Strips `user:pass@` from an smb:// URI before it is sent to a client. */
    private fun sanitizeSmbUri(uri: String): String = SmbUris.publicPath(uri)

    /**
     * Loads the player's configured network shares from the "SmbShares" prefs
     * (the same store MainFragment uses) and returns each as a credential-free
     * smb:// root URI, e.g. smb://ip/share/. Credentials never leave the server;
     * [SmbContext] resolves the login when a client sends the URI back.
     */
    private fun smbShareRoots(): List<String> {
        val roots = ArrayList<String>()
        try {
            val prefs = appContext.getSharedPreferences("SmbShares", Context.MODE_PRIVATE)
            val json = prefs.getString("shares", "[]") ?: "[]"
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ip = obj.optString("ip").trim()
                val share = obj.optString("share").trim()
                if (ip.isEmpty() || share.isEmpty()) continue
                val encShare = Uri.encode(share)
                roots.add("smb://$ip/$encShare/")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load SMB share roots: ${e.javaClass.simpleName}")
        }
        return roots
    }

    private fun writeSmbLsInfo(mpdUri: String, out: StringBuilder) {
        try {
            // jcifs-ng child .path includes the share segment only when the parent
            // URI ends with '/'. The remote normalizes away that trailing slash (it
            // sends "smb://host/share" not "smb://host/share/"), which would make
            // child paths lose the share ("smb://host/child"). Re-add it so the
            // emitted child URIs keep the full "smb://host/share/child" prefix.
            val dirUri = mpdUri.let { if (it.endsWith("/")) it else "$it/" }
            val dir = SmbFile(dirUri, SmbContext.getContextForUri(dirUri))
            if (!dir.exists() || !dir.isDirectory) throw MpdAck(ACK_NO_EXIST, "No such directory")
            val children = try { dir.listFiles() } catch (e: Exception) { null } ?: throw MpdAck(ACK_NO_EXIST, "No such directory")
            val sorted = sortFolderFirst(children, { it.isDirectory() }, { it.name })
            for (f in sorted) {
                val name = f.name.trimEnd('/')
                if (name.startsWith(".")) continue
                val isDir = f.isDirectory()
                if (isDir) {
                    // Raw, unencoded — matches reference MPD. Response values are the
                    // rest of the line, so spaces are unambiguous; clients quote the URI
                    // when sending it back as a command argument.
                    out.append("directory: ").append(sanitizeSmbUri(f.path.trimEnd('/'))).append('/').append('\n')
                } else if (MpdLibrary.isAudioFile(name)) {
                    out.append("file: ").append(sanitizeSmbUri(f.path)).append('\n')
                    out.append("Title: ").append(name).append('\n')
                } else if (PlaylistParser.isPlaylistName(name)) {
                    out.append("playlist: ").append(sanitizeSmbUri(f.path)).append('\n')
                }
            }
        } catch (e: MpdAck) {
            throw e
        } catch (e: Exception) {
            // jcifs-ng throws here (e.g. "The network name cannot be found.") for
            // unreachable/invalid shares. Surface it as a normal MPD ACK so the
            // client sees the error instead of the connection being dropped.
            throw MpdAck(ACK_NO_EXIST, "Cannot access SMB directory: ${e.javaClass.simpleName}")
        }
    }

    private fun writeLsInfo(arg: String?, out: StringBuilder) {
        // /storage and empty both list roots — MALP sometimes does lsinfo "/storage"
        if (arg.isNullOrBlank() || arg == "/" || arg == "/storage" || arg == "storage") {
            // Network shares appear first (virtual roots)
            for (root in smbShareRoots()) {
                out.append("directory: ").append(root).append('\n')
            }
            for ((root, label) in storageRoots()) {
                out.append("directory: ").append(root.absolutePath).append('\n')
                out.append("Last-Modified: ").append(iso8601(root.lastModified())).append('\n')
            }
            // stored playlists at root
            if (playlistDir.isDirectory) {
                playlistDir.listFiles()?.filter { it.isFile && PlaylistParser.isPlaylistName(it.name) }
                    ?.sortedBy { it.name.lowercase() }
                    ?.forEach { out.append("playlist: ").append(it.nameWithoutExtension).append('\n'); out.append("Last-Modified: ").append(iso8601(it.lastModified())).append('\n') }
            }
            return
        }
        // Network share browsing — the mpdUri is a virtual smb:// directory.
        if (isSmbPath(arg)) {
            writeSmbLsInfo(decSmbUri(arg.trim().removePrefix("/")), out)
            return
        }
        val dir = resolveLocalPath(arg)
        if (!dir.exists() || !dir.isDirectory) throw MpdAck(ACK_NO_EXIST, "No such directory")
        val files = try { dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) } catch (_: Exception) { null }
            ?: throw MpdAck(ACK_NO_EXIST, "No such directory")
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                out.append("directory: ").append(f.absolutePath).append('\n')
                out.append("Last-Modified: ").append(iso8601(f.lastModified())).append('\n')
            } else if (PlaylistParser.isPlaylistName(f.name)) {
                out.append("playlist: ").append(f.absolutePath).append('\n')
                out.append("Last-Modified: ").append(iso8601(f.lastModified())).append('\n')
            } else if (MpdLibrary.isAudioFile(f.name)) {
                out.append("file: ").append(f.absolutePath).append('\n')
                out.append("Last-Modified: ").append(iso8601(f.lastModified())).append('\n')
                val lib = library.lookup(f.absolutePath)
                if (lib != null) {
                    if (lib.artist.isNotBlank()) out.append("Artist: ").append(lib.artist).append('\n')
                    if (lib.album.isNotBlank()) out.append("Album: ").append(lib.album).append('\n')
                    out.append("Title: ").append(lib.title).append('\n')
                    if (lib.durationSec > 0) { out.append("Time: ").append(lib.durationSec).append('\n'); out.append("duration: ").append(String.format(Locale.US, "%.3f", lib.durationSec.toDouble())).append('\n') }
                } else {
                    out.append("Title: ").append(f.nameWithoutExtension).append('\n')
                }
            }
        }
    }

    private fun writeListAll(arg: String?, out: StringBuilder, withInfo: Boolean) {
        val base = if (arg.isNullOrBlank() || arg == "/") null else resolveLocalPath(arg)
        val roots = if (base != null) listOf(base) else storageRoots().map { it.first }
        for (root in roots) walkListAll(root, out, withInfo)
    }

    private fun walkListAll(dir: File, out: StringBuilder, withInfo: Boolean) {
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return
        for (f in children) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) { out.append("directory: ").append(f.absolutePath).append('\n'); walkListAll(f, out, withInfo) }
            else if (MpdLibrary.isAudioFile(f.name)) {
                out.append("file: ").append(f.absolutePath).append('\n')
                if (withInfo) {
                    val lib = library.lookup(f.absolutePath)
                    if (lib != null) { out.append("Title: ").append(lib.title).append('\n'); if (lib.artist.isNotBlank()) out.append("Artist: ").append(lib.artist).append('\n') }
                }
            }
        }
    }

    // ── list / find / search ──────────────────────────────────────────────

    private fun writeList(args: List<String>, out: StringBuilder) {
        if (args.isEmpty()) throw MpdAck(ACK_ARG, "need tag")
        val tag = args[0]
        val filterArgs = args.drop(1)
        val tracks = if (filterArgs.isEmpty()) library.all()
        else library.queryAll(parseOldFilter(filterArgs, substring = false))
        val values: List<String> = when (tag.lowercase()) {
            "artist" -> tracks.map { it.artist.ifBlank { "Unknown Artist" } }
            "albumartist" -> tracks.map { (it.albumArtist.ifBlank { it.artist }).ifBlank { "Unknown Artist" } }
            "album" -> tracks.map { it.album.ifBlank { "Unknown Album" } }
            "title" -> tracks.map { it.title }
            "genre" -> tracks.mapNotNull { it.genre.takeIf { g -> g.isNotBlank() } }
            else -> throw MpdAck(ACK_ARG, "unknown tag $tag")
        }.distinctBy { it.lowercase() }.sortedWith(compareBy { it.lowercase() })
        for (v in values) out.append(tag).append(": ").append(v).append('\n')
    }

    private fun writeFindSearch(cmd: String, args: List<String>, out: StringBuilder) {
        val isSearch = cmd.startsWith("search")
        val isAdd = cmd.endsWith("add")
        // strip window [start:end] suffix if present
        val window = args.lastOrNull()?.let { parseWindow(it) }
        val filterArgs = if (window != null && args.isNotEmpty()) args.dropLast(1) else args
        // strip leading -- if present
        val stripped = if (filterArgs.firstOrNull() == "--") filterArgs.drop(1) else filterArgs
        val nodes: List<MpdLibrary.FNode> = when {
            stripped.isEmpty() -> emptyList()
            stripped.size == 1 && stripped[0].startsWith("(") -> listOf(parseFilterExpr(stripped[0]))
            stripped.size >= 1 && stripped[0].startsWith("(") -> {
                // MALP sometimes sends single parenthesized expr as one arg
                listOf(parseFilterExpr(stripped.joinToString(" ")))
            }
            else -> parseOldFilter(stripped, substring = isSearch)
        }
        var results = library.queryAll(nodes)
        if (window != null) {
            val (a, b) = window
            results = results.subList(a.coerceIn(0, results.size), b.coerceIn(a, results.size))
        }
        if (isAdd) {
            val items = results.mapNotNull { t -> File(t.path).takeIf { it.exists() }?.let { fileToMediaItem(it, t) } }
            if (items.isNotEmpty()) hop { it.addMediaItems(items) }
            return
        }
        for (t in results) {
            out.append("file: ").append(t.path).append('\n')
            out.append("Last-Modified: ").append(iso8601(t.lastModified)).append('\n')
            if (t.durationSec > 0) { out.append("Time: ").append(t.durationSec).append('\n'); out.append("duration: ").append(String.format(Locale.US, "%.3f", t.durationSec.toDouble())).append('\n') }
            if (t.artist.isNotBlank()) out.append("Artist: ").append(t.artist).append('\n')
            if (t.album.isNotBlank()) out.append("Album: ").append(t.album).append('\n')
            out.append("Title: ").append(t.title).append('\n')
            if (t.trackNo > 0) out.append("Track: ").append(t.trackNo).append('\n')
            if (t.genre.isNotBlank()) out.append("Genre: ").append(t.genre).append('\n')
        }
    }

    private fun writeCount(args: List<String>, out: StringBuilder) {
        val stripped = if (args.firstOrNull() == "--") args.drop(1) else args
        val nodes = if (stripped.isEmpty()) emptyList() else if (stripped[0].startsWith("(")) listOf(parseFilterExpr(stripped.joinToString(" "))) else parseOldFilter(stripped, substring = false)
        val results = library.queryAll(nodes)
        out.append("songs: ").append(results.size).append('\n')
        out.append("playtime: ").append(results.sumOf { it.durationSec.toLong() }).append('\n')
    }

    // ── Stored playlists ──────────────────────────────────────────────────

    private fun playlistFile(name: String): File {
        val safe = name.substringAfterLast('/').substringAfterLast('\\')
        if (safe.contains("..") || safe.isBlank()) throw MpdAck(ACK_ARG, "invalid playlist name")
        val withExt = if (safe.lowercase().endsWith(".m3u") || safe.lowercase().endsWith(".m3u8")) safe else "$safe.m3u"
        return File(playlistDir, withExt)
    }

    private fun writeListPlaylists(out: StringBuilder) {
        val byName = LinkedHashMap<String, Long>()
        cachedPlaylists().forEach { (name, f) -> byName[name] = f.lastModified() }
        byName.toSortedMap().forEach { (name, ts) ->
            out.append("playlist: ").append(name).append('\n')
            out.append("Last-Modified: ").append(iso8601(ts)).append('\n')
        }
    }

    // Discovered playlists: the dedicated Playlists dir plus any playlist files
    // found across the registered library folders. Cached briefly so listplaylists
    // stays responsive on large libraries.
    private val playlistCacheLock = Any()
    private var playlistCache: Map<String, File>? = null
    private var playlistCacheAt = 0L

    private fun cachedPlaylists(): Map<String, File> = synchronized(playlistCacheLock) {
        val now = System.currentTimeMillis()
        if (playlistCache == null || now - playlistCacheAt > 10_000L) {
            val map = LinkedHashMap<String, File>()
            if (playlistDir.isDirectory) {
                playlistDir.listFiles()?.forEach { f ->
                    if (f.isFile && PlaylistParser.isPlaylistName(f.name)) {
                        if (!map.containsKey(f.nameWithoutExtension)) map[f.nameWithoutExtension] = f
                    }
                }
            }
            library.findPlaylistFiles().forEach { (k, v) -> if (!map.containsKey(k)) map[k] = v }
            playlistCache = map
            playlistCacheAt = now
        }
        playlistCache ?: emptyMap()
    }

    private fun invalidatePlaylistCache() = synchronized(playlistCacheLock) { playlistCache = null }

    private fun findPlaylist(name: String): File? {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return null
        // Only treat real playlist files as playlists — matching by exists()/isFile
        // alone would hijack "add <dir>" or "add <song.mp3>" into an empty playlist
        // parse (BUG). Absolute paths must also stay inside the browsable roots:
        // otherwise `load /data/local/tmp/evil.m3u` could pull in arbitrary files.
        File(trimmed).takeIf { it.isFile && isPlaylistFile(it.name) && isUnderStorageRoots(it) }?.let { return it }
        return MpdServer.resolveStoredPlaylist(trimmed, cachedPlaylists())
    }

    private fun isPlaylistFile(name: String): Boolean = PlaylistParser.isPlaylistName(name)

    private fun writeListPlaylist(args: List<String>, out: StringBuilder, withInfo: Boolean) {
        if (args.isEmpty()) throw MpdAck(ACK_ARG, "need playlist name")
        val f = findPlaylist(args[0]) ?: throw MpdAck(ACK_NO_EXIST, "No such playlist")
        for (entry in parseM3uEntries(f)) {
            out.append("file: ").append(sanitizeSmbUri(entry.raw)).append('\n')
            if (withInfo) {
                var title: String? = null
                var artist = ""
                if (entry.path.startsWith("http://") || entry.path.startsWith("https://")) {
                    // Radio station: show the playlist's station name instead of the raw URL.
                    val rawTitle = entry.title ?: ""
                    if (rawTitle.isNotBlank()) {
                        var splitArtist = ""
                        var splitTrack: String = rawTitle
                        for (d in TrackInfoResolver.TITLE_DELIMITERS) {
                            val idx = splitTrack.indexOf(d)
                            if (idx >= 0) {
                                splitArtist = splitTrack.substring(0, idx).trim()
                                splitTrack = splitTrack.substring(idx + d.length).trim()
                                break
                            }
                        }
                        if (splitTrack.isNotBlank()) title = splitTrack
                        if (splitArtist.isNotBlank()) artist = splitArtist
                    } else {
                        title = entry.path.substringAfterLast('/').takeIf { it.isNotBlank() }
                    }
                } else {
                    val lib = try { library.lookup(entry.path) } catch (_: Exception) { null }
                    if (lib != null) {
                        title = lib.title
                        if (lib.artist.isNotBlank()) artist = lib.artist
                    } else {
                        title = entry.title?.takeIf { it.isNotBlank() }
                            ?: entry.path.substringAfterLast('/').substringBeforeLast('.')
                    }
                }
                if (!title.isNullOrBlank()) out.append("Title: ").append(title).append('\n')
                if (artist.isNotBlank()) out.append("Artist: ").append(artist).append('\n')
            }
        }
    }

    private fun loadStoredPlaylist(name: String): List<MediaItem> {
        // A remote playlist URI is expanded straight from the share — the stored-playlist
        // lookup below is File-based and can never match an smb:// path. Clients get
        // smb:// URIs from the `playlist:` lines that writeSmbLsInfo emits, and the
        // protocol says those are loaded with `load` (replace queue), not `add`.
        if (isSmbPath(name)) {
            val uri = decSmbUri(name.trim().removePrefix("/"))
            val file = try { SmbFile(uri, SmbContext.getContextForUri(uri)) }
                catch (e: Exception) { throw MpdAck(ACK_NO_EXIST, "Cannot open SMB playlist: ${e.javaClass.simpleName}") }
            if (!file.exists() || !file.isFile() || !PlaylistParser.isPlaylistName(file.name)) {
                throw MpdAck(ACK_NO_EXIST, "No such playlist")
            }
            val items = parseSmbPlaylist(file)
            if (items.isEmpty()) throw MpdAck(ACK_NO_EXIST, "Playlist is empty or unreadable")
            return items
        }
        val f = findPlaylist(name) ?: throw MpdAck(ACK_NO_EXIST, "No such playlist")
        return parsePlaylistFile(f)
    }

    /**
     * Parses a playlist file on an SMB share. Entries resolve against the playlist's
     * parent share dir, so relative .m3u entries become smb:// URIs carrying the
     * share's embedded credentials (SmbFile.getParent() keeps the authority).
     */
    private fun parseSmbPlaylist(file: SmbFile): List<MediaItem> = try {
        file.getInputStream().use { PlaylistParser.parsePlaylistStream(file.name, it, file.parent) }
            .let { ApeMetadata.attachArtwork(context, filterLocalItems(it)) }
    } catch (e: Exception) {
        Log.w(TAG, "SMB playlist parse failed: ${sanitizeSmbUri(file.path)} (${e.javaClass.simpleName})")
        emptyList()
    }

    private fun saveStoredPlaylist(name: String) {
        val f = playlistFile(name)
        f.parentFile?.mkdirs()
        val items = hop { c -> (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId } }
        f.writeText(buildString {
            append("#EXTM3U\n")
            for (uri in items) {
                // store absolute path for file:// uris; never persist SMB credentials
                append(mpdPath(uri)).append('\n')
            }
        })
        invalidatePlaylistCache()
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun expandUri(mpdUri: String): List<MediaItem> {
        val u = mpdUri.trim()
        if (u.startsWith("http://") || u.startsWith("https://")) return listOf(streamItem(u))
        if (isSmbPath(u)) return expandSmbUri(decSmbUri(u.removePrefix("/")))
        if (u.startsWith("content://")) return listOf(genericItem(u))
        // try stored playlist name first
        findPlaylist(u)?.let { return parsePlaylistFile(it) }
        // Strict containment: no "it exists so it must be allowed" fallback —
        // that let a remote client address any file the app can read.
        val f = resolveLocalPath(u)
        if (!f.exists()) throw MpdAck(ACK_NO_EXIST, "No such file or directory")
        return when {
            f.isDirectory -> collectDir(f)
            f.name.lowercase().endsWith(".iso") -> expandSacdIsoLocal(f)
            f.name.lowercase().endsWith(".m3u") || f.name.lowercase().endsWith(".m3u8") -> parseM3uFile(f)
            f.name.lowercase().endsWith(".pls") -> parsePlsFile(f)
            f.name.lowercase().endsWith(".cue") -> parseCueFile(f)
            MpdLibrary.isAudioFile(f.name) -> listOf(fileToMediaItem(f, library.lookup(f.absolutePath)))
            else -> throw MpdAck(ACK_NO_EXIST, "Not a playable file")
        }
    }

    /** Expands a local SACD ISO into its stereo tracks (via the native decoder). */
    private fun expandSacdIsoLocal(f: File): List<MediaItem> {
        val access = try {
            LocalSacdRandomAccess(f)
        } catch (e: Exception) {
            Log.w(TAG, "SACD ISO open failed: ${f.path}", e)
            return emptyList()
        }
        val uri = Uri.fromFile(f).toString()
        return try {
            SacdSupport.buildTrackMediaItems(access, SacdSupport.AREA_STEREO, null, uri)
                .getOrDefault(emptyList())
        } catch (e: Exception) {
            Log.w(TAG, "SACD ISO expand failed: ${f.path}", e)
            emptyList()
        } finally {
            access.close()
        }
    }

    /** Expands an SMB-hosted SACD ISO into its stereo tracks. */
    private fun expandSacdIsoSmb(smbFile: SmbFile): List<MediaItem> {
        val access = SmbSacdRandomAccess(smbFile)
        return try {
            SacdSupport.buildTrackMediaItems(access, SacdSupport.AREA_STEREO, null, smbFile.path)
                .getOrDefault(emptyList())
        } catch (e: Exception) {
            Log.w(TAG, "SACD ISO expand failed: ${sanitizeSmbUri(smbFile.path)} (${e.javaClass.simpleName})")
            emptyList()
        } finally {
            access.close()
        }
    }

    /**
     * Expands an smb:// URI into playable MediaItems. A directory is enumerated
     * recursively (exactly like the player's own "add to playlist" UI); a single
     * audio file becomes one item. SmbDataSource resolves saved share logins at open.
     */
    private fun expandSmbUri(smbUri: String): List<MediaItem> {
        try {
            val file = SmbFile(smbUri, SmbContext.getContextForUri(smbUri))
            if (!file.exists()) throw MpdAck(ACK_NO_EXIST, "No such file or directory")
            if (!file.isDirectory()) {
                if (file.name.lowercase().endsWith(".iso")) return expandSacdIsoSmb(file)
                // Remote playlists: parse the stream with the share dir as base so
                // relative entries resolve to authenticated smb:// URIs.
                if (PlaylistParser.isPlaylistName(file.name)) return parseSmbPlaylist(file)
                if (!MpdLibrary.isAudioFile(file.name)) throw MpdAck(ACK_NO_EXIST, "Not a playable file")
                return listOf(genericItem(file.path))
            }
            // Force a trailing slash for the walk so jcifs-ng child .path values
            // keep the full share prefix (smb://host/share/child), not just
            // smb://host/child. The remote often sends the directory URI without
            // the trailing slash.
            val dirUri = if (smbUri.endsWith("/")) smbUri else "$smbUri/"
            val out = mutableListOf<MediaItem>()
            fun walk(d: SmbFile) {
                val kids = try { d.listFiles()?.let { sortFolderFirst(it, { f -> f.isDirectory() }, { f -> f.name }) } } catch (e: Exception) { null } ?: return
                for (c in kids) {
                    if (c.name.startsWith(".")) continue
                    if (c.isDirectory()) walk(c)
                    else if (c.name.lowercase().endsWith(".iso")) out.addAll(expandSacdIsoSmb(c))
                    else if (MpdLibrary.isAudioFile(c.name)) out.add(genericItem(c.path))
                }
            }
            walk(SmbFile(dirUri, SmbContext.getContextForUri(dirUri)))
            return out
        } catch (e: MpdAck) {
            throw e
        } catch (e: Exception) {
            // jcifs-ng throws here (e.g. "The network name cannot be found.") for
            // unreachable/invalid shares. Surface it as a normal MPD ACK so the
            // client sees the error instead of the connection being dropped.
            throw MpdAck(ACK_NO_EXIST, "Cannot access SMB path: ${e.javaClass.simpleName}")
        }
    }

    private fun collectDir(dir: File): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        fun walk(d: File) {
            val kids = d.listFiles()?.let { sortFolderFirst(it, { f -> f.isDirectory }, { f -> f.name }) } ?: return
            for (c in kids) {
                if (c.name.startsWith(".")) continue
                if (c.isDirectory) walk(c)
                else if (c.name.lowercase().endsWith(".iso")) out.addAll(expandSacdIsoLocal(c))
                else if (MpdLibrary.isAudioFile(c.name)) out.add(fileToMediaItem(c, library.lookup(c.absolutePath)))
                else if (c.name.lowercase().endsWith(".m3u") || c.name.lowercase().endsWith(".m3u8")) out.addAll(parseM3uFile(c))
            }
        }
        walk(dir)
        return out
    }

    private fun fileToMediaItem(f: File, lib: MpdLibrary.Track?): MediaItem {
        val uri = Uri.fromFile(f).toString()
        val title = lib?.title ?: f.nameWithoutExtension
        val artist = lib?.artist ?: ""
        return MediaItem.Builder().setMediaId(uri).setUri(uri).setMimeType(mimeFor(uri))
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).apply { if (artist.isNotBlank()) setArtist(artist); if (!lib?.album.isNullOrBlank()) setAlbumTitle(lib.album) }.build()).build()
    }

    private fun streamItem(url: String, title: String? = null): MediaItem =
        MediaItem.Builder().setMediaId(url).setUri(url).setMimeType(MimeTypes.AUDIO_MPEG)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title?.takeIf { it.isNotBlank() } ?: url.substringAfterLast('/')).build()).build()

    private fun genericItem(uri: String): MediaItem =
        MediaItem.Builder().setMediaId(uri).setUri(uri).setMimeType(mimeFor(uri))
            .setMediaMetadata(MediaMetadata.Builder().setTitle(uri.substringAfterLast('/')).build()).build()

    private fun mimeFor(uri: String): String? = PlaylistParser.mimeTypeFor(uri)

    private fun mpdPath(mediaId: String): String = when {
        mediaId.startsWith("file://") -> Uri.decode(mediaId.removePrefix("file://"))
        else -> sanitizeSmbUri(mediaId)
    }

    private fun iso8601(ms: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US); sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(java.util.Date(ms))
    }

    private fun pcmBits(fmt: Format): Int? = when (fmt.pcmEncoding) {
        C.ENCODING_PCM_16BIT -> 16; C.ENCODING_PCM_24BIT -> 24; C.ENCODING_PCM_32BIT -> 32
        C.ENCODING_PCM_FLOAT -> 32; else -> null
    }

    private fun findAudioFormat(c: MediaController): Format? {
        for (g in c.currentTracks.groups) if (g.type == C.TRACK_TYPE_AUDIO && g.isSelected) {
            for (i in 0 until g.length) if (g.isTrackSelected(i)) return g.getTrackFormat(i)
        }
        return null
    }

    private fun parseRange(s: String): Pair<Int, Int> {
        val t = s.trim().removePrefix("[").removeSuffix("]")
        return if (":" in t) {
            val (a, b) = t.split(":", limit = 2)
            val from = a.toIntOrNull() ?: 0
            val until = b.toIntOrNull() ?: Int.MAX_VALUE
            from to until
        } else { val p = t.toIntOrNull() ?: throw MpdAck(ACK_ARG, "bad range"); p to p + 1 }
    }

    private fun parseWindow(s: String): Pair<Int, Int>? {
        if (!s.startsWith("window")) return null
        val inner = s.substringAfter("\"").substringBefore("\"")
        return parseRange(inner)
    }

    // ── Filter parsing ────────────────────────────────────────────────────

    private fun parseOldFilter(args: List<String>, substring: Boolean): List<MpdLibrary.FNode> {
        if (args.size % 2 != 0) throw MpdAck(ACK_ARG, "wrong number of filter arguments")
        return args.chunked(2).map { (type, value) ->
            val tag = type.lowercase()
            when (tag) {
                "base" -> MpdLibrary.FTag("base", "prefix", value)
                "any" -> MpdLibrary.FTag("any", if (substring) "contains" else "eq", value)
                else -> MpdLibrary.FTag(tag, if (substring) "contains" else "eq", value)
            }
        }
    }

    private fun parseFilterExpr(expr: String): MpdLibrary.FNode {
        // Very small parser for "(tag == \"val\")" with AND/OR/NOT and parens
        val s = expr.trim()
        return FilterExprParser(s).parse()
    }

    private class FilterExprParser(private val s: String) {
        private var pos = 0
        private val toks = mutableListOf<Pair<String, String>>()
        init { tokenize() }
        private fun tokenize() {
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                when {
                    ch.isWhitespace() -> i++
                    ch == '(' -> { toks.add("LP" to "("); i++ }
                    ch == ')' -> { toks.add("RP" to ")"); i++ }
                    s.startsWith("==", i) -> { toks.add("OP" to "=="); i += 2 }
                    s.startsWith("!=", i) -> { toks.add("OP" to "!="); i += 2 }
                    s.startsWith("=~", i) -> { toks.add("OP" to "=~"); i += 2 }
                    s.startsWith("!~", i) -> { toks.add("OP" to "!~"); i += 2 }
                    ch == '"' -> {
                        i++; val sb = StringBuilder()
                        while (i < s.length && s[i] != '"') {
                            if (s[i] == '\\' && i + 1 < s.length) { sb.append(s[i + 1]); i += 2 } else { sb.append(s[i]); i++ }
                        }
                        i++ // closing "
                        toks.add("STR" to sb.toString())
                    }
                    else -> {
                        val start = i
                        while (i < s.length && !s[i].isWhitespace() && s[i] != '(' && s[i] != ')' && s[i] != '"') {
                            if (s.startsWith("==", i) || s.startsWith("!=", i) || s.startsWith("=~", i) || s.startsWith("!~", i)) break
                            i++
                        }
                        val w = s.substring(start, i)
                        val up = w.uppercase()
                        when (up) {
                            "AND", "OR", "NOT" -> toks.add(up to w)
                            "CONTAINS" -> toks.add("OP" to "contains")
                            else -> toks.add("WORD" to w)
                        }
                    }
                }
            }
        }
        private var idx = 0
        private fun peek() = toks.getOrNull(idx)
        private fun peekType() = peek()?.first
        private fun peekWord(w: String) = peek()?.let { it.first == w || (it.first == "WORD" && it.second.equals(w, true)) } == true
        private fun next() = toks[idx++]
        private fun expect(type: String): String {
            val t = toks.getOrNull(idx) ?: throw MpdAck(ACK_ARG, "unexpected end of filter")
            if (t.first != type) throw MpdAck(ACK_ARG, "expected $type got ${t.second}")
            idx++; return t.second
        }
        fun parse(): MpdLibrary.FNode {
            val n = parseOr()
            if (idx != toks.size) throw MpdAck(ACK_ARG, "unexpected token in filter")
            return n
        }
        private fun parseOr(): MpdLibrary.FNode {
            var left = parseAnd()
            while (idx < toks.size && peekWord("OR")) { next(); val r = parseAnd(); left = MpdLibrary.FOr(listOf(left, r)) }
            return left
        }
        private fun parseAnd(): MpdLibrary.FNode {
            var left = parseUnary()
            while (idx < toks.size && peekWord("AND")) { next(); val r = parseUnary(); left = MpdLibrary.FAnd(listOf(left, r)) }
            return left
        }
        private fun parseUnary(): MpdLibrary.FNode {
            if (peekWord("NOT") || peek()?.first == "NOT") { next(); return MpdLibrary.FNot(parseUnary()) }
            if (peekType() == "LP") {
                // lookahead for comparison: ( WORD OP STR )
                if (idx + 3 < toks.size && toks[idx + 1].first == "WORD" && (toks[idx + 2].first == "OP")) {
                    next() // LP
                    val tag = expect("WORD")
                    val opRaw = expect("OP")
                    val v = expect("STR")
                    val rp = next(); if (rp.first != "RP") throw MpdAck(ACK_ARG, "expected )")
                    val op = when (opRaw) { "==" -> "eq"; "!=" -> "ne"; "contains" -> "contains"; "=~" -> "regex"; "!~" -> "notregex"; else -> "eq" }
                    return MpdLibrary.FTag(tag, op, v)
                }
                next(); val inner = parseOr(); val rp = next(); if (rp.first != "RP") throw MpdAck(ACK_ARG, "expected )"); return inner
            }
            throw MpdAck(ACK_ARG, "bad filter")
        }
    }

    // ── Playlist file parsers ─────────────────────────────────────────────

    private data class PlaylistEntry(val raw: String, val path: String, val title: String?)

    /** Parses an .m3u/.m3u8 file into entries with their EXTINF titles resolved. */
    private fun parseM3uEntries(f: File): List<PlaylistEntry> {
        val out = mutableListOf<PlaylistEntry>()
        try {
            FileInputStream(f).bufferedReader().use { br ->
                var title: String? = null
                for (raw in br.lineSequence()) {
                    val line = raw.trim().removePrefix("\uFEFF")
                    if (line.isEmpty()) continue
                    if (line.startsWith("#EXTINF:")) {
                        // Attributes (tvg-id=..., tvg-logo=..., group-title=...) sit between
                        // the duration and the actual title, so the title starts after the
                        // LAST comma — indexOf(',') would pollute it with the attributes.
                        val c = line.lastIndexOf(',')
                        if (c >= 0) title = line.substring(c + 1).trim()
                    } else if (!line.startsWith("#")) {
                        val norm = line.replace('\\', '/')
                        val resolved = if (norm.startsWith("/") || norm.contains("://")) norm else File(f.parentFile, norm).absolutePath
                        out.add(PlaylistEntry(line, resolved, title))
                        title = null
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun parseM3uFile(f: File): List<MediaItem> {
        val roots = storageRootPaths()
        val out = mutableListOf<MediaItem>()
        var albumUri: String? = null
        var albumTracks: List<MediaItem> = emptyList()
        for (entry in parseM3uEntries(f)) {
            val track = SacdSupport.parseTrackInfo(entry.raw)
            if (track != null) {
                // Obtain rate, area and duration from the disc, not an external playlist.
                // Consecutive tracks from the same ISO need only one TOC read.
                if (track.srcUri != albumUri) {
                    albumUri = track.srcUri
                    albumTracks = storedSacdTracks(track.srcUri, roots)
                }
                albumTracks.getOrNull(track.track)?.takeIf {
                    SacdSupport.parseTrackInfo(it.mediaId)?.area == track.area
                }?.let(out::add)
                continue
            }
            if (isSmbPath(entry.path)) {
                val uri = entry.path.removePrefix("/")
                if (MpdLibrary.isAudioFile(uri.substringAfterLast('/'))) out.add(genericItem(uri))
                continue
            }
            val file = File(entry.path)
            if (file.isFile && MpdLibrary.isAudioFile(file.name) && isUnderRoots(canonicalPath(file), roots)) {
                val lib = library.lookup(file.absolutePath)
                out.add(fileToMediaItem(file, lib))
            } else if (entry.path.startsWith("http")) out.add(streamItem(entry.path, entry.title))
        }
        return out
    }

    private fun storedSacdTracks(uri: String, roots: List<String>): List<MediaItem> {
        if (!SacdSupport.isIsoName(uri)) return emptyList()
        if (isSmbPath(uri)) {
            val path = uri.removePrefix("/")
            return try {
                expandSacdIsoSmb(SmbFile(path, SmbContext.getContextForUri(path)))
            } catch (_: Exception) { emptyList() }
        }
        val path = if (uri.startsWith("file://")) uri.toUri().path ?: return emptyList() else uri
        val file = File(path)
        return if (file.isAbsolute && isUnderRoots(canonicalPath(file), roots) && file.isFile) {
            expandSacdIsoLocal(file)
        } else emptyList()
    }

    private fun parsePlsFile(f: File): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        try {
            val props = mutableMapOf<String, String>()
            FileInputStream(f).bufferedReader().use { br ->
                for (raw in br.lineSequence()) {
                    var line = raw.trim().removePrefix("\uFEFF")
                    if (line.isEmpty() || line.startsWith("[")) continue
                    val eq = line.indexOf('='); if (eq < 0) continue
                    props[line.substring(0, eq).trim().lowercase()] = line.substring(eq + 1).trim()
                }
            }
            val n = props["numberofentries"]?.toIntOrNull() ?: 0
            val roots = storageRootPaths()
            for (i in 1..n) {
                val file = props["file$i"] ?: continue
                val stationTitle = props["title$i"]
                val norm = file.replace('\\', '/')
                val resolved = if (norm.startsWith("/") || norm.contains("://")) norm else File(f.parentFile, norm).absolutePath
                val fileObj = File(resolved)
                if (fileObj.isFile && MpdLibrary.isAudioFile(fileObj.name) && isUnderRoots(canonicalPath(fileObj), roots)) out.add(fileToMediaItem(fileObj, library.lookup(fileObj.absolutePath)))
                else if (resolved.startsWith("http")) out.add(streamItem(resolved, stationTitle))
            }
        } catch (_: Exception) {}
        return out
    }

    /** One clipped item per CUE track, via the parser shared with the TV UI. */
    private fun parseCueFile(f: File): List<MediaItem> = try {
        FileInputStream(f).use { PlaylistParser.parseCueFromStream(it, f.parentFile?.absolutePath) }
            .let { ApeMetadata.attachArtwork(context, filterLocalItems(it)) }
    } catch (e: Exception) {
        Log.w(TAG, "cue read failed: ${f.path}", e); emptyList()
    }

    /**
     * Drops local file:// items whose path resolves outside the browsable storage
     * roots. Playlist entries are client-controlled (a `../` path in an .m3u/.cue),
     * so the same containment rule as [resolveLocalPath] must apply to them.
     */
    private fun filterLocalItems(items: List<MediaItem>): List<MediaItem> {
        val roots = storageRootPaths()
        return items.filter { item ->
            val uri = item.localConfiguration?.uri ?: return@filter true
            when (uri.scheme?.lowercase()) {
                null, "file" -> uri.path?.let { isUnderRoots(canonicalPath(File(it)), roots) } == true
                else -> true
            }
        }
    }

    private class BrowseSortKey<T>(val value: T, val directory: Boolean, val name: String)

    /** Folders first, then case-insensitive name; classify each entry once. */
    private fun <T> sortFolderFirst(children: Array<out T>, isDir: (T) -> Boolean, name: (T) -> String): List<T> =
        children.map { BrowseSortKey(it, isDir(it), name(it).lowercase(Locale.ROOT)) }
            .sortedWith(compareBy<BrowseSortKey<T>> { !it.directory }
                .thenComparator { a, b -> a.name.compareTo(b.name) })
            .map { it.value }

    /**
     * Parses a local playlist document, dispatching on its extension. [findPlaylist]
     * matches any of .m3u/.m3u8/.pls/.cue, so a single parser entry point keeps
     * inactive playlist types (especially CUE sheets) out of the .m3u parser.
     */
    private fun parsePlaylistFile(f: File): List<MediaItem> {
        val extension = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            "cue" -> parseCueFile(f)
            "pls" -> parsePlsFile(f)
            else -> parseM3uFile(f)
        }
    }
}
