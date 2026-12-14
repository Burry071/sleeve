package com.sleeve.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabRowFitTest {
    private val page =
        downloadsPageSource()

    @Test
    fun `tab labels are never cut and the row scrolls when a phone is too narrow`() {
        assertFalse(page.contains("chipListState"))
        val row = page.substringAfter("FILTER_DISPLAY_ORDER.forEach").substringBefore("Pictures is an icon chip")
        assertFalse(row.contains("weight(1f)"))
        assertFalse(row.contains("TextOverflow.Ellipsis"))
        assertTrue(page.contains("horizontalScroll(rememberScrollState())"))
        assertTrue(row.contains("softWrap = false"))
    }
}
