package com.antoxa78.bitperfectplayer

import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException

/**
 * UPnP/DLNA MediaRenderer (DMR) wire protocol: XML documents, SOAP envelopes,
 * DIDL-Lite metadata, GENA event bodies and SSDP messages.
 *
 * Kept free of Android imports so the whole protocol surface can be unit
 * tested on the JVM with [DlnaProtocolTest]. The network layer lives in
 * `DlnaServer.kt` and the player binding in `DlnaControl.kt`/`PlaybackService`.
 */
object DlnaProtocol {
    private val CALLBACK_URL = Regex("<([^<>]+)>")
    private val SUBSCRIPTION_TIMEOUT = Regex("Second-(\\d+|infinite)", RegexOption.IGNORE_CASE)
    private val LINE_BREAK = Regex("\\r?\\n")

    const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val DEVICE_DESCRIPTION_PATH = "/device.xml"
    const val AVT_EVENT_NAMESPACE = "urn:schemas-upnp-org:metadata-1-0/AVT/"
    const val RCS_EVENT_NAMESPACE = "urn:schemas-upnp-org:metadata-1-0/RCS/"
    const val CONTROL_NAMESPACE = "urn:schemas-upnp-org:control-1-0"

    const val SSDP_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val MAX_AGE_SECONDS = 1800

    /**
     * SinkProtocolInfo advertised through ConnectionManager. A DMR has to say
     * what it can decode or controllers such as BubbleUPnP/Windows will
     * transcode to an unspecified default (or refuse FLAC/DSD casts). These
     * entries mirror the formats the player's extractors actually handle.
     */
    val SINK_PROTOCOL_INFO: String = listOf(
        "http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
        "http-get:*:audio/x-flac:*",
        "http-get:*:audio/wav:*",
        "http-get:*:audio/x-wav:*",
        "http-get:*:audio/wave:*",
        "http-get:*:audio/L16:*",
        "http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
        "http-get:*:audio/mp4:*",
        "http-get:*:audio/aac:*",
        "http-get:*:audio/aacp:*",
        "http-get:*:audio/x-m4a:*",
        "http-get:*:audio/ogg:*",
        "http-get:*:audio/opus:*",
        "http-get:*:audio/x-ape:*",
        "http-get:*:audio/x-wavpack:*",
        "http-get:*:audio/x-dsf:*",
        "http-get:*:audio/x-dff:*"
    ).joinToString(",")

    // ── Services ─────────────────────────────────────────────────────────────

    enum class DlnaService(
        val serviceType: String,
        val serviceId: String,
        val scpdPath: String,
        val controlPath: String,
        val eventPath: String
    ) {
        AV_TRANSPORT(
            "urn:schemas-upnp-org:service:AVTransport:1",
            "urn:upnp-org:serviceId:AVTransport",
            "/AVTransport/scpd.xml",
            "/AVTransport/control",
            "/AVTransport/event"
        ),
        RENDERING_CONTROL(
            "urn:schemas-upnp-org:service:RenderingControl:1",
            "urn:upnp-org:serviceId:RenderingControl",
            "/RenderingControl/scpd.xml",
            "/RenderingControl/control",
            "/RenderingControl/event"
        ),
        CONNECTION_MANAGER(
            "urn:schemas-upnp-org:service:ConnectionManager:1",
            "urn:upnp-org:serviceId:ConnectionManager",
            "/ConnectionManager/scpd.xml",
            "/ConnectionManager/control",
            "/ConnectionManager/event"
        );

        companion object {
            fun forScpdPath(path: String): DlnaService? = values().firstOrNull { it.scpdPath == path }
            fun forControlPath(path: String): DlnaService? = values().firstOrNull { it.controlPath == path }
            fun forEventPath(path: String): DlnaService? = values().firstOrNull { it.eventPath == path }
        }
    }

    // ── Faults ───────────────────────────────────────────────────────────────

    /**
     * A UPnP SOAP fault. [code] is the numeric UPnPError code ([description] is
     * the standard errorDescription); [detail] is an internal diagnostic only
     * logged, never sent to the control point.
     */
    class DlnaFault(
        val code: Int,
        val description: String,
        val detail: String? = null
    ) : Exception(detail ?: description)

