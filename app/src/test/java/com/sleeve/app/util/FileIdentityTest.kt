package com.sleeve.app.util

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FileIdentityTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("file-identity").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file(bytes: ByteArray, name: String = "media.bin"): File =
        File(dir, name).apply {
            writeBytes(bytes)
            setLastModified(1_700_000_000_000L)
        }

    /** Rewrites one byte in place and puts the old size and timestamp back. */
    private fun rewriteInPlace(file: File, offset: Long) {
        val length = file.length()
        val modified = file.lastModified()
        RandomAccessFile(file, "rw").use {
            it.seek(offset)
            val old = it.read()
            it.seek(offset)
            it.write(old xor 0x01)
        }
        assertEquals(length, file.length())
        file.setLastModified(modified)
        assertEquals(modified, file.lastModified())
    }

    @Test
    fun `an untouched file matches its own identity`() {
        val f = file(ByteArray(4096) { (it % 251).toByte() })
        val identity = FileIdentity.capture(f)!!
        assertTrue(identity.matches(f))
    }

    @Test
    fun `a same-size same-timestamp rewrite of the first bytes is caught`() {
        val f = file(ByteArray(8192) { 7 })
        val identity = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = 0)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `a same-size same-timestamp rewrite of the last byte is caught`() {
        val f = file(ByteArray(8192) { 7 })
        val identity = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = f.length() - 1)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `size and timestamp alone would have missed the rewrite`() {
        val f = file(ByteArray(8192) { 7 })
        val before = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = 100)
        val after = FileIdentity.capture(f)!!
        assertEquals(before.length, after.length)
        assertEquals(before.lastModified, after.lastModified)
        assertFalse(before.matches(f))
    }

    @Test
    fun `edges of a file larger than two edges are both covered`() {
        val size = FileIdentity.EDGE_BYTES * 3
        val f = File(dir, "big.bin").apply {
            RandomAccessFile(this, "rw").use { it.setLength(size) }
            setLastModified(1_700_000_000_000L)
        }
        val identity = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = FileIdentity.EDGE_BYTES - 1)
        assertFalse("last byte of the head edge", identity.matches(f))
        val second = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = size - FileIdentity.EDGE_BYTES)
        assertFalse("first byte of the tail edge", second.matches(f))
    }

    @Test
    fun `a change in the middle of a large file is outside what the identity can see`() {
        val size = FileIdentity.EDGE_BYTES * 3
        val f = File(dir, "big.bin").apply {
            RandomAccessFile(this, "rw").use { it.setLength(size) }
            setLastModified(1_700_000_000_000L)
        }
        val identity = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = size / 2)
        assertTrue(identity.matches(f))
    }

    @Test
    fun `a different length does not match`() {
        val f = file(ByteArray(100) { 1 })
        val identity = FileIdentity.capture(f)!!
        val modified = f.lastModified()
        f.appendBytes(byteArrayOf(1))
        f.setLastModified(modified)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `a different timestamp does not match`() {
        val f = file(ByteArray(100) { 1 })
        val identity = FileIdentity.capture(f)!!
        f.setLastModified(f.lastModified() + 5_000L)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `a deleted file, a directory and a replacement with other bytes do not match`() {
        val f = file(ByteArray(64) { 1 })
        val identity = FileIdentity.capture(f)!!
        val modified = f.lastModified()
        f.delete()
        assertFalse(identity.matches(f))
        f.mkdirs()
        assertFalse(identity.matches(f))
        f.delete()
        f.writeBytes(ByteArray(64) { 2 })
        f.setLastModified(modified)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `a missing path and a directory have no identity`() {
        assertNull(FileIdentity.capture(File(dir, "absent")))
        assertNull(FileIdentity.capture(dir))
    }

    @Test
    fun `an empty file has an identity that matches until it gains a byte`() {
        val f = file(ByteArray(0))
        val identity = FileIdentity.capture(f)!!
        assertNotNull(identity)
        assertEquals(0L, identity.length)
        assertTrue(identity.matches(f))
        val modified = f.lastModified()
        f.writeBytes(byteArrayOf(9))
        f.setLastModified(modified)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `a file shorter than an edge is hashed whole`() {
        val f = file(ByteArray(10) { it.toByte() })
        val identity = FileIdentity.capture(f)!!
        rewriteInPlace(f, offset = 5)
        assertFalse(identity.matches(f))
    }

    @Test
    fun `the ffmpeg metadata step checks the original before it replaces it`() {
        val source =
            com.sleeve.app.sourceOf("download/engine/EngineSupport.kt")
                .substringAfter("fun embedMetadataWithFfmpeg(")
        val captured = source.indexOf("FileIdentity.capture(inFile)")
        val checked = source.indexOf("original.matches(inFile)")
        val replaced = source.indexOf("replaceFileSafely(tmpOut, inFile)")
        assertTrue(captured in 0 until checked)
        assertTrue(checked in 0 until replaced)
    }
}
