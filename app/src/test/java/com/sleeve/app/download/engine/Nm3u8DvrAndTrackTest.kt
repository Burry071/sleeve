package com.sleeve.app.download.engine

import com.sleeve.app.ui.page.downloadv2.configure.ConfigureSessionState
import com.sleeve.app.ui.page.downloadv2.configure.LIVE_RECORD_LIMIT_OPTIONS
import com.sleeve.app.ui.page.downloadv2.configure.isLiveOrManifestUrl
import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.Format
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Nm3u8DvrAndTrackTest {

    @Test
    fun `formatLiveRecordLimit formats positive durations and returns null for non-positive`() {
        assertNull(Nm3u8TransferEngine.formatLiveRecordLimit(0))
        assertNull(Nm3u8TransferEngine.formatLiveRecordLimit(-1))
        assertNull(Nm3u8TransferEngine.formatLiveRecordLimit(-3600))

        assertEquals("00:00:59", Nm3u8TransferEngine.formatLiveRecordLimit(59))
        assertEquals("00:30:00", Nm3u8TransferEngine.formatLiveRecordLimit(1800))
        assertEquals("01:00:00", Nm3u8TransferEngine.formatLiveRecordLimit(3600))
        assertEquals("02:00:00", Nm3u8TransferEngine.formatLiveRecordLimit(7200))
        assertEquals("01:01:01", Nm3u8TransferEngine.formatLiveRecordLimit(3661))
    }

    @Test
    fun `buildLiveDvrArgs emits record limit and real-time merge only when positive`() {
        assertEquals(emptyList<String>(), Nm3u8TransferEngine.buildLiveDvrArgs(0))
        assertEquals(emptyList<String>(), Nm3u8TransferEngine.buildLiveDvrArgs(-30))

        assertEquals(
            listOf("--live-record-limit", "00:30:00", "--live-real-time-merge"),
            Nm3u8TransferEngine.buildLiveDvrArgs(1800),
        )
        assertEquals(
            listOf("--live-record-limit", "01:00:00", "--live-real-time-merge"),
            Nm3u8TransferEngine.buildLiveDvrArgs(3600),
        )
        assertEquals(
            listOf("--live-record-limit", "02:00:00", "--live-real-time-merge"),
            Nm3u8TransferEngine.buildLiveDvrArgs(7200),
        )
    }

    @Test
    fun `nm3u8ThreadsForRam scales down on low-RAM or budget devices`() {
        val fourGb = 4L * 1024L * 1024L * 1024L
        val twoGb = 2L * 1024L * 1024L * 1024L
        val sixGb = 6L * 1024L * 1024L * 1024L
        val eightGb = 8L * 1024L * 1024L * 1024L

        assertEquals(4, Nm3u8TransferEngine.nm3u8ThreadsForRam(twoGb, isLowRamDevice = false))
        assertEquals(4, Nm3u8TransferEngine.nm3u8ThreadsForRam(fourGb, isLowRamDevice = false))
        assertEquals(4, Nm3u8TransferEngine.nm3u8ThreadsForRam(eightGb, isLowRamDevice = true))
        assertEquals(4, Nm3u8TransferEngine.nm3u8ThreadsForRam(0L, isLowRamDevice = true))

        assertEquals(8, Nm3u8TransferEngine.nm3u8ThreadsForRam(sixGb, isLowRamDevice = false))
        assertEquals(8, Nm3u8TransferEngine.nm3u8ThreadsForRam(eightGb, isLowRamDevice = false))
        assertEquals(8, Nm3u8TransferEngine.nm3u8ThreadsForRam(0L, isLowRamDevice = false))
    }

    @Test
    fun `chooseNm3u8Container keeps H264 and HEVC with AAC in mp4 and routes VP9 AV1 Opus or mkv pref to mkv`() {
        assertEquals(
            "mp4",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "avc1.640028",
                acodec = "mp4a.40.2",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mp4",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "hvc1.1.6.L93.B0",
                acodec = "aac",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mp4",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = null,
                acodec = null,
                mergeOutputMkv = false,
            ),
        )

        assertEquals(
            "mkv",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "vp9",
                acodec = "mp4a.40.2",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mkv",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "VP09.00.41.08",
                acodec = "aac",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mkv",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "av01.0.08M.08",
                acodec = "mp4a.40.2",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mkv",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "AV1",
                acodec = "aac",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mkv",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "avc1.640028",
                acodec = "Opus",
                mergeOutputMkv = false,
            ),
        )
        assertEquals(
            "mkv",
            Nm3u8TransferEngine.chooseNm3u8Container(
                vcodec = "avc1.640028",
                acodec = "mp4a.40.2",
                mergeOutputMkv = true,
            ),
        )
    }

    @Test
    fun `selectNm3u8TrackArgs toggles between multi-audio and auto-select`() {
        assertEquals(
            listOf("-sv", "best", "-sa", "all"),
            Nm3u8TransferEngine.selectNm3u8TrackArgs(keepAllAudioTracks = true),
        )
        assertEquals(
            listOf("--auto-select"),
            Nm3u8TransferEngine.selectNm3u8TrackArgs(keepAllAudioTracks = false),
        )
    }

    @Test
    fun `salvageTargetFileName preserves produced extension and falls back to default container`() {
        assertEquals(
            "live_stream.ts",
            Nm3u8TransferEngine.salvageTargetFileName(
                baseName = "live_stream",
                producedExtension = "ts",
                defaultContainer = "mp4",
            ),
        )
        assertEquals(
            "live_stream.mkv",
            Nm3u8TransferEngine.salvageTargetFileName(
                baseName = "live_stream",
                producedExtension = ".MKV",
                defaultContainer = "mp4",
            ),
        )
        assertEquals(
            "live_stream.mp4",
            Nm3u8TransferEngine.salvageTargetFileName(
                baseName = "live_stream",
                producedExtension = "",
                defaultContainer = "mp4",
            ),
        )
        assertEquals(
            "live_stream.mkv",
            Nm3u8TransferEngine.salvageTargetFileName(
                baseName = "live_stream",
                producedExtension = "   ",
                defaultContainer = "mkv",
            ),
        )
    }

    @Test
    fun `hasSufficientDiskSpace blocks below 500 MB and allows at or above threshold`() {
        val floor = Nm3u8TransferEngine.MIN_FREE_DISK_BYTES
        assertEquals(500L * 1024L * 1024L, floor)

        assertFalse(Nm3u8TransferEngine.hasSufficientDiskSpace(0L))
        assertFalse(Nm3u8TransferEngine.hasSufficientDiskSpace(100L * 1024L * 1024L))
        assertFalse(Nm3u8TransferEngine.hasSufficientDiskSpace(floor - 1L))

        assertTrue(Nm3u8TransferEngine.hasSufficientDiskSpace(floor))
        assertTrue(Nm3u8TransferEngine.hasSufficientDiskSpace(floor + 1L))
        assertTrue(Nm3u8TransferEngine.hasSufficientDiskSpace(2L * 1024L * 1024L * 1024L))
    }

    @Test
    fun `sweepStaleWorkDirs deletes only stale nm3re directories and preserves fresh or unrelated entries`() {
        val cacheDir = Files.createTempDirectory("sleeve-nm3re-sweep").toFile()
        try {
            val nowMs = 1_750_000_000_000L
            val dayMs = 24L * 60L * 60L * 1000L

            val staleOld = File(cacheDir, "nm3re_deadbeef01").apply {
                mkdirs()
                File(this, "segment.ts").writeText("partial")
                setLastModified(nowMs - dayMs - 3_600_000L)
            }
            val staleBoundary = File(cacheDir, "nm3re_deadbeef02").apply {
                mkdirs()
                setLastModified(nowMs - dayMs)
            }
            val freshDir = File(cacheDir, "nm3re_fresh01").apply {
                mkdirs()
                File(this, "active.ts").writeText("active")
                setLastModified(nowMs - 3_600_000L)
            }
            val unrelatedDir = File(cacheDir, "image_cache").apply {
                mkdirs()
                setLastModified(nowMs - 2 * dayMs)
            }
            val staleRegularFile = File(cacheDir, "nm3re_not_a_dir").apply {
                writeText("keep")
                setLastModified(nowMs - 2 * dayMs)
            }

            val deleted = Nm3u8TransferEngine.sweepStaleWorkDirs(cacheDir, nowMs = nowMs)

            assertEquals(2, deleted)
            assertFalse(staleOld.exists())
            assertFalse(staleBoundary.exists())
            assertTrue(freshDir.isDirectory)
            assertTrue(File(freshDir, "active.ts").isFile)
            assertTrue(unrelatedDir.isDirectory)
            assertTrue(staleRegularFile.isFile)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleWorkDirs returns zero safely for missing directory`() {
        val missing = File(System.getProperty("java.io.tmpdir"), "sleeve-missing-${System.nanoTime()}")
        assertEquals(0, Nm3u8TransferEngine.sweepStaleWorkDirs(missing))
    }

    @Test
    fun `isLiveOrManifestUrl matches live and manifest URLs and rejects standard videos`() {
        assertTrue(isLiveOrManifestUrl("https://cdn.example.com/hls/master.m3u8?token=xyz"))
        assertTrue(isLiveOrManifestUrl("https://cdn.example.com/dash/stream.MPD"))
        assertTrue(isLiveOrManifestUrl("https://www.youtube.com/live/dQw4w9WgXcQ"))
        assertTrue(isLiveOrManifestUrl("https://www.twitch.tv/shroud"))
        assertTrue(isLiveOrManifestUrl("https://KICK.COM/creator"))
        assertTrue(isLiveOrManifestUrl("https://video.example.com/v1/Manifest?id=42"))

        assertFalse(isLiveOrManifestUrl(""))
        assertFalse(isLiveOrManifestUrl("   "))
        assertFalse(isLiveOrManifestUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(isLiveOrManifestUrl("https://vimeo.com/123456789"))
        assertFalse(isLiveOrManifestUrl("https://cdn.example.com/video/clip.mp4"))
        assertFalse(isLiveOrManifestUrl("https://cdn.example.com/audio/track.mp3"))

        assertEquals(listOf(0, 1800, 3600, 7200), LIVE_RECORD_LIMIT_OPTIONS)
    }

    @Test
    fun `DownloadPreferences defaults DVR limit off and keepAllAudioTracks false`() {
        val empty = DownloadUtil.DownloadPreferences.EMPTY
        assertEquals(0, empty.liveRecordLimitSeconds)
        assertFalse(empty.keepAllAudioTracks)

        val updated = empty.copy(liveRecordLimitSeconds = 3600, keepAllAudioTracks = true)
        assertEquals(3600, updated.liveRecordLimitSeconds)
        assertTrue(updated.keepAllAudioTracks)
    }

    @Test
    fun `ConfigureSessionState withBasePreferences preserves liveRecordLimitSeconds and keepAllAudioTracks`() {
        val base = DownloadUtil.DownloadPreferences.EMPTY
        val session =
            ConfigureSessionState(
                basePreferences = base,
                selectedType = DownloadType.Video,
                useFormatSelection = false,
                sessionPreferences =
                    base.copy(
                        liveRecordLimitSeconds = 3600,
                        keepAllAudioTracks = true,
                    ),
                splitByChapter = false,
                convertAudioOverride = null,
            )

        val updatedBase = base.copy(videoResolution = 2, videoFormat = 1)
        val merged = session.withBasePreferences(updatedBase)

        assertEquals(2, merged.sessionPreferences.videoResolution)
        assertEquals(1, merged.sessionPreferences.videoFormat)
        assertEquals(3600, merged.sessionPreferences.liveRecordLimitSeconds)
        assertTrue(merged.sessionPreferences.keepAllAudioTracks)
    }

    @Test
    fun `canHandOffManifestPick allows videoOnly only when keepAllAudioTracks and audio exist`() {
        val videoOnlyPick =
            Format(
                formatId = "hls-v",
                url = "https://cdn.example.com/v.m3u8",
                ext = "m3u8",
                vcodec = "avc1",
                acodec = "none",
            )
        val audioStream =
            Format(
                formatId = "hls-a",
                url = "https://cdn.example.com/a.m3u8",
                ext = "m3u8",
                vcodec = "none",
                acodec = "mp4a.40.2",
            )
        val muxedManifest =
            Format(
                formatId = "manifest",
                url = "https://cdn.example.com/master.m3u8",
                ext = "m3u8",
                vcodec = "avc1",
                acodec = "aac",
            )

        assertFalse(
            Nm3u8TransferEngine.canHandOffManifestPick(
                pick = videoOnlyPick,
                formats = listOf(videoOnlyPick),
                keepAllAudioTracks = true,
            )
        )
        assertFalse(
            Nm3u8TransferEngine.canHandOffManifestPick(
                pick = videoOnlyPick,
                formats = listOf(videoOnlyPick, audioStream),
                keepAllAudioTracks = false,
            )
        )
        assertTrue(
            Nm3u8TransferEngine.canHandOffManifestPick(
                pick = videoOnlyPick,
                formats = listOf(videoOnlyPick, audioStream),
                keepAllAudioTracks = true,
            )
        )
        assertTrue(
            Nm3u8TransferEngine.canHandOffManifestPick(
                pick = muxedManifest,
                formats = listOf(muxedManifest),
                keepAllAudioTracks = false,
            )
        )
    }
}
