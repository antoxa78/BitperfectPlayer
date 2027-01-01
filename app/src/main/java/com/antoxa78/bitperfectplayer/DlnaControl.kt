package com.antoxa78.bitperfectplayer

import com.antoxa78.bitperfectplayer.DlnaProtocol.DlnaFault

/** Keep the Android gain for fallback. Direct USB supports silence and unity only. */
internal class DlnaVolume {
    private var level = 100
    var muted = false
    val gain: Float get() = if (muted) 0f else level / 100f

    fun reported(fixed: Boolean) = if (fixed && level != 0) 100 else level

    fun set(value: Int, fixed: Boolean) {
        if (fixed && value in 1..99) {
            throw DlnaFault(501, "Fixed USB volume: use the DAC volume control")
        }
        level = value.coerceIn(0, 100)
    }
}

/** Metadata parsed from a control point's DIDL-Lite CurrentURIMetaData. */
data class DlnaTrackMetadata(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtUri: String = "",
    val durationMs: Long = 0L,
    val mimeType: String = ""
)

/** Point-in-time view of the renderer, used to answer queries and GENA events. */
data class DlnaSnapshot(
    val hasMedia: Boolean = false,
    val transportState: String = "NO_MEDIA_PRESENT",
    val uri: String = "",
    val metadataXml: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val volume: Int = 100,
    val muted: Boolean = false,
    val playMode: String = "NORMAL",
    val actions: String = "",
    /** Gapless next track queued via SetNextAVTransportURI, "" when none. */
    val nextUri: String = "",
    val nextMetadataXml: String = ""
)

/**
 * Narrow player interface the DLNA renderer drives. Implemented by
 * PlaybackService (main-thread hops) and by a fake in DlnaProtocolTest, so the
 * UPnP action semantics can be tested without ExoPlayer or Android.
 */
interface DlnaTransport {
    fun snapshot(): DlnaSnapshot
    fun setUri(uri: String, metadataXml: String, metadata: DlnaTrackMetadata)
    /**
     * Called by SetNextAVTransportURI with a non-empty URI. Two cases:
     * a URI different from the current track is the gapless next track and
     * must be queued behind the current one so it preloads and the boundary
     * has no gap (BubbleUPnP-style controllers); the same URI as the current
     * track is a streaming bridge such as pa-dlna reusing one HTTP live
     * stream and only updating track metadata. The default is a no-op for
     * transports that only support a single item.
     */
    fun setNextUri(uri: String, metadataXml: String, metadata: DlnaTrackMetadata) {}

    /**
     * Called by SetNextAVTransportURI with an empty NextURI: the control
     * point withdrew the queued next track, so drop it. The current track
     * is not affected.
     */
    fun clearNextUri() {}
    fun play()
    fun pause()
    fun stop()
    fun seekTo(positionMs: Long)
    fun setVolume(volume: Int)
    fun setMute(muted: Boolean)
    fun setPlayMode(mode: String)
}

/**
 * Maps UPnP AVTransport:1, RenderingControl:1 and ConnectionManager:1 actions
 * onto [DlnaTransport]. Pure JVM code: validation lives here so the HTTP/SOAP
 * layer stays a thin transport.
 */
class DlnaSoapDispatcher(private val transport: DlnaTransport) {

    fun dispatch(service: DlnaProtocol.DlnaService, action: String, args: Map<String, String>): List<Pair<String, String>> =
        when (service) {
            DlnaProtocol.DlnaService.AV_TRANSPORT -> dispatchAvTransport(action, args)
            DlnaProtocol.DlnaService.RENDERING_CONTROL -> dispatchRenderingControl(action, args)
            DlnaProtocol.DlnaService.CONNECTION_MANAGER -> dispatchConnectionManager(action, args)
        }

    // ── Argument validation helpers ─────────────────────────────────────────

    private fun requireInstance(args: Map<String, String>) {
        val raw = args["InstanceID"] ?: throw DlnaProtocol.fault(402, "InstanceID missing")
        if (raw.trim() != "0") throw DlnaProtocol.fault(718, "InstanceID=$raw")
    }

    private fun requiredArg(args: Map<String, String>, name: String): String =
        args[name] ?: throw DlnaProtocol.fault(402, "$name missing")

    private fun requireChannel(args: Map<String, String>) {
        val channel = args["Channel"]?.trim()
            ?: throw DlnaProtocol.fault(402, "Channel missing")
        if (!channel.equals("Master", ignoreCase = true)) {
            throw DlnaProtocol.fault(402, "Unsupported channel: $channel")
        }
    }

    private fun parseBoolean(value: String): Boolean = when (value.trim().lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> throw DlnaProtocol.fault(402, "Invalid boolean: $value")
    }

