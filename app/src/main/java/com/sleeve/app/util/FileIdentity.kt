package com.sleeve.app.util

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * What a file looked like when it was last read: its size, modification time and a SHA-256 over
 * its first and last [EDGE_BYTES]. Size and time alone cannot tell a file that was rewritten within
 * the same second at the same length; the edge bytes can, for any change that touches either end.
 * A change confined to the middle of a file larger than two edges is not detected.
 */
internal data class FileIdentity(
    val length: Long,
    val lastModified: Long,
    val edgesSha256: String,
) {
    /** True only when [file] is still the file this identity was taken from. */
    fun matches(file: File): Boolean = capture(file) == this

    companion object {
        const val EDGE_BYTES: Long = 1L shl 20

        /** The identity of a readable regular file, or null when there is none to compare. */
        fun capture(file: File): FileIdentity? {
            if (!file.isFile) return null
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    val length = raf.length()
                    val edge = minOf(EDGE_BYTES, length)
                    val digest = MessageDigest.getInstance("SHA-256")
                    digest.update(readAt(raf, 0L, edge))
                    digest.update(readAt(raf, length - edge, edge))
                    FileIdentity(
                        length = length,
                        lastModified = file.lastModified(),
                        edgesSha256 = digest.digest().joinToString("") { "%02x".format(it) },
                    )
                }
            } catch (_: IOException) {
                null
            }
        }

        private fun readAt(raf: RandomAccessFile, offset: Long, count: Long): ByteArray {
            val bytes = ByteArray(count.toInt())
            raf.seek(offset)
            raf.readFully(bytes)
            return bytes
        }
    }
}
