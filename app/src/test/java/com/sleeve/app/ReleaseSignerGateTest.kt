package com.sleeve.app

import com.sleeve.app.util.RELEASE_CERT_SHA256
import com.sleeve.app.util.SignerState
import com.sleeve.app.util.UpdateVerifier
import com.sleeve.app.util.classifySigners
import com.sleeve.app.util.matchesPinnedCert
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseSignerGateTest {
    private val pinned = "2d5fd54b83c2b24d5fc267b8d082c936c44fd113db4267eb1c2f573a36adcad3"
    private val other = "0f".repeat(32)
    private val older = "a1".repeat(32)

    @Test
    fun `a digest equal to the pin matches`() {
        assertTrue(matchesPinnedCert(setOf(pinned), pinned))
    }

    @Test
    fun `the match ignores hex case`() {
        assertTrue(matchesPinnedCert(setOf(pinned.uppercase()), pinned))
    }

    @Test
    fun `a different digest does not match`() {
        assertFalse(matchesPinnedCert(setOf(other), pinned))
    }

    @Test
    fun `a digest that only starts like the pin does not match`() {
        assertFalse(matchesPinnedCert(setOf(pinned.dropLast(1) + "4"), pinned))
        assertFalse(matchesPinnedCert(setOf(pinned.take(32)), pinned))
    }

    @Test
    fun `no digests and a blank pin both match nothing`() {
        assertFalse(matchesPinnedCert(emptySet(), pinned))
        assertFalse(matchesPinnedCert(setOf(pinned), ""))
        assertFalse(matchesPinnedCert(setOf(""), ""))
    }

    @Test
    fun `an app signed with the pinned key is official`() {
        assertEquals(SignerState.Official, classifySigners(setOf(pinned), setOf(pinned), pinned))
    }

    @Test
    fun `an app signed with another key is not official`() {
        assertEquals(SignerState.NotOfficial, classifySigners(setOf(other), setOf(other), pinned))
    }

    @Test
    fun `a rotated app whose lineage contains the pinned key is official`() {
        assertEquals(
            SignerState.Official,
            classifySigners(current = setOf(other), history = setOf(pinned, other), pinned = pinned),
        )
    }

    @Test
    fun `a lineage that never contained the pinned key is not official`() {
        assertEquals(
            SignerState.NotOfficial,
            classifySigners(current = setOf(other), history = setOf(older, other), pinned = pinned),
        )
    }

    @Test
    fun `a multi-signer app is judged on its current signers only`() {
        assertEquals(
            SignerState.Official,
            classifySigners(current = setOf(pinned, other), history = null, pinned = pinned),
        )
        assertEquals(
            SignerState.NotOfficial,
            classifySigners(current = setOf(other, older), history = null, pinned = pinned),
        )
    }

    @Test
    fun `an app with no readable signer is unknown, never official`() {
        assertEquals(SignerState.Unreadable, classifySigners(null, null, pinned))
        assertEquals(SignerState.Unreadable, classifySigners(emptySet(), setOf(pinned), pinned))
    }

    @Test
    fun `an unconfigured pin never makes a build official`() {
        assertEquals(SignerState.NotOfficial, classifySigners(setOf(pinned), setOf(pinned), ""))
    }

    @Test
    fun `only an official build may download and the other states say why`() {
        assertNull(UpdateVerifier.blockedMessage(SignerState.Official))
        assertNotNull(UpdateVerifier.blockedMessage(SignerState.NotOfficial))
        assertTrue(UpdateVerifier.blockedMessage(SignerState.Unreadable)!!.contains("Cannot read"))
        assertTrue(
            UpdateVerifier.blockedMessage(SignerState.NotOfficial)!!
                .contains("official Sleeve release key")
        )
    }

    @Test
    fun `the compiled pin is the newest published certificate in the release record`() {
        assertTrue(RELEASE_CERT_SHA256.matches(Regex("[0-9a-f]{64}")))
        val record =
            Json.parseToJsonElement(File("../release-record.json").readText()).jsonObject
        val newest =
            record["releases"]!!
                .jsonArray
                .map { it.jsonObject }
                .last { it["published"]?.jsonPrimitive?.content == "true" }
        assertEquals(newest["cert_sha256"]!!.jsonPrimitive.content, RELEASE_CERT_SHA256)
    }

    @Test
    fun `the update download entry points check the signer before any network call`() {
        val source = sourceOf("util/AppUpdateManager.kt")
        for (entry in listOf("fun startDownload(", "suspend fun download(")) {
            val body = source.substringAfter(entry)
            val gate = body.indexOf("UpdateVerifier.downloadBlockedReason(context)")
            val network = body.indexOf("openConnection()").let { if (it < 0) Int.MAX_VALUE else it }
            val service = body.indexOf("startForegroundService").let { if (it < 0) Int.MAX_VALUE else it }
            assertTrue("$entry has no signer gate", gate >= 0)
            assertTrue("$entry gates after it starts work", gate < minOf(network, service))
        }
    }
}
