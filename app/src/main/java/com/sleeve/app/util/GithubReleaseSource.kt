package com.sleeve.app.util

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Plain https reads with timeouts and a size cap. */
internal object GithubReleaseSource : ReleaseSource {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_TEXT_BYTES = 1 shl 20
    private const val MAX_BINARY_BYTES = 64L shl 20

    override fun latest(apiUrl: String): String = text(apiUrl)

    override fun text(url: String): String =
        open(url).useBody { input ->
            val out = ByteArrayOutputStream()
            input.copyCapped(out, MAX_TEXT_BYTES.toLong(), "response too large")
            out.toByteArray().decodeToString()
        }

    override fun download(url: String, into: File) {
        open(url).useBody { input ->
            into.outputStream().use { out ->
                input.copyCapped(out, MAX_BINARY_BYTES, "download too large")
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        require(url.startsWith("https://")) { "https only" }
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        }
    }

    private inline fun <T> HttpURLConnection.useBody(block: (InputStream) -> T): T =
        try {
            if (responseCode !in 200..299) throw IOException("HTTP $responseCode")
            inputStream.use(block)
        } finally {
            disconnect()
        }
}
