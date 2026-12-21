package com.sleeve.app

import com.sleeve.app.util.Format
import com.sleeve.app.util.FormatLabels
import com.sleeve.app.util.displayStoragePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatLabelsDistinctTest {
    private fun video(id: String, vcodec: String?, ext: String = "mp4", height: Double? = null, tbr: Double? = null) =
        Format(
            formatId = id,
            ext = ext,
            vcodec = vcodec,
            acodec = "none",
            height = height,
            tbr = tbr,
        )

    @Test
    fun `codec names are the ones people use`() {
        assertEquals("H.264", FormatLabels.codecName(video("1", "avc1.640028")))
        assertEquals("VP9", FormatLabels.codecName(video("2", "vp09.00.40.08")))
        assertEquals("AV1", FormatLabels.codecName(video("3", "av01.0.08M.08")))
        assertEquals("H.265", FormatLabels.codecName(video("4", "hev1.1.6.L93")))
        assertEquals("", FormatLabels.codecName(video("5", null)))
        assertEquals("", FormatLabels.codecName(video("6", "none")))
    }

    @Test
    fun `detail names codec and bitrate when known`() {
        assertEquals("H.264 · 2.5 Mbps", FormatLabels.detail(video("1", "avc1.640028", tbr = 2500.0)))
        assertEquals("VP9 · 640 kbps", FormatLabels.detail(video("2", "vp09.00", tbr = 640.0)))
        assertEquals("VP9", FormatLabels.detail(video("2", "vp09.00")))
        assertEquals("", FormatLabels.detail(video("7", null)))
    }

    @Test
    fun `bare duplicate containers are told apart by codec`() {
        val formats = listOf(video("a", "avc1.4d401f"), video("b", "vp09.00.10.08", ext = "mp4"))

        assertEquals(listOf("MP4 · H.264", "MP4 · VP9"), FormatLabels.distinctBases(formats))
    }

    @Test
    fun `same quality and codec fall back to the format id`() {
        val formats =
            listOf(
                video("137", "avc1.640028", height = 1080.0),
                video("299", "avc1.64002a", height = 1080.0),
                video("248", "vp09.00.40.08", ext = "webm", height = 1080.0),
            )

        val labels = FormatLabels.distinctBases(formats)

        assertEquals(listOf("1080p · MP4 · H.264 · #137", "1080p · MP4 · H.264 · #299", "1080p · WEBM"), labels)
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test
    fun `a missing id falls back to the position`() {
        val formats = listOf(video("", null), video("", null))

        assertEquals(listOf("MP4 · #1", "MP4 · #2"), FormatLabels.distinctBases(formats))
    }

    @Test
    fun `labels never change for a list with no clashes and are deterministic`() {
        val formats = listOf(video("1", "avc1", height = 720.0), video("2", "avc1", height = 1080.0))

        assertEquals(listOf("720p · MP4", "1080p · MP4"), FormatLabels.distinctBases(formats))
        assertEquals(FormatLabels.distinctBases(formats), FormatLabels.distinctBases(formats))
        assertTrue(FormatLabels.distinctBases(emptyList()).isEmpty())
    }

    @Test
    fun `shared storage paths drop their root and say Downloads`() {
        assertEquals("Downloads/Sleeve", displayStoragePath("/storage/emulated/0/Download/Sleeve"))
        assertEquals("Downloads/Sleeve", displayStoragePath("/storage/emulated/0/Download/Sleeve/"))
        assertEquals("Downloads", displayStoragePath("/storage/emulated/0/Download"))
        assertEquals("Documents/Sleeve", displayStoragePath("/sdcard/Documents/Sleeve"))
        assertEquals("Movies/Clips", displayStoragePath("/storage/emulated/10/Movies/Clips"))
    }

    @Test
    fun `paths outside shared storage keep their full text`() {
        assertEquals("/storage/ABCD-1234/Sleeve", displayStoragePath("/storage/ABCD-1234/Sleeve"))
        assertEquals("/data/user/0/app/files", displayStoragePath("/data/user/0/app/files"))
        assertEquals("", displayStoragePath(""))
        assertEquals("/sdcard/", displayStoragePath("/sdcard/"))
        // Only the folder named exactly Download is renamed.
        assertEquals("Downloaded", displayStoragePath("/storage/emulated/0/Downloaded"))
    }
}
