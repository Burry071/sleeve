package com.sleeve.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistEntryDecodeTest {
    @Test
    fun `a flat playlist entry keeps the extractor key yt-dlp reports as ie_key`() {
        val entry =
            DownloadUtil.jsonFormat.decodeFromString<PlaylistEntry>(
                """{"_type": "url", "ie_key": "Youtube", "id": "4D7u5KF7SP8",
                    "url": "https://music.youtube.com/watch?v=4D7u5KF7SP8", "title": "Get Lucky"}"""
            )
        assertEquals("Youtube", entry.ieKey)
        assertEquals("url", entry.type)
        assertEquals("4D7u5KF7SP8", entry.id)
    }

    @Test
    fun `an entry without ie_key decodes with a null extractor key`() {
        val entry =
            DownloadUtil.jsonFormat.decodeFromString<PlaylistEntry>(
                """{"id": "abc", "url": "https://example.com/v", "title": "t"}"""
            )
        assertNull(entry.ieKey)
    }

    @Test
    fun `a camelCase ieKey key is ignored rather than mistaken for the extractor key`() {
        val entry =
            DownloadUtil.jsonFormat.decodeFromString<PlaylistEntry>("""{"id": "abc", "ieKey": "Youtube"}""")
        assertNull(entry.ieKey)
    }
}
