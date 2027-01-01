"""Spotify metadata resolver for Sleeve — zero-credentials first.

Reverse-engineered public surfaces, tried in order:
  1. open.spotify.com/embed/... page: the __NEXT_DATA__ JSON carries the
     full entity (name + trackList with artists/durations) — no auth.
  2. The anonymous session token embedded in the embed page
     (props.pageProps.state.settings.session.accessToken), used against
     api.spotify.com v1 endpoints; falls back to the embed on 403/404.
  3. Client credentials (spotDL pattern) — optional, for users who pasted
     their own pair; the bundled shared pair is heavily rate-limited.

Spotify is used for METADATA ONLY (spotDL pattern); audio is always
fetched from YouTube via yt-dlp. No DRM is touched.

Public surface (JSON strings, like sleeve_engine):
    resolve(url, client_id, client_secret) ->
        '{"ok": true, "kind": "...", "title": ..., "tracks":
         [{"title", "artist", "album", "durationMs", "isrc", "cover",
           "trackNumber", "trackId"}]}'

urllib only, so it runs on Chaquopy as-is.
"""

import concurrent.futures
import datetime
import email.utils
import json
import os
import random
import re
import socket
import tempfile
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request

MAX_TRACKS = 1000
_SPCLIENT_PLAYLIST_URL = "https://spclient.wg.spotify.com/playlist/v2/playlist/%s?format=json"
_EMBED_TRACK_URL = "https://open.spotify.com/embed/track/%s"
_URI_CACHE_TTL_S = 30 * 24 * 3600
_URI_WORKERS = 4
_TIMEOUT = 15
_PATHFINDER_ENABLED = True
spotify_resolver_mode = "v251"
_PATHFINDER_URL = "https://api-partner.spotify.com/pathfinder/v1/query"
_PATHFINDER_LIMIT = 200
_RESOLVE_DEADLINE_S = 60.0
_TOKEN_REFRESH_BUFFER_S = 60.0
_HEAL_COOLDOWN_S = 6 * 3600
_PATHFINDER_HASHES = (
    "5c94045b048151be305a86df3e5c339309cbe07082e2f7975dbf14b055b06e6b",
    "8964e8eafb21aa992a7d951d256d83285c04be2105d209262901de70cb97584a",
    "86dde7b9d9356e2369414647cf6950cfed96e778e129cfdfc99aea6c1613b3b0",
    "a65e12194ed5fc443a1cdebed5fabe33ca5b07b987185d63c72483867ad13cb4",
    "346811f856fb0b7e4f6c59f8ebea78dd081c6e2fb01b77c954b26259d5fc6763",
)
_UA = (
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
)
_DESKTOP_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
_URL_RE = re.compile(r"(track|album|playlist)[/:]([A-Za-z0-9]+)")
_NEXT_DATA_RE = re.compile(
    r'<script id="__NEXT_DATA__" type="application/json">(.*?)</script>', re.S
)


def _best_image(*sources):
    """URL of the largest image among Spotify image lists (v1 or embed shapes)."""
    best_url, best_size = "", -1
    for images in sources:
        if not isinstance(images, list):
            continue
        for img in images:
            if not isinstance(img, dict) or not img.get("url"):
                continue
            size = max(
                int(img.get("width") or img.get("maxWidth") or 0),
                int(img.get("height") or img.get("maxHeight") or 0),
            )
            if size > best_size:
                best_url, best_size = img["url"], size
    return best_url


def _entity_cover(entity):
    """Cover of an embed entity: coverArt.sources, then visualIdentity.image."""
    entity = entity or {}
    return _best_image(
        (entity.get("coverArt") or {}).get("sources"),
        (entity.get("visualIdentity") or {}).get("image"),
        entity.get("images"),
    )


def _uri_id(uri):
    m = re.search(r"track[:/]([A-Za-z0-9]+)", uri or "")
    return m.group(1) if m else ""


def _track_dto(
    title, artist, album="", duration_ms=0, isrc="", cover="", track_number=0, track_id=""
):
    return {
        "title": title or "",
        "artist": artist or "",
        "album": album or "",
        "durationMs": int(duration_ms or 0),
        "isrc": isrc,
        "cover": cover or "",
        "trackNumber": int(track_number or 0),
        "trackId": track_id or "",
    }


def cover_for_track(track_id):
    """Largest album art of one track, from its public embed page; "" when none."""
    if not re.fullmatch(r"[A-Za-z0-9]+", track_id or ""):
        return ""
    try:
        html = _http_get("https://open.spotify.com/embed/track/" + track_id)
        m = _NEXT_DATA_RE.search(html)
        data = json.loads(m.group(1)) if m else {}
        page = (data.get("props") or {}).get("pageProps") or {}
        entity = ((page.get("state") or {}).get("data") or {}).get("entity") or {}
        return _entity_cover(entity)
    except Exception:  # noqa: BLE001 art is optional; the song still downloads
        return ""


_TRANSIENT_HTTP_CODES = (502, 503, 504)
_resolve_state = threading.local()
_pathfinder_heal_lock = threading.Lock()
_pathfinder_heal_state = {"hash": "", "failed_at": 0.0}
_BUNDLE_SCRIPT_RE = re.compile(r'src=["\']([^"\']*web-player[^"\']*\.js(?:\?[^"\']*)?)["\']')
_HEAL_HASH_PATTERNS = (
    re.compile(r'["\']fetchPlaylist["\'][^}]{0,400}?sha256Hash["\']?\s*:\s*["\']([0-9a-f]{64})["\']'),
    re.compile(r'sha256Hash["\']?\s*:\s*["\']([0-9a-f]{64})["\'][^}]{0,400}?["\']fetchPlaylist["\']'),
)


class SpotifyNotFoundError(RuntimeError):
    """Raised when Spotify indicates the entity is missing, deleted, or private."""


class _PersistedQueryNotFoundError(RuntimeError):
    """Raised when Pathfinder returns PersistedQueryNotFound in HTTP 200 errors."""


class _PathfinderFatalError(RuntimeError):
    """Raised on non-PQNF GraphQL errors so the hash ring stops immediately."""


def _is_transient_timeout(err):
    if isinstance(err, (TimeoutError, socket.timeout)):
        return True
    if isinstance(err, urllib.error.URLError):
        reason = getattr(err, "reason", None)
        if isinstance(reason, (TimeoutError, socket.timeout)):
            return True
        if reason is not None and "timed out" in str(reason).lower():
            return True
    return False


def _request_with_retry(make_req, timeout=_TIMEOUT):
    """Execute one urllib request, retrying transient 502/503/504 or timeout once.

    HTTP 429 is never retried here (especially long Retry-After blocks > 5s).
    """
    for attempt in range(2):
        try:
            with urllib.request.urlopen(make_req(), timeout=timeout) as resp:
                return resp.read().decode()
        except urllib.error.HTTPError as e:
            if e.code == 429:
                raise
            if e.code in _TRANSIENT_HTTP_CODES and attempt == 0:
                time.sleep(random.uniform(0.4, 0.9))
                continue
            raise
        except Exception as e:
            if _is_transient_timeout(e) and attempt == 0:
                time.sleep(random.uniform(0.4, 0.9))
                continue
            raise


def _http_get(url, headers=None):
    return _request_with_retry(
        lambda: urllib.request.Request(url, headers={"User-Agent": _UA, **(headers or {})}),
        timeout=_TIMEOUT,
    )


def _http_post_json(url, payload, headers=None, timeout=_TIMEOUT):
    body = json.dumps(payload).encode("utf-8")
    merged = {"Content-Type": "application/json", "User-Agent": _DESKTOP_UA, **(headers or {})}
    return _request_with_retry(
        lambda: urllib.request.Request(url, data=body, headers=merged),
        timeout=timeout,
    )


