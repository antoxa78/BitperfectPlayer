package com.example.bitperfectplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NaturalOrderTest {

    @Test
    fun numericRunsCompareByValue() {
        assertTrue(NaturalOrder.compare("2 Foo", "10 Bar") < 0)
        assertEquals(0, NaturalOrder.compare("2 Foo", "2 Foo"))
        assertTrue(NaturalOrder.compare("10 Bar", "2 Foo") > 0)
    }

    @Test
    fun leadingZerosCompareEqualByValue() {
        // Numeric runs compare by value: "01" == "1" numerically,
        // so compare returns based on the rest of the string.
        assertTrue(NaturalOrder.compare("01 There", "1 There") < 0) // '0' < '1' lexicographically as tiebreaker
        assertTrue(NaturalOrder.compare("002", "2") < 0)            // same: leading zero loses tiebreaker
    }

    @Test
    fun caseInsensitiveCharacterComparison() {
        // Characters compare case-insensitively,
        // but the final tiebreaker is case-sensitive String.compareTo.
        assertTrue(NaturalOrder.compare("Apple", "apple") < 0) // 'A' < 'a' as tiebreaker
        assertTrue(NaturalOrder.compare("apple", "banana") < 0)
    }

    @Test
    fun mixedAlphaNumeric() {
        assertTrue(NaturalOrder.compare("Track 1", "Track 2") < 0)
        assertTrue(NaturalOrder.compare("Track 9", "Track 10") < 0)
        assertTrue(NaturalOrder.compare("Disc 1 Track 2", "Disc 1 Track 10") < 0)
    }

    @Test
    fun shorterStringSortsFirstWhenPrefix() {
        assertTrue(NaturalOrder.compare("ab", "abc") < 0)
        assertTrue(NaturalOrder.compare("abc", "ab") > 0)
    }

    @Test
    fun equalStringsReturnZero() {
        assertEquals(0, NaturalOrder.compare("", ""))
        assertEquals(0, NaturalOrder.compare("same", "same"))
    }

    @Test
    fun sortChildrenPutsFilesBeforeFolders() {
        data class Node(val name: String, val isDir: Boolean)
        val children = listOf(
            Node("10 Zeta", true),
            Node("2 Alpha", false),
            Node("1 Beta", true),
            Node("3 Gamma", false)
        )
        val sorted = NaturalOrder.sortChildren(children, { it.isDir }, { it.name })
        assertEquals(
            listOf("2 Alpha", "3 Gamma", "1 Beta", "10 Zeta"),
            sorted.map { it.name }
        )
    }

    @Test
    fun isListFileRecognisesPlaylistAndImageExtensions() {
        assertTrue(NaturalOrder.isListFile("album.m3u"))
        assertTrue(NaturalOrder.isListFile("album.M3U8"))
        assertTrue(NaturalOrder.isListFile("station.pls"))
        assertTrue(NaturalOrder.isListFile("album.cue"))
        assertTrue(NaturalOrder.isListFile("disc.iso"))
        assertFalse(NaturalOrder.isListFile("song.flac"))
        assertFalse(NaturalOrder.isListFile("song.mp3"))
        assertFalse(NaturalOrder.isListFile("cover.jpg"))
    }
}