    // ── AVTransport:1 ────────────────────────────────────────────────────────

    private fun dispatchAvTransport(action: String, args: Map<String, String>): List<Pair<String, String>> {
        requireInstance(args)
        return when (action) {
            "SetAVTransportURI" -> {
                val rawUri = args["CurrentURI"]?.trim().orEmpty()
                val metadataXml = args["CurrentURIMetaData"] ?: ""
                val parsed = DlnaProtocol.parseDidlLite(metadataXml)
                val uri = rawUri.ifBlank { parsed.resourceUrl }.trim()
                if (uri.isEmpty()) throw DlnaProtocol.fault(716, "CurrentURI is empty")
                if (!DlnaProtocol.isHttpUrl(uri)) {
                    throw DlnaProtocol.fault(714, "Only http/https stream URLs are supported: $uri")
                }
                transport.setUri(
                    uri,
                    metadataXml,
                    DlnaTrackMetadata(
                        title = parsed.title,
                        artist = parsed.artist,
                        album = parsed.album,
                        albumArtUri = parsed.albumArtUri,
                        durationMs = parsed.durationMs,
                        mimeType = parsed.mimeType
                    )
                )
                emptyList()
            }
            "SetNextAVTransportURI" -> {
                val nextUri = args["NextURI"]?.trim().orEmpty()
                val nextMetadataXml = args["NextURIMetaData"] ?: ""
                val parsed = DlnaProtocol.parseDidlLite(nextMetadataXml)
                val uri = nextUri.ifBlank { parsed.resourceUrl }.trim()
                if (uri.isEmpty()) {
                    // Empty NextURI withdraws a previously queued gapless
                    // next track; it is not an error.
                    transport.clearNextUri()
                } else {
                    if (!DlnaProtocol.isHttpUrl(uri)) {
                        throw DlnaProtocol.fault(714, "Only http/https stream URLs are supported: $uri")
                    }
                    transport.setNextUri(
                        uri,
                        nextMetadataXml,
                        DlnaTrackMetadata(
                            title = parsed.title,
                            artist = parsed.artist,
                            album = parsed.album,
                            albumArtUri = parsed.albumArtUri,
                            durationMs = parsed.durationMs,
                            mimeType = parsed.mimeType
                        )
                    )
                }
                emptyList()
            }
            "GetMediaInfo" -> {
                val s = transport.snapshot()
                listOf(
                    "NrTracks" to when {
                        !s.hasMedia -> "0"
                        s.nextUri.isNotEmpty() -> "2"
                        else -> "1"
                    },
                    "MediaDuration" to DlnaProtocol.formatDuration(s.durationMs),
                    "CurrentURI" to if (s.hasMedia) s.uri else "",
                    "CurrentURIMetaData" to if (s.hasMedia) s.metadataXml else "",
                    "NextURI" to if (s.hasMedia) s.nextUri else "",
                    "NextURIMetaData" to if (s.hasMedia) s.nextMetadataXml else "",
                    "PlayMedium" to if (s.hasMedia) "NETWORK" else "NONE",
                    "RecordMedium" to "NOT_IMPLEMENTED",
                    "WriteStatus" to "NOT_IMPLEMENTED"
                )
            }
            "GetTransportInfo" -> {
                val s = transport.snapshot()
                listOf(
                    "CurrentTransportState" to s.transportState,
                    "CurrentTransportStatus" to "OK",
                    "CurrentSpeed" to "1"
                )
            }
            "GetPositionInfo" -> {
                val s = transport.snapshot()
                val time = if (s.hasMedia) DlnaProtocol.formatDuration(s.positionMs) else "00:00:00"
                listOf(
                    "Track" to if (s.hasMedia) "1" else "0",
                    "TrackDuration" to DlnaProtocol.formatDuration(s.durationMs),
                    "TrackMetaData" to if (s.hasMedia) s.metadataXml else "",
                    "TrackURI" to if (s.hasMedia) s.uri else "",
                    "RelTime" to time,
                    "AbsTime" to time,
                    "RelCount" to "2147483647",
                    "AbsCount" to "2147483647"
                )
            }
            "GetDeviceCapabilities" -> listOf(
                "PlayMedia" to "NETWORK",
                "RecMedia" to "NOT_IMPLEMENTED",
                "RecQualityModes" to "NOT_IMPLEMENTED"
            )
            "GetTransportSettings" -> {
                val s = transport.snapshot()
                listOf(
                    "PlayMode" to s.playMode,
                    "RecQualityMode" to "NOT_IMPLEMENTED"
                )
            }
            "Stop" -> {
                transport.stop()
                emptyList()
            }
            "Play" -> {
                val speed = args["Speed"]?.trim().orEmpty()
                if (speed.isNotEmpty() && speed != "1" && speed != "1.0" && speed != "+1") {
                    throw DlnaProtocol.fault(717, "Speed=$speed")
                }
                if (!transport.snapshot().hasMedia) throw DlnaProtocol.fault(701, "No media loaded")
                transport.play()
                emptyList()
            }
            "Pause" -> {
                if (!transport.snapshot().hasMedia) throw DlnaProtocol.fault(701, "No media loaded")
                transport.pause()
                emptyList()
            }
            "Seek" -> {
                val unit = args["Unit"]?.trim().orEmpty()
                val target = args["Target"]?.trim().orEmpty()
                if (unit !in setOf("REL_TIME", "ABS_TIME", "TRACK_NR")) {
                    throw DlnaProtocol.fault(710, "Unit=$unit")
                }
                val s = transport.snapshot()
                if (!s.hasMedia) throw DlnaProtocol.fault(701, "No media loaded")
                val positionMs = if (unit == "TRACK_NR") {
                    if (target != "1") throw DlnaProtocol.fault(711, "Track=$target")
                    0L
                } else {
                    DlnaProtocol.parseDuration(target) ?: throw DlnaProtocol.fault(711, "Target=$target")
                }
                if (s.durationMs > 0 && positionMs > s.durationMs + 1000L) {
                    throw DlnaProtocol.fault(711, "Target past duration")
                }
                transport.seekTo(positionMs)
                emptyList()
            }
            "SetPlayMode" -> {
                val mode = requiredArg(args, "NewPlayMode").trim().uppercase()
                if (mode !in setOf("NORMAL", "REPEAT_ONE", "REPEAT_ALL", "SHUFFLE")) {
                    throw DlnaProtocol.fault(712, "NewPlayMode=$mode")
                }
                transport.setPlayMode(mode)
                emptyList()
            }
            "GetCurrentTransportActions" -> {
                val s = transport.snapshot()
                listOf("Actions" to s.actions)
            }
            else -> throw DlnaProtocol.fault(401, "Action=$action")
        }
    }