    fun errorDescription(code: Int): String = when (code) {
        401 -> "Invalid Action"
        402 -> "Invalid Args"
        501 -> "Action Failed"
        600 -> "Argument Value Invalid"
        601 -> "Argument Value Out of Range"
        701 -> "Transition not available"
        702 -> "No contents"
        706 -> "Invalid connection reference"
        710 -> "Seek mode not supported"
        711 -> "Illegal seek target"
        712 -> "Play mode not supported"
        714 -> "Illegal MIME-type"
        716 -> "Resource not found"
        717 -> "Play speed not supported"
        718 -> "Invalid InstanceID"
        else -> "Action Failed"
    }

    fun fault(code: Int, detail: String? = null): DlnaFault =
        DlnaFault(code, errorDescription(code), detail)

    // ── XML helpers ──────────────────────────────────────────────────────────

    /** Escapes text for XML element content or a double-quoted attribute. */
    fun escapeXml(value: String): String = buildString(value.length + 16) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                // XML 1.0 forbids most control characters, even escaped.
                '\t', '\n', '\r' -> append(ch)
                else -> if (ch.code >= 0x20) append(ch)
            }
        }
    }

    private fun localNameOf(node: Node): String = node.localName ?: node.nodeName.substringAfter(':')

    private fun elementsByLocalName(root: Node, name: String): List<Element> {
        val result = ArrayList<Element>()
        fun walk(node: Node) {
            if (node is Element && localNameOf(node) == name) result.add(node)
            var child = node.firstChild
            while (child != null) {
                if (child is Element) walk(child)
                child = child.nextSibling
            }
        }
        walk(root)
        return result
    }

    private fun firstElement(parent: Node): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child is Element) return child
            child = child.nextSibling
        }
        return null
    }

    private fun firstText(root: Node, name: String): String? =
        elementsByLocalName(root, name)
            .firstNotNullOfOrNull { it.textContent?.trim()?.takeIf(String::isNotEmpty) }

    private val noopErrorHandler = object : ErrorHandler {
        override fun warning(e: SAXParseException) {}
        override fun error(e: SAXParseException) { throw e }
        override fun fatalError(e: SAXParseException) { throw e }
    }

    /**
     * Parses untrusted XML with DOCTYPE/external entities disabled: the SOAP
     * and DIDL bodies come straight from LAN clients.
     */
    fun parseXmlDocument(xml: String): Document? {
        if (xml.isBlank()) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = true
            factory.isExpandEntityReferences = false
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { factory.isXIncludeAware = false }
            val builder = factory.newDocumentBuilder()
            builder.setErrorHandler(noopErrorHandler)
            builder.parse(InputSource(StringReader(xml)))
        } catch (_: Exception) {
            null
        }
    }

    // ── Durations ────────────────────────────────────────────────────────────

    /** Formats milliseconds as UPnP `HH:MM:SS` (rounded down to seconds). */
    fun formatDuration(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return buildString(8) {
            if (hours < 10L) append('0')
            append(hours).append(':')
            if (minutes < 10L) append('0')
            append(minutes).append(':')
            if (seconds < 10L) append('0')
            append(seconds)
        }
    }

    private val durationPattern = Regex("""^(\d+):(\d{1,2}):(\d{1,2})(?:\.(\d+))?$""")

    /** Parses UPnP `H+:MM:SS[.fff]`, returning milliseconds or null. */
    fun parseDuration(value: String): Long? {
        val match = durationPattern.matchEntire(value.trim()) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toIntOrNull() ?: return null
        val seconds = match.groupValues[3].toIntOrNull() ?: return null
        if (minutes !in 0..59 || seconds !in 0..59) return null
        val fraction = match.groupValues[4]
        val millis: Long = if (fraction.isEmpty()) 0L else {
            val padded = (fraction + "000").substring(0, 3)
            (padded.toIntOrNull() ?: 0).toLong()
        }
        return ((hours * 3600L + minutes * 60L + seconds) * 1000L + millis)
    }

    /** HTTP-date header value (RFC 1123) in GMT. */
    fun httpDate(nowMs: Long = System.currentTimeMillis()): String {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        return format.format(Date(nowMs))
    }

    // ── URLs & DIDL-Lite metadata ────────────────────────────────────────────

    /** True only for absolute http/https URLs with a host (never file:// etc.). */
    fun isHttpUrl(value: String): Boolean {
        val text = value.trim()
        if (text.isEmpty()) return false
        return try {
            val uri = URI(text)
            val scheme = uri.scheme?.lowercase(Locale.US)
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    /** Last path segment of [uri], percent-decoded, for a missing title. */
    fun displayTitleFromUri(uri: String): String {
        val raw = try { URI(uri).path?.substringAfterLast('/') } catch (_: Exception) { null }
        val decoded = try {
            raw?.let { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
        } catch (_: Exception) {
            raw
        }
        return decoded?.trim()?.takeIf { it.isNotEmpty() } ?: "DLNA stream"
    }

    data class DidlMetadata(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val albumArtUri: String = "",
        val durationMs: Long = 0L,
        val mimeType: String = "",
        val resourceUrl: String = ""
    )

    /**
     * Extracts the display/stream fields of the first item (or resource) from
     * a DIDL-Lite document supplied by a control point in CurrentURIMetaData.
     * Never throws: metadata is advisory and controllers send all sorts of
     * odd documents.
     */
    fun parseDidlLite(xml: String): DidlMetadata {
        if (xml.isBlank()) return DidlMetadata()
        val doc = parseXmlDocument(xml) ?: return DidlMetadata()
        val root = doc.documentElement ?: return DidlMetadata()

        val title = firstText(root, "title").orEmpty()
        val artist = firstText(root, "artist") ?: firstText(root, "creator").orEmpty()
        val album = firstText(root, "album").orEmpty()
        val art = firstText(root, "albumArtURI").orEmpty()

        val resources = elementsByLocalName(root, "res")
        val res = resources.firstOrNull { it.textContent?.trim()?.let(::isHttpUrl) == true }
            ?: resources.firstOrNull()
        val resourceUrl = res?.textContent?.trim().orEmpty()
        val protocolInfo = res?.getAttribute("protocolInfo").orEmpty()
        val mime = protocolInfo.split(':', limit = 4).getOrNull(2)?.trim().orEmpty()
        val durationMs = res?.getAttribute("duration")
            ?.takeIf { it.isNotBlank() }
            ?.let { parseDuration(it) } ?: 0L

        return DidlMetadata(
            title = title.take(512),
            artist = artist.take(512),
            album = album.take(512),
            albumArtUri = art.take(2048),
            durationMs = durationMs,
            mimeType = mime.take(128),
            resourceUrl = resourceUrl.take(4096)
        )
    }

    /** Builds a minimal DIDL-Lite item for TrackMetaData/CurrentURIMetaData replies. */
    fun buildDidlLite(
        uri: String,
        title: String = "",
        artist: String = "",
        album: String = "",
        albumArtUri: String = "",
        durationMs: Long = 0L,
        mimeType: String = ""
    ): String = buildString {
        val displayTitle = title.ifBlank { displayTitleFromUri(uri) }
        val mime = mimeType.ifBlank { "audio/mpeg" }
        append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""")
        append("""<item id="0" parentID="-1" restricted="1">""")
        append("<dc:title>${escapeXml(displayTitle)}</dc:title>")
        if (artist.isNotBlank()) {
            append("<dc:creator>${escapeXml(artist)}</dc:creator>")
            append("<upnp:artist>${escapeXml(artist)}</upnp:artist>")
        }
        if (album.isNotBlank()) append("<upnp:album>${escapeXml(album)}</upnp:album>")
        if (albumArtUri.isNotBlank() && isHttpUrl(albumArtUri)) {
            append("<upnp:albumArtURI>${escapeXml(albumArtUri)}</upnp:albumArtURI>")
        }
        append("<upnp:class>object.item.audioItem.musicTrack</upnp:class>")
        append("""<res protocolInfo="http-get:*:${escapeXml(mime)}:*"""")
        if (durationMs > 0) append(""" duration="${escapeXml(formatDuration(durationMs))}"""")
        append(">${escapeXml(uri)}</res>")
        append("</item></DIDL-Lite>")
    }

    // ── Device & service descriptions ────────────────────────────────────────

    fun deviceDescriptionXml(
        udn: String,
        friendlyName: String,
        modelName: String,
        modelNumber: String,
        manufacturer: String = "antoxa78",
        manufacturerUrl: String = "https://github.com/antoxa78/BitperfectPlayer"
    ): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">""")
        append("<specVersion><major>1</major><minor>0</minor></specVersion>")
        append("<device>")
        append("<deviceType>").append(DEVICE_TYPE).append("</deviceType>")
        append("<friendlyName>").append(escapeXml(friendlyName)).append("</friendlyName>")
        append("<manufacturer>").append(escapeXml(manufacturer)).append("</manufacturer>")
        append("<manufacturerURL>").append(escapeXml(manufacturerUrl)).append("</manufacturerURL>")
        append("<modelDescription>Bitperfect Player DLNA renderer</modelDescription>")
        append("<modelName>").append(escapeXml(modelName)).append("</modelName>")
        append("<modelNumber>").append(escapeXml(modelNumber)).append("</modelNumber>")
        append("<modelURL>").append(escapeXml(manufacturerUrl)).append("</modelURL>")
        append("<UDN>").append(escapeXml(udn)).append("</UDN>")
        append("<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>")
        append("<serviceList>")
        for (service in DlnaService.values()) {
            append("<service>")
            append("<serviceType>").append(service.serviceType).append("</serviceType>")
            append("<serviceId>").append(service.serviceId).append("</serviceId>")
            append("<SCPDURL>").append(service.scpdPath).append("</SCPDURL>")
            append("<controlURL>").append(service.controlPath).append("</controlURL>")
            append("<eventSubURL>").append(service.eventPath).append("</eventSubURL>")
            append("</service>")
        }
        append("</serviceList>")
        append("</device>")
        append("</root>")
    }

    private data class ScpdAction(val name: String, val args: List<ScpdArg> = emptyList())
    private data class ScpdArg(val name: String, val direction: String, val stateVar: String)
    private data class ScpdStateVar(
        val name: String,
        val dataType: String,
        val sendEvents: Boolean = false,
        val allowedValues: List<String>? = null,
        val minimum: Int? = null,
        val maximum: Int? = null
    )

    private fun inArg(name: String, stateVar: String) = ScpdArg(name, "in", stateVar)
    private fun outArg(name: String, stateVar: String) = ScpdArg(name, "out", stateVar)
    private fun action(name: String, vararg args: ScpdArg) = ScpdAction(name, args.toList())

    private fun renderScpd(service: DlnaService): String {
        val actions: List<ScpdAction>
        val states: List<ScpdStateVar>
        val instance = "A_ARG_TYPE_InstanceID"
        when (service) {
            DlnaService.AV_TRANSPORT -> {
                val id = inArg("InstanceID", instance)
                actions = listOf(
                    action(
                        "SetAVTransportURI", id,
                        inArg("CurrentURI", "AVTransportURI"),
                        inArg("CurrentURIMetaData", "AVTransportURIMetaData")
                    ),
                    // pa-dlna (and other gapless controllers) update the current
                    // stream's metadata with SetNextAVTransportURI on track changes.
                    action(
                        "SetNextAVTransportURI", id,
                        inArg("NextURI", "NextAVTransportURI"),
                        inArg("NextURIMetaData", "NextAVTransportURIMetaData")
                    ),
                    action(
                        "GetMediaInfo", id,
                        outArg("NrTracks", "NumberOfTracks"),
                        outArg("MediaDuration", "CurrentMediaDuration"),
                        outArg("CurrentURI", "AVTransportURI"),
                        outArg("CurrentURIMetaData", "AVTransportURIMetaData"),
                        outArg("NextURI", "NextAVTransportURI"),
                        outArg("NextURIMetaData", "NextAVTransportURIMetaData"),
                        outArg("PlayMedium", "PlaybackStorageMedium"),
                        outArg("RecordMedium", "RecordStorageMedium"),
                        outArg("WriteStatus", "RecordMediumWriteStatus")
                    ),
                    action(
                        "GetTransportInfo", id,
                        outArg("CurrentTransportState", "TransportState"),
                        outArg("CurrentTransportStatus", "TransportStatus"),
                        outArg("CurrentSpeed", "TransportPlaySpeed")
                    ),
                    action(
                        "GetPositionInfo", id,
                        outArg("Track", "CurrentTrack"),
                        outArg("TrackDuration", "CurrentTrackDuration"),
                        outArg("TrackMetaData", "CurrentTrackMetaData"),
                        outArg("TrackURI", "CurrentTrackURI"),
                        outArg("RelTime", "RelativeTimePosition"),
                        outArg("AbsTime", "AbsoluteTimePosition"),
                        outArg("RelCount", "RelativeCounterPosition"),
                        outArg("AbsCount", "AbsoluteCounterPosition")
                    ),
                    action(
                        "GetDeviceCapabilities", id,
                        outArg("PlayMedia", "PossiblePlaybackStorageMedia"),
                        outArg("RecMedia", "PossibleRecordStorageMedia"),
                        outArg("RecQualityModes", "PossibleRecordQualityModes")
                    ),
                    action(
                        "GetTransportSettings", id,
                        outArg("PlayMode", "CurrentPlayMode"),
                        outArg("RecQualityMode", "CurrentRecordQualityMode")
                    ),
                    action("Stop", id),
                    action("Play", id, inArg("Speed", "TransportPlaySpeed")),
                    action("Pause", id),
                    action(
                        "Seek", id,
                        inArg("Unit", "A_ARG_TYPE_SeekMode"),
                        inArg("Target", "A_ARG_TYPE_SeekTarget")
                    ),
                    action("SetPlayMode", id, inArg("NewPlayMode", "CurrentPlayMode")),
                    action("GetCurrentTransportActions", id, outArg("Actions", "CurrentTransportActions"))
                )
                states = listOf(
                    ScpdStateVar("TransportState", "string", allowedValues = listOf("STOPPED", "PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING", "NO_MEDIA_PRESENT")),
                    ScpdStateVar("TransportStatus", "string", allowedValues = listOf("OK", "ERROR_OCCURRED")),
                    ScpdStateVar("PlaybackStorageMedium", "string", allowedValues = listOf("NONE", "NETWORK")),
                    ScpdStateVar("RecordStorageMedium", "string", allowedValues = listOf("NOT_IMPLEMENTED")),
                    ScpdStateVar("PossiblePlaybackStorageMedia", "string"),
                    ScpdStateVar("PossibleRecordStorageMedia", "string"),
                    ScpdStateVar("CurrentPlayMode", "string", allowedValues = listOf("NORMAL", "REPEAT_ONE", "REPEAT_ALL", "SHUFFLE")),
                    ScpdStateVar("TransportPlaySpeed", "string", allowedValues = listOf("1")),
                    ScpdStateVar("RecordMediumWriteStatus", "string", allowedValues = listOf("NOT_IMPLEMENTED")),
                    ScpdStateVar("CurrentRecordQualityMode", "string", allowedValues = listOf("NOT_IMPLEMENTED")),
                    ScpdStateVar("PossibleRecordQualityModes", "string"),
                    ScpdStateVar("NumberOfTracks", "ui4"),
                    ScpdStateVar("CurrentTrack", "ui4"),
                    ScpdStateVar("CurrentTrackDuration", "string"),
                    ScpdStateVar("CurrentMediaDuration", "string"),
                    ScpdStateVar("CurrentTrackMetaData", "string"),
                    ScpdStateVar("CurrentTrackURI", "string"),
                    ScpdStateVar("AVTransportURI", "string"),
                    ScpdStateVar("AVTransportURIMetaData", "string"),
                    ScpdStateVar("NextAVTransportURI", "string"),
                    ScpdStateVar("NextAVTransportURIMetaData", "string"),
                    ScpdStateVar("CurrentTransportActions", "string"),
                    ScpdStateVar("RelativeTimePosition", "string"),
                    ScpdStateVar("AbsoluteTimePosition", "string"),
                    ScpdStateVar("RelativeCounterPosition", "i4"),
                    ScpdStateVar("AbsoluteCounterPosition", "i4"),
                    ScpdStateVar(instance, "ui4"),
                    ScpdStateVar("A_ARG_TYPE_SeekMode", "string", allowedValues = listOf("TRACK_NR", "REL_TIME", "ABS_TIME")),
                    ScpdStateVar("A_ARG_TYPE_SeekTarget", "string"),
                    ScpdStateVar("LastChange", "string", sendEvents = true)
                )
            }
            DlnaService.RENDERING_CONTROL -> {
                val id = inArg("InstanceID", instance)
                val channel = inArg("Channel", "A_ARG_TYPE_Channel")
                actions = listOf(
                    action("ListPresets", id, outArg("CurrentPresetNameList", "PresetNameList")),
                    action("SelectPreset", id, inArg("PresetName", "A_ARG_TYPE_PresetName")),
                    action("GetMute", id, channel, outArg("CurrentMute", "Mute")),
                    action("SetMute", id, channel, inArg("DesiredMute", "Mute")),
                    action("GetVolume", id, channel, outArg("CurrentVolume", "Volume")),
                    action("SetVolume", id, channel, inArg("DesiredVolume", "Volume"))
                )
                states = listOf(
                    ScpdStateVar("PresetNameList", "string"),
                    ScpdStateVar("LastChange", "string", sendEvents = true),
                    ScpdStateVar("Mute", "boolean"),
                    ScpdStateVar("Volume", "ui2", minimum = 0, maximum = 100),
                    ScpdStateVar("A_ARG_TYPE_Channel", "string", allowedValues = listOf("Master")),
                    ScpdStateVar(instance, "ui4"),
                    ScpdStateVar("A_ARG_TYPE_PresetName", "string", allowedValues = listOf("FactoryDefaults"))
                )
            }
            DlnaService.CONNECTION_MANAGER -> {
                actions = listOf(
                    action(
                        "GetProtocolInfo",
                        outArg("Source", "SourceProtocolInfo"),
                        outArg("Sink", "SinkProtocolInfo")
                    ),
                    action("GetCurrentConnectionIDs", outArg("ConnectionIDs", "CurrentConnectionIDs")),
                    action(
                        "GetCurrentConnectionInfo",
                        inArg("ConnectionID", "A_ARG_TYPE_ConnectionID"),
                        outArg("RcsID", "A_ARG_TYPE_RcsID"),
                        outArg("AVTransportID", "A_ARG_TYPE_AVTransportID"),
                        outArg("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"),
                        outArg("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"),
                        outArg("PeerConnectionID", "A_ARG_TYPE_ConnectionID"),
                        outArg("Direction", "A_ARG_TYPE_Direction"),
                        outArg("Status", "A_ARG_TYPE_ConnectionStatus")
                    )
                )
                states = listOf(
                    ScpdStateVar("SourceProtocolInfo", "string", sendEvents = true),
                    ScpdStateVar("SinkProtocolInfo", "string", sendEvents = true),
                    ScpdStateVar("CurrentConnectionIDs", "string"),
                    ScpdStateVar("A_ARG_TYPE_ConnectionStatus", "string", allowedValues = listOf("OK", "ContentFormatMismatch", "InsufficientBandwidth", "UnreliableChannel", "Unknown")),
                    ScpdStateVar("A_ARG_TYPE_ConnectionManager", "string"),
                    ScpdStateVar("A_ARG_TYPE_Direction", "string", allowedValues = listOf("Input", "Output")),
                    ScpdStateVar("A_ARG_TYPE_ProtocolInfo", "string"),
                    ScpdStateVar("A_ARG_TYPE_ConnectionID", "i4"),
                    ScpdStateVar("A_ARG_TYPE_AVTransportID", "i4"),
                    ScpdStateVar("A_ARG_TYPE_RcsID", "i4")
                )
            }
        }

        return buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<scpd xmlns="urn:schemas-upnp-org:service-1-0">""")
            append("<specVersion><major>1</major><minor>0</minor></specVersion>")
            append("<actionList>")
            for (a in actions) {
                append("<action><name>").append(a.name).append("</name>")
                if (a.args.isNotEmpty()) {
                    append("<argumentList>")
                    for (arg in a.args) {
                        append("<argument>")
                        append("<name>").append(arg.name).append("</name>")
                        append("<direction>").append(arg.direction).append("</direction>")
                        append("<relatedStateVariable>").append(arg.stateVar).append("</relatedStateVariable>")
                        append("</argument>")
                    }
                    append("</argumentList>")
                }
                append("</action>")
            }
            append("</actionList>")
            append("<serviceStateTable>")
            for (s in states) {
                append("""<stateVariable sendEvents="${if (s.sendEvents) "yes" else "no"}">""")
                append("<name>").append(s.name).append("</name>")
                append("<dataType>").append(s.dataType).append("</dataType>")
                if (s.minimum != null) append("<allowedValueRange><minimum>${s.minimum}</minimum><maximum>${s.maximum}</maximum></allowedValueRange>")
                s.allowedValues?.let { values ->
                    append("<allowedValueList>")
                    for (v in values) append("<allowedValue>").append(v).append("</allowedValue>")
                    append("</allowedValueList>")
                }
                append("</stateVariable>")
            }
            append("</serviceStateTable>")
            append("</scpd>")
        }
    }

    fun scpdXml(service: DlnaService): String = renderScpd(service)

    // ── SOAP ─────────────────────────────────────────────────────────────────

    data class SoapRequest(val action: String, val args: Map<String, String>)

    private fun actionFromHeader(header: String?): String? {
        val value = header?.trim()?.trim('"') ?: return null
        val hash = value.lastIndexOf('#')
        return value.substring(hash + 1).takeIf { it.isNotBlank() }
    }

    /**
     * Parses a SOAP request body. The action name is taken from the body's
     * first element under `s:Body`; `SOAPACTION` is a fallback (some clients
     * quote it, some omit the header). Returns null only when no action can be
     * determined at all.
     */
    fun parseSoapRequest(body: String, soapActionHeader: String? = null): SoapRequest? {
        var action: String? = null
        val args = LinkedHashMap<String, String>()
        val doc = parseXmlDocument(body)
        val root = doc?.documentElement
        if (root != null) {
            val envelopeBody = elementsByLocalName(root, "Body").firstOrNull()
            val actionElement = envelopeBody?.let { firstElement(it) }
            if (actionElement != null) {
                val name = localNameOf(actionElement)
                if (name.isNotBlank()) action = name
                val children = actionElement.childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i)
                    if (child is Element) {
                        args[localNameOf(child)] = child.textContent?.trim().orEmpty()
                    }
                }
            }
        }
        val finalAction = action ?: actionFromHeader(soapActionHeader) ?: return null
        return SoapRequest(finalAction, args)
    }

    fun soapResponse(
        service: DlnaService,
        action: String,
        outArgs: List<Pair<String, String>>
    ): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        append("<s:Body>")
        append("""<u:${action}Response xmlns:u="${service.serviceType}">""")
        for ((name, value) in outArgs) {
            append("<").append(name).append(">")
            append(escapeXml(value))
            append("</").append(name).append(">")
        }
        append("</u:${action}Response>")
        append("</s:Body></s:Envelope>")
    }

    fun soapFaultXml(fault: DlnaFault): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        append("<s:Body><s:Fault>")
        append("<faultcode>s:Client</faultcode>")
        append("<faultstring>UPnPError</faultstring>")
        append("<detail>")
        append("""<UPnPError xmlns="$CONTROL_NAMESPACE">""")
        append("<errorCode>${fault.code}</errorCode>")
        append("<errorDescription>${escapeXml(fault.description)}</errorDescription>")
        append("</UPnPError>")
        append("</detail>")
        append("</s:Fault></s:Body></s:Envelope>")
    }

    // ── GENA event bodies ────────────────────────────────────────────────────

    /** Wraps property values in a `e:propertyset` as required by GENA NOTIFY. */
    fun propertysetXml(properties: Map<String, String>): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">""")
        for ((name, value) in properties) {
            append("<e:property><").append(name).append(">")
            append(escapeXml(value))
            append("</").append(name).append("></e:property>")
        }
        append("</e:propertyset>")
    }

    fun avTransportLastChange(snapshot: DlnaSnapshot): String = buildString {
        fun varAttr(name: String, value: String) {
            append("<").append(name).append(" val=\"").append(escapeXml(value)).append("\"/>")
        }
        append("""<Event xmlns="$AVT_EVENT_NAMESPACE"><InstanceID val="0">""")
        varAttr("TransportState", snapshot.transportState)
        varAttr("TransportStatus", "OK")
        varAttr("PlaybackStorageMedium", if (snapshot.hasMedia) "NETWORK" else "NONE")
        varAttr("TransportPlaySpeed", "1")
        varAttr("CurrentPlayMode", snapshot.playMode)
        varAttr("NumberOfTracks", when {
            !snapshot.hasMedia -> "0"
            snapshot.nextUri.isNotEmpty() -> "2"
            else -> "1"
        })
        varAttr("CurrentTrack", if (snapshot.hasMedia) "1" else "0")
        varAttr("CurrentMediaDuration", formatDuration(snapshot.durationMs))
        varAttr("CurrentTrackDuration", formatDuration(snapshot.durationMs))
        varAttr("AVTransportURI", snapshot.uri)
        varAttr("AVTransportURIMetaData", snapshot.metadataXml)
        varAttr("CurrentTrackURI", snapshot.uri)
        varAttr("CurrentTrackMetaData", snapshot.metadataXml)
        varAttr("NextAVTransportURI", if (snapshot.hasMedia) snapshot.nextUri else "")
        varAttr("NextAVTransportURIMetaData", if (snapshot.hasMedia) snapshot.nextMetadataXml else "")
        varAttr("CurrentTransportActions", snapshot.actions)
        append("</InstanceID></Event>")
    }

    fun renderingControlLastChange(snapshot: DlnaSnapshot): String = buildString {
        append("""<Event xmlns="$RCS_EVENT_NAMESPACE"><InstanceID val="0">""")
        append("""<PresetNameList val="FactoryDefaults"/>""")
        append("""<Mute channel="Master" val="${if (snapshot.muted) "1" else "0"}"/>""")
        append("""<Volume channel="Master" val="${snapshot.volume.coerceIn(0, 100)}"/>""")
        append("</InstanceID></Event>")
    }

    fun connectionManagerProperties(): Map<String, String> = linkedMapOf(
        "SourceProtocolInfo" to "",
        "SinkProtocolInfo" to SINK_PROTOCOL_INFO,
        "CurrentConnectionIDs" to "0"
    )

    // ── GENA subscription headers ────────────────────────────────────────────

    /** Extracts the first http(s) callback URL from a `CALLBACK: <url>` header. */
    fun extractCallbackUrl(header: String?): String? {
        if (header.isNullOrBlank()) return null
        for (match in CALLBACK_URL.findAll(header)) {
            val candidate = match.groupValues[1].trim()
            if (isHttpUrl(candidate)) return candidate
        }
        return null
    }

    /** Parses `TIMEOUT: Second-1800|Second-infinite`, clamped to [30, 1800]. */
    fun parseSubscriptionTimeout(header: String?, defaultSeconds: Int = 1800): Int {
        val match = SUBSCRIPTION_TIMEOUT.find(header ?: "")
            ?: return defaultSeconds
        if (match.groupValues[1].equals("infinite", ignoreCase = true)) return defaultSeconds
        return match.groupValues[1].toIntOrNull()?.coerceIn(30, 1800) ?: defaultSeconds
    }

    // ── SSDP ─────────────────────────────────────────────────────────────────

    data class SsdpHeaders(val startLine: String, val headers: Map<String, String>)

    fun parseSsdpHeaders(message: String): SsdpHeaders? {
        val lines = message.split(LINE_BREAK)
        val start = lines.firstOrNull()?.trim().orEmpty()
        if (start.isEmpty()) return null
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().uppercase(Locale.US)] =
                line.substring(colon + 1).trim()
        }
        return SsdpHeaders(start, headers)
    }

    data class SsdpTarget(val nt: String, val usn: String)

    /** All (NT, USN) pairs a device advertises: root, UUID, device, services. */
    fun ssdpTargets(udn: String): List<SsdpTarget> {
        val targets = ArrayList<SsdpTarget>(5)
        targets.add(SsdpTarget("upnp:rootdevice", "$udn::upnp:rootdevice"))
        targets.add(SsdpTarget(udn, udn))
        targets.add(SsdpTarget(DEVICE_TYPE, "$udn::$DEVICE_TYPE"))
        for (service in DlnaService.values()) {
            targets.add(SsdpTarget(service.serviceType, "$udn::${service.serviceType}"))
        }
        return targets
    }

    /**
     * Returns the response targets for an M-SEARCH ST header. `ssdp:all` asks
     * for one response per advertised target; a specific ST matches only that
     * target; anything else yields no response.
     */
    fun ssdpSearchTargets(st: String, udn: String): List<SsdpTarget> {
        val search = st.trim()
        if (search.isEmpty()) return emptyList()
        if (search.equals("ssdp:all", ignoreCase = true)) return ssdpTargets(udn)
        return ssdpTargets(udn).filter { it.nt.equals(search, ignoreCase = true) }.take(1)
    }

    fun ssdpSearchResponse(
        date: String,
        location: String,
        target: SsdpTarget,
        server: String,
        bootId: Int,
        configId: Int = 1
    ): String = buildString {
        append("HTTP/1.1 200 OK\r\n")
        append("CACHE-CONTROL: max-age=$MAX_AGE_SECONDS\r\n")
        append("DATE: ").append(date).append("\r\n")
        append("EXT:\r\n")
        append("LOCATION: ").append(location).append("\r\n")
        append("SERVER: ").append(server).append("\r\n")
        append("ST: ").append(target.nt).append("\r\n")
        append("USN: ").append(target.usn).append("\r\n")
        append("BOOTID.UPNP.ORG: ").append(bootId).append("\r\n")
        append("CONFIGID.UPNP.ORG: ").append(configId).append("\r\n")
        append("\r\n")
    }

    fun ssdpNotifyMessage(
        target: SsdpTarget,
        location: String,
        alive: Boolean,
        server: String,
        bootId: Int,
        configId: Int = 1
    ): String = buildString {
        append("NOTIFY * HTTP/1.1\r\n")
        append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
        if (alive) {
            append("CACHE-CONTROL: max-age=$MAX_AGE_SECONDS\r\n")
            append("LOCATION: ").append(location).append("\r\n")
        }
        append("NT: ").append(target.nt).append("\r\n")
        append("NTS: ").append(if (alive) "ssdp:alive" else "ssdp:byebye").append("\r\n")
        append("SERVER: ").append(server).append("\r\n")
        append("USN: ").append(target.usn).append("\r\n")
        append("BOOTID.UPNP.ORG: ").append(bootId).append("\r\n")
        append("CONFIGID.UPNP.ORG: ").append(configId).append("\r\n")
        append("\r\n")
    }
}
