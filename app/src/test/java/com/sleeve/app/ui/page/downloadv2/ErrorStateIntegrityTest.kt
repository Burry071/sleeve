package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.R
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.ErrorReason
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.download.engine.DrmProtectedStreamException
import com.sleeve.app.util.DownloadErrorMessages
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.DownloadErrorMessages.ErrorFamily
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bot walls and rate limits are separate states, and a failed card has one primary action. */
class ErrorStateIntegrityTest {
    private val botWall =
        "Sign in to confirm you're not a bot. Use --cookies-from-browser or --cookies for the authentication."
    private val tooManyRequests = "HTTP Error 429: Too Many Requests"

    private fun errorState(
        throwable: Throwable,
        message: String = "",
        reason: ErrorReason? = null,
    ): Error =
        Error(
            throwable = throwable,
            action = RestartableAction.Download,
            message = message,
            reason = reason,
        )

    private fun task(id: String, batch: BatchInfo? = null): Task =
        Task(
            url = "https://example.com/$id",
            preferences = DownloadUtil.DownloadPreferences.EMPTY,
            batch = batch,
            id = id,
        )

    private fun state(downloadState: Task.DownloadState): Task.State =
        Task.State(
            downloadState = downloadState,
            videoInfo = null,
            viewState = Task.ViewState(),
            match = null,
        )

    @Test
    fun `bot wall and 429 land in different categories`() {
        assertEquals(
            CardErrorCategory.BOT_CHECK,
            classifyCardError(errorState(IOException(botWall))),
        )
        assertEquals(
            CardErrorCategory.RATE_LIMITED,
            classifyCardError(errorState(IOException(tooManyRequests))),
        )
    }

    @Test
    fun `captcha and unusual traffic are bot checks, not rate limits`() {
        listOf("Please solve the CAPTCHA to continue", "Our systems detected unusual traffic").forEach {
            assertEquals(it, CardErrorCategory.BOT_CHECK, classifyCardError(errorState(IOException(it))))
        }
    }

    @Test
    fun `both files agree on the family of each text`() {
        assertEquals(ErrorFamily.BOT_CHECK, DownloadErrorMessages.classify(botWall))
        assertEquals(ErrorFamily.RATE_LIMITED, DownloadErrorMessages.classify(tooManyRequests))
        assertEquals(R.string.site_bot_check, DownloadErrorMessages.messageRes(ErrorFamily.BOT_CHECK))
        assertEquals(
            R.string.site_rate_limited,
            DownloadErrorMessages.messageRes(ErrorFamily.RATE_LIMITED),
        )
        assertEquals(null, DownloadErrorMessages.messageRes(ErrorFamily.OTHER))
    }

    @Test
    fun `bot check has its own card copy that is not the rate limit copy`() {
        assertEquals(R.string.card_error_bot_check, cardErrorStringRes(CardErrorCategory.BOT_CHECK))
        assertNotEquals(
            cardErrorStringRes(CardErrorCategory.RATE_LIMITED),
            cardErrorStringRes(CardErrorCategory.BOT_CHECK),
        )
    }

    @Test
    fun `a bot wall leads with Retry with cookies and keeps plain Retry secondary`() {
        val actions = errorCardActions(errorState(IOException(botWall)))
        assertTrue(actions.showCookies)
        assertTrue(actions.cookiesPrimary)
        assertTrue(actions.showRetry)
    }

    @Test
    fun `a rate limit offers only Retry`() {
        val actions = errorCardActions(errorState(IOException(tooManyRequests)))
        assertTrue(actions.showRetry)
        assertFalse(actions.showCookies)
        assertFalse(actions.cookiesPrimary)
    }

    @Test
    fun `a login wall keeps Retry primary with cookies as the secondary`() {
        val actions = errorCardActions(errorState(IOException("HTTP Error 403: Forbidden")))
        assertTrue(actions.showRetry)
        assertTrue(actions.showCookies)
        assertFalse(actions.cookiesPrimary)
    }

    @Test
    fun `a persisted login reason still offers cookies after a restore`() {
        val actions =
            errorCardActions(errorState(Throwable(), reason = ErrorReason.LOGIN_REQUIRED))
        assertTrue(actions.showCookies)
        assertFalse(actions.cookiesPrimary)
    }

    @Test
    fun `a DRM failure offers no recovery control`() {
        val actions = errorCardActions(errorState(DrmProtectedStreamException()))
        assertFalse(actions.showRetry)
        assertFalse(actions.showCookies)
        assertFalse(actions.cookiesPrimary)
    }

    @Test
    fun `a card that is not failed has no error actions`() {
        val actions = errorCardActions(Canceled(RestartableAction.Download))
        assertFalse(actions.showRetry)
        assertFalse(actions.showCookies)
    }

    @Test
    fun `at most one control is primary for every state`() {
        listOf(botWall, tooManyRequests, "HTTP Error 403: Forbidden", "unexpected parser bug")
            .map { errorCardActions(errorState(IOException(it))) }
            .forEach { actions ->
                // Retry is the filled control unless cookies lead; exactly one is filled.
                val filled =
                    listOf(actions.showRetry && !actions.cookiesPrimary, actions.cookiesPrimary)
                        .count { it }
                assertEquals(1, filled)
            }
    }

    @Test
    fun `Clear canceled is derived from canceled tasks only`() {
        val canceled = task("canceled")
        val failed = task("failed")
        val songInBatch = task("song", batch = BatchInfo(id = "b1", title = "Mix", provider = "YouTube"))
        val states =
            mapOf<Task, Task.State>(
                canceled to state(Canceled(RestartableAction.Download)),
                failed to state(errorState(IOException("boom"))),
                songInBatch to state(Canceled(RestartableAction.Download)),
            )

        assertEquals(listOf(canceled), canceledTasksToClear(states))
        assertTrue(canceledTasksToClear(mapOf(failed to state(errorState(IOException("boom"))))).isEmpty())
        assertTrue(canceledTasksToClear(emptyMap()).isEmpty())
    }
}
