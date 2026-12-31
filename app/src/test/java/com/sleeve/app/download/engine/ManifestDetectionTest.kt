package com.sleeve.app.download.engine

import com.sleeve.app.util.Format
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestDetectionTest {

    private fun format(url: String, ext: String? = null) =
        Format(formatId = "0", ext = ext, url = url)

    @Test
    fun `dashboard clip mp4 is not treated as a manifest`() {
        val clip = format("https://cdn.example.com/dashboard/clip.mp4", ext = "mp4")
        assertFalse(ManifestDetection.isManifestUrl(clip.url))
        assertFalse(ManifestDetection.isManifestFormat(clip))
        assertFalse(GhostHttpTransferEngine.isManifestCandidate(clip, extractorKey = "SleeveDirect"))
    }

    @Test
    fun `manifest extensions and query hints are recognised`() {
        assertTrue(ManifestDetection.isManifestUrl("https://cdn.example.com/live/master.m3u8?tok=1"))
        assertTrue(ManifestDetection.isManifestUrl("https://cdn.example.com/stream/manifest.MPD"))
        assertTrue(ManifestDetection.isManifestUrl("https://cdn.example.com/play?format=m3u8"))
        assertTrue(ManifestDetection.isManifestUrl("https://cdn.example.com/play?type=dash"))
        assertTrue(ManifestDetection.isManifestUrl("https://cdn.example.com/play?manifest=1"))
        assertFalse(ManifestDetection.isManifestUrl("https://cdn.example.com/play?format=mp4"))
        assertFalse(ManifestDetection.isManifestUrl("https://cdn.example.com/hls/clip.mp4"))
        assertFalse(ManifestDetection.isManifestUrl("https://cdn.example.com/dash/clip.mp4?type=video"))
    }

    @Test
    fun `format ext still classifies extensionless manifests`() {
        assertTrue(
            ManifestDetection.isManifestFormat(
                format("https://cdn.example.com/stream/abc123", ext = "m3u8")
            )
        )
        assertTrue(
            ManifestDetection.isManifestFormat(
                format("https://cdn.example.com/stream/abc123", ext = "mpd")
            )
        )
        assertFalse(
            ManifestDetection.isManifestFormat(
                format("https://cdn.example.com/dashboard/clip.mp4", ext = "mp4")
            )
        )
    }

    @Test
    fun `content type matching uses the MIME type not substrings`() {
        assertTrue(ManifestDetection.isManifestContentType("application/vnd.apple.mpegurl"))
        assertTrue(ManifestDetection.isManifestContentType("application/dash+xml; charset=utf-8"))
        assertFalse(ManifestDetection.isManifestContentType("video/mp4"))
        assertFalse(ManifestDetection.isManifestContentType("application/octet-stream"))
        assertFalse(ManifestDetection.isManifestContentType(null))
    }
}
