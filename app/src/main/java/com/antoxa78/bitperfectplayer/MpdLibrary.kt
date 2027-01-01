package com.antoxa78.bitperfectplayer

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.util.Locale

/**
 * Lightweight in-memory music database for the embedded MPD server.
 * Scans registered local folders (file://) plus fallback primary storage.
 * Tags are extracted via MediaMetadataRetriever; results are queryable
 * with a small filter-expression engine compatible with MALP.
 */
class MpdLibrary(private val context: Context) {

    companion object {
        private const val TAG = "MpdLibrary"
        private val AUDIO_EXT = setOf(
            "mp3", "flac", "wav", "m4a", "aac", "ogg", "wma", "ape", "mac", "apl", "opus", "iso",
            "dsf", "dff", "wv"
        )
        fun isAudioFile(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase(Locale.ROOT) in AUDIO_EXT

        /** Compiles the filter AST once, so a regex is not rebuilt for every track. */
        internal fun compileFilter(node: FNode): (Track) -> Boolean = when (node) {
            is FAnd -> {
                val parts = node.parts.map(::compileFilter)
                val predicate: (Track) -> Boolean = { track -> parts.all { it(track) } }
                predicate
            }
            is FOr -> {
                val parts = node.parts.map(::compileFilter)
                val predicate: (Track) -> Boolean = { track -> parts.any { it(track) } }
                predicate
            }
            is FNot -> {
                val inner = compileFilter(node.inner)
                val predicate: (Track) -> Boolean = { track -> !inner(track) }
                predicate
            }
            is FTag -> compileTag(node)
        }

        private fun fieldAccessor(tag: String): (Track) -> String = when (tag.lowercase(Locale.ROOT)) {
            "artist" -> { t -> t.artist }
            "albumartist" -> { t -> t.albumArtist.ifBlank { t.artist } }
            "album" -> { t -> t.album }
            "title" -> { t -> t.title }
            "genre" -> { t -> t.genre }
            "track" -> { t -> t.trackNo.toString() }
            "file", "base" -> { t -> t.path }
            "any" -> { t -> "${t.title}\n${t.artist}\n${t.albumArtist}\n${t.album}\n${t.genre}\n${t.path}" }
            else -> { _ -> "" }
        }

        private fun compileTag(node: FTag): (Track) -> Boolean {
            val field = fieldAccessor(node.tag)
            val target = node.value
            return when (node.op) {
                "eq" -> { t -> field(t).equals(target, ignoreCase = true) }
                "ne" -> { t -> !field(t).equals(target, ignoreCase = true) }
                "contains" -> { t -> field(t).contains(target, ignoreCase = true) }
                "regex", "notregex" -> {
                    val regex = try {
                        Regex(target, RegexOption.IGNORE_CASE)
                    } catch (_: Exception) {
                        null
                    }
                    val negate = node.op == "notregex"
                    val predicate: (Track) -> Boolean = if (regex == null) {
                        { _ -> negate }
                    } else {
                        { t -> regex.containsMatchIn(field(t)) != negate }
                    }
                    predicate
                }
                "prefix" -> {
                    val prefix = target.trimEnd('/')
                    val predicate: (Track) -> Boolean = { t ->
                        field(t).trimEnd('/').startsWith(prefix, ignoreCase = true)
                    }
                    predicate
                }
                else -> { _ -> false }
            }
        }
    }

    data class Track(
        val path: String,
        val title: String,
        val artist: String,
        val albumArtist: String,
        val album: String,
        val genre: String,
        val trackNo: Int,
        val durationSec: Int,
        val lastModified: Long
    )

    // ── Filter AST ─────────────────────────────────────────────────────────
    sealed class FNode
    data class FTag(val tag: String, val op: String, val value: String) : FNode()
    data class FAnd(val parts: List<FNode>) : FNode()
    data class FOr(val parts: List<FNode>) : FNode()
    data class FNot(val inner: FNode) : FNode()

    private val appContext = context.applicationContext
    private val lock = Any()

    private var tracks: List<Track> = emptyList()
    private var byPath: Map<String, Track> = emptyMap()
    private var lastUpdate: Long = 0L

    @Volatile var scanning: Boolean = false
        private set
    @Volatile private var cancelRequested = false
    private var jobId: Int = 0

    /** Called on background thread when a scan finishes. */
    var onScanFinished: (() -> Unit)? = null

    // ── Public queries ──────────────────────────────────────────────────────

    fun all(): List<Track> = synchronized(lock) { tracks }
    fun lookup(path: String): Track? = synchronized(lock) { byPath[path] }
    fun lastUpdated(): Long = synchronized(lock) { lastUpdate }
    fun currentJob(): Int = synchronized(lock) { jobId }
    fun cancel() { cancelRequested = true }

    fun counts(): Triple<Int, Int, Int> = synchronized(lock) {
        val artists = tracks.map { it.artist.ifBlank { "Unknown Artist" } }
            .distinctBy { it.lowercase() }.size
        val albums = tracks.map { it.album.ifBlank { "Unknown Album" } }
            .distinctBy { it.lowercase() }.size
        Triple(artists, albums, tracks.size)
    }

    fun totalPlaytimeSec(): Long = synchronized(lock) { tracks.sumOf { it.durationSec.toLong() } }

    fun artists(): List<String> = synchronized(lock) {
        tracks.map { it.artist.ifBlank { "Unknown Artist" } }
            .distinctBy { it.lowercase() }
            .sortedWith(compareBy { it.lowercase() })
    }

    fun albumArtists(): List<String> = synchronized(lock) {
        tracks.map { (it.albumArtist.ifBlank { it.artist }).ifBlank { "Unknown Artist" } }
            .distinctBy { it.lowercase() }
            .sortedWith(compareBy { it.lowercase() })
    }

    fun albumsFor(artistFilter: String?): List<String> = synchronized(lock) {
        var seq = tracks.asSequence()
        if (!artistFilter.isNullOrBlank()) {
            val af = artistFilter.lowercase()
            seq = seq.filter {
                it.artist.equals(af, ignoreCase = true) ||
                    it.albumArtist.equals(af, ignoreCase = true)
            }
        }
        seq.map { it.album.ifBlank { "Unknown Album" } }
            .distinctBy { it.lowercase() }
            .sortedWith(compareBy { it.lowercase() })
            .toList()
    }

    fun genres(): List<String> = synchronized(lock) {
        tracks.mapNotNull { it.genre.takeIf { g -> g.isNotBlank() } }
            .distinctBy { it.lowercase() }
            .sortedWith(compareBy { it.lowercase() })
    }

    fun query(node: FNode): List<Track> {
        val predicate = compileFilter(node)
        return synchronized(lock) { tracks.filter(predicate) }
    }

    /** Applies all filters with each predicate/regex compiled only once. */
    fun queryAll(nodes: List<FNode>): List<Track> {
        if (nodes.isEmpty()) return all()
        val predicates = nodes.map(::compileFilter)
        return synchronized(lock) {
            tracks.filter { track -> predicates.all { it(track) } }
        }
    }

    // ── Matching ────────────────────────────────────────────────────────────

    fun matches(t: Track, node: FNode): Boolean = compileFilter(node)(t)

    // ── Scan ────────────────────────────────────────────────────────────────

    fun startUpdate(): Int {
        val j = synchronized(lock) {
            if (scanning) throw MpdServer.MpdAck(54, "already updating database")
            jobId += 1
            scanning = true
            cancelRequested = false
            jobId
        }
        Thread({ doScan(j) }, "mpd-db-scan").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
        return j
    }

    private fun doScan(job: Int) {
        try {
            val files = ArrayList<File>()
            for (root in libraryRoots()) {
                if (cancelRequested) return
                walk(root, files)
            }
            // Rescans only re-read tags for new or modified files. Path + mtime is
            // enough because tags and duration live inside the file itself.
            val previous = synchronized(lock) { byPath }
            val list = ArrayList<Track>(files.size)
            var reused = 0
            for (f in files) {
                if (cancelRequested) {
                    Log.i(TAG, "Scan cancelled ($job)")
                    return
                }
                val modified = f.lastModified()
                val cached = previous[f.absolutePath]
                if (modified > 0L && cached?.lastModified == modified) {
                    list.add(cached)
                    reused++
                } else {
                    list.add(extract(f))
                }
            }
            synchronized(lock) {
                tracks = list.sortedBy { it.path.lowercase(Locale.ROOT) }
                byPath = tracks.associateBy { it.path }
                lastUpdate = System.currentTimeMillis() / 1000L
            }
            Log.i(TAG, "MPD database scan finished: ${list.size} tracks ($reused reused, job $job)")
            onScanFinished?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "Scan failed", e)
        } finally {
            scanning = false
        }
    }

