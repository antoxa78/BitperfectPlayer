package com.antoxa78.bitperfectplayer

import androidx.media3.common.PlaybackException
import java.io.FileNotFoundException
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import jcifs.smb.SmbException
import jcifs.smb.NtStatus
import org.junit.Assert.*
import org.junit.Test

class NetworkRecoveryTest {
    private val policy = NetworkRecovery()
    private val timeout = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
    private val io = PlaybackException.ERROR_CODE_IO_UNSPECIFIED

    @Test fun briefPlaybackDoesNotAllowInfiniteReconnects() {
        for ((n, delay) in listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L).withIndex()) {
            val now = n * 60_000L
            policy.playingChanged(true, now)
            assertEquals(delay, policy.nextDelayMs("https", timeout, null, now + 1_000))
        }
        assertNull(policy.nextDelayMs("https", timeout, null, 400_000))
        policy.reset()
        assertEquals(2_000L, policy.nextDelayMs("http", timeout, null, 500_000))
    }

    @Test fun stablePlaybackRestoresRetryBudget() {
        assertEquals(2_000L, policy.nextDelayMs("smb", io, IOException(), 0))
        policy.playingChanged(true, 5_000)
        policy.playingChanged(false, 35_000)
        assertEquals(2_000L, policy.nextDelayMs("smb", io, IOException(), 36_000))
    }

    @Test fun localAndPermanentFailuresAreNotRetried() {
        for (scheme in listOf("content", "file", null)) assertNull(policy.nextDelayMs(scheme, io, null, 0))
        assertNull(policy.nextDelayMs("smb", io, IOException(FileNotFoundException()), 0))
        assertNull(policy.nextDelayMs("https", timeout, IOException(SSLHandshakeException("bad cert")), 0))
        assertNull(policy.nextDelayMs(
            "smb", io,
            IOException(SmbException(NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND, IOException())), 0
        ))
        assertNull(policy.nextDelayMs(
            "smb", io, IOException(SmbException(NtStatus.NT_STATUS_ACCESS_DENIED, IOException())), 0
        ))
        assertNull(policy.nextDelayMs("http", PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED, null, 0))
        assertNull(policy.nextDelayMs("http", PlaybackException.ERROR_CODE_DECODING_FAILED, null, 0))
        assertEquals(0, policy.attempts)
    }

    @Test fun onlyTemporaryHttpFailuresAreRetried() {
        val code = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        for (status in listOf(401, 403, 404, 410, 416)) assertFalse(NetworkRecovery.transient(code, status))
        for (status in listOf(408, 429, 500, 502, 503, 504)) assertTrue(NetworkRecovery.transient(code, status))
    }
}
