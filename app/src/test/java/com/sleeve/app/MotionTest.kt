package com.sleeve.app

import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    private val page = downloadsPageSource()

    @Test
    fun `compact card and detail share bounds, skipped under reduced motion`() {
        assertTrue(page.contains("SharedTransitionLayout("))
        assertTrue(page.contains(".playlistBounds(group.batch.id, reducedMotion, this)"))
        assertTrue(page.contains(".playlistBounds(group.batch.id, reducedMotion, this@AnimatedVisibility)"))
        val bounds = page.substringAfter("internal fun Modifier.playlistBounds(")
        assertTrue(bounds.contains("if (reducedMotion || scope == null) return this"))
    }

    @Test
    fun `tabs move on one horizontal axis and stand still under reduced motion`() {
        val effect = page.substringAfter("LaunchedEffect(activeFilter) {").substringBefore("\n    }\n")
        assertTrue(effect.contains("tabAxisIndex(activeFilter)"))
        assertTrue(effect.contains("if (direction == 0 || reducedMotion) return@LaunchedEffect"))
        assertTrue(page.contains("translationX = tabShift.value"))
    }
}
