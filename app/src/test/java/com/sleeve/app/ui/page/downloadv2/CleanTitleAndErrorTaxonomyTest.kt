package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.R
import com.sleeve.app.download.ErrorReason
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.download.engine.DrmProtectedStreamException
import com.sleeve.app.util.DownloadErrorMessages
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanTitleAndErrorTaxonomyTest {

    private fun errorState(
        throwable: Throwable = IllegalStateException("failure"),
        message: String = "",
        reason: ErrorReason? = null,
    ): Error =
        Error(
            throwable = throwable,
            action = RestartableAction.Download,
            message = message,
            reason = reason,
        )

    @Test
    fun formatDisplayTitle_formatsYouTubeUrlsCleanly() {
        assertEquals(
            DisplayTitle("youtube.com/watch?v=C8kSrkz8Hz8", null),
            formatDisplayTitle(
                rawTitle = "https://www.youtube.com/watch?v=C8kSrkz8Hz8",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("youtube.com/shorts/abc123XYZ", null),
            formatDisplayTitle(
                rawTitle = "https://m.youtube.com/shorts/abc123XYZ?feature=share",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("youtu.be/C8kSrkz8Hz8", null),
            formatDisplayTitle(
                rawTitle = "https://youtu.be/C8kSrkz8Hz8?t=42",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("youtube.com/playlist?list=PL123456", null),
            formatDisplayTitle(
                rawTitle = "https://www.youtube.com/playlist?list=PL123456",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("music.youtube.com/live/liveId99", null),
            formatDisplayTitle(
                rawTitle = "https://music.youtube.com/live/liveId99",
                rawUploader = "",
            ),
        )
    }

    @Test
    fun formatDisplayTitle_formatsInstagramAndSocialPlatforms() {
        assertEquals(
            DisplayTitle("instagram.com/p/C9xYz12AbCd", null),
            formatDisplayTitle(
                rawTitle = "https://www.instagram.com/p/C9xYz12AbCd/",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("instagram.com/reel/C9xYz12AbCd", null),
            formatDisplayTitle(
                rawTitle = "https://www.instagram.com/reel/C9xYz12AbCd/",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("instagram.com/stories/creator/34567890", null),
            formatDisplayTitle(
                rawTitle = "https://www.instagram.com/stories/creator/34567890/",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("vm.tiktok.com/ZM8abc123", null),
            formatDisplayTitle(
                rawTitle = "https://vm.tiktok.com/ZM8abc123/",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("twitter.com/user/status/123456789", null),
            formatDisplayTitle(
                rawTitle = "https://mobile.twitter.com/user/status/123456789",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("soundcloud.com/artist/song", null),
            formatDisplayTitle(
                rawTitle = "https://soundcloud.com/artist/song",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M", null),
            formatDisplayTitle(
                rawTitle = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy", null),
            formatDisplayTitle(
                rawTitle = "https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("open.spotify.com/episode/512ojhOuo1ktJprKbVcKyQ", null),
            formatDisplayTitle(
                rawTitle = "https://open.spotify.com/episode/512ojhOuo1ktJprKbVcKyQ",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("audible.co.uk/pd/Book-Title/B0123456", null),
            formatDisplayTitle(
                rawTitle = "https://www.audible.co.uk/pd/Book-Title/B0123456",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("twitch.tv/streamer", null),
            formatDisplayTitle(
                rawTitle = "https://www.twitch.tv/streamer",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("vimeo.com/123456789", null),
            formatDisplayTitle(
                rawTitle = "https://vimeo.com/123456789",
                rawUploader = "",
            ),
        )
    }

    @Test
    fun formatDisplayTitle_extractsDirectMediaFilenameAndIgnoresQueryParams() {
        assertEquals(
            DisplayTitle("sample-5s.mp4", "cdn.example.com"),
            formatDisplayTitle(
                rawTitle = "https://cdn.example.com/media/sample-5s.mp4?token=xyz&exp=999",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("live stream.m3u8", "hls.example.org"),
            formatDisplayTitle(
                rawTitle = "",
                rawUploader = "",
                fallbackUrl = "https://www.hls.example.org/channels/live%20stream.m3u8?auth=1",
            ),
        )
    }

    @Test
    fun formatDisplayTitle_usesFallbackUrlWhenTitleIsBlankAndCombinesUploader() {
        assertEquals(
            DisplayTitle("youtube.com/watch?v=C8kSrkz8Hz8", "Veritasium"),
            formatDisplayTitle(
                rawTitle = "   ",
                rawUploader = "Veritasium",
                fallbackUrl = "https://www.youtube.com/watch?v=C8kSrkz8Hz8",
            ),
        )
        assertEquals(
            DisplayTitle("youtube.com/watch?v=C8kSrkz8Hz8", null),
            formatDisplayTitle(
                rawTitle = "",
                rawUploader = "youtube.com",
                fallbackUrl = "https://www.youtube.com/watch?v=C8kSrkz8Hz8",
            ),
        )
        assertEquals(
            DisplayTitle("example.org/watch/item", null),
            formatDisplayTitle(
                rawTitle = "",
                rawUploader = "",
                fallbackUrl = "https://www.example.org/watch/item",
            ),
        )
    }

    @Test
    fun formatDisplayTitle_preservesCleanHumanTitlesAndFiltersRawUrlUploader() {
        assertEquals(
            DisplayTitle("Big Buck Bunny", "Blender Foundation"),
            formatDisplayTitle(
                rawTitle = "  Big Buck Bunny  ",
                rawUploader = "  Blender Foundation ",
                fallbackUrl = "https://www.youtube.com/watch?v=C8kSrkz8Hz8",
            ),
        )
        assertEquals(
            DisplayTitle("Big Buck Bunny", null),
            formatDisplayTitle(
                rawTitle = "Big Buck Bunny",
                rawUploader = "https://www.youtube.com/@blender",
            ),
        )
    }

    @Test
    fun formatDisplayTitle_handlesMalformedAndBlankInputsWithoutThrowing() {
        assertEquals(
            DisplayTitle("Media download", null),
            formatDisplayTitle(rawTitle = "", rawUploader = "", fallbackUrl = ""),
        )
        assertEquals(
            DisplayTitle("Media download", null),
            formatDisplayTitle(
                rawTitle = "https://[malformed-host:invalid",
                rawUploader = "",
            ),
        )
        assertEquals(
            DisplayTitle("Media download", "Creator"),
            formatDisplayTitle(
                rawTitle = "   ",
                rawUploader = "Creator",
                fallbackUrl = "http://bad host with spaces/file.mp4",
            ),
        )
    }

    @Test
    fun classifyCardError_identifiesAllSixCategoriesAndReturnsNullForNonErrors() {
        assertNull(classifyCardError(Idle))
        assertNull(classifyCardError(ReadyWithInfo))
        assertNull(classifyCardError(Running(Job(), "t1", 0.5f)))
        assertNull(classifyCardError(Canceled(RestartableAction.Download)))
        assertNull(classifyCardError(Completed("/sdcard/video.mp4")))

        // DRM_UNSUPPORTED via typed exception and markers
        assertEquals(
            CardErrorCategory.DRM_UNSUPPORTED,
            classifyCardError(errorState(throwable = DrmProtectedStreamException())),
        )
        assertEquals(
            CardErrorCategory.DRM_UNSUPPORTED,
            classifyCardError(errorState(throwable = IOException("Widevine L1 stream detected"))),
        )
        assertEquals(
            CardErrorCategory.DRM_UNSUPPORTED,
            classifyCardError(errorState(message = "This video is DRM protected")),
        )
        // Word boundary guard: "bedroom" must NOT match DRM
        assertEquals(
            CardErrorCategory.GENERIC,
            classifyCardError(errorState(throwable = IOException("Failed to fetch bedroom tour"))),
        )

        // LOW_STORAGE via ENOSPC and <500 MB free storage threshold
        assertEquals(
            CardErrorCategory.LOW_STORAGE,
            classifyCardError(errorState(throwable = IOException("write failed: ENOSPC (No space left on device)"))),
        )
        assertEquals(
            CardErrorCategory.LOW_STORAGE,
            classifyCardError(
                errorState(
                    throwable = IOException("Not enough free storage (at least 500 MB required)")
                )
            ),
        )
        assertEquals(
            CardErrorCategory.LOW_STORAGE,
            classifyCardError(
                errorState(message = "N_m3u8DL-RE live recording stopping: free storage below 500 MB")
            ),
        )
        // Bare "free space" in a generic title must NOT false-match LOW_STORAGE
        assertEquals(
            CardErrorCategory.GENERIC,
            classifyCardError(
                errorState(throwable = IOException("Failed to fetch Free Space Documentary"))
            ),
        )

        // RATE_LIMITED for 429; the YouTube bot check is its own state (BOT_CHECK) that
        // outranks AUTH_REQUIRED, so it offers cookies instead of telling the user to wait.
        assertEquals(
            CardErrorCategory.RATE_LIMITED,
            classifyCardError(errorState(throwable = IOException("HTTP Error 429: Too Many Requests"))),
        )
        assertEquals(
            CardErrorCategory.BOT_CHECK,
            classifyCardError(
                errorState(
                    throwable =
                        IOException(
                            "Sign in to confirm you're not a bot. Use --cookies-from-browser or --cookies."
                        )
                )
            ),
        )

        // AUTH_REQUIRED via 401/403/cookies/persisted reason
        assertEquals(
            CardErrorCategory.AUTH_REQUIRED,
            classifyCardError(errorState(throwable = IOException("HTTP Error 401: Unauthorized"))),
        )
        assertEquals(
            CardErrorCategory.AUTH_REQUIRED,
            classifyCardError(errorState(throwable = IOException("HTTP Error 403: Forbidden"))),
        )
        assertEquals(
            CardErrorCategory.AUTH_REQUIRED,
            classifyCardError(errorState(throwable = IOException("Cookies required for this site"))),
        )
        assertEquals(
            CardErrorCategory.AUTH_REQUIRED,
            classifyCardError(
                errorState(throwable = Throwable(), reason = ErrorReason.LOGIN_REQUIRED)
            ),
        )

        // NETWORK via UnknownHostException, SocketTimeoutException, offline
        assertEquals(
            CardErrorCategory.NETWORK,
            classifyCardError(errorState(throwable = UnknownHostException("www.youtube.com"))),
        )
        assertEquals(
            CardErrorCategory.NETWORK,
            classifyCardError(errorState(throwable = SocketTimeoutException("connect timed out"))),
        )
        assertEquals(
            CardErrorCategory.NETWORK,
            classifyCardError(errorState(message = "Device is offline")),
        )

        // GENERIC fallback
        assertEquals(
            CardErrorCategory.GENERIC,
            classifyCardError(errorState(throwable = IllegalStateException("Unexpected parser bug"))),
        )
    }

    @Test
    fun cardErrorStringRes_mapsEveryCategory() {
        assertEquals(
            R.string.card_error_drm_unsupported,
            cardErrorStringRes(CardErrorCategory.DRM_UNSUPPORTED),
        )
        assertEquals(
            R.string.card_error_auth_required,
            cardErrorStringRes(CardErrorCategory.AUTH_REQUIRED),
        )
        assertEquals(
            R.string.card_error_network,
            cardErrorStringRes(CardErrorCategory.NETWORK),
        )
        assertEquals(
            R.string.card_error_rate_limited,
            cardErrorStringRes(CardErrorCategory.RATE_LIMITED),
        )
        assertEquals(
            R.string.card_error_low_storage,
            cardErrorStringRes(CardErrorCategory.LOW_STORAGE),
        )
        assertNull(cardErrorStringRes(CardErrorCategory.GENERIC))
    }

    @Test
    fun sanitizeCardErrorFallback_stripsTracebacksStackFramesAndNoisyPrefixes() {
        val pythonTraceback =
            """
            Traceback (most recent call last):
              File "/data/user/0/com.sleeve.app/files/yt-dlp/yt_dlp/YoutubeDL.py", line 1626, in wrapper
                return func(self, *args, **kwargs)
              File "/data/user/0/com.sleeve.app/files/yt-dlp/yt_dlp/extractor/youtube.py", line 4120, in _real_extract
                raise ExtractorError('Video unavailable')
            yt_dlp.utils.DownloadError: ERROR: [youtube] C8kSrkz8Hz8: Video unavailable
            """
                .trimIndent()
        assertEquals("Video unavailable", sanitizeCardErrorFallback(pythonTraceback))

        assertEquals(
            "Requested format is not available",
            sanitizeCardErrorFallback("ERROR: [youtube] C8kSrkz8Hz8: Requested format is not available"),
        )
        assertEquals(
            "Unsupported URL",
            sanitizeCardErrorFallback("WARNING: [generic] Unsupported URL"),
        )

        val javaStack =
            """
            java.lang.IllegalStateException: Download failed
                at com.sleeve.app.download.TaskWorker.run(TaskWorker.kt:120)
                at kotlinx.coroutines.DispatchedTask.run(DispatchedTask.kt:108)
            Caused by: java.io.IOException: Stream closed unexpectedly
                at java.io.BufferedInputStream.read(BufferedInputStream.java:265)
            """
                .trimIndent()
        assertEquals(
            "Download failed Stream closed unexpectedly",
            sanitizeCardErrorFallback(javaStack),
        )

        val withHeaders =
            """
            > GET /video.mp4 HTTP/1.1
            User-Agent: Mozilla/5.0
            Cookie: session=secret
            ERROR: [generic] Server returned invalid media
            """
                .trimIndent()
        assertEquals("Server returned invalid media", sanitizeCardErrorFallback(withHeaders))

        val longText = "ERROR: " + "a".repeat(200)
        val truncated = sanitizeCardErrorFallback(longText)
        assertNotNull(truncated)
        assertTrue(truncated!!.length <= 120)
        assertTrue(truncated.endsWith("…"))

        assertNull(sanitizeCardErrorFallback("   \n\t  "))
        assertNull(
            sanitizeCardErrorFallback(
                """
                Traceback (most recent call last):
                  File "main.py", line 1, in <module>
                    run()
                """
                    .trimIndent()
            )
        )
    }

    @Test
    fun shouldShowErrorRetry_suppressesRetryOnlyForDrmErrors() {
        assertFalse(shouldShowErrorRetry(errorState(throwable = DrmProtectedStreamException())))
        assertFalse(shouldShowErrorRetry(errorState(message = "DRM-protected stream")))
        assertTrue(shouldShowErrorRetry(errorState(throwable = UnknownHostException("example.com"))))
        assertTrue(shouldShowErrorRetry(errorState(throwable = IOException("HTTP Error 401"))))
        assertTrue(shouldShowErrorRetry(errorState(throwable = IllegalStateException("boom"))))
    }

    @Test
    fun hasCardCookieAction_matchesAuthAndCookieErrorsOnly() {
        assertTrue(
            hasCardCookieAction(
                errorState(
                    throwable =
                        DownloadErrorMessages.LoginRequiredError("login", IOException("raw"))
                )
            )
        )
        assertTrue(
            hasCardCookieAction(
                errorState(throwable = Throwable(), reason = ErrorReason.LOGIN_REQUIRED)
            )
        )
        assertTrue(
            hasCardCookieAction(errorState(throwable = IOException("HTTP Error 401: Unauthorized")))
        )
        assertTrue(
            hasCardCookieAction(errorState(throwable = IOException("HTTP Error 403: Forbidden")))
        )
        assertFalse(hasCardCookieAction(errorState(throwable = DrmProtectedStreamException())))
        assertFalse(
            hasCardCookieAction(errorState(throwable = UnknownHostException("example.com")))
        )
        assertFalse(hasCardCookieAction(Idle))
        assertFalse(hasCardCookieAction(Completed("/sdcard/video.mp4")))
    }

    @Test
    fun resolveCardErrorDisplay_preservesLocalizedReasonsStorageMoveAndMultilineErrors() {
        assertNull(resolveCardErrorDisplay(Idle))
        assertNull(resolveCardErrorDisplay(Completed("/sdcard/video.mp4")))

        // NotReadyError (STREAM_ENDED & STREAM_UPCOMING) -> localized Resource
        assertEquals(
            CardErrorDisplay.Resource(R.string.error_stream_just_ended),
            resolveCardErrorDisplay(
                errorState(
                    throwable =
                        DownloadErrorMessages.NotReadyError(R.string.error_stream_just_ended),
                    reason = ErrorReason.STREAM_ENDED,
                )
            ),
        )
        assertEquals(
            CardErrorDisplay.Resource(R.string.error_stream_upcoming),
            resolveCardErrorDisplay(
                errorState(
                    throwable =
                        DownloadErrorMessages.NotReadyError(R.string.error_stream_upcoming),
                    reason = ErrorReason.STREAM_UPCOMING,
                )
            ),
        )

        // PlaylistShiftedError -> localized Resource
        assertEquals(
            CardErrorDisplay.Resource(R.string.status_playlist_shifted),
            resolveCardErrorDisplay(
                errorState(
                    throwable = DownloadErrorMessages.PlaylistShiftedError("id1", "id2"),
                    reason = ErrorReason.PLAYLIST_SHIFTED,
                )
            ),
        )

        // AlreadyDownloadedError -> localized Resource
        assertEquals(
            CardErrorDisplay.Resource(R.string.status_already_downloaded),
            resolveCardErrorDisplay(
                errorState(
                    throwable =
                        DownloadErrorMessages.AlreadyDownloadedError(
                            extractorKey = "youtube",
                            id = "abc",
                            message = "already downloaded",
                        ),
                    reason = ErrorReason.ALREADY_DOWNLOADED,
                )
            ),
        )

        // StorageMoveError -> preserves exact count sentence via statusText
        val moveState =
            errorState(
                throwable =
                    DownloadErrorMessages.StorageMoveError(
                        copied = 1,
                        failed = listOf("b.mp4"),
                        retainedDir = "/tmp/abc",
                    ),
                message = "Downloaded 1 of 2 file(s) to the chosen folder.\n/tmp/abc",
            )
        assertEquals(
            CardErrorDisplay.Text("Downloaded 1 of 2 file(s) to the chosen folder."),
            resolveCardErrorDisplay(moveState),
        )

        // Taxonomy categories map to Resource
        assertEquals(
            CardErrorDisplay.Resource(R.string.card_error_drm_unsupported),
            resolveCardErrorDisplay(errorState(throwable = DrmProtectedStreamException())),
        )
        assertEquals(
            CardErrorDisplay.Resource(R.string.card_error_auth_required),
            resolveCardErrorDisplay(
                errorState(throwable = Throwable(), reason = ErrorReason.LOGIN_REQUIRED)
            ),
        )

        // Multiline yt-dlp log in error.message -> prefers ERROR line over earlier [extractor] chatter
        val multilineError =
            errorState(
                throwable = IllegalStateException("yt-dlp failed"),
                message = "[youtube] abc123: Extracting URL\nERROR: Video unavailable",
            )
        assertEquals(
            CardErrorDisplay.Text("Video unavailable"),
            resolveCardErrorDisplay(multilineError),
        )
    }
}
