package com.sleeve.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieCountPluralTest {

    @Test
    fun `cookie and website counts use plurals`() {
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<item quantity=\"one\">%d website</item>"))
        assertTrue(strings.contains("<item quantity=\"one\">%d cookie</item>"))
        val page =
            File("src/main/java/com/sleeve/app/ui/page/settings/network/CookieProfilesPage.kt").readText()
        assertTrue(page.contains("R.plurals.cookie_count"))
        assertTrue(page.contains("R.plurals.website_count"))
        assertFalse(page.contains("R.string.cookies_in_database"))
    }
}
