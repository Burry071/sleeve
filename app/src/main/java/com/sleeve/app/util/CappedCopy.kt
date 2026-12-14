package com.sleeve.app.util

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Copies this stream into [out] and returns the byte count. Throws [IOException] with [tooLarge]
 * as soon as more than [maxBytes] arrive; nothing past the cap is written.
 */
internal fun InputStream.copyCapped(out: OutputStream, maxBytes: Long, tooLarge: String): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) return total
        total += n
        if (total > maxBytes) throw IOException(tooLarge)
        out.write(buffer, 0, n)
    }
}
