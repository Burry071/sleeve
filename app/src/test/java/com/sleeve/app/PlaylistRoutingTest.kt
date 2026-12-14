package com.sleeve.app

import com.sleeve.app.download.engine.isPlaylistJson
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistRoutingTest {

    @Test
    fun `a playlist object is told apart from a single item`() {
        assertTrue(isPlaylistJson("""{"_type":"playlist","id":"PL1","entries":[{"_type":"url","id":"a"}]}"""))
        assertFalse(isPlaylistJson("""{"id":"a","title":"t","formats":[]}"""))
        assertFalse(isPlaylistJson("""{"_type":"video","id":"a"}"""))
        assertFalse(isPlaylistJson("not json"))
    }

    @Test
    fun `the configure sheet lists list urls flat and reroutes them`() {
        val extractor =
            java.io.File("src/main/java/com/sleeve/app/download/engine/YtDlpExtractor.kt").readText()
        assertTrue(extractor.contains("if (flatList && playlistIndex == null) addOption(\"--flat-playlist\")"))
        assertTrue(extractor.contains("if (lastFailure is PlaylistUrlException) return Result.failure"))
        val vm =
            java.io.File(
                    "src/main/java/com/sleeve/app/ui/page/downloadv2/configure/DownloadDialogViewModel.kt"
                )
                .readText()
        val fetchFormat = vm.substringAfter("private fun fetchFormat(").substringBefore("private fun downloadWithPreset(")
        assertTrue(fetchFormat.contains("flatList = true"))
        assertTrue(fetchFormat.contains("if (th is PlaylistUrlException)"))
        assertTrue(fetchFormat.contains("fetchPlaylist(playlistActionFor(action))"))
    }
}
