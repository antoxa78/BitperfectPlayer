package com.antoxa78.bitperfectplayer

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.io.FileNotFoundException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.NtStatus

/** Service-level recovery after the media loader has exhausted its own retries. */
internal class NetworkRecovery {
    private val delaysMs = longArrayOf(2_000, 4_000, 8_000, 16_000, 30_000)
    private var playingSince: Long? = null
    var attempts = 0
        private set
    val limit get() = delaysMs.size

    fun reset() {
        attempts = 0
        playingSince = null
    }

    // A flapping station can reach READY for just a few samples on every attempt.
    fun playingChanged(playing: Boolean, now: Long) {
        if (playingSince?.let { now - it >= 30_000 } == true) reset()
        playingSince = if (playing) now else null
    }

    fun nextDelayMs(scheme: String?, code: Int, cause: Throwable?, now: Long): Long? {
        playingChanged(false, now)
        if (attempts >= limit || scheme?.lowercase() !in networkSchemes) return null
        val causes = generateSequence(cause) { it.cause }.take(16).toList()
        if (causes.any { it is SmbAuthException || it is FileNotFoundException ||
                it is SSLHandshakeException || it is SSLPeerUnverifiedException }) return null
        if (causes.filterIsInstance<SmbException>().any { it.ntStatus in permanentSmb }) return null
        val status = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode
        if (!transient(code, status)) return null
        return delaysMs[attempts++]
    }

    companion object {
        private val networkSchemes = setOf("http", "https", "smb")
        private val permanentSmb = setOf(
            NtStatus.NT_STATUS_ACCESS_DENIED,
            NtStatus.NT_STATUS_NETWORK_ACCESS_DENIED,
            NtStatus.NT_STATUS_LOGON_FAILURE,
            NtStatus.NT_STATUS_NO_SUCH_FILE,
            NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND
        )

        fun transient(code: Int, httpStatus: Int?): Boolean {
            if (httpStatus != null) return httpStatus == 408 || httpStatus == 429 ||
                httpStatus in 500..599
            return when (code) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> true
                else -> false
            }
        }
    }
}
