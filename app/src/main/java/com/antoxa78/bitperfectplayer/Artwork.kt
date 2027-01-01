package com.antoxa78.bitperfectplayer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal object Artwork {
    const val MAX_BYTES = 4 * 1024 * 1024

    fun read(input: InputStream, limit: Int = MAX_BYTES): ByteArray? {
        val output = ByteArrayOutputStream(minOf(limit, 64 * 1024).coerceAtLeast(32))
        val buffer = ByteArray(8192)
        while (!Thread.currentThread().isInterrupted) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (count > limit - output.size()) return null
            output.write(buffer, 0, count)
        }
        return null
    }

    fun decode(bytes: ByteArray): Bitmap? {
        if (bytes.size > MAX_BYTES) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1024)
            options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
