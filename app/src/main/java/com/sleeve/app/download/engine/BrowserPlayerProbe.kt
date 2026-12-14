package com.sleeve.app.download.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Reads http(s) `video` / `audio` / `source` URLs and iframe `src` values,
 * including same-origin frames. Cross-origin frame documents stay unread;
 * their network requests are still intercepted. `blob:` URLs are skipped
 * here because they are not a file the app can fetch. One `{type:"player"}`
 * entry with no URL marks a page that has a media element or a fullscreen-capable
 * iframe, so the browser can say "Press Play" even when nothing is downloadable yet.
 */
internal val BROWSER_PLAYER_PROBE_JS: String =
    """
    (function(){
      var out = [];
      var player = false;
      function markPlayer() {
        if (player) return;
        player = true;
        out.push({url: '', type: 'player'});
      }
      function add(url, type) {
        if (!url || out.length >= 40) return;
        var u = String(url);
        if (u.indexOf('http://') !== 0 && u.indexOf('https://') !== 0) return;
        out.push({url: u, type: type ? String(type) : ''});
      }
      // A frame the user cannot see (zero size, display:none, hidden) is not a player.
      function shown(el) {
        try {
          // Content size: the default 2px frame border must not make a 0x0 or 1x1 frame count.
          var w = el.clientWidth, h = el.clientHeight;
          if (w === undefined || h === undefined) {
            var box = el.getBoundingClientRect();
            w = box.width; h = box.height;
          }
          if (w < 2 || h < 2) return false;
          var style = (el.ownerDocument.defaultView || window).getComputedStyle(el);
          return style.display !== 'none' && style.visibility !== 'hidden';
        } catch (e) { return true; }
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
            if (!shown(el)) continue;
            var allow = (el.getAttribute('allow') || '').toLowerCase();
            if (el.hasAttribute('allowfullscreen') || allow.indexOf('fullscreen') >= 0) {
              markPlayer();
            }
            add(el.src || el.getAttribute('src') || '', '');
            try { walk(el.contentDocument); } catch (e2) {}
          } else {
            if (tag === 'VIDEO' || tag === 'AUDIO') markPlayer();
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

/** Briefly set as document.title by [BROWSER_PAGE_WATCH_JS]; never shown or saved. */
internal const val PLAYBACK_SIGNAL_TITLE = "\u2063sleeve:play"
internal const val MEDIA_SIGNAL_TITLE = "\u2063sleeve:media"

internal enum class PageSignal { PLAYBACK, NEW_MEDIA }

internal fun pageSignalOf(title: String?): PageSignal? =
    when (title) {
        PLAYBACK_SIGNAL_TITLE -> PageSignal.PLAYBACK
        MEDIA_SIGNAL_TITLE -> PageSignal.NEW_MEDIA
        else -> null
    }

/**
 * Installs once per document. Tells the app when the user starts playback or
 * the page adds a player, without a JS bridge: the title flips to a marker
 * that onReceivedTitle reads, then goes back. Debounced and capped at 8
 * signals, so an ad carousel cannot keep it busy.
 */
internal val BROWSER_PAGE_WATCH_JS: String =
    """
    (function(){
      if (window.__sleeveWatch) return;
      window.__sleeveWatch = true;
      var PLAY = '\u2063sleeve:play', MEDIA = '\u2063sleeve:media';
      var sent = 0, busy = false, pending = {};
      function flip(marker) {
        if (busy) { setTimeout(function(){ flip(marker); }, 80); return; }
        busy = true;
        var real = document.title;
        document.title = marker;
        setTimeout(function(){
          if (document.title === marker) document.title = real;
          busy = false;
        }, 50);
      }
      function signal(marker) {
        if (sent >= 8 || pending[marker]) return;
        pending[marker] = true;
        setTimeout(function(){
          pending[marker] = false;
          if (sent >= 8) return;
          sent++;
          flip(marker);
        }, 500);
      }
      document.addEventListener('play', function(){ signal(PLAY); }, true);
      document.addEventListener('playing', function(){ signal(PLAY); }, true);
      var MEDIA_TAGS = {IFRAME: 1, VIDEO: 1, AUDIO: 1, SOURCE: 1};
      function isMedia(n) { return !!(n && n.tagName && MEDIA_TAGS[n.tagName.toUpperCase()]); }
      function hasMedia(nodes) {
        for (var i = 0; i < nodes.length; i++) {
          var n = nodes[i];
          if (isMedia(n)) return true;
          if (n.querySelector && n.querySelector('iframe,video,audio,source')) return true;
        }
        return false;
      }
      try {
        new MutationObserver(function(list){
          for (var i = 0; i < list.length; i++) {
            var m = list[i];
            if (m.type === 'attributes' ? isMedia(m.target) : hasMedia(m.addedNodes)) {
              signal(MEDIA);
              return;
            }
          }
        }).observe(document.documentElement || document, {
          childList: true, subtree: true, attributes: true, attributeFilter: ['src']
        });
      } catch (e) {}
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
    val found = LinkedHashMap<String, StreamCapture>()
    for (hit in probeHits(payload)) {
        if (hit.url.isBlank()) continue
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

/** True when the probe saw a video, audio or player iframe on the page. */
internal fun probeFoundPlayer(payload: String?): Boolean =
    probeHits(payload).any { it.url.isBlank() && it.type == "player" }

private fun probeHits(payload: String?): List<ProbeHit> {
    val text = unwrapProbePayload(payload) ?: return emptyList()
    return runCatching { probeJson.decodeFromString(ListSerializer(ProbeHit.serializer()), text) }
        .getOrNull()
        .orEmpty()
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
