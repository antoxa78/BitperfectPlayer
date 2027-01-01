package com.antoxa78.bitperfectplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpdFilterTest {
    private val track = MpdLibrary.Track(
        path = "/music/Artist/Album/01 - Song.flac",
        title = "Song",
        artist = "Artist",
        albumArtist = "Album Artist",
        album = "Album",
        genre = "Rock",
        trackNo = 1,
        durationSec = 180,
        lastModified = 42L
    )

    @Test fun compiledFiltersMatchTagsCaseInsensitively() {
        assertTrue(MpdLibrary.compileFilter(MpdLibrary.FTag("artist", "eq", "artist"))(track))
        assertTrue(MpdLibrary.compileFilter(MpdLibrary.FTag("Album", "contains", "LBU"))(track))
        assertTrue(MpdLibrary.compileFilter(MpdLibrary.FTag("base", "prefix", "/MUSIC/artist/"))(track))
        assertTrue(MpdLibrary.compileFilter(MpdLibrary.FTag("track", "eq", "1"))(track))
        assertFalse(MpdLibrary.compileFilter(MpdLibrary.FTag("genre", "ne", "rock"))(track))
    }

    @Test fun regexIsCompiledOnceButKeepsInvalidPatternSemantics() {
        val regex = MpdLibrary.compileFilter(MpdLibrary.FTag("title", "regex", "^S.NG$"))
        val noRegex = MpdLibrary.compileFilter(MpdLibrary.FTag("title", "regex", "["))
        val notRegex = MpdLibrary.compileFilter(MpdLibrary.FTag("title", "notregex", "["))
        repeat(3) {
            assertTrue(regex(track))
            assertFalse(noRegex(track))
            assertTrue(notRegex(track))
        }
    }

    @Test fun nestedAndOrNotComposePredicates() {
        val node = MpdLibrary.FTag("artist", "eq", "Artist")
        val filter = MpdLibrary.compileFilter(node)
        val nested = MpdLibrary.FAnd(listOf(
            MpdLibrary.FOr(listOf(node, MpdLibrary.FTag("artist", "eq", "Other"))),
            MpdLibrary.FNot(MpdLibrary.FTag("genre", "eq", "Jazz"))
        ))
        assertTrue(filter(track))
        assertTrue(MpdLibrary.compileFilter(nested)(track))
        assertFalse(MpdLibrary.compileFilter(MpdLibrary.FNot(node))(track))
    }

    @Test fun libraryAudioExtensionsIgnoreCaseAndDirectories() {
        assertTrue(MpdLibrary.isAudioFile("Track.FLAC"))
        assertTrue(MpdLibrary.isAudioFile("disc.dsf"))
        assertFalse(MpdLibrary.isAudioFile("folder"))
        assertFalse(MpdLibrary.isAudioFile("Mix.m3u"))
    }
}
