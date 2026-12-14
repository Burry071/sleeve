package com.sleeve.app.util

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One GitHub release of yt-dlp: the zipapp asset and its checksum file. */
internal data class YtdlpRelease(
    val tag: String,
    val name: String,
    val binaryUrl: String,
    val checksumsUrl: String,
)

/** How a self-update attempt ended before the bookkeeping. */
internal sealed interface SelfUpdateResult {
    data class Installed(val tag: String, val name: String) : SelfUpdateResult

    data object UpToDate : SelfUpdateResult

    /** Engine work was running at swap time; the verified file was discarded. */
    data object Busy : SelfUpdateResult
}

/** The network side, swappable in tests. */
internal interface ReleaseSource {
    fun latest(apiUrl: String): String

    fun text(url: String): String

    fun download(url: String, into: File)
}

/**
 * Updates yt-dlp without holding the engine gate over the network: lookup, download and checks
 * run freely; only the final rename takes the gate.
 */
internal class YtdlpSelfUpdate(
    private val source: ReleaseSource,
    private val gate: EngineGate,
) {
    fun run(apiUrl: String, installedTag: String?, binary: File): SelfUpdateResult {
        val release =
            parseRelease(source.latest(apiUrl)) ?: throw IOException("unexpected release data")
        if (release.tag == installedTag && binary.isFile) return SelfUpdateResult.UpToDate
        val expected =
            expectedSha256(source.text(release.checksumsUrl))
                ?: throw IOException("no checksum for yt-dlp in this release")
        val dir = checkNotNull(binary.parentFile)
        dir.mkdirs()
        val staged = File(dir, "${binary.name}.download")
        try {
            staged.delete()
            source.download(release.binaryUrl, staged)
            val actual = sha256(staged)
            if (!actual.equals(expected, ignoreCase = true)) {
                throw IOException("checksum mismatch for the downloaded yt-dlp")
            }
            if (!looksLikeZipapp(staged)) throw IOException("downloaded yt-dlp is not a zipapp")
            val swapped =
                gate.trySwap {
                    if (!staged.renameTo(binary)) replaceBinary(staged, binary)
                    true
                }
            return if (swapped == true) {
                SelfUpdateResult.Installed(release.tag, release.name)
            } else {
                SelfUpdateResult.Busy
            }
        } finally {
            staged.delete()
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Puts [staged] at [binary] after a plain rename refused. A plain rename replaces an existing
         * file on Android and Linux but not on Windows (host-side tests). This moves the current
         * binary aside, renames the new one in, and puts the old one back if that fails, so a failed
         * update never leaves the engine without a binary. [rename] is a seam for tests.
         */
        internal fun replaceBinary(
            staged: File,
            binary: File,
            rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
        ) {
            val aside = File(checkNotNull(binary.parentFile), "${binary.name}.previous")
            aside.delete()
            if (binary.exists() && !rename(binary, aside)) {
                throw IOException("could not move yt-dlp into place")
            }
            if (!rename(staged, binary)) {
                if (aside.exists()) rename(aside, binary)
                throw IOException("could not move yt-dlp into place")
            }
            aside.delete()
        }

        fun parseRelease(body: String): YtdlpRelease? =
            runCatching {
                    val root = json.parseToJsonElement(body).jsonObject
                    val tag = root["tag_name"]!!.jsonPrimitive.content
                    val name = root["name"]?.jsonPrimitive?.content ?: tag
                    val assets = root["assets"]!!.jsonArray.map { it.jsonObject }
                    fun asset(named: String): String? =
                        assets
                            .firstOrNull { it["name"]?.jsonPrimitive?.content == named }
                            ?.get("browser_download_url")
                            ?.jsonPrimitive
                            ?.content
                            ?.takeIf { it.startsWith("https://") }
                    YtdlpRelease(
                        tag = tag,
                        name = name,
                        binaryUrl = asset("yt-dlp")!!,
                        checksumsUrl = asset("SHA2-256SUMS")!!,
                    )
                }
                .getOrNull()

        /** The SHA-256 listed for the plain `yt-dlp` asset in a SHA2-256SUMS file. */
        fun expectedSha256(sums: String, asset: String = "yt-dlp"): String? =
            sums.lineSequence()
                .map { it.trim().split(Regex("\\s+"), limit = 2) }
                .firstOrNull { it.size == 2 && it[1].removePrefix("*") == asset }
                ?.first()
                ?.lowercase()
                ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

        /** A Python zipapp: a #! line followed by a zip local file header. */
        fun looksLikeZipapp(file: File): Boolean {
            val head = ByteArray(512)
            val read = file.inputStream().use { it.read(head) }
            if (read < 4 || head[0] != '#'.code.toByte() || head[1] != '!'.code.toByte()) return false
            val newline = (0 until read).firstOrNull { head[it] == '\n'.code.toByte() } ?: return false
            val at = newline + 1
            return at + 4 <= read &&
                head[at] == 'P'.code.toByte() &&
                head[at + 1] == 'K'.code.toByte() &&
                head[at + 2] == 3.toByte() &&
                head[at + 3] == 4.toByte()
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
