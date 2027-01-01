package com.antoxa78.bitperfectplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {

    private val udn = "uuid:11111111-2222-3333-4444-555555555555"

    @Test
    fun durationsFormatAndParseAsUpnpTimes() {
        assertEquals("00:00:00", DlnaProtocol.formatDuration(0))
        assertEquals("00:00:00", DlnaProtocol.formatDuration(-500))
        assertEquals("01:02:03", DlnaProtocol.formatDuration(3_723_000))
        assertEquals("100:00:00", DlnaProtocol.formatDuration(100L * 3_600_000))

        assertEquals(3_723_000L, DlnaProtocol.parseDuration("01:02:03"))
        assertEquals(3_723_500L, DlnaProtocol.parseDuration("01:02:03.500"))
        assertEquals(3_723_050L, DlnaProtocol.parseDuration("1:02:03.05"))
        assertNull(DlnaProtocol.parseDuration("01:60:00"))
        assertNull(DlnaProtocol.parseDuration("NOT_IMPLEMENTED"))
        assertNull(DlnaProtocol.parseDuration("-00:00:01"))
    }

    @Test
    fun xmlEscapingHandlesMarkupAndControlCharacters() {
        assertEquals("a &amp; b &lt;c&gt; &quot;d&quot; &apos;e&apos;", DlnaProtocol.escapeXml("a & b <c> \"d\" 'e'"))
        assertEquals("ab", DlnaProtocol.escapeXml("a\u0001b"))
    }

    @Test
    fun soapRequestParsesBodyArgumentsAndHeaderFallback() {
        val body = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <CurrentURI>http://192.168.1.5:8200/music/track.flac?a=1&amp;b=2</CurrentURI>
                  <CurrentURIMetaData>&lt;DIDL-Lite&gt;x&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
                </u:SetAVTransportURI>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val request = DlnaProtocol.parseSoapRequest(body, "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"")
        assertNotNull(request)
        assertEquals("SetAVTransportURI", request!!.action)
        assertEquals("0", request.args["InstanceID"])
        assertEquals("http://192.168.1.5:8200/music/track.flac?a=1&b=2", request.args["CurrentURI"])
        assertEquals("<DIDL-Lite>x</DIDL-Lite>", request.args["CurrentURIMetaData"])

        // Body element name works even when the SOAPACTION header is absent.
        val noHeader = DlnaProtocol.parseSoapRequest(body, null)
        assertEquals("SetAVTransportURI", noHeader?.action)

        // And the header is a fallback when the body is not usable XML.
        val headerOnly = DlnaProtocol.parseSoapRequest("not xml", "urn:test#Play")
        assertEquals("Play", headerOnly?.action)
        assertNull(DlnaProtocol.parseSoapRequest("not xml", null))
    }

    @Test
    fun soapResponseAndFaultAreWellFormedXml() {
        val response = DlnaProtocol.soapResponse(
            DlnaProtocol.DlnaService.AV_TRANSPORT,
            "GetTransportInfo",
            listOf("CurrentTransportState" to "PLAYING", "CurrentSpeed" to "1")
        )
        val doc = DlnaProtocol.parseXmlDocument(response)
        assertNotNull(doc)
        assertTrue(response.contains("u:GetTransportInfoResponse"))
        assertTrue(response.contains("<CurrentTransportState>PLAYING</CurrentTransportState>"))
        assertTrue(response.contains("urn:schemas-upnp-org:service:AVTransport:1"))

        val fault = DlnaProtocol.soapFaultXml(DlnaProtocol.fault(711, "bad target"))
        assertNotNull(DlnaProtocol.parseXmlDocument(fault))
        assertTrue(fault.contains("<errorCode>711</errorCode>"))
        assertTrue(fault.contains("<errorDescription>Illegal seek target</errorDescription>"))
        assertTrue(fault.contains("urn:schemas-upnp-org:control-1-0"))
    }

    @Test
    fun didlLiteMetadataIsParsed() {
        val xml = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                xmlns:dc="http://purl.org/dc/elements/1.1/"
                xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <item id="1" parentID="0" restricted="1">
                <dc:title>Track &amp; Title</dc:title>
                <dc:creator>Fallback Artist</dc:creator>
                <upnp:artist>Real Artist</upnp:artist>
                <upnp:album>Some Album</upnp:album>
                <upnp:albumArtURI>http://192.168.1.5/art.jpg</upnp:albumArtURI>
                <upnp:class>object.item.audioItem.musicTrack</upnp:class>
                <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_PN=FLAC" duration="0:03:42.000">http://192.168.1.5/a.flac</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()
        val meta = DlnaProtocol.parseDidlLite(xml)
        assertEquals("Track & Title", meta.title)
        assertEquals("Real Artist", meta.artist)
        assertEquals("Some Album", meta.album)
        assertEquals("http://192.168.1.5/art.jpg", meta.albumArtUri)
        assertEquals("audio/flac", meta.mimeType)
        assertEquals(222_000L, meta.durationMs)
        assertEquals("http://192.168.1.5/a.flac", meta.resourceUrl)

        // Malformed or hostile metadata must not throw.
        assertEquals(DlnaProtocol.DidlMetadata(), DlnaProtocol.parseDidlLite("<not-closed"))
        assertEquals(DlnaProtocol.DidlMetadata(), DlnaProtocol.parseDidlLite(""))
        val withDoctype = DlnaProtocol.parseDidlLite(
            "<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><DIDL-Lite><item><dc:title>&e;</dc:title></item></DIDL-Lite>"
        )
        assertEquals("", withDoctype.title)
    }

    @Test
    fun builtDidlLiteRoundTrips() {
        val xml = DlnaProtocol.buildDidlLite(
            uri = "http://192.168.1.5:8200/a%20b.flac",
            title = "A & B",
            artist = "Artist",
            album = "Album",
            albumArtUri = "http://192.168.1.5/art.jpg",
            durationMs = 65_000,
            mimeType = "audio/flac"
        )
        assertNotNull(DlnaProtocol.parseXmlDocument(xml))
        val parsed = DlnaProtocol.parseDidlLite(xml)
        assertEquals("A & B", parsed.title)
        assertEquals("Artist", parsed.artist)
        assertEquals("Album", parsed.album)
        assertEquals("http://192.168.1.5/art.jpg", parsed.albumArtUri)
        assertEquals(65_000L, parsed.durationMs)
        assertEquals("audio/flac", parsed.mimeType)
        assertEquals("http://192.168.1.5:8200/a%20b.flac", parsed.resourceUrl)
    }

    @Test
    fun urlsAndTitlesAreSanitized() {
        assertTrue(DlnaProtocol.isHttpUrl("http://192.168.1.5:8080/a.flac"))
        assertTrue(DlnaProtocol.isHttpUrl("https://example.org/a.flac?x=1"))
        assertFalse(DlnaProtocol.isHttpUrl("file:///sdcard/a.flac"))
        assertFalse(DlnaProtocol.isHttpUrl("smb://192.168.1.5/share/a.flac"))
        assertFalse(DlnaProtocol.isHttpUrl("http://"))
        assertFalse(DlnaProtocol.isHttpUrl(""))
        assertEquals("My Song.flac", DlnaProtocol.displayTitleFromUri("http://host/dir/My%20Song.flac?x=1"))
        assertEquals("DLNA stream", DlnaProtocol.displayTitleFromUri("http://host/"))
    }

    @Test
    fun deviceDescriptionListsRendererAndServices() {
        val xml = DlnaProtocol.deviceDescriptionXml(udn, "Bitperfect Player (Test & TV)", "Bitperfect Player", "3.2.0")
        assertNotNull(DlnaProtocol.parseXmlDocument(xml))
        assertTrue(xml.contains("urn:schemas-upnp-org:device:MediaRenderer:1"))
        assertTrue(xml.contains("<UDN>$udn</UDN>"))
        assertTrue(xml.contains("Bitperfect Player (Test &amp; TV)"))
        assertTrue(xml.contains("DMR-1.50"))
        for (service in DlnaProtocol.DlnaService.values()) {
            assertTrue(xml.contains(service.serviceType))
            assertTrue(xml.contains(service.scpdPath))
            assertTrue(xml.contains(service.controlPath))
            assertTrue(xml.contains(service.eventPath))
        }
    }

    @Test
    fun serviceDescriptionsAdvertiseImplementedActionsAndVariables() {
        val avt = DlnaProtocol.scpdXml(DlnaProtocol.DlnaService.AV_TRANSPORT)
        assertNotNull(DlnaProtocol.parseXmlDocument(avt))
        for (action in listOf(
            "SetAVTransportURI", "SetNextAVTransportURI", "GetMediaInfo", "GetTransportInfo", "GetPositionInfo",
            "GetDeviceCapabilities", "GetTransportSettings", "Stop", "Play", "Pause",
            "Seek", "SetPlayMode", "GetCurrentTransportActions"
        )) {
            assertTrue("AVT action $action", avt.contains("<name>$action</name>"))
        }
        assertTrue(avt.contains("<name>LastChange</name>"))
        // Every referenced argument state variable must exist in the state table.
        assertStateReferencesResolve(avt)

        val rcs = DlnaProtocol.scpdXml(DlnaProtocol.DlnaService.RENDERING_CONTROL)
        assertNotNull(DlnaProtocol.parseXmlDocument(rcs))
        for (action in listOf("ListPresets", "SelectPreset", "GetMute", "SetMute", "GetVolume", "SetVolume")) {
            assertTrue("RCS action $action", rcs.contains("<name>$action</name>"))
        }
        assertStateReferencesResolve(rcs)

        val cm = DlnaProtocol.scpdXml(DlnaProtocol.DlnaService.CONNECTION_MANAGER)
        assertNotNull(DlnaProtocol.parseXmlDocument(cm))
        for (action in listOf("GetProtocolInfo", "GetCurrentConnectionIDs", "GetCurrentConnectionInfo")) {
            assertTrue("CM action $action", cm.contains("<name>$action</name>"))
        }
        assertStateReferencesResolve(cm)
    }

    private fun assertStateReferencesResolve(scpd: String) {
        val doc = DlnaProtocol.parseXmlDocument(scpd) ?: error("invalid SCPD")
        val referenced = Regex("<relatedStateVariable>([^<]+)</relatedStateVariable>")
            .findAll(scpd).map { it.groupValues[1] }.toSet()
        val stateTable = scpd.substringAfter("<serviceStateTable>")
        val declared = Regex("<stateVariable[^>]*>\\s*<name>([^<]+)</name>").findAll(stateTable)
            .map { it.groupValues[1] }.toSet()
        for (ref in referenced) {
            assertTrue("State variable $ref referenced but not declared", ref in declared)
        }
        assertNotNull(doc)
    }

    @Test
    fun protocolInfoListsSupportedAudioTypes() {
        val info = DlnaProtocol.SINK_PROTOCOL_INFO
        val entries = info.split(',')
        for (entry in entries) {
            assertTrue("Malformed protocolInfo entry: $entry", entry.startsWith("http-get:*:"))
        }
        assertTrue(info.contains("audio/flac"))
        assertTrue(info.contains("audio/mpeg"))
        assertTrue(info.contains("audio/L16"))
        assertTrue(info.contains("audio/x-wav"))
        assertTrue(info.contains("audio/ogg"))
        assertTrue(info.contains("audio/x-dsf"))
    }

    @Test
    fun genaEventBodiesCarryEscapedLastChange() {
        val snapshot = DlnaSnapshot(
            hasMedia = true,
            transportState = "PLAYING",
            uri = "http://host/a&b.flac",
            metadataXml = "<DIDL-Lite><item/></DIDL-Lite>",
            durationMs = 65_000,
            positionMs = 1_000,
            volume = 42,
            muted = true,
            playMode = "REPEAT_ALL",
            actions = "Pause,Stop,Seek",
            nextUri = "http://host/next.flac",
            nextMetadataXml = "<DIDL-Lite><item/></DIDL-Lite>"
        )
        val avt = DlnaProtocol.avTransportLastChange(snapshot)
        assertNotNull(DlnaProtocol.parseXmlDocument(avt))
        assertTrue(avt.contains("""<TransportState val="PLAYING"/>"""))
        assertTrue(avt.contains("""<AVTransportURI val="http://host/a&amp;b.flac"/>"""))
        assertTrue(avt.contains("""<CurrentMediaDuration val="00:01:05"/>"""))
        assertTrue(avt.contains("""<CurrentPlayMode val="REPEAT_ALL"/>"""))
        assertTrue(avt.contains("""<NumberOfTracks val="2"/>"""))
        assertTrue(avt.contains("""<NextAVTransportURI val="http://host/next.flac"/>"""))

        val rcs = DlnaProtocol.renderingControlLastChange(snapshot)
        assertNotNull(DlnaProtocol.parseXmlDocument(rcs))
        assertTrue(rcs.contains("""<Volume channel="Master" val="42"/>"""))
        assertTrue(rcs.contains("""<Mute channel="Master" val="1"/>"""))

        val set = DlnaProtocol.propertysetXml(mapOf("LastChange" to avt))
        assertNotNull(DlnaProtocol.parseXmlDocument(set))
        assertTrue(set.contains("&lt;TransportState val=&quot;PLAYING&quot;/&gt;"))
        val cm = DlnaProtocol.propertysetXml(DlnaProtocol.connectionManagerProperties())
        assertNotNull(DlnaProtocol.parseXmlDocument(cm))
        assertTrue(cm.contains("<SinkProtocolInfo>"))
        assertTrue(cm.contains("audio/flac"))
    }

    @Test
    fun genaHeadersAreParsedSafely() {
        assertEquals(
            "http://192.168.1.9:1234/event",
            DlnaProtocol.extractCallbackUrl("<http://192.168.1.9:1234/event>")
        )
        assertEquals(
            "https://192.168.1.9/event",
            DlnaProtocol.extractCallbackUrl("<ftp://bad/x><https://192.168.1.9/event>")
        )
        assertNull(DlnaProtocol.extractCallbackUrl("file:///etc/passwd"))
        assertNull(DlnaProtocol.extractCallbackUrl(null))
        assertEquals(300, DlnaProtocol.parseSubscriptionTimeout("Second-300"))
        assertEquals(1800, DlnaProtocol.parseSubscriptionTimeout("Second-infinite"))
        assertEquals(30, DlnaProtocol.parseSubscriptionTimeout("Second-5"))
        assertEquals(1800, DlnaProtocol.parseSubscriptionTimeout("garbage"))
    }

    @Test
    fun ssdpTargetsAndNotifications() {
        val all = DlnaProtocol.ssdpSearchTargets("ssdp:all", udn)
        assertEquals(6, all.size)
        assertTrue(all.any { it.nt == "upnp:rootdevice" && it.usn == "$udn::upnp:rootdevice" })
        assertTrue(all.any { it.nt == udn && it.usn == udn })
        assertTrue(all.any { it.nt == "urn:schemas-upnp-org:device:MediaRenderer:1" })
        assertTrue(all.any { it.nt == "urn:schemas-upnp-org:service:AVTransport:1" })

        val device = DlnaProtocol.ssdpSearchTargets("urn:schemas-upnp-org:device:MediaRenderer:1", udn)
        assertEquals(1, device.size)
        assertEquals("$udn::urn:schemas-upnp-org:device:MediaRenderer:1", device[0].usn)
        assertTrue(DlnaProtocol.ssdpSearchTargets("urn:schemas-upnp-org:device:MediaServer:1", udn).isEmpty())
        assertTrue(DlnaProtocol.ssdpSearchTargets("", udn).isEmpty())

        val response = DlnaProtocol.ssdpSearchResponse(
            "Tue, 01 Jan 2030 00:00:00 GMT",
            "http://192.168.1.10:49494/device.xml",
            device[0],
            "Android/14 UPnP/1.0 BitperfectPlayer/1.0",
            7
        )
        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(response.contains("LOCATION: http://192.168.1.10:49494/device.xml\r\n"))
        assertTrue(response.contains("ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"))
        assertTrue(response.contains("USN: ${device[0].usn}\r\n"))
        assertTrue(response.contains("CACHE-CONTROL: max-age=1800\r\n"))
        assertTrue(response.contains("EXT:\r\n"))
        assertTrue(response.contains("BOOTID.UPNP.ORG: 7\r\n"))
        assertTrue(response.endsWith("\r\n\r\n"))

        val alive = DlnaProtocol.ssdpNotifyMessage(
            all[0], "http://192.168.1.10:49494/device.xml", true,
            "Android/14 UPnP/1.0 BitperfectPlayer/1.0", 7
        )
        assertTrue(alive.startsWith("NOTIFY * HTTP/1.1\r\n"))
        assertTrue(alive.contains("NTS: ssdp:alive\r\n"))
        assertTrue(alive.contains("LOCATION: http://192.168.1.10:49494/device.xml\r\n"))

        val byebye = DlnaProtocol.ssdpNotifyMessage(all[1], "", false, "s", 7)
        assertTrue(byebye.contains("NTS: ssdp:byebye\r\n"))
        assertFalse(byebye.contains("LOCATION:"))
        assertFalse(byebye.contains("CACHE-CONTROL:"))
    }

    @Test
    fun ssdpSearchHeadersParse() {
        val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n"
        val parsed = DlnaProtocol.parseSsdpHeaders(msg)
        assertNotNull(parsed)
        assertEquals("M-SEARCH * HTTP/1.1", parsed!!.startLine)
        assertEquals("239.255.255.250:1900", parsed.headers["HOST"])
        assertEquals("\"ssdp:discover\"", parsed.headers["MAN"])
        assertEquals("ssdp:all", parsed.headers["ST"])
        assertNull(DlnaProtocol.parseSsdpHeaders(""))
    }
}
