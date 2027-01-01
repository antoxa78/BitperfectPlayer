package com.antoxa78.bitperfectplayer

import com.antoxa78.bitperfectplayer.DlnaProtocol.DlnaFault
import com.antoxa78.bitperfectplayer.DlnaProtocol.DlnaService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaControlTest {

    private class FakeTransport(var snap: DlnaSnapshot = DlnaSnapshot()) : DlnaTransport {
        val calls = mutableListOf<String>()
        var lastUri: String? = null
        var lastMetadataXml: String? = null
        var lastMetadata: DlnaTrackMetadata? = null
        var lastSeekMs: Long? = null
        var lastPlayMode: String? = null
        var lastNextUri: String? = null
        var lastNextMetadataXml: String? = null
        var lastNextMetadata: DlnaTrackMetadata? = null

        override fun snapshot(): DlnaSnapshot = snap

        override fun setNextUri(uri: String, metadataXml: String, metadata: DlnaTrackMetadata) {
            calls.add("setNextUri")
            lastNextUri = uri
            lastNextMetadataXml = metadataXml
            lastNextMetadata = metadata
            snap = if (snap.uri == uri) {
                // pa-dlna same-stream case: metadata update only.
                snap.copy(metadataXml = metadataXml)
            } else {
                // Gapless case: queued as the next track.
                snap.copy(nextUri = uri, nextMetadataXml = metadataXml)
            }
        }

        override fun clearNextUri() {
            calls.add("clearNextUri")
            lastNextUri = null
            lastNextMetadataXml = null
            lastNextMetadata = null
            snap = snap.copy(nextUri = "", nextMetadataXml = "")
        }

        override fun setUri(uri: String, metadataXml: String, metadata: DlnaTrackMetadata) {
            calls.add("setUri")
            lastUri = uri
            lastMetadataXml = metadataXml
            lastMetadata = metadata
            snap = snap.copy(
                hasMedia = true,
                transportState = "STOPPED",
                uri = uri,
                metadataXml = metadataXml,
                durationMs = metadata.durationMs,
                // A new current URI invalidates any queued next track.
                nextUri = "",
                nextMetadataXml = ""
            )
        }

        override fun play() {
            calls.add("play")
            snap = snap.copy(transportState = "TRANSITIONING")
        }

        override fun pause() {
            calls.add("pause")
            snap = snap.copy(transportState = "PAUSED_PLAYBACK")
        }

        override fun stop() {
            calls.add("stop")
            snap = snap.copy(transportState = "STOPPED", nextUri = "", nextMetadataXml = "")
        }

        override fun seekTo(positionMs: Long) {
            calls.add("seek($positionMs)")
            lastSeekMs = positionMs
            snap = snap.copy(positionMs = positionMs)
        }

        override fun setVolume(volume: Int) {
            calls.add("volume($volume)")
            snap = snap.copy(volume = volume)
        }

        override fun setMute(muted: Boolean) {
            calls.add("mute($muted)")
            snap = snap.copy(muted = muted)
        }

        override fun setPlayMode(mode: String) {
            calls.add("playMode($mode)")
            lastPlayMode = mode
            snap = snap.copy(playMode = mode)
        }
    }

    private val mediaSnapshot = DlnaSnapshot(
        hasMedia = true,
        transportState = "PLAYING",
        uri = "http://192.168.1.5/a.flac",
        metadataXml = "<DIDL-Lite><item/></DIDL-Lite>",
        durationMs = 222_000,
        positionMs = 65_000,
        volume = 80,
        muted = false,
        playMode = "NORMAL",
        actions = "Pause,Stop,Seek"
    )

    private fun fault(block: () -> Unit): DlnaFault {
        try {
            block()
        } catch (e: DlnaFault) {
            return e
        }
        throw AssertionError("Expected DlnaFault")
    }

    @Test
    fun setAvTransportUriParsesMetadataAndStoresIt() {
        val transport = FakeTransport()
        val dispatcher = DlnaSoapDispatcher(transport)
        val metadata = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
              xmlns:dc="http://purl.org/dc/elements/1.1/"
              xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <item id="1" parentID="0" restricted="1">
                <dc:title>Song Title</dc:title>
                <dc:creator>Artist</dc:creator>
                <upnp:album>Album</upnp:album>
                <upnp:albumArtURI>http://192.168.1.5/art.jpg</upnp:albumArtURI>
                <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_PN=FLAC" duration="0:03:42.000">http://192.168.1.5/a.flac</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()
        val out = dispatcher.dispatch(
            DlnaService.AV_TRANSPORT,
            "SetAVTransportURI",
            mapOf("InstanceID" to "0", "CurrentURI" to "http://192.168.1.5/a.flac", "CurrentURIMetaData" to metadata)
        )
        assertTrue(out.isEmpty())
        assertEquals(listOf("setUri"), transport.calls)
        assertEquals("http://192.168.1.5/a.flac", transport.lastUri)
        assertEquals(metadata, transport.lastMetadataXml)
        val meta = transport.lastMetadata!!
        assertEquals("Song Title", meta.title)
        assertEquals("Artist", meta.artist)
        assertEquals("Album", meta.album)
        assertEquals("http://192.168.1.5/art.jpg", meta.albumArtUri)
        assertEquals(222_000L, meta.durationMs)
        assertEquals("audio/flac", meta.mimeType)
    }

    @Test
    fun setAvTransportUriFallsBackToMetadataResourceAndRejectsUnsafeUris() {
        val transport = FakeTransport()
        val dispatcher = DlnaSoapDispatcher(transport)
        val metadata = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item><res protocolInfo="http-get:*:audio/mpeg:*">https://example.org/stream.mp3</res></item></DIDL-Lite>"""
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetAVTransportURI",
            mapOf("InstanceID" to "0", "CurrentURI" to "", "CurrentURIMetaData" to metadata)
        )
        assertEquals("https://example.org/stream.mp3", transport.lastUri)
        assertEquals("audio/mpeg", transport.lastMetadata?.mimeType)

        val badScheme = fault {
            dispatcher.dispatch(
                DlnaService.AV_TRANSPORT, "SetAVTransportURI",
                mapOf("InstanceID" to "0", "CurrentURI" to "file:///sdcard/secret.flac", "CurrentURIMetaData" to "")
            )
        }
        assertEquals(714, badScheme.code)

        val empty = fault {
            dispatcher.dispatch(
                DlnaService.AV_TRANSPORT, "SetAVTransportURI",
                mapOf("InstanceID" to "0", "CurrentURI" to "", "CurrentURIMetaData" to "")
            )
        }
        assertEquals(716, empty.code)

        val badInstance = fault {
            dispatcher.dispatch(
                DlnaService.AV_TRANSPORT, "SetAVTransportURI",
                mapOf("InstanceID" to "1", "CurrentURI" to "http://host/a.flac", "CurrentURIMetaData" to "")
            )
        }
        assertEquals(718, badInstance.code)
    }

    @Test
    fun setNextAvTransportUriUpdatesMetadataAndValidates() {
        val transport = FakeTransport(mediaSnapshot)
        val dispatcher = DlnaSoapDispatcher(transport)
        val metadata = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/"><item><dc:title>Next Track</dc:title><res protocolInfo="http-get:*:audio/flac:*">http://192.168.1.70:8080/audio-content/stream</res></item></DIDL-Lite>"""
        val out = dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf(
                "InstanceID" to "0",
                "NextURI" to "http://192.168.1.70:8080/audio-content/stream",
                "NextURIMetaData" to metadata
            )
        )
        assertTrue(out.isEmpty())
        assertEquals("setNextUri", transport.calls.last())
        assertEquals("http://192.168.1.70:8080/audio-content/stream", transport.lastNextUri)
        assertEquals(metadata, transport.lastNextMetadataXml)
        assertEquals("Next Track", transport.lastNextMetadata?.title)

        // Clearing the next URI (empty) withdraws the queued next track.
        transport.calls.clear()
        assertTrue(dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf("InstanceID" to "0", "NextURI" to "", "NextURIMetaData" to "")
        ).isEmpty())
        assertEquals(listOf("clearNextUri"), transport.calls)
        assertEquals("", transport.snap.nextUri)

        assertEquals(714, fault {
            dispatcher.dispatch(
                DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
                mapOf("InstanceID" to "0", "NextURI" to "file:///etc/passwd", "NextURIMetaData" to "")
            )
        }.code)
        assertEquals(718, fault {
            dispatcher.dispatch(
                DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
                mapOf("InstanceID" to "7", "NextURI" to "http://host/a.flac", "NextURIMetaData" to "")
            )
        }.code)
    }

    @Test
    fun gaplessNextUriIsQueuedReportedAndCleared() {
        val transport = FakeTransport(mediaSnapshot)
        val dispatcher = DlnaSoapDispatcher(transport)
        val nextMetadata = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/"><item><dc:title>Second Song</dc:title><res protocolInfo="http-get:*:audio/flac:*">http://192.168.1.5/b.flac</res></item></DIDL-Lite>"""

        // Different URI from the current track: queued as gapless next.
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf(
                "InstanceID" to "0",
                "NextURI" to "http://192.168.1.5/b.flac",
                "NextURIMetaData" to nextMetadata
            )
        )
        assertEquals("http://192.168.1.5/b.flac", transport.snap.nextUri)

        // GetMediaInfo reports both tracks.
        val media = dispatcher.dispatch(DlnaService.AV_TRANSPORT, "GetMediaInfo", mapOf("InstanceID" to "0")).toMap()
        assertEquals("2", media["NrTracks"])
        assertEquals("http://192.168.1.5/a.flac", media["CurrentURI"])
        assertEquals("http://192.168.1.5/b.flac", media["NextURI"])
        assertEquals(nextMetadata, media["NextURIMetaData"])

        // Replacing the next track swaps the queued URI.
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf("InstanceID" to "0", "NextURI" to "http://192.168.1.5/c.flac", "NextURIMetaData" to "")
        )
        assertEquals("http://192.168.1.5/c.flac", transport.snap.nextUri)

        // Same URI as current (pa-dlna) updates metadata, next stays queued.
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf(
                "InstanceID" to "0",
                "NextURI" to "http://192.168.1.5/a.flac",
                "NextURIMetaData" to "<DIDL-Lite><item/></DIDL-Lite>"
            )
        )
        assertEquals("http://192.168.1.5/c.flac", transport.snap.nextUri)

        // Empty NextURI clears the queued next track.
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf("InstanceID" to "0", "NextURI" to "", "NextURIMetaData" to "")
        )
        assertEquals("", transport.snap.nextUri)
        val cleared = dispatcher.dispatch(DlnaService.AV_TRANSPORT, "GetMediaInfo", mapOf("InstanceID" to "0")).toMap()
        assertEquals("1", cleared["NrTracks"])
        assertEquals("", cleared["NextURI"])

        // A new current URI also invalidates a queued next track.
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetNextAVTransportURI",
            mapOf("InstanceID" to "0", "NextURI" to "http://192.168.1.5/b.flac", "NextURIMetaData" to "")
        )
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "SetAVTransportURI",
            mapOf("InstanceID" to "0", "CurrentURI" to "http://192.168.1.5/d.flac", "CurrentURIMetaData" to "")
        )
        assertEquals("", transport.snap.nextUri)
    }

    @Test
    fun transportControlsValidateStateAndArguments() {
        val transport = FakeTransport()
        val dispatcher = DlnaSoapDispatcher(transport)
        assertEquals(701, fault { dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Play", mapOf("InstanceID" to "0", "Speed" to "1")) }.code)
        assertEquals(701, fault { dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Pause", mapOf("InstanceID" to "0")) }.code)
        assertEquals(701, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Seek", mapOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "00:00:10"))
        }.code)

        transport.snap = mediaSnapshot
        assertTrue(dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Play", mapOf("InstanceID" to "0", "Speed" to "1")).isEmpty())
        assertEquals(717, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Play", mapOf("InstanceID" to "0", "Speed" to "2"))
        }.code)
        dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Pause", mapOf("InstanceID" to "0"))
        dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Stop", mapOf("InstanceID" to "0"))
        assertEquals(listOf("play", "pause", "stop"), transport.calls)

        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "Seek",
            mapOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "00:01:05.500")
        )
        assertEquals(65_500L, transport.lastSeekMs)
        dispatcher.dispatch(
            DlnaService.AV_TRANSPORT, "Seek",
            mapOf("InstanceID" to "0", "Unit" to "TRACK_NR", "Target" to "1")
        )
        assertEquals(0L, transport.lastSeekMs)
        assertEquals(710, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Seek", mapOf("InstanceID" to "0", "Unit" to "BAD", "Target" to "00:00:01"))
        }.code)
        assertEquals(711, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Seek", mapOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "not-a-time"))
        }.code)
        assertEquals(711, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Seek", mapOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to "00:59:00"))
        }.code)
        assertEquals(711, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Seek", mapOf("InstanceID" to "0", "Unit" to "TRACK_NR", "Target" to "2"))
        }.code)
    }

    @Test
    fun playbackModeIsValidated() {
        val transport = FakeTransport(mediaSnapshot)
        val dispatcher = DlnaSoapDispatcher(transport)
        dispatcher.dispatch(DlnaService.AV_TRANSPORT, "SetPlayMode", mapOf("InstanceID" to "0", "NewPlayMode" to "REPEAT_ALL"))
        assertEquals("REPEAT_ALL", transport.lastPlayMode)
        assertEquals(712, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "SetPlayMode", mapOf("InstanceID" to "0", "NewPlayMode" to "RANDOM"))
        }.code)
        assertEquals(402, fault {
            dispatcher.dispatch(DlnaService.AV_TRANSPORT, "SetPlayMode", mapOf("InstanceID" to "0"))
        }.code)
    }

    @Test
    fun transportInfoAndPositionInfoAreFormatted() {
        val dispatcher = DlnaSoapDispatcher(FakeTransport(mediaSnapshot))
        val info = dispatcher.dispatch(DlnaService.AV_TRANSPORT, "GetTransportInfo", mapOf("InstanceID" to "0")).toMap()
        assertEquals("PLAYING", info["CurrentTransportState"])
        assertEquals("OK", info["CurrentTransportStatus"])
        assertEquals("1", info["CurrentSpeed"])

        val media = dispatcher.dispatch(DlnaService.AV_TRANSPORT, "GetMediaInfo", mapOf("InstanceID" to "0")).toMap()
        assertEquals("1", media["NrTracks"])
        assertEquals("00:03:42", media["MediaDuration"])
        assertEquals("http://192.168.1.5/a.flac", media["CurrentURI"])
        assertEquals("<DIDL-Lite><item/></DIDL-Lite>", media["CurrentURIMetaData"])
        assertEquals("NETWORK", media["PlayMedium"])
        assertEquals("NOT_IMPLEMENTED", media["RecordMedium"])

        val pos = dispatcher.dispatch(DlnaService.AV_TRANSPORT, "GetPositionInfo", mapOf("InstanceID" to "0")).toMap()
        assertEquals("1", pos["Track"])
        assertEquals("00:03:42", pos["TrackDuration"])
        assertEquals("00:01:05", pos["RelTime"])
        assertEquals("00:01:05", pos["AbsTime"])
        assertEquals("2147483647", pos["RelCount"])

        val actions = dispatcher.dispatch(DlnaService.AV_TRANSPORT, "GetCurrentTransportActions", mapOf("InstanceID" to "0")).toMap()
        assertEquals("Pause,Stop,Seek", actions["Actions"])

        val empty = DlnaSoapDispatcher(FakeTransport()).dispatch(
            DlnaService.AV_TRANSPORT, "GetMediaInfo", mapOf("InstanceID" to "0")
        ).toMap()
        assertEquals("0", empty["NrTracks"])
        assertEquals("NONE", empty["PlayMedium"])
    }

    @Test
    fun renderingControlHandlesVolumeMuteAndPresets() {
        val transport = FakeTransport(mediaSnapshot)
        val dispatcher = DlnaSoapDispatcher(transport)
        assertEquals("80", dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "GetVolume", mapOf("InstanceID" to "0", "Channel" to "Master")).toMap()["CurrentVolume"])
        assertEquals("0", dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "GetMute", mapOf("InstanceID" to "0", "Channel" to "Master")).toMap()["CurrentMute"])
        dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SetVolume", mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "35"))
        dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SetMute", mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredMute" to "1"))
        assertEquals(35, transport.snap.volume)
        assertTrue(transport.snap.muted)
        assertEquals(listOf("volume(35)", "mute(true)"), transport.calls)

        assertEquals("FactoryDefaults", dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "ListPresets", mapOf("InstanceID" to "0")).toMap()["CurrentPresetNameList"])
        assertTrue(dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SelectPreset", mapOf("InstanceID" to "0", "PresetName" to "FactoryDefaults")).isEmpty())
        assertEquals(701, fault {
            dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SelectPreset", mapOf("InstanceID" to "0", "PresetName" to "Nope"))
        }.code)

        assertEquals(402, fault {
            dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "GetVolume", mapOf("InstanceID" to "0", "Channel" to "LF"))
        }.code)
        assertEquals(402, fault {
            dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SetVolume", mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "abc"))
        }.code)
        assertEquals(601, fault {
            dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SetVolume", mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "101"))
        }.code)
        assertEquals(402, fault {
            dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "SetMute", mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredMute" to "maybe"))
        }.code)
    }

    @Test
    fun connectionManagerReportsProtocolInfo() {
        val dispatcher = DlnaSoapDispatcher(FakeTransport())
        val info = dispatcher.dispatch(DlnaService.CONNECTION_MANAGER, "GetProtocolInfo", emptyMap()).toMap()
        assertEquals("", info["Source"])
        assertTrue(info["Sink"]!!.contains("audio/flac"))
        assertEquals("0", dispatcher.dispatch(DlnaService.CONNECTION_MANAGER, "GetCurrentConnectionIDs", emptyMap()).toMap()["ConnectionIDs"])

        val conn = dispatcher.dispatch(DlnaService.CONNECTION_MANAGER, "GetCurrentConnectionInfo", mapOf("ConnectionID" to "0")).toMap()
        assertEquals("Input", conn["Direction"])
        assertEquals("OK", conn["Status"])
        assertEquals("-1", conn["PeerConnectionID"])
        assertEquals(706, fault {
            dispatcher.dispatch(DlnaService.CONNECTION_MANAGER, "GetCurrentConnectionInfo", mapOf("ConnectionID" to "5"))
        }.code)
        assertEquals(402, fault {
            dispatcher.dispatch(DlnaService.CONNECTION_MANAGER, "GetCurrentConnectionInfo", mapOf("ConnectionID" to "x"))
        }.code)
    }

    @Test
    fun unknownActionIsRejected() {
        val dispatcher = DlnaSoapDispatcher(FakeTransport(mediaSnapshot))
        assertEquals(401, fault { dispatcher.dispatch(DlnaService.AV_TRANSPORT, "Next", mapOf("InstanceID" to "0")) }.code)
        assertEquals(401, fault { dispatcher.dispatch(DlnaService.RENDERING_CONTROL, "GetVolumeDB", mapOf("InstanceID" to "0")) }.code)
        assertEquals(401, fault { dispatcher.dispatch(DlnaService.CONNECTION_MANAGER, "Bogus", emptyMap()) }.code)
    }
}
