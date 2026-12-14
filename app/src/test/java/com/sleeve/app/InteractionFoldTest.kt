package com.sleeve.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractionFoldTest {
    private fun src(path: String) = File("src/main/java/com/sleeve/app/$path").readText()

    @Test
    fun `the interface and interaction screen is gone`() {
        assertFalse(src("ui/common/Route.kt").contains("INTERACTION"))
        assertFalse(src("ui/page/AppEntry.kt").contains("Route.INTERACTION"))
        assertFalse(src("ui/page/settings/SettingsPage.kt").contains("Route.INTERACTION"))
    }

    @Test
    fun `download type lives in general download settings`() {
        val general = src("ui/page/settings/general/GeneralDownloadPreferences.kt")
        assertTrue(general.contains("DownloadTypePreference()"))
    }
}