    // ── RenderingControl:1 ───────────────────────────────────────────────────

    private fun dispatchRenderingControl(action: String, args: Map<String, String>): List<Pair<String, String>> {
        requireInstance(args)
        return when (action) {
            "ListPresets" -> listOf("CurrentPresetNameList" to "FactoryDefaults")
            "SelectPreset" -> {
                val preset = requiredArg(args, "PresetName").trim()
                if (preset != "FactoryDefaults") throw DlnaFault(701, "Invalid Name", "PresetName=$preset")
                emptyList()
            }
            "GetMute" -> {
                requireChannel(args)
                val s = transport.snapshot()
                listOf("CurrentMute" to if (s.muted) "1" else "0")
            }
            "SetMute" -> {
                requireChannel(args)
                val muted = parseBoolean(requiredArg(args, "DesiredMute"))
                transport.setMute(muted)
                emptyList()
            }
            "GetVolume" -> {
                requireChannel(args)
                val s = transport.snapshot()
                listOf("CurrentVolume" to s.volume.coerceIn(0, 100).toString())
            }
            "SetVolume" -> {
                requireChannel(args)
                val raw = requiredArg(args, "DesiredVolume").trim()
                val volume = raw.toIntOrNull() ?: throw DlnaProtocol.fault(402, "DesiredVolume=$raw")
                if (volume !in 0..100) throw DlnaProtocol.fault(601, "DesiredVolume=$raw")
                transport.setVolume(volume)
                emptyList()
            }
            else -> throw DlnaProtocol.fault(401, "Action=$action")
        }
    }

    // ── ConnectionManager:1 ──────────────────────────────────────────────────

    private fun dispatchConnectionManager(action: String, args: Map<String, String>): List<Pair<String, String>> =
        when (action) {
            "GetProtocolInfo" -> listOf(
                "Source" to "",
                "Sink" to DlnaProtocol.SINK_PROTOCOL_INFO
            )
            "GetCurrentConnectionIDs" -> listOf("ConnectionIDs" to "0")
            "GetCurrentConnectionInfo" -> {
                val raw = requiredArg(args, "ConnectionID").trim()
                val id = raw.toIntOrNull() ?: throw DlnaProtocol.fault(402, "ConnectionID=$raw")
                if (id != 0) throw DlnaProtocol.fault(706, "ConnectionID=$raw")
                listOf(
                    "RcsID" to "0",
                    "AVTransportID" to "0",
                    "ProtocolInfo" to "",
                    "PeerConnectionManager" to "",
                    "PeerConnectionID" to "-1",
                    "Direction" to "Input",
                    "Status" to "OK"
                )
            }
            else -> throw DlnaProtocol.fault(401, "Action=$action")
        }
}
