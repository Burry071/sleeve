package com.sleeve.app.download.engine

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Credentials
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sends one request head through a [GuardProxy] URL and reads the reply. */
internal class ProxyClient(proxyUrl: String, auth: Boolean = true) : AutoCloseable {
    private val url = URL(proxyUrl)
    private val socket = Socket(url.host, url.port).apply { soTimeout = 5_000 }
    private val authHeader =
        if (auth) {
            val (user, pass) = url.userInfo.split(':', limit = 2)
            "Proxy-Authorization: ${Credentials.basic(user, pass)}\r\n"
        } else {
            ""
        }

    fun send(requestLine: String, headers: String = ""): String {
        socket.getOutputStream().write("$requestLine\r\n$authHeader$headers\r\n".toByteArray())
        return readLine()
    }

    fun readLine(): String {
        val line = StringBuilder()
        while (true) {
            val b = socket.getInputStream().read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) line.append(b.toChar())
        }
        return line.toString()
    }

    fun readHeadAndBody(): String = socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)

    fun write(bytes: String) = socket.getOutputStream().write(bytes.toByteArray())

    override fun close() = socket.close()
}

class GuardProxyTest {

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val previousCheck = GuardProxy.addressCheck

    @After
    fun restore() {
        GuardProxy.addressCheck = previousCheck
    }

    @Test
    fun `a host rebound to loopback is refused before any connection`() {
        SsrfDns.withResolver(HostAddressResolver { listOf(loopback) }) {
            ProxyClient(GuardProxy.url(ipv4Only = false)).use { client ->
                val status = client.send("CONNECT rebind.example:443 HTTP/1.1")
                assertEquals("HTTP/1.1 403 Blocked unsafe address", status)
            }
        }
    }

    @Test
    fun `literal private targets and plain http are refused too`() {
        ProxyClient(GuardProxy.url(ipv4Only = false)).use { client ->
            assertEquals(
                "HTTP/1.1 403 Blocked unsafe address",
                client.send("CONNECT 169.254.169.254:80 HTTP/1.1"),
            )
        }
        ProxyClient(GuardProxy.url(ipv4Only = false)).use { client ->
            assertEquals(
                "HTTP/1.1 403 Blocked unsafe address",
                client.send("GET http://10.0.0.1/admin HTTP/1.1"),
            )
        }
    }

    @Test
    fun `an unresolvable host is a network error not a block`() {
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            ProxyClient(GuardProxy.url(ipv4Only = false)).use { client ->
                assertEquals(
                    "HTTP/1.1 502 Unable to resolve host",
                    client.send("CONNECT missing.example:443 HTTP/1.1"),
                )
            }
        }
    }

    @Test
    fun `requests without the proxy secret are rejected`() {
        ProxyClient(GuardProxy.url(ipv4Only = false), auth = false).use { client ->
            assertEquals(
                "HTTP/1.1 407 Proxy Authentication Required",
                client.send("CONNECT example.com:443 HTTP/1.1"),
            )
        }
        val forged = GuardProxy.url(ipv4Only = false).replace(Regex(":[0-9a-f]{32}@"), ":deadbeef@")
        ProxyClient(forged).use { client ->
            assertEquals(
                "HTTP/1.1 407 Proxy Authentication Required",
                client.send("CONNECT example.com:443 HTTP/1.1"),
            )
        }
    }

    @Test
    fun `a tunnel dials only the checked addresses and never looks the host up again`() {
        ServerSocket(0, 8, loopback).use { origin ->
            val echoed =
                CompletableFuture.supplyAsync {
                    origin.accept().use { peer ->
                        val got = ByteArray(4)
                        peer.getInputStream().read(got)
                        peer.getOutputStream().write("pong".toByteArray())
                        String(got)
                    }
                }
            GuardProxy.addressCheck = { RemoteUrlCheck(RemoteUrlVerdict.SAFE, listOf(loopback)) }
            val lookups = AtomicInteger(0)
            SsrfDns.withResolver(
                HostAddressResolver {
                    lookups.incrementAndGet()
                    throw UnknownHostException("must not resolve")
                }
            ) {
                ProxyClient(GuardProxy.url(ipv4Only = false)).use { client ->
                    val status = client.send("CONNECT pinned.example:${origin.localPort} HTTP/1.1")
                    assertEquals("HTTP/1.1 200 Connection established", status)
                    assertEquals("", client.readLine())
                    client.write("ping")
                    assertEquals("pong", client.readHeadAndBody())
                }
            }
            assertEquals("ping", echoed.get(5, TimeUnit.SECONDS))
            assertEquals(0, lookups.get())
        }
    }

    @Test
    fun `plain http goes out in origin form without the proxy credentials`() {
        ServerSocket(0, 8, loopback).use { origin ->
            val head =
                CompletableFuture.supplyAsync {
                    origin.accept().use { peer ->
                        val reader = peer.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        peer.getOutputStream()
                            .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                        lines
                    }
                }
            GuardProxy.addressCheck = { RemoteUrlCheck(RemoteUrlVerdict.SAFE, listOf(loopback)) }
            ProxyClient(GuardProxy.url(ipv4Only = false)).use { client ->
                val status =
                    client.send(
                        "GET http://files.example:${origin.localPort}/a/b.mp4?sig=1 HTTP/1.1",
                        "Host: files.example\r\nProxy-Connection: keep-alive\r\n",
                    )
                assertEquals("HTTP/1.1 200 OK", status)
            }
            val lines = head.get(5, TimeUnit.SECONDS)
            assertEquals("GET /a/b.mp4?sig=1 HTTP/1.1", lines.first())
            assertTrue(lines.contains("Host: files.example"))
            assertTrue(lines.contains("Connection: close"))
            assertFalse(lines.any { it.startsWith("Proxy-", ignoreCase = true) })
        }
    }

    @Test
    fun `force ipv4 never dials an ipv6 address`() {
        val v6Only = InetAddress.getByName("::1")
        GuardProxy.addressCheck = { RemoteUrlCheck(RemoteUrlVerdict.SAFE, listOf(v6Only)) }
        ProxyClient(GuardProxy.url(ipv4Only = true)).use { client ->
            assertEquals("HTTP/1.1 502 Connect failed", client.send("CONNECT v6.example:443 HTTP/1.1"))
        }
    }

    @Test
    fun `the secret never reaches a log line`() {
        val url = GuardProxy.url(ipv4Only = false)
        val secret = URL(url).userInfo.substringAfter(':')
        assertFalse(GuardProxy.redact("--proxy $url").contains(secret))
    }
}
