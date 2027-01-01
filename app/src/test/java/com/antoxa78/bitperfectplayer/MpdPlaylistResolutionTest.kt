package com.antoxa78.bitperfectplayer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MpdPlaylistResolutionTest {
    private val russian = File("/storage/emulated/0/Playlists/Russian Tv playlist.m3u8")
    private val radio = File("/storage/emulated/0/Music/Internet_Radio_2.9.9.m3u")
    private val disc = File("/storage/emulated/0/Playlists/Album.cue")
    private val playlists = mapOf(
        "Russian Tv playlist" to russian,
        "Internet_Radio_2.9.9" to radio,
        "Album" to disc
    )

    @Test fun resolvesListedBaseName() {
        assertEquals(russian, MpdServer.resolveStoredPlaylist("Russian Tv playlist", playlists))
        assertEquals(radio, MpdServer.resolveStoredPlaylist("Internet_Radio_2.9.9", playlists))
    }

    @Test fun resolvesFilenameWithExtensionUsedByYmuseForM3u8() {
        // ymuse trims only ".m3u" before sending `load`, so a library .m3u8
        // playlist arrives as "Russian Tv playlist.m3u8".
        assertEquals(russian, MpdServer.resolveStoredPlaylist("Russian Tv playlist.m3u8", playlists))
        assertEquals(disc, MpdServer.resolveStoredPlaylist("Album.cue", playlists))
        assertEquals(radio, MpdServer.resolveStoredPlaylist("Internet_Radio_2.9.9.m3u", playlists))
    }

    @Test fun resolvesCaseInsensitivelyAndWithDirectoryPrefix() {
        assertEquals(russian, MpdServer.resolveStoredPlaylist("russian tv playlist.M3U8", playlists))
        assertEquals(russian, MpdServer.resolveStoredPlaylist("Playlists/Russian Tv playlist.m3u8", playlists))
        assertEquals(russian, MpdServer.resolveStoredPlaylist("Playlists\\Russian Tv playlist.m3u8", playlists))
    }

    @Test fun rejectsUnknownOrWrongExtension() {
        assertNull(MpdServer.resolveStoredPlaylist("", playlists))
        assertNull(MpdServer.resolveStoredPlaylist("Missing", playlists))
        assertNull(MpdServer.resolveStoredPlaylist("Russian Tv playlist.m3u", playlists))
        assertNull(MpdServer.resolveStoredPlaylist("Album.m3u8", playlists))
    }
}
