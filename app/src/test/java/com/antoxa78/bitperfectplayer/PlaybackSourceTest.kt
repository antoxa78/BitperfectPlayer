package com.antoxa78.bitperfectplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackSourceTest {

    @Test
    fun detectsNetworkShares() {
        for (uri in listOf(
            "smb://nas/Music/album/song.flac",
            "smb://user:pass@192.168.1.5/share/album.ape",
            "SMB://NAS/Music/song.ape_2",
            "cifs://nas/Music/song.flac",
        )) {
            assertEquals(uri, PlaybackSource.Kind.NETWORK_SHARE, PlaybackSource.fromUri(uri))
        }
    }

    @Test
    fun detectsExternalDriveFilePaths() {
        for (uri in listOf(
            "file:///storage/1234-ABCD/Music/song.flac",
            "file:///storage/1234-ABCD/Music/My%20Song.ape",
            "file:///storage/1234-ABCD/Music/album.ape_2",
            "file:///mnt/usb/1234-ABCD/Music/song.flac",
            "file:///mnt/media_rw/1234-ABCD/Music/song.flac",
            "/storage/1234-ABCD/Music/song.flac",
            "/mnt/usb/1234-ABCD/Music/song.flac",
        )) {
            assertEquals(uri, PlaybackSource.Kind.EXTERNAL_DRIVE, PlaybackSource.fromUri(uri))
        }
    }

    @Test
    fun detectsExternalDriveSafDocuments() {
        for (uri in listOf(
            "content://com.android.externalstorage.documents/tree/1234-ABCD%3AMusic",
            "content://com.android.externalstorage.documents/tree/1234-ABCD%3AMusic/document/1234-ABCD%3AMusic%2Fsong.flac",
            "content://com.android.externalstorage.documents/document/1234-ABCD%3AMusic%2Fsong.flac",
        )) {
            assertEquals(uri, PlaybackSource.Kind.EXTERNAL_DRIVE, PlaybackSource.fromUri(uri))
        }
    }

    @Test
    fun ignoresInternalStorageStreamsAndNonExternalDocuments() {
        for (uri in listOf(
            "file:///storage/emulated/0/Music/song.flac",
            "file:///sdcard/Music/song.flac",
            "file:///storage/self/primary/Music/song.flac",
            "file:///mnt/user/0/emulated/0/Music/song.flac",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic",
            "content://com.android.externalstorage.documents/document/primary%3AMusic%2Fsong.flac",
            "content://com.android.externalstorage.documents/tree/home%3AMusic",
            "content://com.android.providers.media.documents/document/audio%3A42",
            "https://radio.example/stream",
            "http://192.168.1.2:49494/device.xml",
            null,
            "",
        )) {
            assertNull(uri, PlaybackSource.fromUri(uri))
        }
    }

    @Test
    fun prefersItemUriOverSuffixMediaId() {
        assertEquals(
            PlaybackSource.Kind.NETWORK_SHARE,
            PlaybackSource.fromMediaItem(
                "smb://nas/share/album.flac_2",
                "smb://nas/share/album.flac",
            ),
        )
        assertEquals(
            PlaybackSource.Kind.EXTERNAL_DRIVE,
            PlaybackSource.fromMediaItem(
                "file:///storage/1234-ABCD/Music/album.flac_2",
                "file:///storage/1234-ABCD/Music/album.flac",
            ),
        )
        assertNull(
            PlaybackSource.fromMediaItem(
                "content://com.android.externalstorage.documents/master%3A",
                "file:///storage/emulated/0/Music/song.flac",
            ),
        )
    }
}
