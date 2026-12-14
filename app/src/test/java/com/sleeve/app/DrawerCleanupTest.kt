package com.sleeve.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class DrawerCleanupTest {
    private val drawer = File("src/main/java/com/sleeve/app/ui/page/NavigationDrawer.kt").readText()

    @Test
    fun `the drawer has no quick settings copy of the settings pages`() {
        assertFalse(drawer.contains("R.string.quick_settings"))
        assertFalse(drawer.contains("Route.GENERAL_DOWNLOAD_PREFERENCES"))
        assertFalse(drawer.contains("Route.TROUBLESHOOTING"))
    }

    @Test
    fun `the empty running tasks screen has no entry point`() {
        assertFalse(drawer.contains("Route.TASK_LIST"))
    }
}
