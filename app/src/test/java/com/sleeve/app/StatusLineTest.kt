package com.sleeve.app

import com.sleeve.app.download.ErrorReason
import com.sleeve.app.download.Task.DownloadState
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.ui.page.downloadv2.hasCookieAction
import com.sleeve.app.ui.page.downloadv2.statusLine
import com.sleeve.app.ui.page.downloadv2.statusText
import com.sleeve.app.util.DownloadErrorMessages
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusLineTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun error(reason: ErrorReason?) =
        Error(
            throwable = IllegalStateException("boom"),
            action = RestartableAction.FetchInfo,
            message = "boom",
            reason = reason,
        )

    @Test
    fun `each persisted reason maps to its short line`() {
        assertEquals(
            R.string.status_playlist_shifted,
            statusLine(error(ErrorReason.PLAYLIST_SHIFTED)),
        )
        assertEquals(
            R.string.status_already_downloaded,
            statusLine(error(ErrorReason.ALREADY_DOWNLOADED)),
        )
        assertEquals(R.string.status_login_required, statusLine(error(ErrorReason.LOGIN_REQUIRED)))
        assertEquals(R.string.status_cookies_required, statusLine(error(ErrorReason.BOT_CHECK)))
        assertEquals(R.string.error_stream_just_ended, statusLine(error(ErrorReason.STREAM_ENDED)))
        assertEquals(R.string.error_stream_upcoming, statusLine(error(ErrorReason.STREAM_UPCOMING)))
    }

    @Test
    fun `a null reason keeps the pill generic`() {
        assertNull(statusLine(error(null)))
    }

    @Test
    fun `a non-error state has no line`() {
        assertNull(statusLine(Idle))
        assertNull(statusLine(Completed("/tmp/song.m4a")))
    }

    @Test
    fun `a restored error maps exactly as a live one`() {
        // The throwable is @Transient; the persisted reason is what a restore
        // still has, and the line must not vanish on the screen a user
        // returns to after the process died.
        val live = error(ErrorReason.LOGIN_REQUIRED)
        val restored = roundTrip(live)

        assertTrue(restored.throwable !is DownloadErrorMessages.LoginRequiredError)
        assertEquals(statusLine(live), statusLine(restored))
        assertEquals(R.string.status_login_required, statusLine(restored))
        assertTrue(hasCookieAction(restored))
    }

    @Test
    fun `the cookie action needs a login failure by either carrier`() {
        assertTrue(
            hasCookieAction(
                Error(
                    throwable = DownloadErrorMessages.LoginRequiredError("login", Throwable()),
                    action = RestartableAction.FetchInfo,
                )
            )
        )
        assertTrue(hasCookieAction(error(ErrorReason.LOGIN_REQUIRED)))
        assertFalse(hasCookieAction(error(ErrorReason.PLAYLIST_SHIFTED)))
        assertFalse(hasCookieAction(Error(Throwable("x"), RestartableAction.Download)))
        assertFalse(hasCookieAction(Idle))
        assertFalse(hasCookieAction(Completed("/tmp/song.m4a")))
    }

    @Test
    fun `a move failure shows its count sentence, not the retained path`() {
        val state =
            Error(
                throwable =
                    DownloadErrorMessages.StorageMoveError(
                        copied = 1,
                        failed = listOf("b.mp4"),
                        retainedDir = "/tmp/abc",
                    ),
                action = RestartableAction.Download,
                message = "Downloaded 1 of 2 file(s) to the chosen folder.\n/tmp/abc",
            )

        assertEquals("Downloaded 1 of 2 file(s) to the chosen folder.", statusText(state))
    }

    @Test
    fun `a failure with no short line shows its own sentence`() {
        // 403, timeouts, ffmpeg: no persisted reason has a phrase for them, so
        // the stored friendly message is the only thing the row can say.
        assertEquals("boom", statusText(error(null)))
        assertEquals(
            "first line",
            statusText(
                Error(
                    throwable = IllegalStateException("boom"),
                    action = RestartableAction.Download,
                    message = "first line\nsecond line",
                )
            ),
        )
    }

    @Test
    fun `a reason with its own short line keeps it`() {
        assertNull(statusText(error(ErrorReason.LOGIN_REQUIRED)))
        assertNull(statusText(error(ErrorReason.PLAYLIST_SHIFTED)))
    }

    @Test
    fun `an empty or blank message has no line`() {
        assertNull(
            statusText(Error(Throwable(), RestartableAction.Download, message = "", reason = null))
        )
        assertNull(
            statusText(
                Error(Throwable(), RestartableAction.Download, message = " \nsecond", reason = null)
            )
        )
    }

    @Test
    fun `non-error states have no status text`() {
        assertNull(statusText(Idle))
        assertNull(statusText(Completed("/tmp/song.m4a")))
    }

    @Test
    fun `a restored move failure drops the sentence with its throwable`() {
        val live =
            Error(
                throwable =
                    DownloadErrorMessages.StorageMoveError(0, listOf("a.mp4"), "/tmp/abc"),
                action = RestartableAction.Download,
                message = "Downloaded 0 of 1 file(s) to the chosen folder.",
            )

        assertEquals("Downloaded 0 of 1 file(s) to the chosen folder.", statusText(live))
        assertNull(statusText(roundTrip(live)))
    }

    private fun roundTrip(state: DownloadState): Error {
        val text =
            json.encodeToString(
                DownloadState.serializer(),
                state,
            )
        return json.decodeFromString(DownloadState.serializer(), text) as Error
    }
}
