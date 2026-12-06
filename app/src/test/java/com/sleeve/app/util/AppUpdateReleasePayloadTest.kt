package com.sleeve.app.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The update check against what GitHub really returned for Burry071/sleeve.
 *
 * `release-latest-v2.2.0.json` is the verbatim /releases/latest response for
 * v2.2.0. `releases-list-compact.json` is the /releases?per_page=30 list the app
 * actually requests, reduced to the fields the updater reads.
 */
class AppUpdateReleasePayloadTest {
    private val latest: JsonObject = load("release-latest-v2.2.0.json").jsonObject
    private val list: List<JsonObject> = load("releases-list-compact.json").jsonArray.map { it.jsonObject }

    private val arm64Digest = "0e0de60198eb9be821e342b683d943cc0e9eec92c346960cd56495e8ab5ee346"
    private val x86Digest = "cfdfbf7a7f30f7528ce9127493ddaa62176d17760c50d3c4a54f74404fd9256f"
    private val genericDigest = "956bb6480c1cfb7ac843575dbd0a776d1fbadaca7f74080bfabd15db4c04a254"
    private val base = "https://github.com/Burry071/sleeve/releases/download/v2.2.0/"

    private fun load(name: String) =
        Json.parseToJsonElement(
            checkNotNull(javaClass.classLoader?.getResourceAsStream("github/$name")) {
                    "missing test resource github/$name"
                }
                .use { it.readBytes().decodeToString() }
        )

    private fun select(
        releases: List<JsonObject>,
        abis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
        channel: Int = STABLE,
    ) = AppUpdateManager.selectUpdate(releases, abis, channel)

    /** [list] with one asset's digest replaced by [digest]. */
    private fun withDigest(tag: String, assetName: String, digest: kotlinx.serialization.json.JsonElement) =
        list.map { release ->
            if (release["tag_name"]?.jsonPrimitive?.content != tag) return@map release
            buildJsonObject {
                release.forEach { (key, value) ->
                    if (key != "assets") put(key, value)
                }
                put(
                    "assets",
                    JsonArray(
                        release["assets"]!!.jsonArray.map { asset ->
                            if (asset.jsonObject["name"]?.jsonPrimitive?.content != assetName) {
                                asset
                            } else {
                                buildJsonObject {
                                    asset.jsonObject.forEach { (k, v) ->
                                        if (k != "digest") put(k, v)
                                    }
                                    put("digest", digest)
                                }
                            }
                        }
                    ),
                )
            }
        }

    // /releases/latest, verbatim

    @Test
    fun theLatestReleaseIsV220AndItsTagIsAcceptedAsVersion220() {
        assertEquals("v2.2.0", latest["tag_name"]?.jsonPrimitive?.content)
        assertEquals("2.2.0", AppUpdateManager.sanitizeReleaseTag("v2.2.0"))
        assertEquals("false", latest["draft"]?.jsonPrimitive?.content)
        assertEquals("false", latest["prerelease"]?.jsonPrimitive?.content)
    }

    @Test
    fun latestPayloadOffersTheArm64ApkWithItsPublishedDigestToAnArm64Device() {
        val pick = select(listOf(latest))
        assertNotNull(pick)
        assertEquals("2.2.0", pick!!.tag)
        assertEquals(base + "Sleeve-arm64-release.apk", pick.apkUrl)
        assertEquals(arm64Digest, pick.digest)
    }

    @Test
    fun latestPayloadOffersTheX86_64ApkToAnX86_64Device() {
        val pick = select(listOf(latest), abis = listOf("x86_64", "x86"))!!
        assertEquals(base + "Sleeve-x86_64-release.apk", pick.apkUrl)
        assertEquals(x86Digest, pick.digest)
    }

    @Test
    fun devicesWithoutASplitApkGetTheUniversalOneAndItsOwnDigest() {
        // The release has no armeabi-v7a or x86 split, so those fall back.
        for (abis in listOf(listOf("armeabi-v7a", "armeabi"), listOf("x86"), emptyList())) {
            val pick = select(listOf(latest), abis = abis)!!
            assertEquals(base + "Sleeve-generic-release.apk", pick.apkUrl)
            assertEquals(genericDigest, pick.digest)
        }
    }

