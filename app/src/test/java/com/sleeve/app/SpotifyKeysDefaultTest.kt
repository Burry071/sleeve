package com.sleeve.app

import com.sleeve.app.util.SPOTIFY_CLIENT_ID
import com.sleeve.app.util.SPOTIFY_CLIENT_SECRET
import com.sleeve.app.util.getStringDefault
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SpotifyKeysDefaultTest {

    @Test
    fun `no Spotify app keys ship with the app`() {
        assertEquals("", SPOTIFY_CLIENT_ID.getStringDefault())
        assertEquals("", SPOTIFY_CLIENT_SECRET.getStringDefault())
    }

    @Test
    fun `no 32 hex app secret literal in the sources`() {
        val hex = Regex("\"[0-9a-f]{32}\"")
        val offenders =
            File("src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file -> file.readLines().any { hex.containsMatchIn(it) && "SPOTIFY" in it.uppercase() } }
                .map { it.name }
                .toList()
        assertFalse(offenders.toString(), offenders.isNotEmpty())
    }
}
