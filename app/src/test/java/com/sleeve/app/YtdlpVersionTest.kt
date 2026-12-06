package com.sleeve.app

import com.sleeve.app.util.YtdlpVersion
import com.sleeve.app.util.YtdlpVersion.BaselineAction
import com.sleeve.app.util.YtdlpVersionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The version strings the About page and the start-up reconcile depend on: what
 * counts as a yt-dlp tag, how tags order, and what to do with the file the
 * previous build left installed.
 */
class YtdlpVersionTest {
    private val baselineTag = "2026.12.06"
    private val baselineSha = "a".repeat(64)
    private val otherSha = "b".repeat(64)

    @Test
    fun `release nightly and re-release tags are valid`() {
        assertEquals("2026.12.06", YtdlpVersion.normalize("2026.12.06"))
        assertEquals("2026.12.06.1", YtdlpVersion.normalize("2026.12.06.1"))
        assertEquals("2026.12.07.034251", YtdlpVersion.normalize("2026.12.07.034251"))
    }

    @Test
    fun `normalize trims and rejects everything that is not a tag`() {
        assertEquals("2026.12.06", YtdlpVersion.normalize("  2026.12.06\n"))
        assertNull(YtdlpVersion.normalize(null))
        assertNull(YtdlpVersion.normalize(""))
        assertNull(YtdlpVersion.normalize("   "))
        assertNull(YtdlpVersion.normalize("latest"))
        assertNull(YtdlpVersion.normalize("2026.12"))
        assertNull(YtdlpVersion.normalize("v2026.12.06"))
        assertNull(YtdlpVersion.normalize("2026.12.06-nightly"))
        assertNull(YtdlpVersion.normalize("2026.12.06.x"))
    }

    @Test
    fun `tags order by date then by suffix`() {
        assertTrue(YtdlpVersion.compare("2026.12.06", "2025.11.12") > 0)
        assertTrue(YtdlpVersion.compare("2025.09.26", "2026.12.06") < 0)
        assertEquals(0, YtdlpVersion.compare("2026.12.06", "2026.12.06"))
        // A re-release and a nightly of the same day are newer than the plain tag.
        assertTrue(YtdlpVersion.compare("2026.12.06.1", "2026.12.06") > 0)
        assertTrue(YtdlpVersion.compare("2026.12.06.034251", "2026.12.06") > 0)
        // Numeric, not textual: 9 < 10 and a leading zero is not a bigger number.
        assertTrue(YtdlpVersion.compare("2026.12.06.9", "2026.12.06.10") < 0)
        assertTrue(YtdlpVersion.compare("2026.12.07.034251", "2026.12.07.101500") < 0)
    }

    @Test
    fun `display takes the first valid source in order`() {
        assertEquals("2026.12.09", YtdlpVersion.display("2026.12.09", "2026.12.06", "2025.09.26"))
        assertEquals("2026.12.06", YtdlpVersion.display(null, "2026.12.06", "2025.09.26"))
        assertEquals("2025.09.26", YtdlpVersion.display(null, "", "2025.09.26"))
        assertEquals("2026.12.06", YtdlpVersion.display("garbage", " 2026.12.06 "))
        assertNull(YtdlpVersion.display(null, "", "unknown"))
        assertNull(YtdlpVersion.display())
    }

    @Test
    fun `a fresh install holding the baseline file only records it`() {
        val plan = YtdlpVersion.planBaseline(baselineSha, baselineSha, null, baselineTag)
        assertEquals(BaselineAction.RecordBaseline, plan.action)
        assertEquals(baselineTag, plan.version)
    }

    @Test
    fun `the hash comparison ignores case`() {
        val plan =
            YtdlpVersion.planBaseline(baselineSha.uppercase(), baselineSha, null, baselineTag)
        assertEquals(BaselineAction.RecordBaseline, plan.action)
    }

    @Test
    fun `an upgraded install on the old bundled yt-dlp is replaced`() {
        // 2.2.0 shipped 2024.09.27 and never ran a runtime update: no recorded tag.
        val plan = YtdlpVersion.planBaseline(otherSha, baselineSha, null, baselineTag)
        assertEquals(BaselineAction.InstallBaseline, plan.action)
        assertEquals(baselineTag, plan.version)
    }

    @Test
    fun `a runtime update older than the baseline is replaced`() {
        val plan = YtdlpVersion.planBaseline(otherSha, baselineSha, "2025.11.12", baselineTag)
        assertEquals(BaselineAction.InstallBaseline, plan.action)
        assertEquals(baselineTag, plan.version)
    }

    @Test
    fun `a runtime update newer than the baseline is kept and reported`() {
        val plan = YtdlpVersion.planBaseline(otherSha, baselineSha, "2026.12.20", baselineTag)
        assertEquals(BaselineAction.KeepRuntime, plan.action)
        assertEquals("2026.12.20", plan.version)
    }

    @Test
    fun `a nightly of the baseline day is newer than the baseline and kept`() {
        val plan =
            YtdlpVersion.planBaseline(otherSha, baselineSha, "2026.12.06.101500", baselineTag)
        assertEquals(BaselineAction.KeepRuntime, plan.action)
        assertEquals("2026.12.06.101500", plan.version)
    }

    @Test
    fun `a recorded tag cannot vouch for a file that is missing`() {
        val plan = YtdlpVersion.planBaseline(null, baselineSha, "2026.12.20", baselineTag)
        assertEquals(BaselineAction.InstallBaseline, plan.action)
        assertEquals(baselineTag, plan.version)
    }

    @Test
    fun `a malformed recorded tag is not trusted over the baseline`() {
        val plan = YtdlpVersion.planBaseline(otherSha, baselineSha, "oops", baselineTag)
        assertEquals(BaselineAction.InstallBaseline, plan.action)
    }

    @Test
    fun `the live version follows publishes and ignores blanks`() {
        YtdlpVersionState.publish("2026.12.06")
        assertEquals("2026.12.06", YtdlpVersionState.version.value)
        YtdlpVersionState.publish("2026.12.20")
        assertEquals("2026.12.20", YtdlpVersionState.version.value)
        // A failed read must not blank a version the page already shows.
        YtdlpVersionState.publish(null)
        YtdlpVersionState.publish("")
        YtdlpVersionState.publish("not a tag")
        assertEquals("2026.12.20", YtdlpVersionState.version.value)
    }
}