    private fun libraryRoots(): List<File> {
        val out = LinkedHashSet<File>()
        try {
            val raw = appContext.appSettings().musicFolders ?: "[]"
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val uriStr = arr.getJSONObject(i).optString("uri", "")
                if (uriStr.startsWith("file://")) {
                    try {
                        val decoded = Uri.decode(uriStr.removePrefix("file://"))
                        val f = File(decoded)
                        if (f.isDirectory && f.canRead()) out.add(f)
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read music_folders", e)
        }
        if (out.isEmpty()) {
            val primary = android.os.Environment.getExternalStorageDirectory()
            if (primary != null && primary.isDirectory) out.add(primary)
        }
        return out.toList()
    }

    private fun walk(dir: File, out: MutableList<File>) {
        if (cancelRequested) return
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return
        for (c in children) {
            if (cancelRequested) return
            if (c.name.startsWith(".")) continue
            if (c.isDirectory) walk(c, out)
            else if (isAudioFile(c.name)) out.add(c)
        }
    }

    /**
     * Finds playlist files (.m3u/.m3u8/.pls/.cue) across the registered library
     * roots. Returns name-without-extension -> file; first match wins.
     */
    fun findPlaylistFiles(): Map<String, File> {
        val out = LinkedHashMap<String, File>()
        try {
            for (root in libraryRoots()) walkPlaylists(root, out)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to find playlist files", e)
        }
        return out
    }

    private fun walkPlaylists(dir: File, out: MutableMap<String, File>) {
        if (cancelRequested) return
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return
        for (c in children) {
            if (cancelRequested) return
            if (c.name.startsWith(".")) continue
            if (c.isDirectory) walkPlaylists(c, out)
            else if (PlaylistParser.isPlaylistName(c.name)) {
                val key = c.nameWithoutExtension
                if (!out.containsKey(key)) out[key] = c
            }
        }
    }

    private fun extract(f: File): Track {
        val fallbackTitle = f.nameWithoutExtension

        // MediaMetadataRetriever cannot read Monkey's Audio tags or duration.
        if (ApeSupport.isApeUri(f.name)) {
            ApeMetadata.read(context, Uri.fromFile(f))?.let { ape ->
                return Track(
                    path = f.absolutePath,
                    title = ape.metadata.title ?: fallbackTitle,
                    artist = ape.metadata.artist ?: "",
                    albumArtist = "",
                    album = ape.metadata.album ?: "",
                    genre = "",
                    trackNo = ape.metadata.trackNumber ?: 0,
                    durationSec = (ape.durationMs / 1000L).toInt(),
                    lastModified = f.lastModified()
                )
            }
        }

        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(f.absolutePath)
            val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() } ?: fallbackTitle
            val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
            val albumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST) ?: ""
            val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
            val genre = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE) ?: ""
            val trackNo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                ?.substringBefore("/")?.trim()?.toIntOrNull() ?: 0
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            Track(
                path = f.absolutePath,
                title = title,
                artist = artist,
                albumArtist = albumArtist,
                album = album,
                genre = genre,
                trackNo = trackNo,
                durationSec = (durMs / 1000L).toInt(),
                lastModified = f.lastModified()
            )
        } catch (_: Exception) {
            Track(f.absolutePath, fallbackTitle, "", "", "", "", 0, 0, f.lastModified())
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }
}
