package com.sleeve.app.download.engine

import com.sleeve.app.util.DownloadUtil
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadSpeedConfigTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }

    @Test
    fun `aria2c keeps concurrent fragments for the streams it does not take`() {
        val command =
            YoutubeDLRequest("https://example.com/v")
                .applyTransferOptions(aria2c = true, concurrentFragments = 8)
                .buildCommand()

        assertTrue(command.containsPair("--downloader", "libaria2c.so"))
        assertTrue(command.containsPair("--concurrent-fragments", "8"))
    }

    @Test
    fun `transfer options add nothing when both are off`() {
        val command =
            YoutubeDLRequest("https://example.com/v")
                .applyTransferOptions(aria2c = false, concurrentFragments = 1)
                .buildCommand()

        assertFalse(command.contains("--downloader"))
        assertFalse(command.contains("--concurrent-fragments"))
    }

    @Test
    fun `the aria2c switch leaves HLS and DASH on N_m3u8DL-RE`() {
        val base = DownloadUtil.DownloadPreferences.EMPTY
        assertTrue(Nm3u8TransferEngine.canUseNm3u8(base.copy(aria2c = true)))
        // Plain files still go to aria2c rather than Ghost.
        assertFalse(GhostHttpTransferEngine.canUseGhost(base.copy(aria2c = true)))
    }

    @Test
    fun `exit codes and destinations are read from yt-dlp output`() {
        assertEquals(22, Aria2cOutcome.exitCode("ERROR: aria2c exited with code 22"))
        assertEquals(3, Aria2cOutcome.exitCode("x\nERROR: aria2c exited with code 3\n"))
        assertNull(Aria2cOutcome.exitCode("ERROR: unable to download video data: HTTP Error 403"))
        assertEquals(
            "/data/tmp/Clip [abc].mp4",
            Aria2cOutcome.destinationOf("[download] Destination: /data/tmp/Clip [abc].mp4"),
        )
        assertNull(Aria2cOutcome.destinationOf("[download]  12.0% of 10.00MiB"))
    }

    @Test
    fun `exit 22 with a whole part and no control file counts as finished`() {
        val dest = File(tmp.root, "Clip.mp4").path
        File("$dest.part").writeBytes(ByteArray(4096) { 7 })

        assertTrue(Aria2cOutcome.finishedDespiteExit("ERROR: aria2c exited with code 22", dest))
        assertFalse(Aria2cOutcome.finishedDespiteExit("ERROR: aria2c exited with code 1", dest))
        assertFalse(Aria2cOutcome.finishedDespiteExit("ERROR: aria2c exited with code 22", null))
    }

    @Test
    fun `exit 22 with aria2c's control file still there is not finished`() {
        val dest = File(tmp.root, "Half.mp4").path
        File("$dest.part").writeBytes(ByteArray(4096))
        File("$dest.part.aria2").writeBytes(ByteArray(64))

        assertFalse(Aria2cOutcome.finishedDespiteExit("ERROR: aria2c exited with code 22", dest))
    }

    @Test
    fun `an empty or missing part is not finished`() {
        val dest = File(tmp.root, "Empty.mp4").path
        assertFalse(Aria2cOutcome.finishedDespiteExit("ERROR: aria2c exited with code 22", dest))
        File("$dest.part").createNewFile()
        assertFalse(Aria2cOutcome.finishedDespiteExit("ERROR: aria2c exited with code 22", dest))
    }

    @Test
    fun `an unfinished aria2c part is removed and a finished one is kept`() {
        val unfinished = File(tmp.root, "Holes.mp4").path
        File("$unfinished.part").writeBytes(ByteArray(4096))
        File("$unfinished.part.aria2").writeBytes(ByteArray(64))
        assertTrue(Aria2cOutcome.clearUnfinished(unfinished))
        assertFalse(File("$unfinished.part").exists())
        assertFalse(File("$unfinished.part.aria2").exists())

        val finished = File(tmp.root, "Whole.mp4").path
        File("$finished.part").writeBytes(ByteArray(4096))
        assertFalse(Aria2cOutcome.clearUnfinished(finished))
        assertTrue(File("$finished.part").exists())
        assertFalse(Aria2cOutcome.clearUnfinished(null))
    }
}
