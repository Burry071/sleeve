package com.sleeve.app

import com.sleeve.app.ui.page.downloadv2.configure.inputLinkLabel
import com.sleeve.app.util.DownloadType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextPasteTest {

    @Test
    fun `the link field asks for the section's kind of link`() {
        assertEquals(R.string.playlist_link, inputLinkLabel(DownloadType.Playlist))
        assertEquals(R.string.audio_link, inputLinkLabel(DownloadType.Audio))
        assertEquals(R.string.video_url, inputLinkLabel(DownloadType.Video))
        assertEquals(R.string.video_url, inputLinkLabel(null))
    }

    @Test
    fun `paste playlist link opens the sheet on Playlist`() {
        val page = downloadsPageSource()
        val empty = page.substringAfter("EmptyStateKind.PLAYLIST_EMPTY ->").substringBefore("EmptyStateKind.")
        assertTrue(empty.contains("EmptyStateAction(") && empty.contains("onPastePlaylist,"))
        assertTrue(page.contains("Action.ShowSheet(preferredType = DownloadType.Playlist)"))
        val vm =
            File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/DownloadDialogViewModel.kt").readText()
        assertTrue(vm.contains("refreshBasePreferences(selectedType = sheetTypeFor(action.urlList, action.preferredType))"))
    }

    @Test
    fun `no playlist toast on top of the sheet`() {
        val extractor = File("src/main/java/com/sleeve/app/download/engine/YtDlpExtractor.kt").readText()
        assertTrue("fetching_playlist_info" !in extractor)
    }
}
