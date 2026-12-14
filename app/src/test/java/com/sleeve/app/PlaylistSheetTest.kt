package com.sleeve.app

import com.sleeve.app.download.engine.ListingStoppedException
import com.sleeve.app.download.engine.PlaylistStream
import com.sleeve.app.download.engine.listingResult
import com.sleeve.app.ui.page.downloadv2.configure.listingKey
import com.sleeve.app.ui.page.downloadv2.configure.ticksForNewRows
import com.yausername.youtubedl_android.YoutubeDL
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistSheetTest {
    private val url = "https://www.youtube.com/playlist?list=PL1"

    private fun row(i: Int) =
        """{"_type":"url","ie_key":"Youtube","id":"v$i","url":"https://www.youtube.com/watch?v=v$i",""" +
            """"title":"Song $i","playlist_index":$i,"playlist_title":"Mix","extractor_key":"YoutubeTab"}"""

    @Test
    fun `a listing that fails after some rows is marked stopped, with the rows kept`() {
        val stream = PlaylistStream(url)
        (1..3).forEach { stream.accept(row(it)) }
        val result = listingResult(stream.snapshot(), IOException("HTTP Error 429: Too Many Requests"))!!
        val stopped = result.exceptionOrNull() as ListingStoppedException
        assertEquals(3, stopped.rows.entries?.size)
        assertTrue(stopped.message!!.contains("429"))
    }

    @Test
    fun `a finished or canceled listing is complete, and no rows means no result yet`() {
        val stream = PlaylistStream(url)
        stream.accept(row(1))
        assertTrue(listingResult(stream.snapshot(), null)!!.isSuccess)
        assertTrue(listingResult(stream.snapshot(), YoutubeDL.CanceledException())!!.isSuccess)
        assertNull(listingResult(null, IOException("x")))
    }

    @Test
    fun `new songs arrive ticked and select all covers later songs`() {
        var selected = ticksForNewRows(emptyList(), 0, 2, allCleared = false)
        assertEquals(listOf(1, 2), selected)
        // The user unticks song 2; songs 3 and 4 still arrive ticked.
        selected = ticksForNewRows(selected - 2, 2, 4, allCleared = false)
        assertEquals(listOf(1, 3, 4), selected)
        // After clearing with Select all, later songs stay unticked.
        assertEquals(emptyList<Int>(), ticksForNewRows(emptyList(), 4, 6, allCleared = true))
    }

    @Test
    fun `every snapshot of one listing keeps the user's choices`() {
        val stream = PlaylistStream(url)
        val keys =
            (1..3).map {
                stream.accept(row(it))
                stream.snapshot()
            }
        assertNotEquals(keys[0], keys[2])
        assertEquals(1, keys.map(::listingKey).toSet().size)
    }
}
