package com.sleeve.app.download.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Reads http(s) `video` / `audio` / `source` URLs and iframe `src` values,
 * including same-origin frames. Cross-origin frame documents stay unread;
 * their network requests are still intercepted. `blob:` URLs are skipped
 * here because they are not a file the app can fetch.
 */
internal val BROWSER_PLAYER_PROBE_JS: String =
    """
    (function(){
      var out = [];
      function add(url, type) {
        if (!url || out.length >= 40) return;
        var u = String(url);
        if (u.indexOf('http://') !== 0 && u.indexOf('https://') !== 0) return;
        out.push({url: u, type: type ? String(type) : ''});
      }
      function walk(doc) {
        if (!doc) return;
        var nodes;
        try { nodes = doc.querySelectorAll('video,audio,source,iframe'); }
        catch (e) { return; }
        for (var i = 0; i < nodes.length; i++) {
          var el = nodes[i];
          var tag = (el.tagName || '').toUpperCase();
          if (tag === 'IFRAME') {
            add(el.src || el.getAttribute('src') || '', '');
            try { walk(el.contentDocument); } catch (e2) {}
          } else {
            add(
              el.currentSrc || el.src || el.getAttribute('src') || '',
              el.type || el.getAttribute('type') || ''
            );
          }
        }
      }
      try { walk(document); } catch (e3) {}
      return out;
    })()
    """.trimIndent()

private const val MAX_PROBE_PAYLOAD_CHARS = 100_000
private const val MAX_PROBE_HITS = 40

private val probeJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class ProbeHit(
    val url: String = "",
    val type: String = "",
)

/**
 * Turns a player-probe payload into download offers. Unsafe and `blob:` URLs
 * drop out through the same checks as intercepted requests.
 */
internal fun capturesFromPlayerProbe(
    payload: String?,
    pageUrl: String = "",
    userAgent: String = "",
    detectedAtMs: Long = System.currentTimeMillis(),
): List<StreamCapture> {
    val text = unwrapProbePayload(payload) ?: return emptyList()
    val hits =
        runCatching {
                probeJson.decodeFromString(ListSerializer(ProbeHit.serializer()), text)
            }
            .getOrNull() ?: return emptyList()
    val found = LinkedHashMap<String, StreamCapture>()
    for (hit in hits) {
        if (found.size >= MAX_PROBE_HITS) break
        val captures =
            capturesForBrowserRequest(
                url = hit.url,
                responseContentType = hit.type.ifBlank { null },
                pageUrl = pageUrl,
                userAgent = userAgent,
                detectedAtMs = detectedAtMs,
            )
        for (capture in captures) {
            if (found.size >= MAX_PROBE_HITS) break
            val key = StreamCaptureRanker.normalizeUrlKey(capture.url)
            if (!found.containsKey(key)) found[key] = capture
        }
    }
    return found.values.toList()
}

private fun unwrapProbePayload(payload: String?): String? {
    val trimmed = payload?.trim()?.removePrefix("\uFEFF") ?: return null
    if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
    if (trimmed.length > MAX_PROBE_PAYLOAD_CHARS) return null
    if (trimmed.startsWith("[")) return trimmed
    if (!trimmed.startsWith("\"")) return null
    val inner =
        runCatching { probeJson.decodeFromString(String.serializer(), trimmed) }.getOrNull()
            ?: return null
    val again = inner.trim()
    if (again.length > MAX_PROBE_PAYLOAD_CHARS || !again.startsWith("[")) return null
    return again
}
