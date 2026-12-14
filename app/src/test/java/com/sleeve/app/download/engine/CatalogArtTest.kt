package com.sleeve.app.download.engine

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The real embed path, run on real files with ffmpeg and read back with ffprobe. */
class CatalogArtTest {
    private val tags =
        CatalogTags(
            title = "Nikes",
            artist = "Frank Ocean",
            album = "Blonde = (Deluxe)",
            track = 2,
            coverUrl = "https://i.scdn.co/image/abc",
        )

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val out = process.inputStream.readBytes().toString(Charsets.UTF_8)
        process.waitFor(60, TimeUnit.SECONDS)
        return out
    }

    private fun haveTools(): Boolean =
        runCatching { run("ffmpeg", "-version").startsWith("ffmpeg") && run("ffprobe", "-version").startsWith("ffprobe") }
            .getOrDefault(false)

    private fun coverJpeg(dir: File): ByteArray {
        val file = File(dir, "cover.jpg")
        run("ffmpeg", "-y", "-f", "lavfi", "-i", "color=c=red:s=640x640", "-frames:v", "1", file.absolutePath)
        return file.readBytes()
    }

    private fun sample(dir: File, name: String, codec: String): File {
        val file = File(dir, name)
        run("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", codec, file.absolutePath)
        assertTrue(name, file.length() > 0)
        return file
    }

    private fun probe(file: File): String =
        run(
            "ffprobe", "-v", "error", "-show_entries",
            "format_tags:stream_tags:stream=codec_type,codec_name,width,height:stream_disposition=attached_pic",
            "-of", "default=nw=0", file.absolutePath,
        )

    private fun embed(file: File, image: ByteArray?) =
        CatalogArt.embed("ffmpeg", emptyMap(), file, tags, image)

    @Test
    fun `mp3 gets the cover and the catalogue tags`() {
        assumeTrue(haveTools())
        val dir = Files.createTempDirectory("art").toFile()
        val file = sample(dir, "song.mp3", "libmp3lame")
        assertTrue(embed(file, coverJpeg(dir)))
        val info = probe(file)
        assertTrue(info, info.contains("TAG:title=Nikes"))
        assertTrue(info, info.contains("TAG:artist=Frank Ocean"))
        assertTrue(info, info.contains("TAG:album=Blonde = (Deluxe)"))
        assertTrue(info, info.contains("TAG:track=2"))
        assertTrue(info, info.contains("codec_name=mjpeg"))
        assertTrue(info, info.contains("width=640"))
        assertTrue(info, info.contains("DISPOSITION:attached_pic=1"))
        assertTrue(info, info.contains("codec_name=mp3"))
    }

    @Test
    fun `m4a gets the cover and the catalogue tags`() {
        assumeTrue(haveTools())
        val dir = Files.createTempDirectory("art").toFile()
        val file = sample(dir, "song.m4a", "aac")
        assertTrue(embed(file, coverJpeg(dir)))
        val info = probe(file)
        assertTrue(info, info.contains("TAG:title=Nikes"))
        assertTrue(info, info.contains("TAG:artist=Frank Ocean"))
        assertTrue(info, info.contains("TAG:album=Blonde = (Deluxe)"))
        assertTrue(info, info.contains("TAG:track=2"))
        assertTrue(info, info.contains("codec_name=mjpeg"))
        assertTrue(info, info.contains("DISPOSITION:attached_pic=1"))
        assertTrue(info, info.contains("codec_name=aac"))
    }

    @Test
    fun `opus gets the cover as a picture comment and the catalogue tags`() {
        assumeTrue(haveTools())
        val dir = Files.createTempDirectory("art").toFile()
        val file = sample(dir, "song.opus", "libopus")
        val jpeg = coverJpeg(dir)
        assertTrue(embed(file, jpeg))
        val info = probe(file)
        assertTrue(info, info.contains("TAG:title=Nikes"))
        assertTrue(info, info.contains("TAG:artist=Frank Ocean"))
        assertTrue(info, info.contains("TAG:album=Blonde = (Deluxe)"))
        assertTrue(info, info.contains("TAG:track=2"))
        assertTrue(info, info.contains("codec_name=opus"))
        // ffprobe either exposes the picture as a stream or leaves the raw comment: the
        // picture is in the file either way, and the comment must decode to the same jpeg.
        val comment =
            info.lines().firstOrNull { it.startsWith("TAG:METADATA_BLOCK_PICTURE=") }
        val exposed = info.contains("codec_name=mjpeg")
        assertTrue(info, comment != null || exposed)
        if (comment != null) {
            val block =
                java.util.Base64.getDecoder().decode(comment.substringAfter("="))
            assertEquals(CatalogArt.flacPicture(jpeg, "jpg").toList(), block.toList())
        }
    }

    @Test
    fun `the cover replaces the video thumbnail the download carried`() {
        assumeTrue(haveTools())
        val dir = Files.createTempDirectory("art").toFile()
        val file = sample(dir, "song.mp3", "libmp3lame")
        val blue = File(dir, "blue.jpg")
        run("ffmpeg", "-y", "-f", "lavfi", "-i", "color=c=blue:s=1280x720", "-frames:v", "1", blue.absolutePath)
        assertTrue(CatalogArt.embed("ffmpeg", emptyMap(), file, tags, blue.readBytes()))
        assertTrue(embed(file, coverJpeg(dir)))
        val info = probe(file)
        assertTrue(info, info.contains("width=640"))
        assertFalse(info, info.contains("width=1280"))
        assertEquals(1, Regex("codec_type=video").findAll(info).count())
    }

    @Test
    fun `no art still writes the tags and leaves the audio alone`() {
        assumeTrue(haveTools())
        val dir = Files.createTempDirectory("art").toFile()
        val file = sample(dir, "song.mp3", "libmp3lame")
        assertTrue(embed(file, null))
        val info = probe(file)
        assertTrue(info, info.contains("TAG:title=Nikes"))
        assertFalse(info, info.contains("codec_type=video"))
    }

    @Test
    fun `an unsupported format or a missing file is left untouched`() {
        val dir = Files.createTempDirectory("art").toFile()
        val wav = File(dir, "song.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertFalse(embed(wav, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0)))
        assertEquals(3L, wav.length())
        assertFalse(embed(File(dir, "missing.mp3"), null))
    }

    @Test
    fun `a picture is recognised by its bytes and nothing else is embedded`() {
        assertEquals("jpg", CatalogArt.imageKind(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
        assertEquals("png", CatalogArt.imageKind(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0)))
        assertEquals(null, CatalogArt.imageKind("<html>".toByteArray()))
    }

    @Test
    fun `the picture block follows the FLAC layout`() {
        val block = CatalogArt.flacPicture(byteArrayOf(1, 2, 3), "jpg")
        assertEquals(listOf<Byte>(0, 0, 0, 3), block.take(4))
        assertEquals(listOf<Byte>(0, 0, 0, 10), block.drop(4).take(4))
        assertEquals("image/jpeg", block.drop(8).take(10).toByteArray().toString(Charsets.US_ASCII))
        assertEquals(listOf<Byte>(1, 2, 3), block.takeLast(3))
        assertEquals(4 + 4 + 10 + 4 + 16 + 4 + 3, block.size)
    }

    @Test
    fun `tag text with separators is escaped for the metadata file`() {
        val text = CatalogArt.ffmetadata(tags.copy(title = "a=b;c#d"), "mp3", null, null)
        assertTrue(text, text.contains("title=a\\=b\\;c\\#d"))
        assertTrue(text, text.startsWith(";FFMETADATA1"))
        assertFalse(text, text.contains("track=0"))
    }

    @Test
    fun `every audio format the app writes is covered`() {
        listOf("mp3", "m4a", "opus", "ogg", "flac").forEach { assertTrue(it, CatalogArt.supports(it)) }
        assertFalse(CatalogArt.supports("wav"))
        assertNotNull(CatalogArt.ffmpegArgs("ffmpeg", File("a.mp3"), File("b.mp3"), File("m.txt"), File("c.jpg"), "mp3"))
    }

    @Test
    fun `opus that came with the video's tags and thumbnail ends with the catalogue ones`() {
        assumeTrue(haveTools())
        val dir = Files.createTempDirectory("art").toFile()
        val file = File(dir, "song.opus")
        run(
            "ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", "libopus",
            "-metadata:s:a", "title=Video title (Official Video)", "-metadata:s:a", "artist=Some Channel",
            "-metadata:s:a", "METADATA_BLOCK_PICTURE=" + "A".repeat(64),
            file.absolutePath,
        )
        assertTrue(embed(file, coverJpeg(dir)))
        val tagsOut = probe(file)
        assertTrue(tagsOut, tagsOut.contains("TAG:title=Nikes"))
        assertTrue(tagsOut, tagsOut.contains("TAG:artist=Frank Ocean"))
        assertFalse(tagsOut, tagsOut.contains("Video title"))
        assertFalse(tagsOut, tagsOut.contains("Some Channel"))
        // ffprobe shows the picture comment as an attached picture: exactly one, the 640px cover.
        assertEquals(tagsOut, 1, Regex("DISPOSITION:attached_pic=1").findAll(tagsOut).count())
        assertTrue(tagsOut, tagsOut.contains("width=640"))
    }

    @Test
    fun `side files go to the work folder and the media folder only gets the song back`() {
        assumeTrue(haveTools())
        val media = Files.createTempDirectory("media").toFile()
        val work = Files.createTempDirectory("work").toFile()
        val file = sample(media, "song.mp3", "libmp3lame")
        assertTrue(CatalogArt.embed("ffmpeg", emptyMap(), file, tags, coverJpeg(work), workDir = work))
        assertEquals(listOf("song.mp3"), media.list()!!.sorted())
        assertTrue(probe(file).contains("TAG:title=Nikes"))
    }

    @Test
    fun `opus and ogg tag the audio stream itself`() {
        val args = CatalogArt.ffmpegArgs("ffmpeg", File("a.opus"), File("b.opus"), File("m.txt"), null, "opus")
        val i = args.indexOf("-map_metadata:s:a")
        assertTrue(i > 0)
        assertEquals("1:g", args[i + 1])
        val mp3 = CatalogArt.ffmpegArgs("ffmpeg", File("a.mp3"), File("b.mp3"), File("m.txt"), null, "mp3")
        assertFalse(mp3.contains("-map_metadata:s:a"))
    }
}
