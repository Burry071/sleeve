package com.sleeve.app.util

import com.sleeve.app.download.engine.StreamClassifier
import com.sleeve.app.download.engine.YtDlpExtractor
import com.sleeve.app.download.model.DownloadPreferencesFactory
import java.net.URI
import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicSearchPoolTest {
    private fun entry(id: String, url: String, title: String? = "t $id") =
        PlaylistEntry(type = "url", id = id, url = url, title = title)

    private fun music(id: String) = entry(id, "https://music.youtube.com/watch?v=$id")

    private fun decodeQuery(url: String): String =
        URLDecoder.decode(url.removePrefix("https://music.youtube.com/search?q="), "UTF-8")

    @Test
    fun `search url targets the music search page and escapes spaces as percent 20`() {
        assertEquals(
            "https://music.youtube.com/search?q=Daft%20Punk%20Get%20Lucky",
            MetadataMatch.musicSearchUrl("Daft Punk Get Lucky"),
        )
    }

    @Test
    fun `search url keeps reserved characters inside the single q parameter`() {
        val queries =
            listOf(
                "AC/DC Back In Black audio",
                "Simon & Garfunkel Mrs. Robinson",
                "Hall # Oates",
                "What? Is Love=Real",
                "100% Pure + Simple",
                "Beyoncé Déjà Vu",
                "米津玄師 Lemon",
                "\"Quoted\" 'Title' <tag>",
                "line one\nline two",
            )
        for (query in queries) {
            val url = MetadataMatch.musicSearchUrl(query)
            val uri = URI(url)
            assertEquals("https", uri.scheme)
            assertEquals("music.youtube.com", uri.host)
            assertEquals("/search", uri.rawPath)
            assertEquals("one q parameter and nothing after it: $url", 1, uri.rawQuery.count { it == '=' })
            assertFalse("no raw ampersand in: $url", '&' in uri.rawQuery)
            assertEquals(null, uri.rawFragment)
            assertFalse("no raw whitespace or control chars: $url", url.any { it <= ' ' })
            assertEquals(query, decodeQuery(url))
        }
    }

    @Test
    fun `video entries drop artist and album rows and rewrite to www watch urls`() {
        val page =
            listOf(
                entry("UCRr1xG_2WIDs18a6cIiCxeA", "https://music.youtube.com/browse/UCRr1xG_2WIDs18a6cIiCxeA"),
                music("4D7u5KF7SP8"),
                music("Rgrt_8mXrK8"),
                music("iJVMe_vnlEM"),
                music("XPFJOMBmn0E"),
            )
        val videos = MetadataMatch.musicVideoEntries(page)
        assertEquals(listOf("4D7u5KF7SP8", "Rgrt_8mXrK8", "iJVMe_vnlEM", "XPFJOMBmn0E"), videos.map { it.id })
        assertEquals(
            videos.map { "https://www.youtube.com/watch?v=${it.id}" },
            videos.map { it.url },
        )
        assertEquals("t 4D7u5KF7SP8", videos.first().title)
    }

    @Test
    fun `video entries never exceed the five candidate pool`() {
        val page = (1..12).map { music("abcdefghi%02d".format(it)) }
        val videos = MetadataMatch.musicVideoEntries(page)
        assertEquals(5, MetadataMatch.MUSIC_POOL_SIZE)
        assertEquals(5, videos.size)
        assertEquals(page.take(5).map { it.id }, videos.map { it.id })
    }

    @Test
    fun `video entries ignore lookalike hosts schemes and malformed ids`() {
        val page =
            listOf(
                entry("aaaaaaaaaaa", "https://music.youtube.com.evil.example/watch?v=aaaaaaaaaaa"),
                entry("bbbbbbbbbbb", "http://music.youtube.com/watch?v=bbbbbbbbbbb"),
                entry("ccccccccccc", "https://evil.example/https://music.youtube.com/watch?v=ccccccccccc"),
                entry("short", "https://music.youtube.com/watch?v=short"),
                entry("toolongtoolongtoolong", "https://music.youtube.com/watch?v=toolongtoolongtoolong"),
                entry("ddddddddddd", "https://music.youtube.com/watch?v=ddddddddddd\nx"),
                PlaylistEntry(id = "eeeeeeeeeee", url = null),
            )
        assertTrue(MetadataMatch.musicVideoEntries(page).isEmpty())
    }

    @Test
    fun `video entry keeps its id when the music url carries extra parameters`() {
        val videos =
            MetadataMatch.musicVideoEntries(
                listOf(entry("zzzzzzzzzzz", "https://music.youtube.com/watch?v=4D7u5KF7SP8&list=RDAMVM4D7u5KF7SP8"))
            )
        assertEquals(listOf("4D7u5KF7SP8"), videos.map { it.id })
        assertEquals("https://www.youtube.com/watch?v=4D7u5KF7SP8", videos.single().url)
    }

    @Test
    fun `the music search url is routed through the guard proxy`() {
        val url = MetadataMatch.musicSearchUrl("Daft Punk Get Lucky audio")
        assertTrue(StreamClassifier.shouldRouteThroughGuard(url))
        assertTrue(StreamClassifier.shouldRouteThroughGuard(MetadataMatch.musicSearchUrl("a&b #c?d")))
    }

    @Test
    fun `the ytsearch pools keep their existing guard routing`() {
        assertTrue(StreamClassifier.shouldRouteThroughGuard("ytsearch10:Daft Punk audio"))
        assertTrue(StreamClassifier.shouldRouteThroughGuard("ytsearch30:Dune audiobook"))
        assertTrue(StreamClassifier.isSearchPseudoUrl("ytsearch10:Daft Punk audio"))
        assertFalse(StreamClassifier.isSearchPseudoUrl(MetadataMatch.musicSearchUrl("Daft Punk")))
    }

    @Test
    fun `playlist request adds playlist end only when asked`() {
        val prefs = DownloadPreferencesFactory.EMPTY
        val url = MetadataMatch.musicSearchUrl("Daft Punk Get Lucky")
        val capped =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = url,
                    preferences = prefs,
                    customUserAgentEnabled = false,
                    playlistEnd = MetadataMatch.MUSIC_POOL_SIZE,
                )
                .buildCommand()
        assertEquals("5", capped[capped.indexOf("--playlist-end") + 1])
        assertTrue(capped.contains("--flat-playlist"))
        assertTrue(capped.contains(url))
        val uncapped =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = "ytsearch10:Daft Punk audio",
                    preferences = prefs,
                    customUserAgentEnabled = false,
                )
                .buildCommand()
        assertFalse(uncapped.contains("--playlist-end"))
    }
}
