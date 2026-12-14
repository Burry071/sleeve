package com.sleeve.app.download.engine

import com.sleeve.app.App
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.copyCapped
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * EasyList and EasyPrivacy host rules for the in-app browser. A gzip copy ships in
 * assets/adblock_hosts.bin (built by scripts/gen_adblock_hosts.py, not named .gz because aapt
 * unpacks those). Update lists replaces it only when the user taps it. The rules are parsed once,
 * off the caller's thread, the first time the browser asks.
 *
 * Only rules that can be applied exactly are kept: `||host^` with no options, and
 * `||host^$third-party`, which only blocks requests made from another site.
 */
object AdFilterLists {
    val SOURCES =
        listOf(
            "easylist.txt" to "https://easylist.to/easylist/easylist.txt",
            "easyprivacy.txt" to "https://easylist.to/easylist/easyprivacy.txt",
        )
    private const val MAX_LIST_BYTES = 8L * 1024 * 1024
    private const val BUNDLED_ASSET = "adblock_hosts.bin"
    private val THIRD_PARTY = setOf("third-party", "3p")

    class Rules(val blocked: Set<String>, val thirdParty: Set<String>, val allowed: Set<String>) {
        val size: Int
            get() = blocked.size + thirdParty.size

        /**
         * True when a request to [host] should be dropped. [pageHost] is the site the page
         * belongs to; third-party rules apply only when the request goes to another site.
         * Without a page host the request counts as third-party.
         */
        fun blocks(host: String, pageHost: String? = null): Boolean {
            var h = host.trim().lowercase().trimEnd('.')
            if (h.isEmpty()) return false
            val crossSite = pageHost.isNullOrBlank() || siteOf(h) != siteOf(pageHost)
            var hit = false
            while (true) {
                if (h in allowed) return false
                if (h in blocked || (crossSite && h in thirdParty)) hit = true
                val dot = h.indexOf('.')
                if (dot < 0) break
                h = h.substring(dot + 1)
            }
            return hit
        }
    }

    /**
     * The registrable part of a host, close enough for first- versus third-party: the last two
     * labels, or three under a short second-level label such as co.uk or com.pk.
     */
    internal fun siteOf(host: String): String {
        val labels = host.trim().lowercase().trimEnd('.').split('.')
        if (labels.size <= 2) return labels.joinToString(".")
        val keep = if (labels.last().length == 2 && labels[labels.size - 2].length <= 3) 3 else 2
        return labels.takeLast(keep).joinToString(".")
    }

    /** `||host^` rules from raw filter lists; see the class note for which options are kept. */
    fun parse(lines: Sequence<String>): Rules {
        val blocked = HashSet<String>()
        val thirdParty = HashSet<String>()
        val allowed = HashSet<String>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line[0] == '!' || line[0] == '[' || "#" in line) continue
            val exception = line.startsWith("@@")
            val body = if (exception) line.substring(2) else line
            if (!body.startsWith("||")) continue
            val options =
                body.substringAfter('$', "").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val host = body.substring(2).substringBefore('$').removeSuffix("^|").removeSuffix("^").lowercase()
            if (host.isEmpty() || host.any { it in "/*^:|" }) continue
            if (exception) {
                // Widening an exception only lets more through, which never breaks a page.
                if (options.none { it.startsWith("domain=") || it == "badfilter" }) allowed += host
                continue
            }
            val limits = options.filter { it != "important" }
            when {
                limits.isEmpty() -> blocked += host
                limits.all { it in THIRD_PARTY } -> thirdParty += host
            }
        }
        thirdParty -= blocked
        return Rules(blocked, thirdParty, allowed)
    }

    @Volatile private var loaded: Rules? = null
    private val loadStarted = AtomicBoolean(false)

    private fun dir(): File = File(App.context.filesDir, "adblock")

    /** Null until the lists are parsed. Only the first call starts the parse; a failure is kept. */
    fun rulesOrNull(): Rules? {
        loaded?.let { return it }
        if (loadStarted.compareAndSet(false, true)) {
            Thread { loaded = readFromDisk() }.apply { isDaemon = true }.start()
        }
        return null
    }

    private fun readFromDisk(): Rules? =
        loadRules(
            downloaded = SOURCES.map { File(dir(), it.first) },
            bundled = { App.context.assets.open(BUNDLED_ASSET) },
        )

    /** Fresh lists win once the user has fetched them; until then the release's copy is used. */
    internal fun loadRules(downloaded: List<File>, bundled: () -> InputStream): Rules? {
        val files = downloaded.filter { it.isFile }
        if (files.isNotEmpty()) {
            return files
                .map { file -> file.bufferedReader().useLines { parse(it) } }
                .reduce { a, b ->
                    Rules(a.blocked + b.blocked, (a.thirdParty + b.thirdParty) - (a.blocked + b.blocked), a.allowed + b.allowed)
                }
        }
        return runCatching { GZIPInputStream(bundled()).bufferedReader().useLines { parseCompact(it) } }
            .getOrNull()
    }

    /** The bundled format: one host per line, third-party-only hosts prefixed with |, exceptions with @@. */
    internal fun parseCompact(lines: Sequence<String>): Rules {
        val blocked = HashSet<String>(131_072)
        val thirdParty = HashSet<String>()
        val allowed = HashSet<String>()
        for (line in lines) {
            when {
                line.isEmpty() -> Unit
                line.startsWith("@@") -> allowed += line.substring(2)
                line.startsWith("|") -> thirdParty += line.substring(1)
                else -> blocked += line
            }
        }
        return Rules(blocked, thirdParty, allowed)
    }

    fun lastUpdated(): Long = SOURCES.maxOfOrNull { File(dir(), it.first).lastModified() } ?: 0L

    /** Downloads both lists over https and swaps them in; returns the number of host rules. */
    fun update(): Result<Int> = runCatching {
        replaceLists(dir()) { url, target -> download(url, target) }
        val rules = readFromDisk() ?: error("lists missing")
        loaded = rules
        rules.size
    }

    /**
     * Fetches every list into a staging file and only then moves them all into place, so a
     * failed list leaves the previous copies (or the bundled table) in use.
     */
    internal fun replaceLists(dir: File, fetch: (url: String, target: File) -> Unit) {
        dir.mkdirs()
        val staged = SOURCES.map { (name, url) -> Triple(File(dir, "$name.download"), File(dir, name), url) }
        try {
            staged.forEach { (tmp, _, url) -> fetch(url, tmp) }
            staged.forEach { (tmp, target, _) -> check(tmp.renameTo(target)) { "could not save ${target.name}" } }
        } finally {
            staged.forEach { (tmp, _, _) -> tmp.delete() }
        }
    }

    private fun download(url: String, target: File) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        try {
            check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    input.copyCapped(out, MAX_LIST_BYTES, "list too large")
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}

/** Sites where the user turned the blocker off, by host. Saved across launches. */
object AdBlockSites {
    private const val KEY = "adblock_off_sites"

    fun isOff(host: String): Boolean = host.lowercase() in read()

    fun setOff(host: String, off: Boolean) {
        val h = host.lowercase().ifBlank { return }
        val sites = read().toMutableSet()
        if (off) sites += h else sites -= h
        PreferenceUtil.encodeStringSet(KEY, sites)
    }

    private fun read(): Set<String> = PreferenceUtil.decodeStringSet(KEY)
}
