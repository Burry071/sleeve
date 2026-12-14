package com.sleeve.app

import com.sleeve.app.util.SpeedMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedPartsTest {
    @Test
    fun `compatible never runs aria2c, even when it was switched on`() {
        assertFalse(SpeedMode.aria2Allowed(SpeedMode.Compatible, saved = true))
        assertTrue(SpeedMode.aria2Allowed(SpeedMode.Fast, saved = true))
        assertFalse(SpeedMode.aria2Allowed(SpeedMode.Fast, saved = false))
    }

    @Test
    fun `fast picks parts until the user sets a count`() {
        assertEquals(8, SpeedMode.parts(SpeedMode.Fast, stored = 1, userSet = false, lowRam = false, metered = false))
        assertEquals(4, SpeedMode.parts(SpeedMode.Fast, stored = 16, userSet = false, lowRam = true, metered = false))
        assertEquals(1, SpeedMode.parts(SpeedMode.Fast, stored = 1, userSet = true, lowRam = false, metered = false))
        assertEquals(16, SpeedMode.parts(SpeedMode.Fast, stored = 16, userSet = true, lowRam = true, metered = true))
        assertEquals(1, SpeedMode.parts(SpeedMode.Compatible, stored = 1, userSet = false, lowRam = false, metered = false))
    }

    @Test
    fun `a part count saved before the update stays the user's own`() {
        assertTrue(SpeedMode.userSetParts(autoSaved = null, storedSaved = 1))
        assertTrue(SpeedMode.userSetParts(autoSaved = null, storedSaved = 16))
        assertFalse(SpeedMode.userSetParts(autoSaved = null, storedSaved = 8))
        assertFalse(SpeedMode.userSetParts(autoSaved = null, storedSaved = null))
        // Once the user picks, their pick wins over the old count.
        assertFalse(SpeedMode.userSetParts(autoSaved = true, storedSaved = 1))
        assertTrue(SpeedMode.userSetParts(autoSaved = false, storedSaved = 8))
    }
}