def _http_post_form(url, fields, timeout=_TIMEOUT):
    body = urllib.parse.urlencode(fields).encode()
    req = urllib.request.Request(
        url,
        data=body,
        headers={
            "Content-Type": "application/x-www-form-urlencoded",
            "User-Agent": _UA,
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode()


def _api_get(url, token):
    return json.loads(_http_get(url, {"Authorization": "Bearer " + token}))


# ------------------------------------------------------ playlist pagination
def _session_info_from_page(page):
    session = ((page.get("state") or {}).get("settings") or {}).get("session") or {}
    return (session.get("accessToken") or ""), session.get("accessTokenExpirationTimestampMs")


def _session_token_from_page(page):
    token, _ = _session_info_from_page(page)
    return token


def _embed_session_token(kind, obj_id):
    """Anonymous session accessToken from the memoized embed page's __NEXT_DATA__."""
    page = _embed_page(kind, obj_id)
    token = _session_token_from_page(page)
    if not token:
        raise RuntimeError("spclient: no session accessToken")
    return token


def _playlist_uris(playlist_id, token):
    """Ordered track ids of a playlist from spclient's playlist/v2 endpoint."""
    if not re.fullmatch(r"[A-Za-z0-9]+", playlist_id or ""):
        return []
    payload = _api_get(_SPCLIENT_PLAYLIST_URL % playlist_id, token)
    items = (payload.get("contents") or {}).get("items") or []
    uris = []
    for item in items:
        if not isinstance(item, dict):
            continue
        tid = _uri_id(item.get("uri") or "")
        if tid:
            uris.append(tid)
    return uris[:MAX_TRACKS]


def _uri_cache_path(playlist_id):
    return os.path.join(tempfile.gettempdir(), "sleeve-playlist-uris", playlist_id + ".json")


def _cached_playlist_uris(playlist_id, ttl=_URI_CACHE_TTL_S):
    """30-day cached track ids; [] on miss or expiry."""
    try:
        path = _uri_cache_path(playlist_id)
        with open(path, encoding="utf-8") as f:
            cached = json.load(f)
        if not isinstance(cached, dict) or time.time() - cached.get("ts", 0) > ttl:
            return []
        uris = cached.get("uris")
        return uris if isinstance(uris, list) else []
    except Exception:  # noqa: BLE001 cache is an optimization only
        return []


def _write_cached_uris(playlist_id, uris):
    try:
        path = _uri_cache_path(playlist_id)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            json.dump({"ts": time.time(), "uris": uris}, f)
    except Exception:  # noqa: BLE001 cache is an optimization only
        pass


def _embed_track_dto(track_id):
    """One track's catalogue row from its public /embed/track page."""
    html = _http_get(_EMBED_TRACK_URL % track_id)
    m = _NEXT_DATA_RE.search(html)
    if not m:
        return None
    entity = (
        (((json.loads(m.group(1)).get("props") or {}).get("pageProps") or {}).get("state") or {})
        .get("data")
        or {}
    ).get("entity") or {}
    if not entity:
        return None
    return _track_dto(
        title=entity.get("title") or entity.get("name") or "",
        artist=", ".join(
            (a.get("name") if isinstance(a, dict) else str(a)) or ""
            for a in (entity.get("artists") or [])
        ),
        duration_ms=entity.get("duration") or 0,
        cover=_entity_cover(entity),
        track_id=track_id,
    )


def _fetch_embed_tracks(track_ids):
    """Fetch remaining rows with a 4-worker thread pool, keeping playlist order."""
    if not track_ids:
        return []
    with concurrent.futures.ThreadPoolExecutor(max_workers=_URI_WORKERS) as pool:
        rows = list(pool.map(_embed_track_dto, track_ids))
    return [row for row in rows if row is not None]


# ---------------------------------------------------------------- strategy 1
def _fetch_embed_page_uncached(kind, obj_id):
    """Fetch and validate __NEXT_DATA__ pageProps of one public embed page."""
    html = _http_get("https://open.spotify.com/embed/%s/%s" % (kind, obj_id))
    m = _NEXT_DATA_RE.search(html)
    if not m:
        raise RuntimeError("embed: no __NEXT_DATA__")
    data = json.loads(m.group(1))
    page = (data.get("props") or {}).get("pageProps") or {}
    status = page.get("status")
    if str(status) == "404":
        raise SpotifyNotFoundError("not_found: Spotify link not found or is private")
    if str(status) not in (None, "None", "200"):
        raise RuntimeError("embed: page status %s" % status)
    return page


def _embed_page(kind, obj_id, bypass_memo=False):
    """__NEXT_DATA__ pageProps, memoized per resolve() for both success and failure."""
    memo = getattr(_resolve_state, "embed_memo", None)
    key = (kind, obj_id)
    if memo is not None and not bypass_memo and key in memo:
        ok, val = memo[key]
        if ok:
            return val
        raise val
    try:
        page = _fetch_embed_page_uncached(kind, obj_id)
    except Exception as exc:
        if memo is not None:
            memo[key] = (False, exc)
        raise
    if memo is not None:
        memo[key] = (True, page)
    return page


def _embed_title(kind, obj_id):
    """Best-effort entity name from the embed page; "" when unavailable."""
    try:
        page = _embed_page(kind, obj_id)
        entity = (((page.get("state") or {}).get("data") or {}).get("entity")) or {}
        return entity.get("name") or ""
    except Exception:  # noqa: BLE001 the title is optional on the v1 path
        return ""


def _via_embed(kind, obj_id, allow_spclient=True):
    """The public embed page embeds entity JSON — zero auth, zero API.

    Entity shapes: playlists/albums carry entity.trackList; a track embed
    IS the entity itself (type "track", title/name, artists, duration ms).
    When [allow_spclient] is False (v251 embed-100 degrade / embed_only),
    playlists never spam /embed/track/{id} and report truncated=True when
    the raw embed trackList hits 100+ rows.
    """
    page = _embed_page(kind, obj_id)
    entity = (((page.get("state") or {}).get("data") or {}).get("entity")) or {}

    def artist_names(t):
        arts = t.get("artists") or []
        return ", ".join(
            (a.get("name") if isinstance(a, dict) else str(a)) or "" for a in arts
        )

    track_list = entity.get("trackList") or []
    if not track_list and entity.get("type") == "track":
        # Single-track embed: the entity is the track.
        tracks = [
            _track_dto(
                title=entity.get("title") or entity.get("name") or "",
                artist=artist_names(entity),
                duration_ms=entity.get("duration") or 0,
                cover=_entity_cover(entity),
                track_id=obj_id,
            )
        ]
        return {
            "ok": True,
            "kind": "track",
            "title": entity.get("title") or entity.get("name") or "",
            "tracks": tracks,
            "totalTracks": len(tracks),
            "truncated": False,
            "source": "embed",
        }
    if not track_list:
        raise RuntimeError("embed: no trackList and not a track entity")

    raw_total = len(track_list)
    entity_total = entity.get("total")
    if not isinstance(entity_total, int):
        entity_tracks = entity.get("tracks")
        if isinstance(entity_tracks, dict):
            entity_total = entity_tracks.get("total")
    total_tracks = (
        entity_total
        if isinstance(entity_total, int) and entity_total > raw_total
        else raw_total
    )
    entity_cover = _entity_cover(entity)
    tracks = [
        _track_dto(
            title=t.get("title") or "",
            artist=artist_names(t) or t.get("subtitle") or "",
            album=entity.get("name") if kind == "album" else "",
            duration_ms=t.get("duration") or 0,
            # An album's art is every track's art. A playlist's is not, so its
            # songs fetch their own art when they download.
            cover=entity_cover if kind == "album" else _best_image(t.get("images")),
            track_number=(pos + 1) if kind == "album" else 0,
            track_id=_uri_id(t.get("uri")),
        )
        for pos, t in enumerate(track_list[:MAX_TRACKS])
    ]
    uris = []
    if allow_spclient and kind == "playlist" and (raw_total >= 100 or not isinstance(entity_total, int)):
        try:
            token = _session_token_from_page(page) or _embed_session_token(kind, obj_id)
            uris = _cached_playlist_uris(obj_id)
            if not uris:
                uris = _playlist_uris(obj_id, token)
                if uris:
                    _write_cached_uris(obj_id, uris)
        except Exception:  # noqa: BLE001 spclient pagination is best-effort
            uris = []
        if uris:
            total_tracks = max(len(uris), total_tracks)
            known = {t["trackId"] for t in tracks if t["trackId"]}
            remaining = [tid for tid in uris if tid not in known][: MAX_TRACKS - len(tracks)]
            tracks.extend(_fetch_embed_tracks(remaining))
    embed_capped = (not allow_spclient) and kind == "playlist" and raw_total >= 100
    title = entity.get("name") or ""
    return {
        "ok": True,
        "kind": kind,
        "title": title,
        "tracks": tracks,
        "totalTracks": total_tracks,
        "truncated": bool(embed_capped or total_tracks > len(tracks)),
        "source": "embed",
    }


# --------------------------------------------------------- pathfinder pager
def _ensure_fresh_embed_session(kind, obj_id, page):
    """Return an active embed bearer token, refreshing proactively if expiry <= 60s."""
    token, exp_ms = _session_info_from_page(page)
    if not token:
        raise RuntimeError("pathfinder: no session accessToken")
    if isinstance(exp_ms, (int, float)) and exp_ms > 0:
        if (exp_ms / 1000.0) - time.time() <= _TOKEN_REFRESH_BUFFER_S:
            refreshed = _embed_page(kind, obj_id, bypass_memo=True)
            new_token, _ = _session_info_from_page(refreshed)
            if not new_token:
                raise RuntimeError("pathfinder: no refreshed accessToken")
            return refreshed, new_token
    return page, token


def _is_persisted_query_not_found(errors):
    for err in errors:
        if not isinstance(err, dict):
            continue
        msg = str(err.get("message") or "")
        code = str(((err.get("extensions") or {}).get("code")) or "")
        if "PersistedQueryNotFound" in msg or code == "PERSISTED_QUERY_NOT_FOUND":
            return True
    return False


def _extract_fetch_playlist_hash(bundle_js):
    for pat in _HEAL_HASH_PATTERNS:
        m = pat.search(bundle_js or "")
        if m:
            return m.group(1)
    return ""


def _heal_pathfinder_hash():
    """One-shot web-player bundle regex heal with a 6 h cooldown on failure."""
    now = time.time()
    with _pathfinder_heal_lock:
        if now - _pathfinder_heal_state["failed_at"] < _HEAL_COOLDOWN_S:
            return ""
    healed = ""
    try:
        home_html = _http_get("https://open.spotify.com/", headers={"User-Agent": _DESKTOP_UA})
        for rel_or_abs in _BUNDLE_SCRIPT_RE.findall(home_html):
            bundle_url = urllib.parse.urljoin("https://open.spotify.com/", rel_or_abs)
            bundle_js = _http_get(bundle_url, headers={"User-Agent": _DESKTOP_UA})
            healed = _extract_fetch_playlist_hash(bundle_js)
            if healed:
                break
    except Exception:  # noqa: BLE001 fail-closed into cooldown
        healed = ""
    with _pathfinder_heal_lock:
        if healed:
            _pathfinder_heal_state["hash"] = healed
            _pathfinder_heal_state["failed_at"] = 0.0
        else:
            _pathfinder_heal_state["failed_at"] = time.time()
    return healed


def _pathfinder_query_page(playlist_id, offset, limit, token, query_hash, timeout=_TIMEOUT):
    payload = {
        "operationName": "fetchPlaylist",
        "variables": {
            "uri": "spotify:playlist:" + playlist_id,
            "offset": offset,
            "limit": limit,
            "enableWatchFeedEntrypoint": True,
        },
        "extensions": {
            "persistedQuery": {
                "version": 1,
                "sha256Hash": query_hash,
            }
        },
    }
    raw = _http_post_json(
        _PATHFINDER_URL,
        payload,
        headers={
            "Authorization": "Bearer " + token,
            "app-platform": "WebPlayer",
            "User-Agent": _DESKTOP_UA,
            "Accept": "application/json",
        },
        timeout=timeout,
    )
    resp = json.loads(raw)
    if not isinstance(resp, dict):
        raise _PathfinderFatalError("pathfinder: invalid response object")
    # Check HTTP 200 body errors BEFORE reading data.
    errors = resp.get("errors")
    if isinstance(errors, list) and errors:
        if _is_persisted_query_not_found(errors):
            raise _PersistedQueryNotFoundError("pathfinder: PersistedQueryNotFound")
        summary = "; ".join(
            str(e.get("message") or "graphql error") for e in errors if isinstance(e, dict)
        )
        raise _PathfinderFatalError("pathfinder: " + (summary or "graphql error"))
    playlist_v2 = (resp.get("data") or {}).get("playlistV2") or {}
    if not isinstance(playlist_v2, dict) or not playlist_v2:
        raise _PathfinderFatalError("pathfinder: missing playlistV2")
    if playlist_v2.get("__typename") == "NotFound":
        raise SpotifyNotFoundError("not_found: Spotify playlist not found or is private")
    return playlist_v2


def _pathfinder_page_with_ring(playlist_id, offset, limit, token, preferred_hash="", timeout=_TIMEOUT):
    with _pathfinder_heal_lock:
        healed_cached = _pathfinder_heal_state["hash"]
    candidates = []
    for h in [preferred_hash, healed_cached, *_PATHFINDER_HASHES]:
        if h and h not in candidates:
            candidates.append(h)

    last_pqnf = None
    for query_hash in candidates:
        try:
            return _pathfinder_query_page(
                playlist_id, offset, limit, token, query_hash, timeout=timeout
            ), query_hash
        except _PersistedQueryNotFoundError as e:
            last_pqnf = e
            continue

    healed = _heal_pathfinder_hash()
    if healed and healed not in candidates:
        try:
            return _pathfinder_query_page(
                playlist_id, offset, limit, token, healed, timeout=timeout
            ), healed
        except _PersistedQueryNotFoundError as e:
            last_pqnf = e

    raise last_pqnf or _PathfinderFatalError("pathfinder: all persisted query hashes failed")


def _pathfinder_track_from_row(row):
    if not isinstance(row, dict):
        return None
    item_v2 = row.get("itemV2") or {}
    if not isinstance(item_v2, dict) or item_v2.get("__typename") != "TrackResponseWrapper":
        return None
    data = item_v2.get("data") or {}
    if not isinstance(data, dict):
        return None
    uri = data.get("uri") or ""
    if not uri.startswith("spotify:track:"):
        return None
    artists = []
    for a in ((data.get("artists") or {}).get("items") or []):
        if not isinstance(a, dict):
            continue
        name = ((a.get("profile") or {}).get("name")) or a.get("name") or ""
        if name:
            artists.append(name)
    album_obj = data.get("albumOfTrack") or {}
    album_name = album_obj.get("name") or ""
    cover = _best_image((album_obj.get("coverArt") or {}).get("sources"))
    duration_ms = (
        (data.get("trackDuration") or {}).get("totalMilliseconds")
        or (data.get("duration") or {}).get("totalMilliseconds")
        or 0
    )
    return _track_dto(
        title=data.get("name") or "",
        artist=", ".join(artists),
        album=album_name,
        duration_ms=duration_ms,
        isrc="",
        cover=cover,
        track_number=data.get("trackNumber") or 0,
        track_id=_uri_id(uri),
    )


def _via_pathfinder(playlist_id, deadline=None):
    """Paginate every playlist unconditionally via Pathfinder fetchPlaylist."""
    if not re.fullmatch(r"[A-Za-z0-9]+", playlist_id or ""):
        raise ValueError("pathfinder: invalid playlist id")
    if deadline is None:
        deadline = time.monotonic() + _RESOLVE_DEADLINE_S

    page = _embed_page("playlist", playlist_id)
    entity = (((page.get("state") or {}).get("data") or {}).get("entity")) or {}
    title = entity.get("name") or ""
    page, token = _ensure_fresh_embed_session("playlist", playlist_id, page)

    tracks = []
    offset = 0
    active_hash = ""
    total_count = None
    hit_deadline = False

    while len(tracks) < MAX_TRACKS:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            hit_deadline = True
            break
        if offset > 0:
            pace = min(random.uniform(0.4, 0.8), max(0.0, remaining))
            if pace > 0:
                time.sleep(pace)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                hit_deadline = True
                break
            page, token = _ensure_fresh_embed_session("playlist", playlist_id, page)

        req_timeout = min(_TIMEOUT, max(1.0, remaining))
        playlist_v2, active_hash = _pathfinder_page_with_ring(
            playlist_id,
            offset=offset,
            limit=_PATHFINDER_LIMIT,
            token=token,
            preferred_hash=active_hash,
            timeout=req_timeout,
        )
        if not title:
            title = playlist_v2.get("name") or ""
        content = playlist_v2.get("content") or {}
        if isinstance(content.get("totalCount"), int):
            total_count = content.get("totalCount")
        raw_items = content.get("items") or []
        if not raw_items:
            break

        for row in raw_items:
            if len(tracks) >= MAX_TRACKS:
                break
            dto = _pathfinder_track_from_row(row)
            if dto is not None:
                tracks.append(dto)

        # Always advance by RAW rows received so skipped episodes/local rows cannot stall or loop.
        offset += len(raw_items)
        if isinstance(total_count, int) and offset >= total_count:
            break
        if len(raw_items) < _PATHFINDER_LIMIT and not (
            isinstance(total_count, int) and total_count > offset
        ):
            break

    if hit_deadline and not tracks:
        raise TimeoutError("pathfinder: resolve deadline exceeded")

    reached_end = (not hit_deadline) and (
        total_count is None or (isinstance(total_count, int) and offset >= total_count)
    )
    if reached_end and len(tracks) < MAX_TRACKS:
        total_tracks = len(tracks)
        truncated = False
    else:
        total_tracks = (
            total_count
            if isinstance(total_count, int) and total_count >= len(tracks)
            else len(tracks)
        )
        truncated = bool(hit_deadline or total_tracks > len(tracks) or (isinstance(total_count, int) and offset < total_count))

    return {
        "ok": True,
        "kind": "playlist",
        "title": title,
        "tracks": tracks,
        "totalTracks": total_tracks,
        "truncated": truncated,
        "source": "pathfinder",
    }


# ---------------------------------------------------------------- strategy 2
def _anon_token(kind, obj_id):
    """Harvest the anonymous session token from the embed page's __NEXT_DATA__."""
    page = _embed_page(kind, obj_id)
    session = ((page.get("state") or {}).get("settings") or {}).get("session") or {}
    token = session.get("accessToken") or ""
    if not token:
        raise RuntimeError("anon: no session accessToken in embed page")
    return token


def _v1_tracks(kind, obj_id, token):
    """Web API v1 with any bearer token; returns (title, tracks, total_tracks, truncated)."""
    if kind == "track":
        t = _api_get("https://api.spotify.com/v1/tracks/" + obj_id, token)
        tracks = [
            _track_dto(
                title=t.get("name"),
                artist=", ".join(a.get("name", "") for a in (t.get("artists") or [])),
                album=(t.get("album") or {}).get("name", ""),
                duration_ms=t.get("duration_ms") or 0,
                isrc=(t.get("external_ids") or {}).get("isrc", ""),
                cover=_best_image((t.get("album") or {}).get("images")),
                track_number=t.get("track_number") or 0,
                track_id=obj_id,
            )
        ]
        return t.get("name", ""), tracks, len(tracks), False
    if kind == "album":
        album = _api_get("https://api.spotify.com/v1/albums/" + obj_id, token)
        album_name = album.get("name", "")
        tracks, page = [], album.get("tracks") or {}
        api_total = page.get("total")
        if not isinstance(api_total, int):
            api_total = album.get("total_tracks")
        seen_items = 0

        def take(items):
            nonlocal seen_items
            seen_items += len(items)
            for t in items:
                if len(tracks) >= MAX_TRACKS:
                    continue
                tracks.append(
                    _track_dto(
                        title=t.get("name"),
                        artist=", ".join(
                            a.get("name", "") for a in (t.get("artists") or [])
                        ),
                        album=album_name,
                        duration_ms=t.get("duration_ms") or 0,
                        cover=_best_image(album.get("images")),
                        track_number=t.get("track_number") or 0,
                        track_id=t.get("id") or "",
                    )
                )

        take(page.get("items", []))
        nxt = page.get("next")
        while nxt and len(tracks) < MAX_TRACKS:
            page = _api_get(nxt, token)
            take(page.get("items", []))
            nxt = page.get("next")
        has_more = bool(nxt) or seen_items > len(tracks)
        total_tracks = (
            api_total
            if isinstance(api_total, int) and api_total >= len(tracks)
            else max(seen_items, len(tracks))
        )
        return album_name, tracks, total_tracks, (total_tracks > len(tracks) or has_more)

    # playlist
    try:
        page = _api_get(
            "https://api.spotify.com/v1/playlists/" + obj_id + "/items?limit=100",
            token,
        )
    except urllib.error.HTTPError as e:
        if e.code in (403, 404):
            # Some anonymous session tokens cannot read v1 playlist items;
            # the embed page still carries the row.
            return _via_embed("playlist", obj_id)
        raise
    api_total = page.get("total")
    if not isinstance(api_total, int):
        api_total = (page.get("tracks") or {}).get("total")
    tracks = []
    seen_tracks = 0
    while True:
        items = page.get("items")
        if items is None:
            # Legacy v1 replies nest the same paging object under "tracks".
            items = (page.get("tracks") or {}).get("items") or []
        for it in items:
            t = it.get("track") if "track" in it else it
            if t:
                seen_tracks += 1
                if len(tracks) < MAX_TRACKS:
                    tracks.append(
                        _track_dto(
                            title=t.get("name"),
                            artist=", ".join(
                                a.get("name", "") for a in (t.get("artists") or [])
                            ),
                            album=(t.get("album") or {}).get("name", ""),
                            duration_ms=t.get("duration_ms") or 0,
                            isrc=(t.get("external_ids") or {}).get("isrc", ""),
                            cover=_best_image((t.get("album") or {}).get("images")),
                            track_number=t.get("track_number") or 0,
                            track_id=t.get("id") or "",
                        )
                    )
        nxt = page.get("next")
        if not nxt or len(tracks) >= MAX_TRACKS:
            break
        page = _api_get(nxt, token)
    has_more = bool(nxt) or seen_tracks > len(tracks)
    total_tracks = (
        api_total
        if isinstance(api_total, int) and api_total >= len(tracks)
        else max(seen_tracks, len(tracks))
    )
    return (
        page.get("name") or _embed_title("playlist", obj_id),
        tracks,
        total_tracks,
        (total_tracks > len(tracks) or has_more),
    )


def _via_anon_token(kind, obj_id):
    token = _anon_token(kind, obj_id)
    title, tracks, total_tracks, truncated = _v1_tracks(kind, obj_id, token)
    return {
        "ok": True,
        "kind": kind,
        "title": title,
        "tracks": tracks,
        "totalTracks": total_tracks,
        "truncated": truncated,
    }


# ---------------------------------------------------------------- strategy 3
def _via_client_credentials(kind, obj_id, client_id, client_secret):
    data = None
    last_err = None
    for attempt in range(2):
        try:
            data = json.loads(
                _http_post_form(
                    "https://accounts.spotify.com/api/token",
                    {
                        "grant_type": "client_credentials",
                        "client_id": client_id,
                        "client_secret": client_secret,
                    },
                    timeout=30,
                )
            )
            break
        except Exception as e:  # noqa: BLE001 — one retry covers transient timeouts
            last_err = e
            time.sleep(1.5)
    if data is None:
        raise RuntimeError("creds: %s" % last_err)
    token = data.get("access_token") or ""
    if not token:
        raise RuntimeError("creds: no access_token in response")
    title, tracks, total_tracks, truncated = _v1_tracks(kind, obj_id, token)
    return {
        "ok": True,
        "kind": kind,
        "title": title,
        "tracks": tracks,
        "totalTracks": total_tracks,
        "truncated": truncated,
    }


def _retry_after_seconds(headers, now=None):
    """Seconds from a Retry-After delta or HTTP-date; 0 when absent or invalid."""
    raw = (headers or {}).get("Retry-After")
    if raw is None:
        return 0
    raw = str(raw).strip()
    try:
        return max(0, int(raw))
    except ValueError:
        pass
    try:
        when = email.utils.parsedate_to_datetime(raw)
        if when is None:
            return 0
        if when.tzinfo is None:
            when = when.replace(tzinfo=datetime.timezone.utc)
        if isinstance(now, (int, float)):
            now = datetime.datetime.fromtimestamp(now, tz=datetime.timezone.utc)
        elif isinstance(now, datetime.datetime) and now.tzinfo is None:
            now = now.replace(tzinfo=datetime.timezone.utc)
        now = now or datetime.datetime.now(datetime.timezone.utc)
        return max(0, int((when - now).total_seconds()))
    except (TypeError, ValueError, OverflowError):
        return 0


def resolve(url, client_id="", client_secret="", mode=None):
    m = _URL_RE.search(url or "")
    if not m:
        return json.dumps({"ok": False, "error": "unsupported spotify url"})
    kind, obj_id = m.group(1), m.group(2)

    active_mode = (mode or spotify_resolver_mode or "v251").strip()
    deadline = time.monotonic() + _RESOLVE_DEADLINE_S
    attempts = []
    if active_mode == "embed_only":
        attempts.append(("embed", lambda: _via_embed(kind, obj_id, allow_spclient=False)))
    elif active_mode == "v250":
        attempts.append(("embed", lambda: _via_embed(kind, obj_id, allow_spclient=True)))
        attempts.append(("anon-token", lambda: _via_anon_token(kind, obj_id)))
    else:
        if kind == "playlist" and _PATHFINDER_ENABLED:
            attempts.append(("pathfinder", lambda: _via_pathfinder(obj_id, deadline=deadline)))
        attempts.append(("embed", lambda: _via_embed(kind, obj_id, allow_spclient=False)))
        attempts.append(("anon-token", lambda: _via_anon_token(kind, obj_id)))

    if (client_id or "").strip() and (client_secret or "").strip():
        attempts.append(
            (
                "client-credentials",
                lambda: _via_client_credentials(
                    kind, obj_id, client_id.strip(), client_secret.strip()
                ),
            )
        )

    errors = []
    _resolve_state.embed_memo = {}
    try:
        for name, fn in attempts:
            if time.monotonic() >= deadline:
                errors.append("%s: resolve deadline exceeded" % name)
                break
            try:
                result = fn()
                result.setdefault("source", name)
                return json.dumps(result)
            except SpotifyNotFoundError as e:
                return json.dumps({"ok": False, "error": str(e), "errorCode": "not_found"})
            except urllib.error.HTTPError as e:
                if e.code == 429:
                    retry_after = _retry_after_seconds(e.headers)
                    if retry_after > 5:
                        errors.append(
                            "%s: HTTP 429 (rate limited: switch Wi-Fi/mobile data or add free "
                            "Personal-tier credentials in Settings > Spotify)" % name
                        )
                    elif retry_after > 0:
                        errors.append("%s: HTTP 429 (rate limited, retry after %ds)" % (name, retry_after))
                        time.sleep(min(retry_after, max(0.0, deadline - time.monotonic())))
                    else:
                        errors.append("%s: HTTP 429 (rate limited)" % name)
                else:
                    errors.append("%s: HTTP %s" % (name, e.code))
            except Exception as e:  # noqa: BLE001; every failure feeds the next attempt
                errors.append("%s: %s" % (name, e))
    finally:
        _resolve_state.embed_memo = None

    hint = ""
    if not (client_id or "").strip():
        hint = (
            " (switch Wi-Fi/mobile data or paste free Personal-tier client credentials from "
            "developer.spotify.com in Settings > Spotify)"
        )
    return json.dumps(
        {"ok": False, "error": "all strategies failed: " + "; ".join(errors) + hint}
    )


# ------------------------------------------------------------ music search
# YouTube Music's Songs search. One JSON request gives title, artists, album and length.

_MUSIC_SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
_MUSIC_CLIENT = {"clientName": "WEB_REMIX", "clientVersion": "1.20241211.01.00", "hl": "en", "gl": "US"}
# Songs filter of the search page (the "Songs" chip).
_MUSIC_SONGS_PARAMS = "EgWKAQIIAWoMEA4QChADEAQQCRAF"
_MUSIC_HOME_URL = "https://music.youtube.com/"
# The web player's own identity: without these the search endpoint answers 403
# after a handful of calls from one IP.
_MUSIC_HEADERS = {
    "Content-Type": "application/json",
    "User-Agent": _UA,
    "Origin": "https://music.youtube.com",
    "Referer": "https://music.youtube.com/",
    "X-YouTube-Client-Name": "67",
    "X-YouTube-Client-Version": _MUSIC_CLIENT["clientVersion"],
}
# One search every 1.2 s plus or minus 0.4 s of jitter, after a free burst of 3.
_RATE_MIN_INTERVAL_S = 1.2
_RATE_JITTER_S = 0.4
_RATE_BURST = 3
_rate_lock = threading.Lock()
_rate_state = {"last": 0.0, "burst": _RATE_BURST}
_music_visitor_data = ""
_CLOCK_RE = re.compile(r"^(?:(\d{1,2}):)?(\d{1,2}):(\d{2})$")
_VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")


def _visitor_data_from_set_cookie(headers):
    """The VISITOR_DATA cookie value of a music.youtube.com response."""
    for header in headers or []:
        for part in (header or "").split(";"):
            name, _, value = part.strip().partition("=")
            if name.lower() == "visitor_data":
                return urllib.parse.unquote(value)
    return ""


def _bootstrap_visitor_data():
    """VISITOR_DATA from a music.youtube.com page load; "" when it fails."""
    try:
        req = urllib.request.Request(_MUSIC_HOME_URL, headers={"User-Agent": _UA})
        with urllib.request.urlopen(req, timeout=_TIMEOUT) as resp:
            return _visitor_data_from_set_cookie(resp.headers.get_all("Set-Cookie"))
    except Exception:  # noqa: BLE001 the visitor id is optional context
        return ""


def _rate_gate_wait(now=None):
    """Seconds to sleep before the next YouTube Music call (0 inside the burst)."""
    now = time.time() if now is None else now
    with _rate_lock:
        if _rate_state["burst"] > 0:
            _rate_state["burst"] -= 1
            _rate_state["last"] = now
            return 0.0
        interval = _RATE_MIN_INTERVAL_S + random.uniform(-_RATE_JITTER_S, _RATE_JITTER_S)
        wait = max(0.0, _rate_state["last"] + interval - now)
        _rate_state["last"] = now + wait
        return wait


def _music_retry_after(headers):
    """Seconds from a Retry-After delta or HTTP-date; 0 when absent or invalid."""
    raw = (headers or {}).get("Retry-After")
    if raw is None:
        return 0
    raw = str(raw).strip()
    try:
        return max(0, int(raw))
    except ValueError:
        pass
    try:
        when = email.utils.parsedate_to_datetime(raw)
        if when is None:
            return 0
        if when.tzinfo is None:
            when = when.replace(tzinfo=datetime.timezone.utc)
        return max(0, int((when - datetime.datetime.now(datetime.timezone.utc)).total_seconds()))
    except (TypeError, ValueError, OverflowError):
        return 0


def _clock_seconds(text):
    m = _CLOCK_RE.match((text or "").strip())
    if not m:
        return None
    hours, minutes, seconds = m.groups()
    return int(hours or 0) * 3600 + int(minutes) * 60 + int(seconds)


def _runs_text(column):
    text = ((column or {}).get("musicResponsiveListItemFlexColumnRenderer") or {}).get("text") or {}
    return [run.get("text", "") for run in text.get("runs") or []]


def _music_rows(node):
    if isinstance(node, dict):
        row = node.get("musicResponsiveListItemRenderer")
        if row is not None:
            yield row
        for value in node.values():
            yield from _music_rows(value)
    elif isinstance(node, list):
        for value in node:
            yield from _music_rows(value)


def parse_music_songs(payload, limit=5):
    """Song rows of a search reply as ranker candidates. Rows without a video id are skipped."""
    out = []
    for row in _music_rows(payload):
        video_id = ((row.get("playlistItemData") or {}).get("videoId")) or ""
        if not _VIDEO_ID_RE.match(video_id):
            continue
        columns = row.get("flexColumns") or []
        title = "".join(_runs_text(columns[0] if columns else None)).strip()
        details = [part.strip() for part in "".join(_runs_text(columns[1] if len(columns) > 1 else None)).split("\u2022")]
        details = [part for part in details if part]
        duration = _clock_seconds(details[-1]) if details else None
        if duration is not None:
            details = details[:-1]
        artist = details[0] if details else ""
        album = details[1] if len(details) > 1 else ""
        if re.search(r"\b(?:views|plays)$", album):
            album = ""
        if not title:
            continue
        out.append(
            {
                "id": video_id,
                "url": "https://www.youtube.com/watch?v=" + video_id,
                "title": title,
                "uploader": artist,
                "channel": artist,
                "album": album,
                "duration": duration,
            }
        )
        if len(out) >= limit:
            break
    return out


def music_songs(query, limit=5):
    """YouTube Music Songs search candidates.

    Returns '{"error":"rate_limited","retryAfter":N}' on HTTP 403/429 so the
    caller stops instead of widening the search, and '[]' only for a genuinely
    empty reply or an unrelated failure.
    """
    global _music_visitor_data
    for attempt in range(2):
        try:
            visitor = _music_visitor_data
            if not visitor:
                visitor = _bootstrap_visitor_data()
                _music_visitor_data = visitor
            body = json.dumps(
                {
                    "context": {"client": {**_MUSIC_CLIENT, "visitorData": visitor}},
                    "query": query,
                    "params": _MUSIC_SONGS_PARAMS,
                }
            ).encode()
            headers = {**_MUSIC_HEADERS, "X-Goog-Visitor-Id": visitor}
            wait = _rate_gate_wait()
            if wait > 0:
                time.sleep(wait)
            req = urllib.request.Request(_MUSIC_SEARCH_URL, data=body, headers=headers)
            with urllib.request.urlopen(req, timeout=_TIMEOUT) as resp:
                payload = json.loads(resp.read().decode())
            return json.dumps(parse_music_songs(payload, int(limit)))
        except urllib.error.HTTPError as e:
            if e.code in (403, 429):
                if e.code == 403 and attempt == 0:
                    # One refresh: a stale visitor id reads as forbidden.
                    _music_visitor_data = ""
                    continue
                return json.dumps(
                    {"error": "rate_limited", "retryAfter": _music_retry_after(e.headers)}
                )
            return "[]"
        except Exception:  # noqa: BLE001 any other failure falls back to the yt-dlp search
            return "[]"
    return "[]"


# ------------------------------------------------------------ ranked matching
# Quality-ranked candidate picking (spotDL-adapted recipe):
#   - name match: difflib ratio on slugified token strings (floor 60); for
#     long-form items the candidate's marketing decoration ("Full Audiobook",
#     "Book One", "|" / "-" separators) is stripped first
#   - artist match: uploader vs artist (+10 for YouTube's official "- Topic"
#     artist channels), floor 40
#   - duration: exp decay of |delta seconds| (x100), slower decay for long
#     items (audiobooks) where YouTube copies are often split/partial
#   - forbidden-keyword penalties: -15 per word present in the candidate
#     title but not the track (live, remix, cover, sped up, ...)
#   - final = 0.4*name + 0.35*artist + 0.25*duration

import difflib as _difflib

_FORBIDDEN_WORDS = [
    "bassboosted", "remix", "remastered", "remaster", "reverb", "bassboost",
    "live", "acoustic", "8daudio", "concert", "acapella", "slowed",
    "instrumental", "cover", "karaoke", "nightcore", "spedup", "speedup",
    "1hour", "fullalbum", "reaction",
]

# A different recording of the same song. A candidate carrying one of these is
# refused outright unless the catalogue title says the same thing.
_VARIANT_WORDS = (
    ("live", "live"), ("cover", "cover"), ("remix", "remix"), ("slowed", "slowed"),
    ("spedup", "sped up"), ("speedup", "sped up"), ("8d", "8D"), ("nightcore", "nightcore"),
    ("karaoke", "karaoke"), ("instrumental", "instrumental"), ("reverb", "reverb"),
)

# Seconds a music candidate may differ from the catalogue length.
_MUSIC_DURATION_TOLERANCE_S = 3.0
# Seconds a strict music candidate may differ from the album length the Deezer
# ISRC lookup reported. A second opinion, not a replacement: it catches rows
# whose catalogue length itself is wrong.
_DEEZER_DURATION_TOLERANCE_S = 4.0
# A few seconds more (a longer fade, a second of silence) are accepted only when the title
# and the artist both match strongly; past this the upload is another recording.
_MUSIC_DURATION_STRETCH_S = 7.0
_MUSIC_STRONG_MATCH = 85.0


def _variant_of(track_title, cand_title):
    """The variant word the candidate carries and the track title does not."""
    cand_words = _raw_slug(cand_title).split()
    cand_joined = "".join(cand_words)
    track_words = _raw_slug(track_title).split()
    track_joined = "".join(track_words)
    for key, label in _VARIANT_WORDS:
        if key in ("spedup", "speedup"):
            in_cand = key in cand_joined
            in_track = key in track_joined
        else:
            in_cand = key in cand_words or (key == "8d" and "8daudio" in cand_joined)
            in_track = key in track_words or (key == "8d" and "8daudio" in track_joined)
        if in_cand and not in_track:
            return label
    return None


# Channels that host re-uploads rather than the artist's own audio.
_JUNK_CHANNEL_WORDS = (
    "lyrics", "lyric", "mix", "mixes", "bootleg", "slowed", "nightcore",
    "cover", "karaoke",
)
_ARTIST_SPLIT_RE = re.compile(r"\s*(?:,|&|\band\b|\bx\b|\bft\b|\bfeat\b)\s*")
_BRACKET_RE = re.compile(r"\([^)]*\)|\[[^]]*]")

# Marketing decoration that audiobook uploads carry and the catalogue title
# never does. Stripped from the *candidate* title for the name score, and only
# when the track is long-form: a music title saying "book one" is the artist's
# own wording and must keep costing name points.
_LONG_FORM_DECOR_RE = re.compile(
    r"\b(?:full|complete)\s+audiobook\b"
    r"|\bunabridged\b"
    r"|\baudiobook\b"
    r"|\b(?:science\s+fiction|sci[\s-]*fi|epic|saga|fantasy|thriller|novel"
    r"|best[\s-]*seller)\b"
    r"|\bbook\s+(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven"
    r"|twelve|\d{1,2})\b",
    re.I,
)
_LONG_FORM_SEP_RE = re.compile(r"\s*\|\s*|\s+[-\u2013\u2014]+\s*|\s*[-\u2013\u2014]+\s+")
# Part markers are not part of the book identity; strip them for the name
# score so "Dune - Part 1" still matches the catalogue title. The gate does the
# actual part parsing later.
_LONG_FORM_PART_RE = re.compile(
    r"\bpart\s+(?:\d{1,2}|[ivxlcdm]{1,6}|one|two|three|four|five|six|seven|eight|nine|ten"
    r"|eleven|twelve)\b"
    r"|\bpt\.?\s*\d{1,2}\b"
    r"|\b\d{1,2}\s*(?:of|/)\s*\d{1,2}\b",
    re.I,
)


def _is_part_upload(title):
    return bool(_LONG_FORM_PART_RE.search(title or ""))


def _strip_marks(text):
    normalized = unicodedata.normalize("NFKD", text)
    return "".join(ch for ch in normalized if not unicodedata.combining(ch))


def _base_slug(text):
    text = _strip_marks((text or "").lower()).replace("&", " and ")
    text = re.sub(r"[^\w\s]", "", text)
    return " ".join(text.split())


def _slug(text):
    """Match form: bracketed decoration ("(feat. X)", "[Live]") removed."""
    return _base_slug(_BRACKET_RE.sub(" ", text or ""))


def _raw_slug(text):
    """Penalty form: keeps bracketed words so a "[Live]" upload still counts."""
    return _base_slug(text)


def _ratio(a, b):
    if not a or not b:
        return 0.0
    return _difflib.SequenceMatcher(None, a, b).ratio() * 100.0


def _strip_long_form_decor(title):
    """Drop audiobook marketing and part decoration from a candidate title."""
    text = _LONG_FORM_DECOR_RE.sub(" ", title or "")
    text = _LONG_FORM_PART_RE.sub(" ", text)
    text = _LONG_FORM_SEP_RE.sub(" ", text)
    return " ".join(text.split())


# Show and series names catalogues append to a song title ("Tu Mera Nahi Nescafe
# Basement", "Song Coke Studio Season 9", "Song | Velo Sound Station").
_SHOW_WORDS = {
    "nescafe", "basement", "coke", "studio", "season", "velo", "sound", "station",
    "session", "sessions", "episode", "ep", "series", "ost", "soundtrack", "vol",
    "volume", "presents", "original", "from", "the"}
_PIPE_SUFFIX_RE = re.compile(r"\s+\|\s+.*$")
_FROM_SUFFIX_RE = re.compile(r"\s*[\(\[]\s*from\s[^\)\]]*[\)\]]", re.I)


def _core_title(title):
    """The title without a trailing "| show" or "(From ...)" piece."""
    text = _PIPE_SUFFIX_RE.sub("", title or "")
    text = _FROM_SUFFIX_RE.sub(" ", text)
    return text.strip() or (title or "")


# Spotify puts version notes after a dash ("Yesterday - Remastered 2009") where YouTube
# Music uses brackets. Only the catalogue title is read this way.
_DASH_NOTE_RE = re.compile(r"\s+-\s+[^-]+$")


def _catalogue_core(title):
    """The catalogue title with its trailing " - note" read as a bracket."""
    core = _core_title(title)
    plain = _DASH_NOTE_RE.sub("", core).strip()
    return plain or core


def _suffix_is_show(extra):
    """True when every leftover word is a show/series word or a number."""
    if not extra:
        return False
    return all(word in _SHOW_WORDS or word.isdigit() or re.fullmatch(r"\d+(st|nd|rd|th)?", word) for word in extra)


def _show_suffix_score(track_title, cand_title):
    """100 when one title is the other plus only a show/series suffix, else 0."""
    t = _slug(_core_title(track_title)).split()
    c = _slug(_core_title(cand_title)).split()
    if not t or not c or t == c:
        return 0.0
    short, long_ = (t, c) if len(t) < len(c) else (c, t)
    if not short or long_[: len(short)] != short:
        return 0.0
    return 100.0 if _suffix_is_show(long_[len(short) :]) else 0.0


def _name_score(track_title, track_artist, cand_title, long_form=False):
    t = _slug(_catalogue_core(track_title) if not long_form else track_title)
    scored_title = _strip_long_form_decor(cand_title) if long_form else _core_title(cand_title)
    c = _slug(scored_title)
    score = _ratio(" ".join(sorted(t.split())), " ".join(sorted(c.split())))
    if not long_form:
        score = max(score, _show_suffix_score(track_title, cand_title))
    if score <= 75.0:
        full = _slug(track_artist + " " + track_title)
        score = max(score, _ratio(" ".join(sorted(full.split())), " ".join(sorted(c.split()))))
    # The penalty reads the title as uploaded: decoration stripping must not
    # hide a "[Live]" or "(Remix)" marker from it.
    cand_raw = _raw_slug(cand_title)
    track_raw = _raw_slug(track_artist + " " + track_title)
    for word in _FORBIDDEN_WORDS:
        if word in cand_raw.replace(" ", "") and word not in track_raw.replace(" ", ""):
            score -= 15.0
    return score


def _artist_names(track_artist):
    raw = _slug(track_artist)
    parts = [p.strip() for p in _ARTIST_SPLIT_RE.split(raw) if p.strip()]
    return parts or ([raw] if raw else [])


def _artist_score(track_artist, cand_uploader, cand_channel, cand_title):
    names = _artist_names(track_artist)
    if not names:
        return 40.0
    main = names[0]
    title_slug = _slug(cand_title)
    scores = []
    # The flat search exposes both the uploader and the channel; the official
    # channel is often the better signal (e.g. VEVO vs a personal uploader).
    for channel_name in (cand_uploader, cand_channel):
        uploader = _slug(channel_name)
        if not uploader:
            continue
        score = max(_ratio(name, uploader) for name in names)
        if main == uploader or score >= 99.0:
            score = 100.0
        elif main in uploader or uploader in main:
            score = max(score, 90.0)
        # Official artist topic channels ("Artist - Topic") are the
        # auto-generated home of the real audio on YouTube.
        if uploader.endswith("topic") and _ratio(main, uploader[:-5].strip()) >= 60.0:
            score = min(100.0, score + 10.0)
        if "vevo" in uploader:
            score = min(100.0, score + 10.0)
        if score < 50.0 and main.split()[0] in title_slug:
            score = max(score, 55.0)
        # Applied after the rescue: otherwise a junk channel whose name shares
        # one word with the artist gets lifted back to 55 and the penalty is
        # lost.
        if any(word in uploader for word in _JUNK_CHANNEL_WORDS):
            score -= 20.0
        scores.append(max(0.0, min(100.0, score)))
    return max(scores) if scores else 40.0


def _duration_delta(track_ms, cand_s):
    track_s = (track_ms or 0) / 1000.0
    if not track_s or cand_s is None or float(cand_s) <= 0:
        return None, None
    delta = abs(track_s - float(cand_s))
    return delta, delta / track_s * 100.0


def _duration_seconds(value):
    """Candidate runtime in whole seconds; None when unknown or non-numeric."""
    if value is None or value == "":
        return None
    try:
        return int(round(float(value)))
    except (TypeError, ValueError):
        return None


def _duration_score(track_ms, cand_s):
    track_s = (track_ms or 0) / 1000.0
    delta, pct = _duration_delta(track_ms, cand_s)
    if delta is None:
        return 55.0
    # Banded tolerance instead of an exponential: a 25-second-overshoot
    # "live version" must not survive next to an exact studio copy.
    if delta <= max(3.0, track_s * 0.01):
        return 100.0
    if pct <= 3.0:
        return 90.0
    if pct <= 5.0:
        return 75.0
    if pct <= 10.0:
        return 50.0
    return 25.0


def rank_candidates(track_json, candidates_json, strictness=1, top_n=3):
    """Pick the best YouTube candidate for a metadata track.

    track_json: {"title","artist","album","durationMs","deezerDurationMs"}
    candidates_json: [{"id","url","title","uploader","channel","duration"}]
    strictness: 0=loose, 1=normal, 2=strict
    top_n: how many ranked candidates to keep for the review sheet.

    returns {"ok","index","id","url","title","score","uploader","channel",
    "duration","candidates":[...],"rejected":[...]} where candidates is the
    top_n list with per-component reasons and the candidate's uploader,
    channel and duration (whole seconds, null when unknown) echoed back, and
    rejected names the duration-vetoed uploads.
    """
    try:
        track = json.loads(track_json) if isinstance(track_json, str) else dict(track_json or {})
        candidates = json.loads(candidates_json) if isinstance(candidates_json, str) else list(candidates_json or [])
        title = track.get("title", "")
        artist = track.get("artist", "")
        duration_ms = track.get("durationMs", 0)
        deezer_ms = track.get("deezerDurationMs", 0)
        try:
            keep = max(1, int(top_n))
        except (TypeError, ValueError):
            keep = 3

        long_form = (duration_ms or 0) > 1800_000
        track_s = (duration_ms or 0) / 1000.0
        ranked = []
        rejected = []
        for i, cand in enumerate(candidates):
            cand_title = cand.get("title", "") or ""
            cand_s = cand.get("duration")
            # An audiobook cannot be a fraction of its own runtime: a trailer,
            # an excerpt or a single part is a different recording. Only a
            # known duration can be vetoed — missing data stays neutral.
            if (
                long_form
                and track_s > 0
                and cand_s is not None
                and float(cand_s) > 0
                and float(cand_s) < track_s * 0.25
                and not _is_part_upload(cand_title)
            ):
                rejected.append(
                    {
                        "index": i,
                        "id": cand.get("id") or "",
                        "title": cand_title,
                        "reason": (
                            "duration %d%% of book — below 25%% floor, "
                            "cannot be the full book"
                        )
                        % round(float(cand_s) / track_s * 100.0),
                    }
                )
                continue
            # Music is strict: a live, cover or sped-up upload is a different
            # recording, and a length off by more than a few seconds is too.
            needs_strong = False
            if not long_form and strictness >= 2:
                variant = _variant_of(title, cand_title)
                if variant:
                    rejected.append(
                        {"index": i, "id": cand.get("id") or "", "title": cand_title,
                         "reason": "%s version" % variant}
                    )
                    continue
                delta, _ = _duration_delta(duration_ms, cand_s)
                if delta is not None and delta > _MUSIC_DURATION_TOLERANCE_S:
                    if delta > _MUSIC_DURATION_STRETCH_S:
                        rejected.append(
                            {"index": i, "id": cand.get("id") or "", "title": cand_title,
                             "reason": "duration off by %ds" % round(delta)}
                        )
                        continue
                    needs_strong = True
                # The Deezer ISRC lookup pinned the album's own runtime. A
                # strict music match has to sit within a few seconds of it
                # too; past that the upload is a different recording even
                # when the catalogue length agrees.
                deezer_s = (deezer_ms or 0) / 1000.0
                if deezer_s > 0 and cand_s is not None and float(cand_s) > 0:
                    deezer_delta = abs(float(cand_s) - deezer_s)
                    if deezer_delta > _DEEZER_DURATION_TOLERANCE_S:
                        rejected.append(
                            {"index": i, "id": cand.get("id") or "", "title": cand_title,
                             "reason": "album length off by %ds" % round(deezer_delta)}
                        )
                        continue
            name = _name_score(title, artist, cand_title, long_form=long_form)
            name_floor = {0: 50.0, 1: 60.0, 2: 75.0}.get(strictness, 60.0)
            if name < name_floor:
                continue
            artist_s = _artist_score(
                artist,
                cand.get("uploader") or "",
                cand.get("channel") or "",
                cand_title,
            )
            # Long-form uploads (audiobooks) live on channels that are not the
            # author — the artist signal is weak there; the title carries it.
            artist_floor = {0: 0.0, 1: 40.0, 2: 60.0}.get(strictness, 40.0)
            if artist_s < artist_floor and not (long_form and strictness < 2):
                continue
            if needs_strong and (name < _MUSIC_STRONG_MATCH or artist_s < _MUSIC_STRONG_MATCH):
                delta, _ = _duration_delta(duration_ms, cand_s)
                rejected.append(
                    {"index": i, "id": cand.get("id") or "", "title": cand_title,
                     "reason": "duration off by %ds" % round(delta)}
                )
                continue
            _, dur_pct = _duration_delta(duration_ms, cand.get("duration"))
            if strictness == 2 and dur_pct is not None and dur_pct > 10.0:
                continue
            dur = _duration_score(duration_ms, cand.get("duration"))
            if long_form:
                final = 0.55 * name + 0.15 * artist_s + 0.30 * dur
            elif strictness == 2:
                final = 0.35 * name + 0.45 * artist_s + 0.20 * dur
            else:
                final = 0.4 * name + 0.35 * artist_s + 0.25 * dur
            reasons = [
                "title %d" % round(name),
                "artist %d" % round(artist_s),
                "duration %d" % round(dur),
            ]
            if dur_pct is None:
                reasons.append("duration unknown")
            elif dur_pct > 5.0:
                reasons.append("duration differs %d%%" % round(dur_pct))
            if long_form:
                reasons.append("long form")
            ranked.append(
                {
                    "index": i,
                    "id": cand.get("id") or "",
                    "url": cand.get("url") or "",
                    "title": cand_title,
                    "score": round(final, 1),
                    "uploader": cand.get("uploader") or "",
                    "channel": cand.get("channel") or "",
                    "duration": _duration_seconds(cand.get("duration")),
                    "reasons": reasons,
                }
            )
        if not ranked:
            error = (
                "no candidate matched the book's duration/length"
                if long_form
                else ("no exact match" if strictness >= 2 else "no candidate passed the floor")
            )
            return json.dumps({"ok": False, "error": error, "rejected": rejected})
        ranked.sort(key=lambda item: item["score"], reverse=True)
        top = ranked[:keep]
        best = dict(top[0])
        best["ok"] = True
        best["candidates"] = top
        best["rejected"] = rejected
        return json.dumps(best)
    except Exception as e:  # noqa: BLE001
        return json.dumps({"ok": False, "error": str(e)})
