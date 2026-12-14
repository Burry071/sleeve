package com.sleeve.app.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real /releases list as of v2.2.2 with the next tag added the way the release job
 * publishes it (three APKs and SHA256SUMS).
 */
class NextReleaseUpdateTest {
    private val next = "v2.3.0"
    private val base = "https://github.com/Burry071/sleeve/releases/download/$next/"

    private fun load(name: String): List<JsonObject> =
        Json.parseToJsonElement(
                checkNotNull(javaClass.classLoader?.getResourceAsStream("github/$name")) {
                        "missing test resource github/$name"
                    }
                    .use { it.readBytes().decodeToString() }
            )
            .jsonArray
            .map { it.jsonObject }

    private val published = load("releases-list-v2.2.2.json")

    private fun asset(name: String, digestByte: String) =
        """{"name":"$name","browser_download_url":"$base$name","digest":"sha256:${digestByte.repeat(32)}"}"""

    private val nextRelease =
        Json.parseToJsonElement(
                """
                {"tag_name":"$next","draft":false,"prerelease":false,"assets":[
                  ${asset("SHA256SUMS", "00")},
                  ${asset("Sleeve-arm64-release.apk", "aa")},
                  ${asset("Sleeve-generic-release.apk", "cc")},
                  ${asset("Sleeve-x86_64-release.apk", "bb")}
                ]}
                """
            )
            .jsonObject

    private val withNext = listOf(nextRelease) + published

    @Test
    fun theRealListStillPicksV222() {
        val pick = AppUpdateManager.selectUpdate(published, listOf("arm64-v8a"), STABLE)!!
        assertEquals("2.2.2", pick.tag)
        assertEquals(
            "https://github.com/Burry071/sleeve/releases/download/v2.2.2/Sleeve-arm64-release.apk",
            pick.apkUrl,
        )
    }

    @Test
    fun thePublishedAssetNamesAreTheOnesTheAppAsksFor() {
        val names = published.first()["assets"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        for (abis in listOf(listOf("arm64-v8a"), listOf("x86_64"), emptyList())) {
            assertTrue(names.contains(AppUpdateManager.assetNameFor(abis)))
        }
    }

    @Test
    fun aPhoneOnV222IsOfferedTheNextTagForItsAbi() {
        val cases =
            listOf(
                Triple(listOf("arm64-v8a", "armeabi-v7a", "armeabi"), "Sleeve-arm64-release.apk", "aa"),
                Triple(listOf("x86_64", "x86"), "Sleeve-x86_64-release.apk", "bb"),
                Triple(listOf("armeabi-v7a"), "Sleeve-generic-release.apk", "cc"),
            )
        for ((abis, file, byte) in cases) {
            for (channel in listOf(STABLE, PRE_RELEASE)) {
                val pick = AppUpdateManager.selectUpdate(withNext, abis, channel)!!
                assertEquals("2.3.0", pick.tag)
                assertEquals(base + file, pick.apkUrl)
                assertEquals(byte.repeat(32), pick.digest)
            }
        }
        assertTrue(AppUpdateManager.isNewer("2.3.0", "2.2.2"))
        assertFalse(AppUpdateManager.isNewer("2.3.0", "2.3.0"))
    }

    @Test
    fun theDownloadedFileNameStaysInsideTheUpdatesFolder() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        assertEquals("Sleeve-2.3.0-release.apk", AppUpdateManager.apkFileForVersion(dir, "2.3.0")!!.name)
        dir.deleteRecursively()
    }
}
