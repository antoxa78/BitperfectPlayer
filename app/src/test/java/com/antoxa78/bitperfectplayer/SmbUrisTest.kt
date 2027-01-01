package com.antoxa78.bitperfectplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmbUrisTest {
    private val root = "smb://nas:445/My music/"
    private val privateRoot = "smb://a%3Ab:p%2540+%23%2F%20@nas:445/My music/"
    private val login = "a:b" to "p%40+#/ "

    private fun saved(server: String, share: String): Pair<String, String>? =
        if (server == "nas:445" && share == "My music") login else null

    @Test fun savedPlaylistOmitsTheLoginAndResolvesItAgainOnOpen() {
        val public = SmbUris.publicPath(privateRoot + "duet@home.flac")
        assertEquals(root + "duet@home.flac", public)
        assertEquals(login, SmbUris.credentialsFor(public, ::saved))
    }

    @Test fun sacdExportRetainsTrackIdentityAndFilename() {
        val prefix = "sacd:0:3:176400:221000:"
        val exported = SmbUris.publicPath(prefix + privateRoot + "d@wn.iso")
        assertEquals(prefix + root + "d@wn.iso", exported)
        val source = SacdSupport.parseTrackInfo(exported)!!
        assertEquals(3, source.track)
        assertEquals(login, SmbUris.credentialsFor(source.srcUri, ::saved))
    }

    @Test fun explicitLoginTakesPrecedenceAndIsDecodedOnce() {
        val incoming = privateRoot.replace("My music", "My%20music") + "disc+1.flac"
        val uri = SmbUris.decodeMpdPath(incoming)
        assertEquals(privateRoot + "disc+1.flac", uri)
        assertEquals(login, SmbUris.credentialsFor(uri) { _, _ -> error("unexpected lookup") })
    }

    @Test fun loginLookupIsBoundToTheActualServerPortAndShare() {
        for (uri in listOf(
            "smb://nas:444/My music/test", "smb://other:445/My music/test", "smb://nas:445/Other/test",
            root + "../Other/test", root + "test?server=other", root + "test?address=192.0.2.5"
        )) assertNull(uri, SmbUris.credentialsFor(uri, ::saved))
        assertEquals(login, SmbUris.credentialsFor(root + "song #2.flac", ::saved))
    }

    @Test fun publicPathsPreserveOtherSchemesAndAtSignsOutsideAuthority() {
        for (uri in listOf(root + "@disc.iso", "file:///storage/@disc.iso", "content://provider/@disc")) {
            assertEquals(uri, SmbUris.publicPath(uri))
        }
        assertEquals("/SMB://server/", SmbUris.publicPath("/SMB://guest@server/"))
    }
}
