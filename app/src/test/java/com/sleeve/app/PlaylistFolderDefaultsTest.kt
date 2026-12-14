package com.sleeve.app

import com.sleeve.app.util.BooleanPreferenceDefaults
import com.sleeve.app.util.EMBED_METADATA
import com.sleeve.app.util.PLAYLIST_NUMBERING
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistFolderDefaultsTest {
    @Test
    fun `playlist files are numbered and tagged by default`() {
        assertEquals(true, BooleanPreferenceDefaults[PLAYLIST_NUMBERING])
        assertEquals(true, BooleanPreferenceDefaults[EMBED_METADATA])
    }
}
