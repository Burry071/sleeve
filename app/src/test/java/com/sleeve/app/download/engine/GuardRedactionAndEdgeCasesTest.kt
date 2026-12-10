package com.sleeve.app.download.engine

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import java.io.IOException
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ytsearchall:` routing, shlex whitespace parity in the template tokenizer,
 * and masking of the GuardProxy secret wherever tool output can reach storage.
 */
class GuardRedactionAndEdgeCasesTest {
    /** The per-process secret, read back out of the proxy URL a run would receive. */
    private val secret: String =
        GuardProxy.url(ipv4Only = false).substringAfter("any:").substringBefore("@")

    private fun routed(url: String, flag: Boolean = true) =
        StreamClassifier.shouldRouteThroughGuard(url, guardKnownExtractorHosts = flag)

    // ytsearchall: / ytmsearchall:

    @Test
    fun searchAllPseudoUrlsRouteThroughTheGuardLikeOtherSearchForms() {
        for (url in
            listOf(
                "ytsearchall:lofi beats",
                "ytmsearchall:lofi beats",
                "YTSEARCHALL:lofi beats",
                "ytsearch:lofi beats",
                "ytsearch25:lofi beats",
                "ytsearchdate10:lofi beats",
                "ytsearchdateall:lofi beats",
            )) {
            assertTrue(url, routed(url))
            // Search URLs follow the rollback flag, like known extractor hosts.
            assertFalse("$url with the rollback flag off", routed(url, flag = false))
        }
    }

    @Test
    fun onlyTheRealSearchKeysAndPrefixesMatch() {
        // `all` or digits, nothing else, between the key and the colon.
        for (url in listOf("ytsearchallx:foo", "ytsearchfoo:bar", "ytsearch-1:bar", "xytsearch:foo")) {
            assertFalse(url, routed(url))
        }
    }

    // configTokens whitespace parity with shlex.split(comments=True)

    @Test
    fun onlySpaceTabCrAndLfSplitWords() {
        // Python: shlex.split('-f best\xa0--proxy x', comments=True)
        //   == ['-f', 'best\xa0--proxy', 'x']
        assertEquals(
            listOf("-f", "best\u00A0--proxy", "x"),
            YtDlpExtractor.configTokens("-f best\u00A0--proxy x"),
        )
        assertEquals(listOf("a\u000Bb", "c\u000Cd"), YtDlpExtractor.configTokens("a\u000Bb c\u000Cd"))
        assertEquals(
            listOf("a", "b", "c", "d"),
            YtDlpExtractor.configTokens("a\tb\r\nc\nd"),
        )
        assertEquals(listOf("a\u2003b"), YtDlpExtractor.configTokens("a\u2003b"))
    }

    @Test
    fun aProxyGluedToExoticWhitespaceIsNotAProxyOption() {
        // yt-dlp sees one odd word, so it has no proxy and the guard must stay.
        assertFalse(YtDlpExtractor.templateSetsProxy("-f best\u00A0--proxy x"))
        assertFalse(YtDlpExtractor.templateSetsProxy("\u00A0--proxy x"))
        assertFalse(YtDlpExtractor.templateSetsProxy("-f best\u000B--proxy x"))
    }

    @Test
    fun aRealProxyAfterOrdinaryWhitespaceIsStillDetected() {
        assertTrue(YtDlpExtractor.templateSetsProxy("-f best\t--proxy x"))
        assertTrue(YtDlpExtractor.templateSetsProxy("-f best\r\n--proxy x"))
    }

    // Secret redaction

    @Test
    fun theSecretAndItsBasicAuthEncodingAreMasked() {
        assertEquals(32, secret.length)
        assertEquals(
            "--proxy http://any:***@127.0.0.1:1",
            GuardProxy.redact("--proxy http://any:$secret@127.0.0.1:1"),
        )
        for (user in listOf("any", "v4")) {
            val header = Credentials.basic(user, secret)
            val masked = GuardProxy.redact("Proxy-Authorization: $header")
            assertFalse(masked, header.removePrefix("Basic ") in masked)
            assertFalse(masked, secret in masked)
        }
        assertEquals("nothing to hide", GuardProxy.redact("nothing to hide"))
    }

    @Test
    fun aFailureMessageWithTheSecretIsMaskedAndKeepsItsType() {
        val stderr =
            "[debug] Command-line config: ['--proxy', 'http://any:$secret@127.0.0.1:4242']\n" +
                "ERROR: Unable to download webpage: HTTP Error 403"
        val original = YoutubeDLException(stderr)
        val clean = GuardProxy.redactFailure(original)
        assertTrue(clean is YoutubeDLException)
        assertNotSame(original, clean)
        assertFalse(clean.message!!, secret in clean.message!!)
        assertTrue(clean.message!!.contains("http://any:***@127.0.0.1:4242"))
        assertTrue(clean.message!!.contains("HTTP Error 403"))
        assertEquals(original.stackTrace.toList(), clean.stackTrace.toList())
        // The classification markers survive, so ladder decisions are unchanged.
        assertFalse(YtDlpExtractor.isGuardProxyBlock(clean.message))
        // The stack trace is what the output log stores.
        assertFalse(secret in clean.stackTraceToString())
    }

    @Test
    fun aGuardBlockStillClassifiesAfterRedaction() {
        val original = YoutubeDLException("Tunnel connection failed: 403 via http://any:$secret@127.0.0.1:1")
        val clean = GuardProxy.redactFailure(original)
        assertTrue(YtDlpExtractor.isGuardProxyBlock(clean.message))
        assertFalse(secret in clean.message!!)
    }

    @Test
    fun aSecretInACauseIsMaskedToo() {
        val original = IOException("outer", IllegalStateException("inner http://v4:$secret@127.0.0.1:2"))
        val clean = GuardProxy.redactFailure(original)
        assertTrue(clean is GuardProxy.RedactedFailure)
        assertEquals("outer", clean.message)
        assertFalse(clean.cause!!.message!!, secret in clean.cause!!.message!!)
        assertFalse(secret in clean.stackTraceToString())
    }

    @Test
    fun aFailureWithNothingToMaskIsReturnedAsTheSameInstance() {
        val plain = YoutubeDLException("ERROR: HTTP Error 403: Forbidden")
        assertSame(plain, GuardProxy.redactFailure(plain))
        val noMessage = IllegalStateException()
        assertSame(noMessage, GuardProxy.redactFailure(noMessage))
    }

    @Test
    fun cancellationsAreNeverReplaced() {
        val canceled = YoutubeDL.CanceledException()
        assertSame(canceled, GuardProxy.redactFailure(canceled))
        val cancellation = java.util.concurrent.CancellationException("task canceled $secret")
        assertSame(cancellation, GuardProxy.redactFailure(cancellation))
    }

    @Test
    fun redactResultMasksFailuresAndLeavesSuccessesAlone() {
        val ok = Result.success("value")
        assertEquals(ok, GuardProxy.redactResult(ok))
        val failed: Result<String> = Result.failure(YoutubeDLException("proxy http://any:$secret@127.0.0.1:3"))
        val clean = GuardProxy.redactResult(failed)
        assertTrue(clean.isFailure)
        assertFalse(secret in clean.exceptionOrNull()!!.message!!)
    }

    @Test
    fun aCommandReplyHasItsOutputErrorAndCommandLineMasked() {
        val proxy = "http://any:$secret@127.0.0.1:5"
        val reply =
            YoutubeDLResponse(
                listOf("--proxy", proxy, "--", "https://example.com/v"),
                0,
                1234L,
                "out $proxy",
                "[debug] Proxy map: {'all': '$proxy'}",
            )
        val clean = GuardProxy.redactCommandResult(Result.success(reply)).getOrThrow()
        assertEquals(0, clean.exitCode)
        assertEquals(1234L, clean.elapsedTime)
        assertEquals(listOf("--proxy", "http://any:***@127.0.0.1:5", "--", "https://example.com/v"), clean.command)
        assertEquals("out http://any:***@127.0.0.1:5", clean.out)
        assertFalse(secret in clean.err)
        val failure = GuardProxy.redactCommandResult(Result.failure(YoutubeDLException("x $proxy")))
        assertFalse(secret in failure.exceptionOrNull()!!.message!!)
    }

    // Wiring that unit tests cannot reach without a device: the call sites.

    private fun source(relative: String): String {
        val roots = listOf("src/main/java/com/sleeve/app", "app/src/main/java/com/sleeve/app")
        return File(roots.map(::File).first { it.isDirectory }, relative).readText()
    }

    @Test
    fun everyPathThatStoresToolOutputPassesThroughTheRedaction() {
        val nm3u8 = source("download/engine/Nm3u8TransferEngine.kt")
        assertTrue("stdout/stderr lines", "val line = GuardProxy.redact(rawLine)" in nm3u8)
        assertTrue("retry warning", "GuardProxy.redact(it.message.orEmpty())" in nm3u8)

        val transfer = source("download/engine/YtDlpTransferEngine.kt")
        assertEquals(
            "cancel, guard block and final failure",
            3,
            Regex("""Result\.failure\(GuardProxy\.redactFailure\(attemptFailure\)\)""")
                .findAll(transfer)
                .count(),
        )
        assertFalse("raw stack trace to logcat", "attemptFailure.printStackTrace()" in transfer)

        val extractor = source("download/engine/YtDlpExtractor.kt")
        assertEquals(
            "info and playlist results",
            2,
            Regex("""\.let \{ GuardProxy\.redactResult\(it\) \}""").findAll(extractor).count(),
        )
        assertTrue("ladder end", "GuardProxy.redactFailure(lastFailure!!)" in extractor)
        assertTrue("last failure", "GuardProxy.redactFailure(it)" in extractor)

        val download = source("util/DownloadUtil.kt")
        assertTrue("custom commands", "GuardProxy.redactCommandResult(it)" in download)
    }
}