    @Test
    fun theAssetNamesTheAppLooksForExistInTheRealRelease() {
        val names = latest["assets"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue(
            names.containsAll(
                listOf(
                    AppUpdateManager.assetNameFor(listOf("arm64-v8a")),
                    AppUpdateManager.assetNameFor(listOf("x86_64")),
                    AppUpdateManager.assetNameFor(emptyList()),
                )
            )
        )
    }

    @Test
    fun everyAssetDigestOnTheRealReleaseIsUnderstoodByTheParser() {
        for (asset in latest["assets"]!!.jsonArray.map { it.jsonObject }) {
            val raw = asset["digest"]?.jsonPrimitive?.content
            assertTrue("${asset["name"]}: $raw", parsePublishedDigest(raw) is PublishedDigest.Sha256)
        }
    }

    // Version comparison against the real tag

    @Test
    fun v220IsNewerThanEveryEarlierShippedVersionAndNotThanItself() {
        for (installed in listOf("2.1.2", "2.1.1", "2.1.0", "2.1.0-rc.1", "2.0.0-beta.11")) {
            assertTrue(installed, AppUpdateManager.isNewer("v2.2.0", installed))
        }
        assertFalse(AppUpdateManager.isNewer("v2.2.0", "2.2.0"))
        // Debug and F-Droid builds append a suffix to the same release.
        assertFalse(AppUpdateManager.isNewer("v2.2.0", "2.2.0-debug"))
        assertFalse(AppUpdateManager.isNewer("v2.2.0", "2.2.0-(F-Droid)"))
    }

    // /releases?per_page=30, the list the app requests

    @Test
    fun theStableChannelPicksV220FromTheRealList() {
        val pick = select(list)!!
        assertEquals("2.2.0", pick.tag)
        assertEquals(arm64Digest, pick.digest)
    }

    @Test
    fun theStableChannelNeverPicksAPrereleaseWhicheverReleasesAreNewest() {
        val prereleaseTags =
            list
                .filter { it["prerelease"]?.jsonPrimitive?.content == "true" }
                .map { AppUpdateManager.sanitizeReleaseTag(it["tag_name"]!!.jsonPrimitive.content) }
                .toSet()
        assertTrue("the real list should contain a prerelease", prereleaseTags.isNotEmpty())
        // Drop the newest releases one at a time so each older release gets its turn.
        for (skip in list.indices) {
            val pick = select(list.drop(skip)) ?: continue
            assertFalse(pick.tag, pick.tag in prereleaseTags)
        }
        assertEquals("2.1.2", select(list.filter { it["tag_name"]?.jsonPrimitive?.content != "v2.2.0" })!!.tag)
    }

    @Test
    fun theBetaChannelAlsoPicksTheNewestRelease() {
        assertEquals("2.2.0", select(list, channel = PRE_RELEASE)!!.tag)
    }

    @Test
    fun aDeviceOnV212IsOfferedV220AndADeviceOnV220IsNot() {
        val pick = select(list)!!
        assertTrue(AppUpdateManager.isNewer(pick.tag, "2.1.2"))
        assertFalse(AppUpdateManager.isNewer(pick.tag, "2.2.0"))
    }

    @Test
    fun everyReleaseInTheRealListParsesWithoutErrorsOnEveryAbi() {
        // One unreadable release anywhere in the list must not fail the check.
        val unusable = mutableListOf<String>()
        for (abis in listOf(listOf("arm64-v8a"), listOf("x86_64"), emptyList<String>())) {
            for (release in list) {
                val tag = release["tag_name"]!!.jsonPrimitive.content
                if (select(listOf(release), abis = abis, channel = PRE_RELEASE) == null) unusable += tag
            }
        }
        // v2.0.0-beta.1 shipped a differently named universal APK, so it offers nothing.
        assertEquals(List(3) { "v2.0.0-beta.1" }, unusable)
    }

    // Digest handling

    @Test
    fun aNullDigestOnAnOldReleaseDoesNotFailTheScan() {
        val patched = withDigest("v2.1.1", "Sleeve-arm64-release.apk", JsonNull)
        assertEquals("2.2.0", select(patched)!!.tag)
    }

    @Test
    fun anUnreadableDigestOnAnOldReleaseDoesNotFailTheScan() {
        val patched = withDigest("v2.1.0", "Sleeve-arm64-release.apk", JsonPrimitive("md5:abc"))
        assertEquals("2.2.0", select(patched)!!.tag)
    }

    @Test
    fun aNullDigestOnTheChosenReleaseMeansNoPublishedDigestNotAFailure() {
        val patched = withDigest("v2.2.0", "Sleeve-arm64-release.apk", JsonNull)
        val pick = select(patched)!!
        assertEquals("2.2.0", pick.tag)
        assertNull(pick.digest)
    }

    @Test
    fun anUnreadableDigestOnTheChosenReleaseFailsClosed() {
        val patched = withDigest("v2.2.0", "Sleeve-arm64-release.apk", JsonPrimitive("md5:abc"))
        try {
            select(patched)
            fail("a digest this build cannot check must stop the update")
        } catch (expected: IllegalStateException) {
            assertEquals("Unsupported update digest", expected.message)
        }
    }

    @Test
    fun draftsAndTagsThatAreNotVersionsAreSkipped() {
        val junk: JsonArray =
            buildJsonArray {
                add(buildJsonObject {
                    put("tag_name", JsonPrimitive("v9.9.9"))
                    put("draft", JsonPrimitive(true))
                    put("prerelease", JsonPrimitive(false))
                    put("assets", latest["assets"]!!)
                })
                add(buildJsonObject {
                    put("tag_name", JsonPrimitive("nightly"))
                    put("draft", JsonPrimitive(false))
                    put("prerelease", JsonPrimitive(false))
                    put("assets", latest["assets"]!!)
                })
                add(buildJsonObject {
                    put("tag_name", JsonNull)
                    put("draft", JsonNull)
                    put("prerelease", JsonNull)
                    put("assets", latest["assets"]!!)
                })
            }
        assertNull(select(junk.map { it.jsonObject }))
        assertEquals("2.2.0", select(junk.map { it.jsonObject } + latest)!!.tag)
    }

    // Auto-check default

    @Test
    fun automaticUpdateChecksAreOnUnlessTheUserTurnedThemOff() {
        // A missing entry reads as false, which silently disabled the foreground
        // check for every user who never opened the Update page.
        assertEquals(true, BooleanPreferenceDefaults[AUTO_UPDATE])
    }
}
