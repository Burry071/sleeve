package com.sleeve.app.download.engine

import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.util.BooleanPreferenceDefaults
import com.sleeve.app.util.GUARD_KNOWN_EXTRACTOR_HOSTS
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The gaps around the guard proxy routing: inputs yt-dlp turns into http(s)
 * requests that the routing check used to wave through, the Audible allowlist,
 * who wins when a custom-command template carries its own proxy, the rollback
 * flag, and which 403 stops the client ladder.
 */
class GuardRoutingFailClosedTest {
    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun publicDns() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
    }

    @After
    fun restoreDns() {
        SsrfDns.resolver = previousResolver
    }

    private fun routed(url: String, flag: Boolean = true) =
        StreamClassifier.shouldRouteThroughGuard(url, guardKnownExtractorHosts = flag)

    // Raw `|`, spaces and protocol-relative input

    @Test
    fun protocolRelativeUrlsRouteThroughTheGuardWithTheFlagOnOrOff() {
        // yt-dlp's sanitize_url turns //host/path into http://host/path.
        for (url in
            listOf(
                "//169.254.169.254/latest/meta-data/",
                "//cdn.example.com/video?sig=a|b",
                "//www.youtube.com/watch?v=dQw4w9WgXcQ",
                "  //cdn.example.com/video  ",
            )) {
            assertTrue(url, routed(url))
            assertTrue("$url with the rollback flag off", routed(url, flag = false))
        }
    }

    @Test
    fun urlsWithNoSchemeRouteThroughTheGuardBecauseYtDlpPrefixesHttp() {
        for (url in
            listOf(
                "169.254.169.254/latest/meta-data/",
                "example.com/video",
                "www.youtube.com/watch?v=dQw4w9WgXcQ",
                "cdn.example.com/video?sig=a|b",
            )) {
            assertTrue(url, routed(url))
            assertTrue("$url with the rollback flag off", routed(url, flag = false))
        }
    }

    @Test
    fun httpSchemeTyposYtDlpRepairRouteThroughTheGuard() {
        // yt-dlp's sanitize_url rewrites httpss:// to https:// before fetching.
        for (url in
            listOf(
                "httpss://169.254.169.254/latest/meta-data/",
                "HTTPSS://cdn.example.com/video",
                "httpss://www.youtube.com/watch?v=dQw4w9WgXcQ",
            )) {
            assertTrue(url, routed(url))
            assertTrue("$url with the rollback flag off", routed(url, flag = false))
            assertEquals(url, RemoteUrlVerdict.UNSAFE, evaluateRemoteUrl(url))
        }
    }

    @Test
    fun inputThatCannotReachTheNetworkStaysUnrouted() {
        for (url in listOf("", "   ", "ftp://example.com/file", "magnet:?xt=urn:btih:abc", "file:///sdcard/x.mp4")) {
            assertFalse(url, routed(url))
        }
    }

    @Test
    fun theAddressCheckRefusesProtocolRelativeSchemelessAndBrokenAuthorities() {
        val unsafe =
            listOf(
                "//169.254.169.254/latest/meta-data/",
                "//cdn.example.com/video",
                "169.254.169.254/latest/meta-data/",
                "example.com/video",
                " https://cdn.example.com/video",
                "https://exa mple.com/video",
                "https://cdn.example.com|evil.example/video",
                "https://127.0.0.1|.example.com/video",
                "https://cdn.example.com\\@127.0.0.1/video",
                "https://user@127.0.0.1/video",
                "https:///video",
            )
        for (url in unsafe) {
            assertEquals(url, RemoteUrlVerdict.UNSAFE, evaluateRemoteUrl(url))
            assertFalse(url, isSafeRemoteUrl(url))
        }
    }

    @Test
    fun aRawPipeOrSpaceAfterTheHostDoesNotChangeTheHostVerdict() {
        // Only the authority decides the address; the signed query may hold anything.
        assertEquals(
            RemoteUrlVerdict.SAFE,
            evaluateRemoteUrl("https://cdn.example.com/video?sig=a|b c"),
        )
        assertEquals(
            RemoteUrlVerdict.UNSAFE,
            evaluateRemoteUrl("https://127.0.0.1/video?sig=a|b c"),
        )
    }

    // Audible allowlist

    private val audibleDomains =
        listOf(
            "audible.com",
            "audible.co.uk",
            "audible.de",
            "audible.fr",
            "audible.it",
            "audible.es",
            "audible.ca",
            "audible.com.au",
            "audible.co.jp",
            "audible.in",
            "audible.com.br",
        )

    @Test
    fun everyAudibleStorefrontAndItsSubdomainsAreKnownExtractorHosts() {
        assertEquals(11, audibleDomains.size)
        for (domain in audibleDomains) {
            for (host in listOf(domain, "www.$domain", "api.$domain")) {
                val url = "https://$host/pd/Book/B001"
                assertFalse("known host must skip preflight: $url", StreamClassifier.shouldPreflightUrl(url))
                // Routing is separate: on by default, off only through the rollback flag.
                assertTrue(url, routed(url))
                assertFalse("$url with the rollback flag off", routed(url, flag = false))
            }
        }
    }

    @Test
    fun lookAlikeAudibleHostsAreNotKnownExtractorHosts() {
        for (host in
            listOf(
                "audible.attacker.example",
                "evil.audible.com.attacker.org",
                "audible.com.evil.org",
                "audible.co.uk.evil.example",
                "notaudible.com",
                "xaudible.co.uk",
                "audible.xyz",
                "www.audible.evil",
            )) {
            val url = "https://$host/pd/Book/B001"
            assertTrue("must still be preflighted: $url", StreamClassifier.shouldPreflightUrl(url))
            assertTrue(url, routed(url, flag = false))
        }
    }

    // Custom-command templates

    @Test
    fun aTemplateProxyIsDetectedTheWayYtDlpReadsAConfigFile() {
        val sets =
            listOf(
                "--proxy socks5://127.0.0.1:1080",
                "--proxy=http://127.0.0.1:8080",
                "-f best\n--proxy \"http://127.0.0.1:8080\"",
                "  --proxy 'http://127.0.0.1:8080'  ",
                "--prox http://127.0.0.1:8080",
                "--no-mtime --proxy \"\"",
            )
        for (template in sets) {
            assertTrue(template, YtDlpExtractor.templateSetsProxy(template))
        }
        val doesNot =
            listOf(
                "",
                "-f best",
                "# --proxy http://127.0.0.1:8080",
                "-f best # --proxy http://127.0.0.1:8080",
                "--progress",
                "--progress-template download:%(progress._percent_str)s",
                "-o '%(title)s.%(ext)s'",
            )
        for (template in doesNot) {
            assertFalse(template, YtDlpExtractor.templateSetsProxy(template))
        }
    }

    @Test
    fun aQuotedHashOrQuotedProxyTextIsReadTheWayShlexReadsIt() {
        // shlex.split(comments=True) keeps '#' inside quotes, so the proxy that
        // follows is real; and a quoted "--proxy" is just another option's value.
        assertTrue(
            YtDlpExtractor.templateSetsProxy(
                "-o \"%(title)s #%(id)s.%(ext)s\" --proxy socks5://127.0.0.1:1080",
            ),
        )
        assertTrue(YtDlpExtractor.templateSetsProxy("-o 'a #b' --proxy=socks5://127.0.0.1:1080"))
        assertTrue(YtDlpExtractor.templateSetsProxy("-o 'a #b'\n--proxy x"))
        assertFalse(YtDlpExtractor.templateSetsProxy("--exec \"curl --proxy x {}\""))
        assertFalse(YtDlpExtractor.templateSetsProxy("--exec 'curl --proxy x {}'"))
        // A comment ends at the end of its line; the next line is live again.
        assertFalse(YtDlpExtractor.templateSetsProxy("-f best # --proxy x"))
        assertTrue(YtDlpExtractor.templateSetsProxy("-f best # note\n--proxy x"))
        // An unquoted '#' inside a word starts a comment, as in shlex.
        assertFalse(YtDlpExtractor.templateSetsProxy("-f best#--proxy x"))
        assertEquals(
            listOf("-o", "a #b", "--proxy", "x y"),
            YtDlpExtractor.configTokens("-o \"a #b\" --proxy 'x y' # tail"),
        )
        assertEquals(
            listOf("--out", "say \"hi\"", "back\\slash"),
            YtDlpExtractor.configTokens("--out \"say \\\"hi\\\"\" back\\\\slash"),
        )
        assertEquals(listOf("--proxy", ""), YtDlpExtractor.configTokens("--proxy \"\""))
    }

    private fun customCommand(
        userProxyInTemplate: Boolean,
        prefs: com.sleeve.app.util.DownloadUtil.DownloadPreferences = DownloadPreferencesFactory.EMPTY,
        url: String = "https://cdn.example.com/video",
    ): List<String> =
        YtDlpExtractor.buildCustomCommandBaseRequest(
                urlList = listOf(url),
                preferences = prefs,
                applyArchive = { this },
                userProxyInTemplate = userProxyInTemplate,
            )
            .buildCommand()

    @Test
    fun theGuardProxyIsAddedToACustomCommandWhenTheTemplateHasNone() {
        val command = customCommand(userProxyInTemplate = false)
        val index = command.indexOf("--proxy")
        assertTrue(command.toString(), index >= 0)
        assertTrue(command[index + 1].startsWith("http://any:"))
        assertEquals(1, command.count { it == "--proxy" })
    }

    @Test
    fun aTemplateProxyIsNeverOverriddenByTheGuardProxy() {
        // yt-dlp loads the template as --config-locations, and a command-line
        // option beats a config-file one. So the only way the user's own
        // --proxy still wins is for the command line not to carry another.
        val command = customCommand(userProxyInTemplate = true)
        assertFalse(command.toString(), "--proxy" in command)
        assertTrue("--config-locations is added by the caller, after the base request", "--config-locations" !in command)
    }

    @Test
    fun theProxySettingStillWinsOverTheGuardAndTheTemplateFlag() {
        val prefs = DownloadPreferencesFactory.EMPTY.copy(proxy = true, proxyUrl = "socks5://127.0.0.1:1080")
        for (flag in listOf(false, true)) {
            val command = customCommand(userProxyInTemplate = flag, prefs = prefs)
            assertEquals(1, command.count { it == "--proxy" })
            assertEquals("socks5://127.0.0.1:1080", command[command.indexOf("--proxy") + 1])
        }
    }

    @Test
    fun forceIpv4StillAppliesWhenTheTemplateOwnsTheProxy() {
        val prefs = DownloadPreferencesFactory.EMPTY.copy(forceIpv4 = true)
        assertTrue("-4" in customCommand(userProxyInTemplate = true, prefs = prefs))
    }

    @Test
    fun theCustomCommandRunPassesTheTemplateProxyFlagToTheBaseRequest() {
        val source = sourceFile("util/DownloadUtil.kt").readText()
        assertTrue(
            "executeCustomCommandTask must pass templateSetsProxy(template.template)",
            Regex("""userProxyInTemplate\s*=\s*YtDlpExtractor\.templateSetsProxy\(template\.template\)""")
                .containsMatchIn(source),
        )
    }

    // Rollback flag

    @Test
    fun theRollbackFlagIsARealPreferenceThatDefaultsOn() {
        assertEquals("guard_known_extractor_hosts", GUARD_KNOWN_EXTRACTOR_HOSTS)
        assertEquals(true, BooleanPreferenceDefaults[GUARD_KNOWN_EXTRACTOR_HOSTS])
        assertTrue(DownloadPreferencesFactory.EMPTY.guardKnownExtractorHosts)
    }

    @Test
    fun theRollbackFlagIsReadFromPreferencesWhenTasksAreCreated() {
        val source = sourceFile("download/model/DownloadPreferences.kt").readText()
        assertTrue(
            "createFromPreferences must read GUARD_KNOWN_EXTRACTOR_HOSTS",
            Regex("""guardKnownExtractorHosts\s*=\s*GUARD_KNOWN_EXTRACTOR_HOSTS\.getBoolean\(\)""")
                .containsMatchIn(source),
        )
    }

    // Proxy-tunnel 403 versus origin 403

    @Test
    fun onlyAProxyTunnelRefusalStopsTheLadder() {
        for (message in
            listOf(
                "ERROR: Unable to download webpage: Tunnel connection failed: 403 Forbidden",
                "ERROR: [youtube] abc: Unable to download API page: ProxyError('Unable to connect to proxy')",
            )) {
            assertTrue(message, YtDlpExtractor.isGuardProxyBlock(message))
        }
        for (message in
            listOf(
                "ERROR: [youtube] abc: HTTP Error 403: Forbidden",
                "ERROR: unable to download video data: HTTP Error 403: Forbidden",
                "ERROR: Sign in to confirm you're not a bot",
                "ERROR: Tunnel connection failed: 407 Proxy Authentication Required",
                // Both texts in one message: do not stop a ladder that may still win.
                "Tunnel connection failed: 403 Forbidden; earlier rung: HTTP Error 403: Forbidden",
                "",
            )) {
            assertFalse(message, YtDlpExtractor.isGuardProxyBlock(message))
        }
        assertFalse(YtDlpExtractor.isGuardProxyBlock(null))
    }

    private fun sourceFile(relative: String): File {
        val roots = listOf("src/main/java/com/sleeve/app", "app/src/main/java/com/sleeve/app")
        val dir = roots.map(::File).first { it.isDirectory }
        return File(dir, relative)
    }
}
