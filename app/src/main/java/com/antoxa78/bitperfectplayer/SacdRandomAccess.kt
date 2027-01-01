package com.antoxa78.bitperfectplayer

import android.content.res.AssetFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Backs the native SACD ISO reader with random block access. The native side
 * calls [read] for 2048-byte LSN reads (up to 1 MB at a time) into one
 * reusable buffer per reader, and [length] for the total image size.
 */
interface SacdRandomAccess {
    /**
     * Reads up to [length] bytes starting at [offset] into [buffer] (from
     * index 0). Returns the number of bytes read — fewer at end of file, 0
     * past it. Throws on I/O errors (reported to the decoder as retryable).
     */
    fun read(offset: Long, buffer: ByteArray, length: Int): Int

    /** Total image size in bytes. */
    fun length(): Long

    /** Releases the underlying file handle/socket. Safe to call more than once. */
    fun close()
}

/** [SacdRandomAccess] backed by an SMB share (jcifs). */
class SmbSacdRandomAccess(private val smbFile: SmbFile) : SacdRandomAccess {
    /**
     * Opened lazily on first [read] rather than in the constructor: media source
     * creation runs on the main thread and a blocking SMB OPEN there throws
     * NetworkOnMainThreadException (which rolls back addMediaItems transactions).
     * The first read always happens on the extractor/loader background thread.
     */
    @Volatile
    private var raf: SmbRandomAccessFile? = null

    private fun open(): SmbRandomAccessFile {
        raf?.let { return it }
        synchronized(this) {
            raf?.let { return it }
            val opened = SmbRandomAccessFile(smbFile, "r")
            raf = opened
            return opened
        }
    }

    @Synchronized
    override fun read(offset: Long, buffer: ByteArray, length: Int): Int {
        return try {
            readOnce(offset, buffer, length)
        } catch (e: Exception) {
            // A dropped TCP session can leave this file handle unusable even
            // though jcifs reconnects the transport (jcifs-ng also throws
            // unchecked RuntimeCIFSException): reopen it and retry once. A
            // second failure propagates; the decoder reports it as a
            // retryable read error and media3 retries the load later.
            closeHandle()
            try {
                readOnce(offset, buffer, length)
            } catch (_: Exception) {
                throw e
            }
        }
    }

    private fun readOnce(offset: Long, buffer: ByteArray, length: Int): Int {
        val want = minOf(length, buffer.size)
        var done = 0
        val handle = open()
        handle.seek(offset)
        while (done < want) {
            val n = handle.read(buffer, done, want - done)
            if (n <= 0) break
            done += n
        }
        return done
    }

    @Synchronized
    override fun length(): Long = smbFile.length()

    private fun closeHandle() {
        raf?.let {
            try {
                it.close()
            } catch (_: IOException) {
            }
        }
        raf = null
    }

    @Synchronized
    override fun close() = closeHandle()
}

/**
 * [SacdRandomAccess] backed by a `content://` provider, for the paths a document picker
 * hands out. The provider exposes a seekable [AssetFileDescriptor], so a real seek is
 * used rather than a read-and-discard.
 */
class ContentResolverRandomAccess(
    private val afd: AssetFileDescriptor,
) : SacdRandomAccess {
    private val startOffset = afd.startOffset
    private val assetLength = if (afd.length >= 0) {
        afd.length
    } else {
        // Some document providers hand out an AssetFileDescriptor with an
        // unknown length. APE (and the SDK's header parser) needs a real size;
        // pread() ignores the descriptor offset, so lseek is safe here.
        runCatching {
            Os.lseek(afd.fileDescriptor, 0, OsConstants.SEEK_END) - startOffset
        }.getOrDefault(-1L)
    }

    @Synchronized
    override fun read(offset: Long, buffer: ByteArray, length: Int): Int {
        require(offset >= 0 && length >= 0)
        val remaining = if (assetLength >= 0) assetLength - offset else Long.MAX_VALUE
        val want = minOf(length.toLong(), buffer.size.toLong(), remaining)
        if (want <= 0 || offset > Long.MAX_VALUE - startOffset) return 0
        val position = startOffset + offset
        var done = 0
        try {
            while (done < want) {
                val n = Os.pread(afd.fileDescriptor, buffer, done, want.toInt() - done, position + done)
                if (n <= 0) break
                done += n
            }
        } catch (e: ErrnoException) {
            throw IOException("Cannot read document asset", e)
        }
        return done
    }

    @Synchronized
    override fun length(): Long = assetLength

    @Synchronized
    override fun close() {
        afd.close()
    }
}

/** [SacdRandomAccess] backed by a local file. */
class LocalSacdRandomAccess(private val file: java.io.File) : SacdRandomAccess {
    private val raf = RandomAccessFile(file, "r")

    @Synchronized
    override fun read(offset: Long, buffer: ByteArray, length: Int): Int {
        val want = minOf(length, buffer.size)
        var done = 0
        raf.seek(offset)
        while (done < want) {
            val n = raf.read(buffer, done, want - done)
            if (n <= 0) break
            done += n
        }
        return done
    }

    @Synchronized
    override fun length(): Long = file.length()

    @Synchronized
    override fun close() {
        try {
            raf.close()
        } catch (_: IOException) {
        }
    }
}
