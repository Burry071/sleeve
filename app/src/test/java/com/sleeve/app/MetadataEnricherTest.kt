package com.sleeve.app

import com.sleeve.app.download.Task
import com.sleeve.app.pythonbridge.SpotifyBridge
import com.sleeve.app.util.MetadataEnricher
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataEnricherTest {

    private class LocalHttpServer(
        private val handler: (path: String, out: OutputStream) -> Unit,
    ) : AutoCloseable {
        private val server =
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = 250
            }

        val port: Int get() = server.localPort
        val requestCount = AtomicInteger(0)

        private val thread =
            Thread {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: continue
                    Thread {
                        runCatching {
                            socket.use { s ->
                                s.soTimeout = 2_000
                                val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                                val requestLine = reader.readLine() ?: return@use
                                val parts = requestLine.split(' ')
                                if (parts.size < 2) return@use
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                requestCount.incrementAndGet()
                                val out = s.getOutputStream()
                                handler(parts[1], out)
                                out.flush()
                            }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        override fun close() {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    private fun writeHttpResponse(
        out: OutputStream,
        status: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers =
            buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: ").append(bytes.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
        out.write(headers)
        out.write(bytes)
    }

    @Test
    fun `spotifyResolve preserves isrc when present and defaults cleanly when absent`() {
        val reply =
            """
            {
              "ok": true,
              "kind": "playlist",
              "title": "Test Playlist",
              "totalTracks": 150,
              "truncated": true,
              "source": "anon-token",
              "tracks": [
                {
                  "title": "Blinding Lights",
                  "artist": "The Weeknd",
                  "album": "After Hours",
                  "durationMs": 200040,
                  "isrc": "USUG11904206",
                  "cover": "https://example.com/cover1.jpg",
                  "trackNumber": 9,
                  "trackId": "0VjIjW4GlUZAMYd2vXMi3b"
                },
                {
                  "title": "Embed Only Track",
                  "artist": "Some Artist",
                  "album": "",
                  "durationMs": 180000,
                  "cover": "",
                  "trackNumber": 0,
                  "trackId": "abc123"
                },
                {
                  "title": "Null Isrc Track",
                  "artist": "Other Artist",
                  "isrc": null
                }
              ]
            }
            """.trimIndent()

        val resolved = SpotifyBridge.decodeSpotifyResolveReply(reply).getOrThrow()
        assertEquals("Test Playlist", resolved.title)
        assertEquals(3, resolved.tracks.size)
        assertEquals(150, resolved.totalTracks)
        assertTrue(resolved.truncated)
        assertEquals("anon-token", resolved.source)
        assertEquals("USUG11904206", resolved.tracks[0].isrc)
        assertEquals("", resolved.tracks[1].isrc)
        assertEquals("", resolved.tracks[2].isrc)
    }

    @Test
    fun `enrichment hit fills missing isrc album durationMs cover and preserves existing fields`() {
        val server =
            LocalHttpServer { path, out ->
                when {
                    path.startsWith("/deezer") ->
                        writeHttpResponse(
                            out,
                            "200 OK",
                            """
                            {
                              "data": [
                                {
                                  "title": "Blinding Lights",
                                  "duration": 200,
                                  "isrc": "USUG11904206",
                                  "artist": {"name": "The Weeknd"},
                                  "album": {
                                    "title": "After Hours",
                                    "cover_xl": "https://cdn-images.dzcdn.net/images/cover/afterhours/1000x1000.jpg"
                                  }
                                }
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> writeHttpResponse(out, "200 OK", """{"results": []}""")
                }
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val missingAll =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Blinding Lights",
                    artist = "The Weeknd",
                    album = "",
                    durationMs = 0L,
                    isrc = "",
                    cover = "",
                )
            val enriched =
                MetadataEnricher.enrichIfNeeded(
                    metadata = missingAll,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )

            assertEquals("USUG11904206", enriched.isrc)
            assertEquals("After Hours", enriched.album)
            assertEquals(200_000L, enriched.durationMs)
            assertEquals(
                "https://cdn-images.dzcdn.net/images/cover/afterhours/1000x1000.jpg",
                enriched.cover,
            )
            assertEquals(1, srv.requestCount.get())

            // Existing non-empty fields from the catalogue are never overwritten.
            val withExistingFields =
                missingAll.copy(
                    album = "Catalogue Album",
                    cover = "https://catalogue.example/existing.jpg",
                )
            val enrichedPartial =
                MetadataEnricher.enrichIfNeeded(
                    metadata = withExistingFields,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )
            assertEquals("Catalogue Album", enrichedPartial.album)
            assertEquals("https://catalogue.example/existing.jpg", enrichedPartial.cover)
            assertEquals("USUG11904206", enrichedPartial.isrc)
            assertEquals(200_000L, enrichedPartial.durationMs)
        }
    }

    @Test
    fun `enrichment falls back to itunes when deezer misses`() {
        val server =
            LocalHttpServer { path, out ->
                when {
                    path.startsWith("/deezer") ->
                        writeHttpResponse(out, "200 OK", """{"data": []}""")
                    path.startsWith("/itunes") ->
                        writeHttpResponse(
                            out,
                            "200 OK",
                            """
                            {
                              "results": [
                                {
                                  "trackName": "Blinding Lights (Remix)",
                                  "artistName": "The Weeknd & ROSALÍA",
                                  "collectionName": "Remix Single",
                                  "trackTimeMillis": 216123,
                                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/remix/100x100bb.jpg"
                                },
                                {
                                  "trackName": "Blinding Lights",
                                  "artistName": "The Weeknd",
                                  "collectionName": "After Hours",
                                  "trackTimeMillis": 200040,
                                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/original/100x100bb.jpg"
                                }
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> writeHttpResponse(out, "404 Not Found", "{}")
                }
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val original =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Blinding Lights",
                    artist = "The Weeknd",
                )
            val enriched =
                MetadataEnricher.enrichIfNeeded(
                    metadata = original,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )

            assertEquals("", enriched.isrc)
            assertEquals("After Hours", enriched.album)
            assertEquals(200_040L, enriched.durationMs)
            assertEquals("https://is1-ssl.mzstatic.com/image/original/100x100bb.jpg", enriched.cover)
        }
    }

    @Test
    fun `enrichment miss returns original metadata unchanged`() {
        val server =
            LocalHttpServer { path, out ->
                when {
                    path.startsWith("/deezer") -> writeHttpResponse(out, "200 OK", """{"data": []}""")
                    else -> writeHttpResponse(out, "200 OK", """{"results": []}""")
                }
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val original =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Unknown Song",
                    artist = "Unknown Artist",
                )
            val result =
                MetadataEnricher.enrichIfNeeded(
                    metadata = original,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )
            assertEquals(original, result)
            assertTrue(result.isrc.isEmpty())
        }
    }

    @Test
    fun `timeout http error and malformed json fail open without retries`() {
        val original =
            Task.TypeInfo.MetadataTrack(
                provider = "Spotify",
                title = "Blinding Lights",
                artist = "The Weeknd",
            )

        // 1. Timeout (zero retries -> exactly 1 call per endpoint)
        val slowServer =
            LocalHttpServer { _, out ->
                Thread.sleep(500)
                writeHttpResponse(out, "200 OK", """{"data": []}""")
            }
        slowServer.use { srv ->
            val shortTimeoutClient =
                MetadataEnricher.buildHttpClient(timeoutMs = 120L, enforceSsrfDns = false)
            val result =
                MetadataEnricher.enrichIfNeeded(
                    metadata = original,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = shortTimeoutClient,
                    enforceSsrfCheck = false,
                )
            assertEquals(original, result)
            assertEquals(2, srv.requestCount.get())
        }

        // 2. HTTP 500 + Malformed JSON
        val badServer =
            LocalHttpServer { path, out ->
                when {
                    path.startsWith("/deezer") ->
                        writeHttpResponse(out, "500 Internal Server Error", "upstream error")
                    else ->
                        writeHttpResponse(out, "200 OK", "{not valid json!!!")
                }
            }
        badServer.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val result =
                MetadataEnricher.enrichIfNeeded(
                    metadata = original,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )
            assertEquals(original, result)
        }
    }

    @Test
    fun `complete track and audible track skip network enrichment`() {
        val server =
            LocalHttpServer { _, out ->
                writeHttpResponse(out, "200 OK", """{"data": []}""")
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)

            val completeTrack =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Blinding Lights",
                    artist = "The Weeknd",
                    durationMs = 200_040L,
                    isrc = "USUG11904206",
                )
            val completeResult =
                MetadataEnricher.enrichIfNeeded(
                    metadata = completeTrack,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )
            assertEquals(completeTrack, completeResult)

            val audibleTrack =
                Task.TypeInfo.MetadataTrack(
                    provider = "Audible",
                    title = "Dune",
                    artist = "Frank Herbert",
                    durationMs = 0L,
                    isrc = "",
                )
            val audibleResult =
                MetadataEnricher.enrichIfNeeded(
                    metadata = audibleTrack,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )
            assertEquals(audibleTrack, audibleResult)
            assertEquals(0, srv.requestCount.get())
        }
    }

    @Test
    fun `weak wrong artist remix or duration mismatch candidate is rejected`() {
        val server =
            LocalHttpServer { path, out ->
                when {
                    path.startsWith("/deezer") ->
                        writeHttpResponse(
                            out,
                            "200 OK",
                            """
                            {
                              "data": [
                                {
                                  "title": "Blinding Lights",
                                  "duration": 200,
                                  "isrc": "ZZWRONG00001",
                                  "artist": {"name": "Completely Different Artist"},
                                  "album": {"title": "Wrong Album"}
                                },
                                {
                                  "title": "Blinding Lights (Acoustic Cover)",
                                  "duration": 200,
                                  "isrc": "ZZWRONG00002",
                                  "artist": {"name": "The Weeknd"},
                                  "album": {"title": "Acoustic Sessions"}
                                },
                                {
                                  "title": "Blinding Lights",
                                  "duration": 320,
                                  "isrc": "ZZWRONG00003",
                                  "artist": {"name": "The Weeknd"},
                                  "album": {"title": "Extended Mix"}
                                }
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> writeHttpResponse(out, "200 OK", """{"results": []}""")
                }
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val original =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Blinding Lights",
                    artist = "The Weeknd",
                    durationMs = 200_040L,
                    isrc = "",
                )
            val result =
                MetadataEnricher.enrichIfNeeded(
                    metadata = original,
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )

            assertEquals(original, result)
            assertTrue(result.isrc.isEmpty())
        }
    }

    @Test
    fun `an isrc row is pinned by one identity lookup with no text search`() {
        val server =
            LocalHttpServer { path, out ->
                when {
                    // The URL builder must have uppercased the code end to end.
                    path == "/isrc:USUG11904206" ->
                        writeHttpResponse(
                            out,
                            "200 OK",
                            """
                            {
                              "title": "Blinding Lights",
                              "duration": 200,
                              "isrc": "usug11904206",
                              "artist": {"name": "The Weeknd"},
                              "album": {
                                "title": "After Hours",
                                "cover_xl": "https://cdn-images.dzcdn.net/images/cover/afterhours/1000x1000.jpg"
                              }
                            }
                            """.trimIndent(),
                        )
                    else ->
                        // Any other path (including the text-search legs)
                        // reaching this server is a bug.
                        writeHttpResponse(out, "200 OK", """{"error": {"type": "DataException"}}""")
                }
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val missing =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Blinding Lights",
                    artist = "The Weeknd",
                    durationMs = 0L,
                    isrc = "usug11904206",
                    cover = "",
                )
            val enriched =
                MetadataEnricher.enrichIfNeeded(
                    metadata = missing,
                    deezerIsrcBaseUrl = "http://127.0.0.1:${srv.port}/isrc:",
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )

            assertEquals("usug11904206", enriched.isrc)
            assertEquals("After Hours", enriched.album)
            assertEquals(200_000L, enriched.durationMs)
            assertEquals(
                "https://cdn-images.dzcdn.net/images/cover/afterhours/1000x1000.jpg",
                enriched.cover,
            )
            // The identity runtime doubles as the ranker's second duration check.
            assertEquals(200_000L, enriched.deezerDurationMs)
            assertEquals(1, srv.requestCount.get())
        }
    }

    @Test
    fun `a failed identity lookup falls back to the text search legs`() {
        val server =
            LocalHttpServer { path, out ->
                when {
                    path.startsWith("/isrc/") ->
                        writeHttpResponse(out, "200 OK", """{"error": {"type": "DataException"}}""")
                    path.startsWith("/deezer") ->
                        writeHttpResponse(
                            out,
                            "200 OK",
                            """
                            {
                              "data": [
                                {
                                  "title": "Blinding Lights",
                                  "duration": 200,
                                  "isrc": "USUG11904206",
                                  "artist": {"name": "The Weeknd"},
                                  "album": {"title": "After Hours"}
                                }
                              ]
                            }
                            """.trimIndent(),
                        )
                    else -> writeHttpResponse(out, "200 OK", """{"results": []}""")
                }
            }

        server.use { srv ->
            val client = MetadataEnricher.buildHttpClient(timeoutMs = 1_500L, enforceSsrfDns = false)
            val missing =
                Task.TypeInfo.MetadataTrack(
                    provider = "Spotify",
                    title = "Blinding Lights",
                    artist = "The Weeknd",
                    durationMs = 0L,
                    isrc = "USUG11904206",
                    cover = "",
                )
            val enriched =
                MetadataEnricher.enrichIfNeeded(
                    metadata = missing,
                    deezerIsrcBaseUrl = "http://127.0.0.1:${srv.port}/isrc:",
                    deezerBaseUrl = "http://127.0.0.1:${srv.port}/deezer",
                    itunesBaseUrl = "http://127.0.0.1:${srv.port}/itunes",
                    httpClient = client,
                    enforceSsrfCheck = false,
                )

            assertEquals("USUG11904206", enriched.isrc)
            assertEquals("After Hours", enriched.album)
            assertEquals(200_000L, enriched.durationMs)
            assertEquals(0L, enriched.deezerDurationMs)
            // Identity lookup + Deezer search + iTunes follow-up (the search
            // found no cover, so the iTunes leg still runs).
            assertEquals(3, srv.requestCount.get())
        }
    }

    @Test
    fun `the isrc url builder validates the code and uppercases it`() {
        assertEquals(
            MetadataEnricher.DEEZER_ISRC_URL + "USUG11904206",
            MetadataEnricher.buildDeezerIsrcUrl(MetadataEnricher.DEEZER_ISRC_URL, " usug11904206 "),
        )
        assertNull(MetadataEnricher.buildDeezerIsrcUrl(MetadataEnricher.DEEZER_ISRC_URL, ""))
        assertNull(MetadataEnricher.buildDeezerIsrcUrl(MetadataEnricher.DEEZER_ISRC_URL, "US-UG1-1904-206"))
        assertNull(
            MetadataEnricher.buildDeezerIsrcUrl(
                MetadataEnricher.DEEZER_ISRC_URL,
                "USUG11904206; rm -rf /",
            )
        )
    }

    @Test
    fun `the identity parser refuses error replies and unsafe covers`() {
        assertNull(MetadataEnricher.parseDeezerIsrcTrack("""{"error": {"type": "DataException"}}"""))
        assertNull(MetadataEnricher.parseDeezerIsrcTrack("""{"title": "  "}"""))
        assertNull(MetadataEnricher.parseDeezerIsrcTrack("not json at all"))
        // A plain-http cover is dropped, but the track itself stays usable.
        val noSafeCover =
            MetadataEnricher.parseDeezerIsrcTrack(
                """
                {
                  "title": "Blinding Lights",
                  "duration": 200,
                  "artist": {"name": "The Weeknd"},
                  "album": {"title": "After Hours", "cover_xl": "http://cdn.example/cover.jpg"}
                }
                """.trimIndent()
            )
        assertEquals("Blinding Lights", noSafeCover?.title)
        assertEquals("", noSafeCover?.cover)
        val parsed =
            MetadataEnricher.parseDeezerIsrcTrack(
                """
                {
                  "title": "Blinding Lights",
                  "duration": 200,
                  "isrc": "usug11904206",
                  "artist": {"name": "The Weeknd"},
                  "album": {
                    "title": "After Hours",
                    "cover_medium": "https://cdn-images.dzcdn.net/images/cover/afterhours/250x250.jpg"
                  }
                }
                """.trimIndent()
            )
        assertEquals("Blinding Lights", parsed?.title)
        assertEquals("The Weeknd", parsed?.artist)
        assertEquals("After Hours", parsed?.album)
        assertEquals(200_000L, parsed?.durationMs)
        assertEquals("USUG11904206", parsed?.isrc)
    }
}
