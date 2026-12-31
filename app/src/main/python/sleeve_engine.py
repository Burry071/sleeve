"""Sleeve embedded download engine — Ghost-shaped task model, standard library only.

Stage B v0: the task/step lifecycle mirrors Ghost Downloader's engine
(XiaoYouChR/Ghost-Downloader-3, GPL-3.0) so Ghost's packs can be vendored on
top later, while the HTTP core uses http.client threads so it runs on Android
through Chaquopy with zero native dependencies.

Public surface (called from Kotlin via Chaquopy) — every function returns a
JSON string so the bridge has no PyObject conversion ambiguity:
    add_uri(url, options) -> '{"taskId": str}'
    progress(task_id)     -> '{"state", "downloaded", "total", "speedBps", "error"}'
    cancel(task_id)       -> '{"ok": bool}'
    pause(task_id)        -> '{"ok": bool}'
    self_test(output_dir) -> '{"ok", "bytes", "seconds", "speedBps", "workers"}'
"""

from __future__ import annotations

import hashlib
import http.client
import ipaddress
import json
import os
import random
import re
import shutil
import socket
import ssl
import threading
import time
import urllib.error
import urllib.parse
import uuid
from collections import deque
from concurrent.futures import ThreadPoolExecutor, as_completed

WAITING = "waiting"
RUNNING = "running"
COMPLETED = "completed"
ERROR = "error"
CANCELLED = "cancelled"

_CHUNK = 512 * 1024
_MAX_REDIRECTS = 6
_SPEED_WINDOW = 3.0
_FAILOVER_HTTP_STATUSES = frozenset({403, 429, 503})
_DEFAULT_THROTTLE_BPS = 32 * 1024
_DEFAULT_THROTTLE_GRACE_SECONDS = 12.0
_DEFAULT_THROTTLE_MIN_BYTES = 256 * 1024
_JOURNAL_VERSION = 2
_JOURNAL_SUFFIX = ".sleeve.meta.json"
# The journal is rewritten after this many new bytes land, not on a wall clock:
# a fast link used to rewrite and sync the whole data file several times a second.
_DEFAULT_JOURNAL_BYTES = 4 * 1024 * 1024
# Every range is written at its offset into this one preallocated file, which
# becomes the output with a rename. No second full-file copy.
_DATA_FILE = "data.part"
_DEFAULT_STEP_DOWN_BASE_DELAY = 0.25
_DEFAULT_STEP_DOWN_MAX_DELAY = 4.0
# Transient network errors a range retries in place before it gives up. The
# count resets whenever an attempt moves the range forward.
_RANGE_RETRIES = 4
# Extra tries for a 429/503 answer to the bytes=0-0 size probe.
_PROBE_RETRIES = 2
# 429/503 responses within the window before concurrency steps down a level.
# One throttle answer is retried; a second one means "fewer connections".
_THROTTLE_EVENTS_PER_LEVEL = 2
_THROTTLE_WINDOW_SECONDS = 30.0
_MAX_RETRY_AFTER_SECONDS = 30.0
_DIRECT_VIDEO_EXT = {
    ".mp4",
    ".m4v",
    ".mov",
    ".webm",
    ".mkv",
    ".avi",
    ".flv",
    ".ts",
    ".m3u8",
    ".mpd",
}


_SENSITIVE_HEADERS = frozenset({
    "authorization",
    "cookie",
    "proxy-authorization",
    "referer",
})

_CONTENT_RANGE_RE = re.compile(r"^bytes\s+(\d+)-(\d+)/(\d+|\*)$", re.IGNORECASE)


def _is_nonstandard_ipv4(host):
    """Return True if `host` uses decimal, hex, octal, or shorthand IPv4 notation."""
    parts = host.split(".")
    if not (1 <= len(parts) <= 4):
        return False
    for part in parts:
        if not part:
            return False
        if part.startswith(("0x", "0X")):
            digits = part[2:]
            if not digits or any(ch not in "0123456789abcdefABCDEF" for ch in digits):
                return False
        elif part.startswith(("0o", "0O")):
            digits = part[2:]
            if not digits or any(ch not in "01234567" for ch in digits):
                return False
        elif part.isdigit():
            continue
        else:
            return False
    return True


def _is_blocked_ip(ip):
    """Return True if `ip` is non-public (loopback, private, link-local, etc.)."""
    if isinstance(ip, ipaddress.IPv6Address):
        if ip.ipv4_mapped is not None:
            return True
        if ip.sixtofour is not None and _is_blocked_ip(ip.sixtofour):
            return True
        if ip.teredo is not None:
            server, client = ip.teredo
            if _is_blocked_ip(server) or _is_blocked_ip(client):
                return True
        if ip.is_site_local:
            return True
    return (
        ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_unspecified
        or ip.is_reserved
        or ip.is_multicast
        or not ip.is_global
    )


def _is_safe_http_url(url, allow_local=False):
    """Validate that `url` is http/https and (unless allow_local) targets a public host."""
    if not isinstance(url, str) or not url:
        return False
    if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in url):
        return False
    try:
        parsed = urllib.parse.urlsplit(url)
        _ = parsed.port
    except ValueError:
        return False
    if parsed.scheme.lower() not in ("http", "https"):
        return False
    host = parsed.hostname
    if not host:
        return False
    if allow_local:
        return True
    norm_host = host.rstrip(".")
    if not norm_host:
        return False
    if (
        norm_host == "localhost"
        or norm_host.endswith(".localhost")
        or norm_host.endswith(".local")
    ):
        return False
    ip_cand = norm_host.split("%", 1)[0]
    try:
        ip = ipaddress.ip_address(ip_cand)
    except ValueError:
        if _is_nonstandard_ipv4(norm_host):
            return False
        return True
    return not _is_blocked_ip(ip)


def _url_origin(url):
    parsed = urllib.parse.urlsplit(url)
    scheme = parsed.scheme.lower()
    host = (parsed.hostname or "").lower()
    default_port = 443 if scheme == "https" else 80
    return (scheme, host, parsed.port or default_port)


def _strip_sensitive_headers(headers):
    return {k: v for k, v in headers.items() if k.lower() not in _SENSITIVE_HEADERS}


def _is_strong_etag(etag):
    """Return True if `etag` is a non-empty strong ETag (not weak W/ or w/)."""
    if not isinstance(etag, str):
        return False
    s = etag.strip()
    return bool(s) and not s.startswith(("W/", "w/"))


def _url_hash(url):
    """SHA-256 hex digest of normalized scheme://host[:port]/path (no query/fragment/userinfo)."""
    parsed = urllib.parse.urlsplit(url or "")
    scheme = parsed.scheme.lower()
    host = (parsed.hostname or "").lower()
    if ":" in host and not host.startswith("["):
        host = f"[{host}]"
    try:
        port = parsed.port
    except ValueError:
        port = None
    default_port = 443 if scheme == "https" else (80 if scheme == "http" else None)
    netloc = f"{host}:{port}" if (port is not None and port != default_port) else host
    path = parsed.path or "/"
    normalized = f"{scheme}://{netloc}{path}"
    return hashlib.sha256(normalized.encode("utf-8")).hexdigest()


def _retry_after_seconds(value):
    """Delta-seconds Retry-After, clamped to 0..cap; None if absent or not seconds
    (a date-form Retry-After falls back to the normal backoff)."""
    raw = (value or "").strip()
    if not raw.isdigit():
        return None
    return min(_MAX_RETRY_AFTER_SECONDS, float(raw))


def _is_transient_network_error(exc):
    """Timeouts, resets, refused connects and TLS handshake failures, which a
    range retries. Certificate failures, SSRF blocks and DNS misses are not."""
    for err in (exc, getattr(exc, "__cause__", None)):
        if err is None:
            continue
        if isinstance(err, ssl.SSLCertVerificationError):
            return False
        if isinstance(err, (SsrfBlocked, DnsUnresolved, FailoverTrigger)):
            return False
        if isinstance(err, (TimeoutError, socket.timeout, ConnectionError, ssl.SSLError)):
            return True
        if isinstance(err, http.client.RemoteDisconnected):
            return True
    return False


def _sync_data(fd):
    """Flush a data file's bytes to storage (fdatasync where available)."""
    sync = getattr(os, "fdatasync", None) or os.fsync
    sync(fd)


def _step_down_workers(current):
    """Monotonic concurrency step-down ladder: >4 -> 4, >2 -> 2, >1 -> 1, else 0."""
    n = int(current)
    if n > 4:
        return 4
    if n > 2:
        return 2
    if n > 1:
        return 1
    return 0


def _real_prefix(path):
    real = os.path.realpath(path)
    return real if real.endswith(os.sep) else real + os.sep


def _is_safe_basename(name):
    return (
        isinstance(name, str)
        and bool(name)
        and name not in (".", "..")
        and "/" not in name
        and "\\" not in name
        and ".." not in name
        and os.path.basename(name) == name
    )


def _safe_remove_file_inside(path, parent_prefix):
    if not os.path.lexists(path) or os.path.islink(path):
        return False
    if not os.path.realpath(path).startswith(parent_prefix):
        return False
    if not os.path.isfile(path):
        return False
    try:
        os.remove(path)
        return True
    except OSError:
        return False


def _safe_rmtree_inside(path, parent_prefix):
    if not os.path.lexists(path) or os.path.islink(path):
        return False
    if not os.path.realpath(path).startswith(parent_prefix):
        return False
    if os.path.isfile(path):
        try:
            os.remove(path)
            return True
        except OSError:
            return False
    if not os.path.isdir(path):
        return False
    for root, dirs, files in os.walk(path, topdown=False, followlinks=False):
        for fname in files:
            fpath = os.path.join(root, fname)
            if os.path.islink(fpath):
                continue
            if not os.path.realpath(fpath).startswith(parent_prefix):
                continue
            try:
                os.remove(fpath)
            except OSError:
                pass
        for dname in dirs:
            dpath = os.path.join(root, dname)
            if os.path.islink(dpath):
                continue
            if not os.path.realpath(dpath).startswith(parent_prefix):
                continue
            try:
                os.rmdir(dpath)
            except OSError:
                pass
    try:
        os.rmdir(path)
        return True
    except OSError:
        return False


def _clear_checkpoint_paths(output_path, keep_part_dir=None):
    """Safely remove checkpoint journal, temp files, and .parts-* dirs for `output_path`."""
    parent_dir = os.path.dirname(os.path.abspath(output_path))
    file_name = os.path.basename(output_path)
    if not os.path.isdir(parent_dir) or not _is_safe_basename(file_name):
        return 0
    parent_prefix = _real_prefix(parent_dir)
    removed = 0
    for suffix in (_JOURNAL_SUFFIX, _JOURNAL_SUFFIX + ".tmp", ".tmp"):
        target = os.path.join(parent_dir, file_name + suffix)
        if _safe_remove_file_inside(target, parent_prefix):
            removed += 1
    parts_prefix = file_name + ".parts-"
    keep_real = os.path.realpath(keep_part_dir) if keep_part_dir else None
    try:
        entries = os.listdir(parent_dir)
    except OSError:
        entries = []
    for entry in entries:
        if not entry.startswith(parts_prefix):
            continue
        candidate = os.path.join(parent_dir, entry)
        if os.path.islink(candidate):
            continue
        if keep_real is not None and os.path.realpath(candidate) == keep_real:
            continue
        if _safe_rmtree_inside(candidate, parent_prefix):
            removed += 1
    return removed


def clear_checkpoint(output_dir, file_name):
    """Safely remove Ghost checkpoint artifacts for `file_name` inside `output_dir`."""
    if not isinstance(output_dir, str) or not output_dir or not os.path.isdir(output_dir):
        return json.dumps({"ok": False, "removed": 0})
    if not _is_safe_basename(file_name):
        return json.dumps({"ok": False, "removed": 0})
    output_path = os.path.join(output_dir, file_name)
    removed = _clear_checkpoint_paths(output_path)
    return json.dumps({"ok": True, "removed": removed})


class Cancelled(Exception):
    pass


class _RoundAborted(Exception):
    """Internal signal that the current round was aborted for adaptive step-down."""


class _StepDownSignal(Exception):
    """Internal signal from a segmented worker to monotonically reduce concurrency."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class _Throttled(Exception):
    """A range got 429/503. The worker backs off and retries the range."""

    def __init__(self, reason, retry_after=None):
        super().__init__(reason)
        self.reason = reason
        self.retry_after = retry_after


class FailoverTrigger(IOError):
    """Raised when a stream hits 403/429/503 or sustained throttling so the
    caller can fail over cleanly to the fallback downloader."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class SsrfBlocked(IOError):
    """Raised when a connect target resolves to loopback/private/metadata space.

    Surfaced to Kotlin as `ssrfBlocked` so the ladder fails closed instead of
    retrying the same URL through yt-dlp (which does its own, unpinned DNS).
    """

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class DnsUnresolved(IOError):
    """Raised when the host a connect is pinned to cannot be resolved.

    A retryable network error, but terminal for the ladder: yt-dlp would do its
    own unpinned lookup, so Kotlin must not hand the URL to it. Reported as
    `dnsUnresolved`, never as an SSRF block.
    """

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


def should_failover_to_fallback(error="", failover_reason=""):
    """Return True when a Ghost failure indicates host refusal or throttling
    that should automatically fall over to yt-dlp."""
    if failover_reason and str(failover_reason).strip():
        return True
    lower = (error or "").lower()
    return any(
        token in lower
        for token in (
            "http 403",
            "http 429",
            "http 503",
            "throttled",
            "server ignored range",
        )
    )


class SegmentedHttpStep:
    """One HTTP resource downloaded with parallel range requests, resumable.

    Mirrors Ghost's HttpTaskStep contract: probe, segment with N subworkers,
    fall back to a single stream when the server rejects ranges.
    """

    def __init__(
        self,
        url,
        output_path,
        headers=None,
        user_agent=None,
        subworkers=8,
        throttle_bps=_DEFAULT_THROTTLE_BPS,
        throttle_grace_seconds=_DEFAULT_THROTTLE_GRACE_SECONDS,
        throttle_min_bytes=_DEFAULT_THROTTLE_MIN_BYTES,
        on_failover=None,
        journal_bytes=_DEFAULT_JOURNAL_BYTES,
        step_down_base_delay=_DEFAULT_STEP_DOWN_BASE_DELAY,
        step_down_max_delay=_DEFAULT_STEP_DOWN_MAX_DELAY,
    ):
        self.url = url
        # Redirect-resolved GET target (set by probe). Range fetches must use
        # the FINAL url: the original can 302 on every request, and a raw
        # http.client GET on a 302 is a non-200 status, not a transfer.
        self._final_url = url
        self._initial_is_public = _is_safe_http_url(url, allow_local=False)
        self._initial_origin = (
            _url_origin(url) if _is_safe_http_url(url, allow_local=True) else None
        )
        self.output_path = output_path
        self.headers = dict(headers or {})
        if user_agent:
            self.headers["User-Agent"] = user_agent
        self.subworkers = max(1, int(subworkers))
        self._active_workers = self.subworkers
        self.state = WAITING
        self.error = ""
        self.failover_reason = ""
        self.ssrf_blocked = False
        self.dns_unresolved = False
        self._downloaded = 0
        self.total = -1
        self._lock = threading.RLock()
        self._journal_lock = threading.Lock()
        self._samples = deque()
        self._prev_sample = None
        self._segments = []
        self._segment_bounds = []
        self._tls = threading.local()
        self._cancel = threading.Event()
        self._user_cancelled = False
        # Live connections, so cancel() can close them and unblock a reader.
        self._conns = set()
        # Validators captured during probe() for If-Range and checkpoint resume.
        self._if_range = None
        self._probe_etag = None
        self._probe_last_modified = None
        self._journal_bytes = max(0, int(journal_bytes))
        # Bytes already covered by the last journal write. The next routine
        # write waits until another `_journal_bytes` land.
        self._journaled_bytes = 0
        # Pause stops the workers but keeps the checkpoint; cancel wipes it.
        self._paused = False
        # Shared fd of the preallocated data file during a segmented run.
        self._data_fd = None
        # Monotonic times of recent 429/503 answers at the current level.
        self._throttle_events = []
        # Adaptive worker step-down backoff bounds.
        self._step_down_base_delay = max(0.0, float(step_down_base_delay))
        self._step_down_max_delay = max(0.0, float(step_down_max_delay))
        # Auto-failover throttling guard.
        self._throttle_bps = max(0, int(throttle_bps))
        self._throttle_grace_seconds = max(0.0, float(throttle_grace_seconds))
        self._throttle_min_bytes = max(0, int(throttle_min_bytes))
        self._low_speed_since = None
        self._on_failover = on_failover
        self._failover_notified = False

    # -- progress bookkeeping -------------------------------------------------

    def _engine_name(self):
        with self._lock:
            workers = self._active_workers
        return f"Ghost {workers}x" if workers > 1 else "Ghost"

    def _has_validator(self):
        return _is_strong_etag(self._probe_etag) or bool(self._probe_last_modified)

    def _notify_failover(self, reason):
        callback = None
        with self._lock:
            if not self.failover_reason:
                self.failover_reason = reason
            if not self._failover_notified and self._on_failover is not None:
                self._failover_notified = True
                callback = self._on_failover
        if callback is not None:
            try:
                callback(reason)
            except Exception:
                pass

    def _trigger_failover(self, reason):
        self._notify_failover(reason)
        raise FailoverTrigger(reason)

    def _check_throttle(self, now=None):
        if self._throttle_bps <= 0 or self._throttle_grace_seconds <= 0.0:
            return
        if now is None:
            now = time.monotonic()
        trigger_reason = None
        with self._lock:
            if self.state != RUNNING or self._cancel.is_set():
                return
            if self.total >= 0 and self.total < self._throttle_min_bytes:
                return
            speed, elapsed = self._speed_and_window()
            min_window = min(2.0, self._throttle_grace_seconds)
            if elapsed < min_window:
                return
            if speed < self._throttle_bps:
                if self._low_speed_since is None:
                    self._low_speed_since = now
                elif now - self._low_speed_since >= self._throttle_grace_seconds:
                    trigger_reason = "throttled"
            else:
                self._low_speed_since = None
        if trigger_reason is not None:
            managed = bool(getattr(self._tls, "managed_segment", False))
            with self._lock:
                active = self._active_workers
            if managed and active > 1:
                raise _StepDownSignal(trigger_reason)
            self._trigger_failover(trigger_reason)

    def _add_bytes(self, n, segment_index=None):
        now = time.monotonic()
        if segment_index is None:
            segment_index = getattr(self._tls, "segment_index", None)
        with self._lock:
            self._downloaded += n
            samples = self._samples
            samples.append((now, self._downloaded))
            while samples and now - samples[0][0] > _SPEED_WINDOW:
                self._prev_sample = samples.popleft()
            if segment_index is not None and 0 <= segment_index < len(self._segments):
                seg = self._segments[segment_index]
                seg["downloaded"] += n
                if seg["total"] > 0 and seg["downloaded"] > seg["total"]:
                    seg["downloaded"] = seg["total"]

    def _set_segment_active(self, segment_index, active, completed=False):
        with self._lock:
            if 0 <= segment_index < len(self._segments):
                seg = self._segments[segment_index]
                seg["active"] = bool(active)
                if completed and seg["total"] > 0:
                    seg["downloaded"] = seg["total"]

    def _speed_and_window(self):
        with self._lock:
            if len(self._samples) >= 2:
                (t0, b0), (t1, b1) = self._samples[0], self._samples[-1]
            elif len(self._samples) == 1 and self._prev_sample is not None:
                (t0, b0), (t1, b1) = self._prev_sample, self._samples[0]
            else:
                return 0, 0.0
            dt = t1 - t0
            return (int((b1 - b0) / dt) if dt > 0.2 else 0), dt

    def _speed(self):
        speed, _ = self._speed_and_window()
        return speed

    def snapshot(self):
        with self._lock:
            return {
                "state": self.state,
                "downloaded": self._downloaded,
                "total": self.total,
                "speedBps": self._speed(),
                "error": self.error,
                "engine": self._engine_name(),
                "segments": [dict(seg) for seg in self._segments],
                "failoverReason": self.failover_reason,
                "ssrfBlocked": self.ssrf_blocked,
                "dnsUnresolved": self.dns_unresolved,
            }

    # -- checkpoint resume journal --------------------------------------------

    def _journal_due(self):
        with self._lock:
            return (self._downloaded - self._journaled_bytes) >= self._journal_bytes

    def _write_journal(self, meta_path, part_dir, force=False):
        """Atomically persist `.sleeve.meta.json` (throttled by bytes unless `force=True`).

        The journal is advisory: it records progress without syncing the data
        file, because every range writes at its own offset and a resume simply
        refetches from the journaled offsets. The data file is synced once
        before the final rename and once before a checkpoint is preserved, so a
        routine journal write never pays for an fdatasync of the whole file.
        """
        if not self._has_validator() or not part_dir or self.total <= 0:
            return
        if not force and not self._journal_due():
            return
        # A routine write never waits on another worker's journal write.
        if not self._journal_lock.acquire(blocking=force):
            return
        try:
            if not force and not self._journal_due():
                return
            self._write_journal_snapshot(meta_path, part_dir)
        finally:
            self._journal_lock.release()

    def _write_journal_snapshot(self, meta_path, part_dir):
        """One journal write. Call with `_journal_lock` held."""
        with self._lock:
            if not self._segments or len(self._segments) != len(self._segment_bounds):
                return
            segs = [
                {
                    "index": i,
                    "start": s,
                    "end": e,
                    "downloaded": min(self._segments[i]["downloaded"], e - s + 1),
                }
                for i, (s, e) in enumerate(self._segment_bounds)
            ]
            self._journaled_bytes = self._downloaded
        self._write_journal_payload(meta_path, part_dir, segs)

    def _write_journal_payload(self, meta_path, part_dir, segs):
        etag = self._probe_etag if _is_strong_etag(self._probe_etag) else None
        last_mod = self._probe_last_modified or None
        if not etag and not last_mod:
            return
        part_dir_name = os.path.basename(part_dir)
        if not _is_safe_basename(part_dir_name):
            return
        payload = {
            "version": _JOURNAL_VERSION,
            "urlHash": _url_hash(self.url),
            "etag": etag,
            "lastModified": last_mod,
            "contentLength": self.total,
            "partDir": part_dir_name,
            "segments": segs,
            "updatedAt": time.time(),
        }
        tmp_meta = meta_path + ".tmp"
        encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        try:
            with open(tmp_meta, "wb") as fh:
                fh.write(encoded)
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp_meta, meta_path)
        except OSError:
            try:
                if os.path.exists(tmp_meta):
                    os.remove(tmp_meta)
            except OSError:
                pass

    def _load_valid_journal(self, meta_path):
        """Strictly validate `.sleeve.meta.json` before resuming; return None on any mismatch."""
        if self.total <= 0 or not self._has_validator():
            return None
        if not os.path.lexists(meta_path) or os.path.islink(meta_path) or not os.path.isfile(meta_path):
            return None
        parent_dir = os.path.dirname(os.path.abspath(self.output_path))
        if not os.path.isdir(parent_dir):
            return None
        parent_prefix = _real_prefix(parent_dir)
        if not os.path.realpath(meta_path).startswith(parent_prefix):
            return None
        try:
            with open(meta_path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
        except (OSError, ValueError, TypeError):
            return None
        if not isinstance(data, dict):
            return None
        version = data.get("version")
        if isinstance(version, bool) or version != _JOURNAL_VERSION:
            return None
        # A checkpoint belongs to the URL that wrote it: two files in one
        # directory can share a name, and a mismatched checkpoint must never
        # resume another URL's offsets.
        url_hash = data.get("urlHash")
        if not isinstance(url_hash, str) or url_hash != _url_hash(self.url):
            return None
        content_length = data.get("contentLength")
        if (
            isinstance(content_length, bool)
            or not isinstance(content_length, int)
            or content_length != self.total
        ):
            return None

        # Validator match: strong ETag takes strict precedence; weak ETags are always rejected.
        j_etag = data.get("etag")
        j_last_mod = data.get("lastModified")
        if j_etag is not None and not _is_strong_etag(j_etag):
            return None
        if _is_strong_etag(self._probe_etag):
            if not _is_strong_etag(j_etag) or j_etag != self._probe_etag:
                return None
        elif self._probe_last_modified:
            if j_etag is not None:
                return None
            if (
                not isinstance(j_last_mod, str)
                or not j_last_mod
                or j_last_mod != self._probe_last_modified
            ):
                return None
        else:
            return None

        # partDir must be a single safe basename pointing to a non-symlink dir inside parent_dir.
        part_dir_name = data.get("partDir")
        expected_prefix = os.path.basename(self.output_path) + ".parts-"
        if (
            not _is_safe_basename(part_dir_name)
            or not part_dir_name.startswith(expected_prefix)
            or len(part_dir_name) <= len(expected_prefix)
        ):
            return None
        part_dir = os.path.join(parent_dir, part_dir_name)
        if os.path.islink(part_dir) or not os.path.isdir(part_dir):
            return None
        if not os.path.realpath(part_dir).startswith(parent_prefix):
            return None
        part_dir_prefix = _real_prefix(part_dir)

        # Contiguous segments covering [0 .. self.total - 1].
        raw_segments = data.get("segments")
        if not isinstance(raw_segments, list) or not raw_segments:
            return None
        bounds = []
        downloaded_list = []
        expected_start = 0
        for i, seg in enumerate(raw_segments):
            if not isinstance(seg, dict):
                return None
            idx = seg.get("index")
            s = seg.get("start")
            e = seg.get("end")
            d = seg.get("downloaded")
            if any(isinstance(v, bool) or not isinstance(v, int) for v in (idx, s, e, d)):
                return None
            if idx != i or s != expected_start or s < 0 or e < s or e >= self.total:
                return None
            seg_len = e - s + 1
            if d < 0 or d > seg_len:
                return None
            bounds.append((s, e))
            downloaded_list.append(d)
            expected_start = e + 1
        if expected_start != self.total:
            return None

        # Offsets are trusted only against the one preallocated data file,
        # which must be a regular file of exactly contentLength bytes.
        data_path = os.path.join(part_dir, _DATA_FILE)
        if os.path.islink(data_path):
            return None
        if os.path.lexists(data_path):
            if not os.path.isfile(data_path):
                return None
            if not os.path.realpath(data_path).startswith(part_dir_prefix):
                return None
            try:
                size = os.path.getsize(data_path)
            except OSError:
                return None
            if size != self.total:
                return None
        elif any(d > 0 for d in downloaded_list):
            return None
        # Bytes past a journaled offset may be a torn write. Nothing to cut:
        # each range resumes at its offset and overwrites them.
        return part_dir, bounds, downloaded_list

    # -- HTTP -----------------------------------------------------------------

    def _resolve_pinned_peers(self, host, port):
        """Resolve `host` once and return every sockaddr, all validated.

        Any blocked A/AAAA on a public-origin download fails closed (no
        "prefer the public sibling"). DNS failure is a plain network error,
        not an SSRF block.
        """
        try:
            infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
        except socket.gaierror as exc:
            self._mark_dns_unresolved()
            raise DnsUnresolved(f"Unable to resolve host {host}: {exc}") from exc
        peers = []
        for _family, _type, _proto, _canon, sockaddr in infos:
            if not sockaddr:
                continue
            try:
                ip = ipaddress.ip_address(str(sockaddr[0]).split("%", 1)[0])
            except ValueError:
                continue
            if self._initial_is_public and _is_blocked_ip(ip):
                self._mark_ssrf_blocked()
                raise SsrfBlocked(f"ssrf blocked: {host} resolved to non-public {ip}")
            if sockaddr not in peers:
                peers.append(sockaddr)
        if not peers:
            self._mark_dns_unresolved()
            raise DnsUnresolved(f"Unable to resolve host {host}: no usable address")
        return peers

    def _mark_dns_unresolved(self):
        with self._lock:
            self.dns_unresolved = True

    def _mark_ssrf_blocked(self):
        with self._lock:
            self.ssrf_blocked = True

    def _connect(self, parsed):
        host = parsed.hostname
        if not host:
            raise IOError("missing host")
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        # Resolve here and dial only those validated addresses, so a DNS
        # rebind after the Kotlin-side check cannot land the socket on
        # loopback/LAN/metadata. http.client keeps the original hostname for
        # the Host header and TLS SNI/cert checks; only the TCP peer is pinned.
        peers = self._resolve_pinned_peers(host, port)

        def _dial(timeout):
            # Walk every validated address like socket.create_connection(host)
            # would (a dead AAAA must not sink a working A); never re-resolve.
            last_err = None
            for peer in peers:
                family = socket.AF_INET6 if len(peer) == 4 else socket.AF_INET
                sock = None
                try:
                    sock = socket.socket(family, socket.SOCK_STREAM)
                    if timeout is not None:
                        sock.settimeout(timeout)
                    sock.connect(peer)
                    return sock
                except OSError as exc:
                    last_err = exc
                    if sock is not None:
                        try:
                            sock.close()
                        except OSError:
                            pass
            raise OSError(f"connect failed for {host}") from last_err

        if parsed.scheme == "https":
            conn = http.client.HTTPSConnection(
                host, port, context=ssl.create_default_context(), timeout=30
            )

            def _connect_pinned(connection=conn):
                sock = _dial(connection.timeout)
                connection.sock = connection._context.wrap_socket(sock, server_hostname=host)

            conn.connect = _connect_pinned
        else:
            conn = http.client.HTTPConnection(host, port, timeout=30)

            def _connect_pinned_http(connection=conn):
                connection.sock = _dial(connection.timeout)

            conn.connect = _connect_pinned_http
        round_abort = getattr(self._tls, "round_abort", None)
        with self._lock:
            if self._cancel.is_set():
                try:
                    conn.close()
                except Exception:
                    pass
                raise Cancelled()
            if round_abort is not None and round_abort.is_set():
                try:
                    conn.close()
                except Exception:
                    pass
                raise _RoundAborted()
            self._conns.add(conn)
        return conn

    def _release(self, conn, resp=None):
        """Close a tracked connection (and its response) exactly once."""
        with self._lock:
            self._conns.discard(conn)
        if resp is not None:
            try:
                resp.close()
            except Exception:
                pass
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass

    def _validate_url(self, url):
        if not _is_safe_http_url(url, allow_local=True):
            # Non-http(s)/malformed target (e.g. a redirect to file://): refuse
            # it as a block so yt-dlp is not handed the same URL.
            self._mark_ssrf_blocked()
            raise SsrfBlocked(f"ssrf blocked url: {url}")
        if self._initial_is_public and not _is_safe_http_url(url, allow_local=False):
            self._mark_ssrf_blocked()
            raise SsrfBlocked(f"ssrf blocked redirect to non-public host: {url}")

    def _headers_for_url(self, url, base_headers):
        if self._initial_origin is None or _url_origin(url) != self._initial_origin:
            return _strip_sensitive_headers(base_headers)
        return dict(base_headers)

    def _resolve(self):
        """Follow redirects, returning (connection, path_with_query, final_url, resp)."""
        url = self.url
        headers = dict(self.headers)
        for _ in range(_MAX_REDIRECTS):
            self._validate_url(url)
            headers = self._headers_for_url(url, headers)
            parsed = urllib.parse.urlsplit(url)
            target = parsed.path or "/"
            if parsed.query:
                target += "?" + parsed.query
            conn = self._connect(parsed)
            resp = None
            try:
                conn.request("HEAD", target, headers=headers)
                resp = conn.getresponse()
                resp.read(16)
                print(f"[engine] head {parsed.hostname} -> {resp.status}")
                if resp.status in (301, 302, 303, 307, 308):
                    location = resp.getheader("Location")
                    self._release(conn, resp)
                    if not location:
                        raise IOError("redirect without Location")
                    next_url = urllib.parse.urljoin(url, location)
                    self._validate_url(next_url)
                    if _url_origin(next_url) != _url_origin(url):
                        headers = _strip_sensitive_headers(headers)
                    url = next_url
                    continue
                return conn, target, url, resp
            except Exception:
                self._release(conn, resp)
                raise
        raise IOError("too many redirects")

    @staticmethod
    def _extract_validators(resp):
        raw_etag = (resp.getheader("ETag") or "").strip()
        strong_etag = raw_etag if _is_strong_etag(raw_etag) else None
        last_mod = (resp.getheader("Last-Modified") or "").strip() or None
        return strong_etag, last_mod

    @staticmethod
    def _extract_if_range(resp):
        strong_etag, last_mod = SegmentedHttpStep._extract_validators(resp)
        return strong_etag or last_mod

    def probe(self):
        """HEAD probe for size + range support, HEAD-fallback to 1-byte GET."""
        self._if_range = None
        self._probe_etag = None
        self._probe_last_modified = None
        conn, target, url, resp = self._resolve()
        self._final_url = url
        accept_ranges = (resp.getheader("Accept-Ranges") or "").lower() == "bytes"
        length = resp.getheader("Content-Length")
        head_etag, head_last_mod = self._extract_validators(resp)
        probe_etag, probe_last_mod = None, None
        self._release(conn, resp)
        print(f"[engine] probe final={urllib.parse.urlsplit(url).hostname} status={resp.status} ranges={accept_ranges} len={length}")
        if not accept_ranges or length is None:
            conn2, target2, url2, resp2 = self._request_range(url, 0, 0)
            # One throttled probe is not a refusal: back off (Retry-After
            # included) and ask again before handing the URL to yt-dlp.
            for attempt in range(_PROBE_RETRIES):
                if resp2.status not in (429, 503):
                    break
                retry_after = _retry_after_seconds(resp2.getheader("Retry-After"))
                self._release(conn2, resp2)
                print(f"[engine] probe HTTP {resp2.status}, retrying")
                self._backoff_wait(self._retry_delay(attempt, retry_after), None)
                conn2, target2, url2, resp2 = self._request_range(url, 0, 0)
            try:
                if resp2.status in _FAILOVER_HTTP_STATUSES:
                    self._trigger_failover(f"HTTP {resp2.status}")
                cr = resp2.getheader("Content-Range") or ""
                probe_etag, probe_last_mod = self._extract_validators(resp2)
                resp2.read(16)
                if resp2.status == 200 and not cr:
                    accept_ranges = False
                    if length is None:
                        length = resp2.getheader("Content-Length")
                elif cr.rpartition("/")[2].isdigit():
                    accept_ranges = True
                    length = cr.rpartition("/")[2]
            finally:
                self._release(conn2, resp2)
            self._final_url = url2
        self._probe_etag = head_etag or probe_etag
        self._probe_last_modified = head_last_mod or probe_last_mod
        self._if_range = self._probe_etag or self._probe_last_modified
        self.total = int(length) if length and length.isdigit() else -1
        return self.total, accept_ranges

    def _request_range(self, url, start, end):
        """Range GET on `url`, following redirects defensively (a CDN may 302
        on every request even after the probe resolved it once)."""
        redirects = 0
        headers = self._headers_for_url(url, self.headers)
        round_abort = getattr(self._tls, "round_abort", None)
        while True:
            self._validate_url(url)
            headers = self._headers_for_url(url, headers)
            parsed = urllib.parse.urlsplit(url)
            target = parsed.path or "/"
            if parsed.query:
                target += "?" + parsed.query
            conn = self._connect(parsed)
            req_headers = dict(headers)
            req_headers["Range"] = f"bytes={start}-{end}" if end is not None else f"bytes={start}-"
            if self._if_range and end is not None:
                req_headers["If-Range"] = self._if_range
            resp = None
            try:
                conn.request("GET", target, headers=req_headers)
                resp = conn.getresponse()
                if self._cancel.is_set():
                    raise Cancelled()
                if round_abort is not None and round_abort.is_set():
                    raise _RoundAborted()
                if resp.status in (301, 302, 303, 307, 308) and resp.getheader("Location"):
                    location = resp.getheader("Location")
                    resp.read(16)
                    self._release(conn, resp)
                    redirects += 1
                    if redirects >= _MAX_REDIRECTS:
                        raise IOError("too many redirects during range request")
                    next_url = urllib.parse.urljoin(url, location)
                    self._validate_url(next_url)
                    if _url_origin(next_url) != _url_origin(url):
                        headers = _strip_sensitive_headers(headers)
                    print(f"[engine] range GET redirect {redirects} -> {urllib.parse.urlsplit(next_url).hostname}")
                    url = next_url
                    continue
                print(f"[engine] range GET {parsed.hostname} -> {resp.status}")
                return conn, target, url, resp
            except Exception:
                self._release(conn, resp)
                raise

    def _stop_check(self, round_abort):
        if self._cancel.is_set():
            raise Cancelled()
        if round_abort is not None and round_abort.is_set():
            raise _RoundAborted()

    def _backoff_wait(self, delay, round_abort):
        """Sleep `delay` seconds, waking at once on cancel or a round abort."""
        deadline = time.monotonic() + max(0.0, delay)
        while True:
            self._stop_check(round_abort)
            left = deadline - time.monotonic()
            if left <= 0:
                return
            if self._cancel.wait(min(left, 0.05)):
                raise Cancelled()

    def _retry_delay(self, attempt, retry_after=None):
        base = min(self._step_down_max_delay, self._step_down_base_delay * (2 ** max(0, attempt)))
        delay = base * random.uniform(0.75, 1.25)
        if retry_after is not None:
            delay = max(delay, retry_after)
        return delay

    def _note_throttle(self, reason, start, end, range_repeat=False):
        """Record a 429/503. The first one in the window is retried in place;
        a repeat, or a second one on the same range however far apart, steps
        concurrency down a level, and at one worker it fails over to yt-dlp."""
        now = time.monotonic()
        with self._lock:
            self._throttle_events = [
                t for t in self._throttle_events if now - t <= _THROTTLE_WINDOW_SECONDS
            ]
            self._throttle_events.append(now)
            repeated = range_repeat or len(self._throttle_events) >= _THROTTLE_EVENTS_PER_LEVEL
            active = self._active_workers
        if not repeated:
            return
        if active > 1:
            raise _StepDownSignal(reason)
        self._notify_failover(reason)
        raise FailoverTrigger(f"{reason} for range {start}-{end}")

    def _run_segment(
        self,
        index,
        url,
        start,
        end,
        data_fd,
        round_abort=None,
        meta_path=None,
        part_dir=None,
    ):
        """Run one range to completion, retrying throttling and transient
        network errors in place so one bad answer does not stop the others."""
        self._tls.segment_index = index
        self._tls.managed_segment = True
        self._tls.round_abort = round_abort
        self._tls.meta_path = meta_path
        self._tls.part_dir = part_dir
        self._set_segment_active(index, True)
        completed = False
        seg_len = end - start + 1
        attempt = 0
        throttled_before = False
        try:
            while True:
                self._stop_check(round_abort)
                with self._lock:
                    done = min(self._segments[index]["downloaded"], seg_len)
                if done >= seg_len:
                    completed = True
                    break
                try:
                    self._fetch_range(url, start, end, data_fd, done)
                    completed = True
                    break
                except _Throttled as throttled:
                    self._stop_check(round_abort)
                    self._note_throttle(throttled.reason, start, end, throttled_before)
                    throttled_before = True
                    print(f"[engine] range {start}-{end} {throttled.reason}, retrying")
                    delay = self._retry_delay(attempt, throttled.retry_after)
                    attempt += 1
                except (OSError, http.client.HTTPException) as exc:
                    if not _is_transient_network_error(exc):
                        raise
                    self._stop_check(round_abort)
                    with self._lock:
                        progressed = self._segments[index]["downloaded"] > done
                    attempt = 0 if progressed else attempt + 1
                    if attempt > _RANGE_RETRIES:
                        raise
                    print(f"[engine] range {start}-{end} {type(exc).__name__}, retry {attempt}")
                    delay = self._retry_delay(attempt - 1)
                self._backoff_wait(delay, round_abort)
        finally:
            self._set_segment_active(index, False, completed=completed)
            self._tls.segment_index = None
            self._tls.managed_segment = False
            self._tls.round_abort = None
            self._tls.meta_path = None
            self._tls.part_dir = None
        if (
            completed
            and meta_path
            and part_dir
            and not self._cancel.is_set()
            and (round_abort is None or not round_abort.is_set())
        ):
            # Nothing to checkpoint once every segment is in: the run loop
            # syncs and renames next, so the last completion skips the write.
            with self._lock:
                remaining = any(
                    self._segments[i]["downloaded"] < (e - s + 1)
                    for i, (s, e) in enumerate(self._segment_bounds)
                )
            if remaining:
                self._write_journal(meta_path, part_dir, force=True)

    def _fetch_range(self, url, start, end, data_fd, done=0):
        """Fetch [start + done, end] and write it at its own offset in `data_fd`."""
        round_abort = getattr(self._tls, "round_abort", None)
        managed = bool(getattr(self._tls, "managed_segment", False))
        meta_path = getattr(self._tls, "meta_path", None)
        part_dir = getattr(self._tls, "part_dir", None)
        self._stop_check(round_abort)
        expected = end - start + 1
        if done >= expected:
            if not managed:
                self._add_bytes(expected)
            return
        if done > 0 and not managed:
            self._add_bytes(done)
        pos = start + done
        try:
            conn, _, resolved, resp = self._request_range(url, pos, end)
        except (OSError, http.client.HTTPException):
            if round_abort is not None and round_abort.is_set() and not self._cancel.is_set():
                raise _RoundAborted()
            raise
        offset = pos
        try:
            self._stop_check(round_abort)
            if resp.status == 200:
                raise RuntimeError("server ignored Range (HTTP 200) or resource changed")
            if resp.status == 403:
                self._notify_failover("HTTP 403")
                raise FailoverTrigger(f"HTTP 403 for range {start}-{end}")
            if resp.status in (429, 503):
                reason = f"HTTP {resp.status}"
                if managed:
                    raise _Throttled(reason, _retry_after_seconds(resp.getheader("Retry-After")))
                self._notify_failover(reason)
                raise FailoverTrigger(f"{reason} for range {start}-{end}")
            if resp.status != 206:
                raise IOError(f"HTTP {resp.status} for range {start}-{end}")
            cr = resp.getheader("Content-Range")
            if cr:
                m = _CONTENT_RANGE_RE.match(cr.strip())
                if not m or int(m.group(1)) != pos:
                    raise RuntimeError(
                        f"Content-Range start mismatch: expected {pos}, got {cr!r}"
                    )
            reader = getattr(resp, "read1", None) or resp.read
            try:
                while offset <= end:
                    self._stop_check(round_abort)
                    chunk = reader(min(_CHUNK, end - offset + 1))
                    if not chunk:
                        break
                    view = memoryview(chunk)
                    while view:
                        written = os.pwrite(data_fd, view, offset)
                        offset += written
                        view = view[written:]
                    self._add_bytes(len(chunk))
                    if meta_path and part_dir:
                        self._write_journal(meta_path, part_dir, force=False)
                    self._check_throttle()
            except FailoverTrigger:
                raise
            except (OSError, http.client.HTTPException):
                if round_abort is not None and round_abort.is_set() and not self._cancel.is_set():
                    raise _RoundAborted()
                raise
        finally:
            self._release(conn, resp)
        self._stop_check(round_abort)
        if offset != end + 1:
            raise IOError(f"segment truncated: {offset - start}/{expected}")

    def _stream_single(self, url):
        with self._lock:
            self._active_workers = 1
            self._segments = [
                {"index": 0, "downloaded": 0, "total": self.total, "active": True}
            ]
        self._tls.segment_index = 0
        self._tls.managed_segment = False
        completed = False
        conn, _, _, resp = self._request_range(url, 0, None)
        tmp = self.output_path + ".tmp"
        try:
            if resp.status in _FAILOVER_HTTP_STATUSES:
                self._trigger_failover(f"HTTP {resp.status}")
            if resp.status not in (200, 206):
                raise IOError(f"HTTP {resp.status}")
            reader = getattr(resp, "read1", None) or resp.read
            with open(tmp, "wb") as fh:
                while True:
                    if self._cancel.is_set():
                        raise Cancelled()
                    chunk = reader(_CHUNK)
                    if not chunk:
                        break
                    fh.write(chunk)
                    self._add_bytes(len(chunk))
                    self._check_throttle()
            # Publish only a complete file: a leftover output from an earlier
            # install may be unwritable, while replacing it needs only a
            # writable directory.
            os.replace(tmp, self.output_path)
            completed = True
        finally:
            self._set_segment_active(0, False, completed=completed)
            self._tls.segment_index = None
            self._release(conn, resp)
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass
            if completed or self._user_cancelled or self.failover_reason:
                _clear_checkpoint_paths(self.output_path)

    def run(self):
        self.state = RUNNING
        aborted_by_error = False
        print(f"[engine] step started: {urllib.parse.urlsplit(self.url).hostname}")
        try:
            total, accept_ranges = self.probe()
            print(f"[engine] run probe: total={self.total} ranges={accept_ranges}")
            if self._cancel.is_set():
                raise Cancelled()
            if not accept_ranges or self.total <= 0 or self.subworkers <= 1:
                self._stream_single(self._final_url)
            else:
                meta_path = self.output_path + _JOURNAL_SUFFIX
                resumed = self._load_valid_journal(meta_path)
                if resumed is not None:
                    part_dir, bounds, initial_downloaded = resumed
                    workers = min(self.subworkers, len(bounds), self.total)
                else:
                    _clear_checkpoint_paths(self.output_path)
                    workers = min(self.subworkers, self.total)
                    if workers <= 1:
                        self._stream_single(self._final_url)
                        self.state = CANCELLED if self._cancel.is_set() else COMPLETED
                        return
                    # A fixed ".parts" directory can be left behind by a previous
                    # install (different app UID) and then rejects every write with
                    # EACCES. A per-attempt directory can never be poisoned.
                    part_dir = self.output_path + ".parts-" + uuid.uuid4().hex[:8]
                    os.makedirs(part_dir)
                    span = self.total // workers
                    bounds = [
                        (i * span, (self.total - 1) if i == workers - 1 else ((i + 1) * span - 1))
                        for i in range(workers)
                    ]
                    initial_downloaded = [0] * len(bounds)

                data_path = os.path.join(part_dir, _DATA_FILE)
                data_fd = None
                completed = False
                fatal_exc = None
                try:
                    # O_NOFOLLOW: the journal check refused a symlinked data
                    # file; never follow one created since.
                    flags = os.O_RDWR | os.O_CREAT | getattr(os, "O_NOFOLLOW", 0)
                    flags |= getattr(os, "O_CLOEXEC", 0)
                    data_fd = os.open(data_path, flags, 0o600)
                    if os.fstat(data_fd).st_size != self.total:
                        # A sparse file reserves nothing, so check the space now.
                        vfs = os.statvfs(part_dir)
                        if vfs.f_bavail * vfs.f_frsize < self.total:
                            raise OSError(f"not enough free space: need {self.total} bytes")
                        # Sparse preallocation: every range writes at its offset.
                        os.ftruncate(data_fd, self.total)
                    with self._lock:
                        self._active_workers = workers
                        self._segment_bounds = list(bounds)
                        self._segments = [
                            {
                                "index": i,
                                "downloaded": initial_downloaded[i],
                                "total": e - s + 1,
                                "active": False,
                            }
                            for i, (s, e) in enumerate(bounds)
                        ]
                        self._throttle_events = []
                        self._downloaded = sum(initial_downloaded)
                        self._samples = deque()
                        self._prev_sample = None
                        self._low_speed_since = None
                        self._journaled_bytes = sum(initial_downloaded)
                        self._data_fd = data_fd

                    if resumed is None and self._has_validator():
                        self._write_journal(meta_path, part_dir, force=True)

                    step_index = 0
                    while True:
                        if self._cancel.is_set():
                            raise Cancelled()
                        pending = []
                        with self._lock:
                            current_workers = self._active_workers
                            for i, (s, e) in enumerate(bounds):
                                if self._segments[i]["downloaded"] < (e - s + 1):
                                    pending.append((i, s, e))
                        if not pending:
                            break

                        round_abort = threading.Event()
                        step_down_reason = None
                        pool = ThreadPoolExecutor(max_workers=current_workers)
                        try:
                            futures = [
                                pool.submit(
                                    self._run_segment,
                                    i,
                                    self._final_url,
                                    s,
                                    e,
                                    data_fd,
                                    round_abort,
                                    meta_path,
                                    part_dir,
                                )
                                for i, s, e in pending
                            ]
                            for f in as_completed(futures):
                                try:
                                    f.result()
                                except _StepDownSignal as sig:
                                    if step_down_reason is None:
                                        step_down_reason = sig.reason
                                        self._abort_round(round_abort)
                                except _RoundAborted:
                                    continue
                                except Cancelled:
                                    if step_down_reason is not None and not self._cancel.is_set():
                                        continue
                                    if not self._user_cancelled:
                                        self._abort_on_error()
                                    raise
                                except (FailoverTrigger, RuntimeError):
                                    if not self._cancel.is_set():
                                        aborted_by_error = True
                                    self._abort_on_error()
                                    raise
                                except Exception:
                                    if step_down_reason is not None and not self._cancel.is_set():
                                        continue
                                    if not self._cancel.is_set():
                                        aborted_by_error = True
                                    self._abort_on_error()
                                    raise
                        finally:
                            pool.shutdown(wait=True, cancel_futures=True)

                        if step_down_reason is not None:
                            if self._cancel.is_set():
                                raise Cancelled()
                            next_workers = _step_down_workers(current_workers)
                            if next_workers <= 0:
                                self._trigger_failover(step_down_reason)
                            with self._lock:
                                if next_workers < self._active_workers:
                                    self._active_workers = next_workers
                                self._low_speed_since = None
                                self._samples = deque()
                                self._prev_sample = None
                                self._throttle_events = []
                            if self._has_validator():
                                self._write_journal(meta_path, part_dir, force=True)
                            delay = self._retry_delay(step_index)
                            step_index += 1
                            if delay > 0 and self._cancel.wait(delay):
                                raise Cancelled()
                            continue
                        break

                    # Durable before visible: sync, then publish with one rename.
                    _sync_data(data_fd)
                    with self._lock:
                        self._data_fd = None
                    os.close(data_fd)
                    data_fd = None
                    os.replace(data_path, self.output_path)
                    completed = True
                except Exception as exc:
                    fatal_exc = exc
                    raise
                finally:
                    # Journal writes after this point must not sync a closed fd.
                    with self._lock:
                        self._data_fd = None
                    if data_fd is not None:
                        # A kept checkpoint's journal may only claim synced bytes.
                        try:
                            _sync_data(data_fd)
                        except OSError:
                            pass
                        try:
                            os.close(data_fd)
                        except OSError:
                            pass
                    # Always remove the journal's temp file.
                    parent_dir = os.path.dirname(os.path.abspath(self.output_path))
                    parent_prefix = _real_prefix(parent_dir) if os.path.isdir(parent_dir) else ""
                    meta_tmp = meta_path + ".tmp"
                    if parent_prefix:
                        _safe_remove_file_inside(meta_tmp, parent_prefix)
                    elif os.path.exists(meta_tmp):
                        try:
                            os.remove(meta_tmp)
                        except OSError:
                            pass

                    with self._lock:
                        saved_bytes = 0 if completed else self._downloaded

                    should_preserve = (
                        not completed
                        and not self._user_cancelled
                        and not self.failover_reason
                        and not isinstance(fatal_exc, (FailoverTrigger, RuntimeError))
                        and (
                            (self._paused and isinstance(fatal_exc, Cancelled))
                            or isinstance(fatal_exc, (OSError, http.client.HTTPException))
                        )
                        and self._has_validator()
                        and saved_bytes > 0
                    )
                    if should_preserve:
                        self._write_journal(meta_path, part_dir, force=True)
                    else:
                        if parent_prefix:
                            _safe_remove_file_inside(meta_path, parent_prefix)
                            _safe_rmtree_inside(part_dir, parent_prefix)
                        else:
                            if os.path.exists(meta_path):
                                try:
                                    os.remove(meta_path)
                                except OSError:
                                    pass
                            try:
                                shutil.rmtree(part_dir, ignore_errors=True)
                            except OSError:
                                pass
            self.state = CANCELLED if self._cancel.is_set() else COMPLETED
        except Cancelled:
            self.state = CANCELLED
        except Exception as exc:  # noqa: BLE001 - surfaced to Kotlin as step error
            if self._cancel.is_set() and not aborted_by_error:
                # The read failure is the cancel landing: cancel() shuts the
                # socket down under a blocked read. Reporting ERROR here would
                # turn a user cancel into a failure card.
                self.state = CANCELLED
            else:
                with self._lock:
                    self.error = str(exc)
                    # A DNS miss swallowed during step-down must not relabel a
                    # later 403 or reset: report DNS only when it ended the run.
                    self.dns_unresolved = isinstance(exc, DnsUnresolved)
                    self.state = ERROR

    def _close_tracked_connections(self):
        # A thread blocked in resp.read() only notices on the next chunk.
        # Shutting the tracked sockets down makes that read fail now.
        with self._lock:
            conns = list(self._conns)
            self._conns.clear()
        for conn in conns:
            sock = getattr(conn, "sock", None)
            if sock is not None:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
            try:
                conn.close()
            except Exception:
                pass

    def _abort_round(self, round_abort):
        round_abort.set()
        self._close_tracked_connections()

    def _abort_on_error(self):
        self._cancel.set()
        self._close_tracked_connections()

    def pause(self):
        """Stop the workers and keep the checkpoint so Resume continues from it."""
        with self._lock:
            self._paused = True
        self._cancel.set()
        self._close_tracked_connections()

    def cancel(self):
        with self._lock:
            if self._paused:
                # Pause already stopped the workers and owns the checkpoint;
                # the teardown that follows a pause must not turn it into a wipe.
                self._cancel.set()
                return
            self._user_cancelled = True
        self._cancel.set()
        self._close_tracked_connections()


def _java_to_dict(m):
    """Chaquopy passes Kotlin Maps as java.util.Map objects, which Python's
    dict() cannot iterate. Convert through keySet()/get() explicitly."""
    if m is None:
        return {}
    result = {}
    try:
        for k in m.keySet():
            result[str(k)] = m.get(k)
    except AttributeError:
        try:
            result = dict(m)
        except Exception:
            result = {}
    return result


class Task:
    def __init__(self, url, options):
        opts = _java_to_dict(options)
        self.id = uuid.uuid4().hex[:12]
        self.url = url
        # Defense in depth: the bridge is trusted, but never let a path
        # separator or dot-dot through into the output file name, and keep
        # the worker pool bounded.
        raw_name = str(
            opts.get("fileName")
            or os.path.basename(urllib.parse.urlsplit(url).path)
            or "download.bin"
        )
        safe_name = os.path.basename(raw_name.replace("\\", "/")) or "download.bin"
        self.step = SegmentedHttpStep(
            url,
            output_path=os.path.join(
                str(opts.get("outputDir") or os.getcwd()),
                safe_name,
            ),
            headers=_java_to_dict(opts.get("headers")),
            user_agent=opts.get("userAgent"),
            subworkers=max(1, min(int(opts.get("subworkerCount") or 8), 16)),
            throttle_bps=int(opts["throttleBps"]) if opts.get("throttleBps") is not None else _DEFAULT_THROTTLE_BPS,
            throttle_grace_seconds=(
                float(opts["throttleGraceSeconds"])
                if opts.get("throttleGraceSeconds") is not None
                else _DEFAULT_THROTTLE_GRACE_SECONDS
            ),
        )
        self.thread = threading.Thread(target=self.step.run, daemon=True)

    def start(self):
        self.thread.start()


_ENGINE_LOCK = threading.Lock()
_GALLERY_LOCK = threading.Lock()
_TASKS: dict[str, Task] = {}
# Final verdicts of settled tasks, so a late poll still gets its answer after
# the live Task is evicted. Oldest entries fall out past _TASK_HISTORY_MAX.
_TASK_HISTORY: dict[str, dict] = {}
_TASK_HISTORY_MAX = 8


def _remember_terminal(task_id, snap):
    """Record a settled snapshot, oldest first. Call under _ENGINE_LOCK."""
    _TASK_HISTORY.pop(task_id, None)
    _TASK_HISTORY[task_id] = snap
    while len(_TASK_HISTORY) > _TASK_HISTORY_MAX:
        _TASK_HISTORY.pop(next(iter(_TASK_HISTORY)), None)


def add_uri(url, options=None):
    if isinstance(options, str):
        opts = json.loads(options) if options else {}
    else:
        opts = _java_to_dict(options)
    task = Task(url, opts)
    with _ENGINE_LOCK:
        _TASKS[task.id] = task
    task.start()
    return json.dumps({"taskId": task.id})


def progress(task_id):
    with _ENGINE_LOCK:
        task = _TASKS.get(task_id)
    if task is None:
        with _ENGINE_LOCK:
            settled = _TASK_HISTORY.get(task_id)
        if settled is not None:
            return json.dumps(settled)
        return json.dumps({"state": ERROR, "error": "unknown task"})
    snap = task.step.snapshot()
    snap["taskId"] = task_id
    if snap["state"] in (COMPLETED, ERROR, CANCELLED):
        # A settled task pins a finished thread and its step. Keep only the
        # verdict: nothing else reads the live object again, and a long
        # session would otherwise grow without bound.
        with _ENGINE_LOCK:
            _TASKS.pop(task_id, None)
            _remember_terminal(task_id, snap)
    return json.dumps(snap)


def cancel(task_id):
    settled = None
    with _ENGINE_LOCK:
        task = _TASKS.get(task_id)
        if task is None:
            settled = _TASK_HISTORY.get(task_id)
    if task is None:
        if settled is not None:
            # Already finished: cancelling is a no-op that still succeeds, and
            # the caller gets the final verdict it may have missed.
            return json.dumps({"ok": True, **settled})
        return json.dumps({"ok": False})
    task.step.cancel()
    return json.dumps({"ok": True})


def pause(task_id):
    """Stop a running task and keep its checkpoint for Resume."""
    with _ENGINE_LOCK:
        task = _TASKS.get(task_id)
    if task is None:
        return json.dumps({"ok": False})
    task.step.pause()
    return json.dumps({"ok": True})


def self_test(output_dir, url="https://proof.ovh.net/files/10Mb.dat"):
    """Download ~10MB through the full segmented path; used by the settings action.

    The endpoint must support Range requests (206) so the parallel path is
    actually exercised — speed.cloudflare.com/__down ignores Range and would
    silently degrade the test to a single stream.
    """
    started = time.monotonic()
    task = Task(url, {"outputDir": output_dir, "fileName": "sleeve-selftest.bin", "subworkerCount": 8})
    task.step.run()
    seconds = time.monotonic() - started
    snap = task.step.snapshot()
    if os.path.exists(task.step.output_path):
        os.remove(task.step.output_path)
    return json.dumps({
        "ok": snap["state"] == COMPLETED,
        "bytes": snap["downloaded"],
        "seconds": round(seconds, 2),
        "speedBps": snap["speedBps"],
        "workers": task.step.subworkers,
        "state": snap["state"],
        "error": snap["error"],
    })


# ---------------------------------------------------------------------------
# gallery-dl bridge: image/media sites yt-dlp cannot serve (Pixiv, danbooru
# family, imagehosts, ...). The package is embedded under app/src/main/python;
# every one of its non-stdlib dependencies is lazily imported and guarded, so
# requests (already present) is the only hard requirement.
# ---------------------------------------------------------------------------

_GALLERY_MAX_ITEMS = 30
_GALLERY_UA = (
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko)"
    " Chrome/126.0 Mobile Safari/537.36"
)


def gallery_matches(url):
    try:
        from gallery_dl import extractor

        # gallery-dl's registry is a lazily built generator; calling find()
        # from two threads (startup warmup vs a share arriving) raises
        # ValueError("generator already executing"). Serialize all registry
        # access behind one lock so a cold start cannot silently report "no
        # match" and skip the configure sheet.
        with _GALLERY_LOCK:
            ext = extractor.find(url)
            if ext is None:
                return False
            # gallery-dl's directlink extractor claims every media URL. A
            # direct video must still reach the configure sheet
            # (quality/audio choice), like any page-based video; direct
            # images can stay on the quick lane.
            if getattr(ext, "category", "") == "directlink":
                path = urllib.parse.urlsplit(url).path
                if os.path.splitext(path)[1].lower() in _DIRECT_VIDEO_EXT:
                    return False
            return True
    except Exception:
        return False


def _gallery_scan(ext, out, pages, depth):
    from gallery_dl.extractor.message import Message

    category = getattr(ext, "category", "")
    for msg in ext:
        if not (isinstance(msg, tuple) and len(msg) >= 2):
            continue
        kind, item_url, kwdict = msg[0], msg[1], msg[2] if len(msg) > 2 else {}
        if kind == Message.Directory:
            continue
        if not isinstance(item_url, str) or not item_url.startswith(("http://", "https://")):
            continue
        if kind == Message.Queue and depth < 1 and len(pages) < 5:
            # Child page (album/post listing): recurse one level.
            pages.append(item_url)
            continue
        if kind != Message.Url:
            continue
        filename = ""
        referer = ""
        if isinstance(kwdict, dict):
            base = kwdict.get("title") or kwdict.get("name") or kwdict.get("id") or ""
            extn = kwdict.get("extension") or ""
            if extn and not str(base).endswith("." + str(extn)):
                filename = "%s.%s" % (base, extn) if base else ""
            elif base:
                filename = str(base)
            headers = kwdict.get("_http_headers")
            if isinstance(headers, dict):
                ref = headers.get("Referer") or headers.get("referer")
                if isinstance(ref, bytes):
                    ref = ref.decode("latin-1", "ignore")
                referer = str(ref or "")
        out.append(
            {
                "url": item_url,
                "filename": filename[-120:],
                "referer": referer,
                "category": category,
            }
        )
        if len(out) >= _GALLERY_MAX_ITEMS:
            return


# True while gallery-dl's process-global config still holds a proxy this module set.
_gallery_proxy_applied = False
def _gallery_apply_proxy(config, proxy_url):
    """Route gallery-dl's requests through proxy_url for this call, and undo it for the next.

    gallery-dl's config is process-global, like the cookie path, so a proxy left
    by one call must not ride into a later call that asked for none. A call
    that never set a proxy writes nothing. proxy-env is switched off while a
    proxy is set: requests' trust_env would otherwise let HTTP_PROXY / NO_PROXY
    in the environment steer a request around it.
    """
    global _gallery_proxy_applied
    if proxy_url:
        config.set(("extractor",), "proxy", proxy_url)
        config.set(("extractor",), "proxy-env", False)
        _gallery_proxy_applied = True
    elif _gallery_proxy_applied:
        config.set(("extractor",), "proxy", None)
        config.set(("extractor",), "proxy-env", True)
        _gallery_proxy_applied = False
def _redact_proxy(text, proxy_url):
    """text with the proxy URL, its password and its Basic-auth encoding masked."""
    if not proxy_url or not isinstance(text, str):
        return text
    try:
        parts = urllib.parse.urlsplit(proxy_url)
        user, password = parts.username, parts.password
    except ValueError:
        user = password = None
    text = text.replace(proxy_url, "<proxy>")
    if password:
        import base64
        # urlsplit keeps the password percent-encoded; requests decodes it
        # before it builds the Basic header, so mask both spellings, and the
        # base64 of every user:password pairing a client could have sent.
        passwords = {password, urllib.parse.unquote(password)}
        users = {user or "", urllib.parse.unquote(user or "")}
        for u in users:
            for pw in passwords:
                pair = ("%s:%s" % (u, pw)).encode("utf-8", "ignore")
                text = text.replace(base64.b64encode(pair).decode("ascii"), "***")
        for pw in sorted(passwords, key=len, reverse=True):
            text = text.replace(pw, "***")
    return text
def gallery_resolve(url, cookies_file=None, max_items=None, proxy_url=None):
    limit = max_items or _GALLERY_MAX_ITEMS
    try:
        from gallery_dl import extractor
    except Exception as e:
        return json.dumps({"ok": False, "error": "gallery-dl import failed: %s" % e})
    try:
        try:
            from gallery_dl import config as _gdl_config
        except Exception:
            _gdl_config = None
        with _GALLERY_LOCK:
            # gallery-dl's config is process-global, so a path left by an
            # authenticated call would ride into the next anonymous one and
            # send the user's session cookies to a site it was never meant
            # for. Assign on every call, including the empty one that clears.
            if _gdl_config is None and proxy_url:
                # The proxy is what keeps gallery-dl from resolving hosts itself:
                # without a config to carry it, do not run at all.
                raise RuntimeError("gallery-dl config unavailable; refusing to run without the proxy")
            if _gdl_config is not None:
                _gdl_config.set(("extractor",), "cookies", cookies_file or None)
                _gallery_apply_proxy(_gdl_config, proxy_url)
            ext = extractor.find(url)
            if ext is None:
                return json.dumps({"ok": False, "error": "no site module matched"})
            out, pages = [], []
            _gallery_scan(ext, out, pages, 0)
            for page in pages:
                if len(out) >= limit:
                    break
                try:
                    sub = extractor.find(page)
                    if sub is not None:
                        _gallery_scan(sub, out, pages, 1)
                except Exception:
                    pass
        del out[limit:]
        return json.dumps(
            {
                "ok": True,
                "category": getattr(ext, "category", ""),
                "items": out,
            }
        )
    except Exception as e:
        # A proxy error can echo the proxy URL, credentials included.
        return json.dumps(
            {"ok": False, "error": _redact_proxy("%s: %s" % (type(e).__name__, e), proxy_url)}
        )


# ---------------------------------------------------------------------------
# Generic page sniffer: last-resort pass for pages no extractor claims.
# Pulls the HTML once and reports direct media candidates found in meta tags
# and inline sources (og:video, twitter:player:stream, video/src, m3u8/mpd).
# ---------------------------------------------------------------------------

_SNIFF_RES = (
    ("property", r'<meta[^>]+property=["\']og:video(?::secure_url)?["\'][^>]+content=["\']([^"\']+)', 0),
    ("property", r'<meta[^>]+content=["\']([^"\']+)["\'][^>]+property=["\']og:video(?::secure_url)?["\']', 0),
    ("name", r'<meta[^>]+name=["\']twitter:player:stream["\'][^>]+content=["\']([^"\']+)', 0),
    ("source", r"<(?:video|audio|source)[^>]+src=[\"']([^\"']+)[\"']", 0),
    ("link", r'(https?://[^\s"\'<>]+?\.(?:m3u8|mpd)(?:\?[^\s"\'<>]*)?)', 0),
)


def _make_safe_redirect_handler():
    import urllib.error
    import urllib.request

    class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            resolved = urllib.parse.urljoin(req.full_url, newurl)
            if not _is_safe_http_url(resolved, allow_local=False):
                raise urllib.error.URLError("blocked redirect url")
            new_req = super().redirect_request(req, fp, code, msg, headers, resolved)
            if new_req is not None and _url_origin(req.full_url) != _url_origin(resolved):
                for hdr_name in list(new_req.headers.keys()):
                    if hdr_name.lower() in _SENSITIVE_HEADERS:
                        del new_req.headers[hdr_name]
                for hdr_name in list(new_req.unredirected_hdrs.keys()):
                    if hdr_name.lower() in _SENSITIVE_HEADERS:
                        del new_req.unredirected_hdrs[hdr_name]
            return new_req

    return _SafeRedirectHandler()


def sniff_media(url):
    if not isinstance(url, str) or not _is_safe_http_url(url, allow_local=False):
        return json.dumps({"ok": False, "error": "blocked url"})
    try:
        import re
        import urllib.request

        req = urllib.request.Request(
            url,
            headers={
                "User-Agent": _GALLERY_UA,
                "Accept": "text/html,application/xhtml+xml",
            },
        )
        opener = urllib.request.build_opener(_make_safe_redirect_handler())
        with opener.open(req, timeout=20) as resp:
            final_url = resp.geturl()
            if not _is_safe_http_url(final_url, allow_local=False):
                return json.dumps({"ok": False, "error": "blocked url"})
            charset = resp.headers.get_content_charset() or "utf-8"
            body = resp.read(1 << 20).decode(charset, "ignore")
    except Exception as e:
        return json.dumps({"ok": False, "error": "%s: %s" % (type(e).__name__, e)})

    out = []

    def _absolute(u):
        u = u.replace("&amp;", "&").strip()
        if u.startswith("//"):
            return "https:" + u
        return urllib.parse.urljoin(final_url, u)

    seen = set()
    for _tag, pattern, _flags in _SNIFF_RES:
        for match in re.findall(pattern, body, re.I):
            item = _absolute(match)
            if item in seen or len(item) > 2000 or not _is_safe_http_url(item, allow_local=False):
                continue
            seen.add(item)
            name = urllib.parse.unquote(item.rsplit("?", 1)[0].rsplit("/", 1)[-1])[:120]
            out.append({"url": item, "filename": name, "referer": final_url})
            if len(out) >= _GALLERY_MAX_ITEMS:
                break
        if len(out) >= _GALLERY_MAX_ITEMS:
            break

    return json.dumps({"ok": True, "items": out, "page": final_url})


def gallery_warmup():
    """Import + pattern-scan the whole gallery-dl registry once.

    The first find() compiles ~300 extractor modules (slow on device); doing
    it at app start means the first shared gallery URL feels instant. Also
    surfaces any import error instead of swallowing it.
    """
    import sys as _sys
    try:
        from gallery_dl import extractor
    except Exception as e:
        print("gallery warmup import failed: %r" % (e,), file=_sys.stderr)
        return json.dumps({"ok": False, "error": "%s: %s" % (type(e).__name__, e)})
    started = time.monotonic()
    try:
        with _GALLERY_LOCK:
            extractor.find("https://warmup.invalid/warmup")
        return json.dumps({"ok": True, "seconds": round(time.monotonic() - started, 2)})
    except Exception as e:
        print("gallery warmup find failed: %r" % (e,), file=_sys.stderr)
        return json.dumps({"ok": False, "error": "%s: %s" % (type(e).__name__, e)})


_IG_SHORTCODE_ALPHABET = (
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
)


def _shortcode_to_pk(code):
    """Decode an Instagram base64url shortcode to its numeric media pk."""
    if not code:
        return None
    pk = 0
    for ch in code:
        idx = _IG_SHORTCODE_ALPHABET.find(ch)
        if idx < 0:
            return None
        pk = pk * 64 + idx
    return pk


def instagram_embed(url, max_seconds=25.0):
    """Anonymous Instagram resilience ladder, tried after gallery-dl fails so
    private posts still end in the cookies guidance instead of a dead end.
    Lanes, first hit wins:
      1. embed pages (captioned reel/p/tv + plain embed) — video_url/og:video,
         then deeper video_versions / playable_url gql markers
      2. anonymous graphql shortcode query (3 doc_id variants)
      3. anonymous /api/v1/media/<pk>/info/ (www + i.instagram.com)
    """
    import random
    import string
    import urllib.request

    m = re.search(
        r"instagram\.com/(?:[A-Za-z0-9_.]+/)?(?:p|reels?|tv)/([A-Za-z0-9_-]+)", url
    )
    if not m:
        return json.dumps({"ok": False, "error": "not an instagram post url"})
    code = m.group(1)

    deadline = time.monotonic() + max(0.0, float(max_seconds))
    definitive_error = None

    def _remaining():
        return deadline - time.monotonic()

    # Round-robin between a mobile and a desktop Chrome fingerprint: embed and
    # graphql endpoints login-wall some datacenter IPs per-UA.
    ua_rotation = (
        _GALLERY_UA,
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like"
        " Gecko) Chrome/131.0.0.0 Safari/537.36",
    )

    def _fetch(path, headers, data=None, user_agent=None):
        nonlocal definitive_error
        # 2 attempts per url; 400-800ms sleep after the first failure; 1 MiB
        # cap + per-request timeout bounded by the overall monotonic deadline.
        for attempt in range(2):
            if definitive_error is not None:
                return None
            rem = _remaining()
            if rem <= 0:
                return None
            ua = user_agent or ua_rotation[attempt % len(ua_rotation)]
            try:
                req = urllib.request.Request(
                    path, data=data, headers=dict(headers, **{"User-Agent": ua})
                )
                with urllib.request.urlopen(req, timeout=min(20.0, rem)) as resp:
                    return resp.read(1 << 20).decode("utf-8", "ignore")
            except urllib.error.HTTPError as e:
                code_http = getattr(e, "code", None)
                try:
                    e.close()
                except Exception:
                    pass
                if code_http in (401, 404):
                    definitive_error = code_http
                    return None
                if attempt == 0:
                    sleep_s = min(random.uniform(0.4, 0.8), max(0.0, _remaining()))
                    if sleep_s <= 0:
                        return None
                    time.sleep(sleep_s)
            except Exception:
                if attempt == 0:
                    sleep_s = min(random.uniform(0.4, 0.8), max(0.0, _remaining()))
                    if sleep_s <= 0:
                        return None
                    time.sleep(sleep_s)
        return None

    def _unescape(raw):
        # Embed pages are HTML: attribute values carry &amp; for every
        # ampersand in a signed CDN query (sniff_media's _absolute does the
        # same). Without this the queued URL 403s on Instagram's CDN.
        try:
            return json.loads('"%s"' % raw).replace("&amp;", "&")
        except Exception:
            return raw.replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    def _emit(target, is_video, referer):
        ext = "mp4" if is_video else "jpg"
        return json.dumps(
            {
                "ok": True,
                "category": "instagram-embed",
                "items": [
                    {
                        "url": target,
                        "filename": "instagram_%s.%s" % (code, ext),
                        "referer": referer,
                    }
                ],
            }
        )

    # -- lane 1: embed pages ---------------------------------------------------
    # Order matters: video_url/og:video first (same markers as the parse test),
    # then the progressive gql blobs, then the poster-image fallback for image
    # posts.
    def _scan_embed(body):
        target = None
        is_video = False

        video_json = re.search(r'"video_url":"((?:[^"\\]|\\.)*)"', body)
        og_video = re.search(
            r'property=["\']og:video(?::secure_url)?["\'][^>]+content=["\']([^"\']+)',
            body,
        )
        raw_video = (
            video_json.group(1) if video_json else (og_video.group(1) if og_video else None)
        )
        if raw_video:
            cand = _unescape(raw_video)
            if isinstance(cand, str) and cand.startswith("http"):
                target, is_video = cand, True

        if not target:
            # gql_data ships progressive mp4s (higher quality than the 640px
            # video_url): first "url" inside ~600 chars after each marker.
            for vm in re.finditer(r'"video_versions":\[', body):
                um = re.search(
                    r'"url":"((?:[^"\\]|\\.)*)"', body[vm.end() : vm.end() + 600]
                )
                if um:
                    cand = _unescape(um.group(1))
                    if isinstance(cand, str) and cand.startswith("http"):
                        target, is_video = cand, True
                        break

        if not target:
            pu = re.search(r'"playable_url":"((?:[^"\\]|\\.)*)"', body)
            if pu:
                cand = _unescape(pu.group(1))
                if isinstance(cand, str) and cand.startswith("http"):
                    target, is_video = cand, True

        if not target:
            # A gql payload (shortcode_media / gql_data) marks a video post
            # even when the stream regexes missed its url — do not serve the
            # poster frame as the media; fall through to the deeper lanes.
            if re.search(r'"(?:shortcode_media|gql_data)"', body) and (
                '"is_video":true' in body
                or '"video_duration"' in body
                or '"product_type":"clips"' in body
            ):
                return None, False
            # Image posts (and video poster fallback, unchanged order).
            img = re.search(r'class="EmbeddedMediaImage"[^>]*src="([^"]+)"', body)
            og_img = re.search(
                r'property=["\']og:image["\'][^>]+content=["\']([^"\']+)', body
            )
            raw_img = img.group(1) if img else (og_img.group(1) if og_img else None)
            if raw_img:
                cand = _unescape(raw_img)
                if isinstance(cand, str) and cand.startswith("http"):
                    target = cand

        return target, is_video

    embed_headers = {
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "en-US,en;q=0.9",
        "Referer": "https://www.instagram.com/",
        "Sec-Fetch-Dest": "iframe",
        "Sec-Fetch-Mode": "navigate",
        "Sec-Fetch-Site": "cross-site",
    }
    for path in (
        "https://www.instagram.com/reel/%s/embed/captioned/" % code,
        "https://www.instagram.com/p/%s/embed/captioned/" % code,
        "https://www.instagram.com/tv/%s/embed/captioned/" % code,
        "https://www.instagram.com/p/%s/embed/" % code,
    ):
        if definitive_error is not None or _remaining() <= 0:
            break
        body = _fetch(path, embed_headers)
        if not body:
            continue
        target, is_video = _scan_embed(body)
        if isinstance(target, str) and target.startswith("http"):
            return _emit(target, is_video, path)

    # -- lane 2: anonymous graphql shortcode query ------------------------------
    lsd = "".join(random.choices(string.ascii_letters + string.digits, k=20))
    csrf = uuid.uuid4().hex  # 32 hex chars

    def _media_from_node(node):
        """video_versions (node + item) → playable_url → display_url/image."""
        if not isinstance(node, dict):
            return None, False
        item = node.get("item") if isinstance(node.get("item"), dict) else {}
        for vv in (node.get("video_versions"), item.get("video_versions")):
            if isinstance(vv, list) and vv:
                u = vv[0].get("url") if isinstance(vv[0], dict) else None
                if isinstance(u, str) and u:
                    return u, True
        u = node.get("playable_url") or item.get("playable_url")
        if isinstance(u, str) and u:
            return u, True
        for source in (node, item):
            u = source.get("display_url")
            if isinstance(u, str) and u:
                return u, False
            iv2 = source.get("image_versions2")
            candidates = iv2.get("candidates") if isinstance(iv2, dict) else None
            if isinstance(candidates, list) and candidates:
                u = candidates[0].get("url") if isinstance(candidates[0], dict) else None
                if isinstance(u, str) and u:
                    return u, False
        return None, False

    def _gql_nodes(payload):
        data = payload.get("data") if isinstance(payload, dict) else None
        if not isinstance(data, dict):
            return []
        nodes = []
        detail = data.get("xdt_api__v1__media__detail")
        if isinstance(detail, list):
            for nd in detail:
                if isinstance(nd, dict):
                    nodes.append(
                        nd["media"] if isinstance(nd.get("media"), dict) else nd
                    )
        elif isinstance(detail, dict):
            nodes.append(detail["media"] if isinstance(detail.get("media"), dict) else detail)
        shortcode_media = data.get("shortcode_media")
        if isinstance(shortcode_media, dict):
            nodes.append(shortcode_media)
        return nodes

    gql_headers = {
        "x-ig-app-id": "936619743392459",
        "x-fb-lsd": lsd,
        "x-asbd-id": "129477",
        "x-csrftoken": csrf,
        "Content-Type": "application/x-www-form-urlencoded",
        "Referer": "https://www.instagram.com/p/%s/" % code,
    }
    for doc_id in (24368985919464652, 8845758582119845, 9510064595728286):
        if definitive_error is not None or _remaining() <= 0:
            break
        data = urllib.parse.urlencode(
            {"variables": json.dumps({"shortcode": code}), "doc_id": doc_id}
        ).encode("utf-8")
        body = _fetch("https://www.instagram.com/graphql/query", gql_headers, data)
        if not body:
            continue
        try:
            payload = json.loads(body)
        except Exception:
            continue
        for node in _gql_nodes(payload):
            target, is_video = _media_from_node(node)
            if isinstance(target, str) and target.startswith("http"):
                return _emit(target, is_video, "https://www.instagram.com/")

    # -- lane 3: anonymous /api/v1/media info ------------------------------------
    pk = _shortcode_to_pk(code)
    if pk is not None and definitive_error is None and _remaining() > 0:
        app_headers = {
            "x-ig-app-id": "936619743392459",
            "x-asbd-id": "359341",
            "x-requested-with": "XMLHttpRequest",
        }
        app_ua = (
            "Instagram 275.0.0.27.301 Android (33/13; 420dpi; 1080x2400; samsung;"
            " SM-S911B; e1q; samsung; en_US; 345634560)"
        )
        for pattern in (
            "https://www.instagram.com/api/v1/media/%s/info/",
            "https://i.instagram.com/api/v1/media/%s/info/",
        ):
            if definitive_error is not None or _remaining() <= 0:
                break
            body = _fetch(pattern % pk, app_headers, user_agent=app_ua)
            if not body:
                continue
            try:
                payload = json.loads(body)
            except Exception:
                continue
            media_items = payload.get("items") if isinstance(payload, dict) else None
            if not isinstance(media_items, list) or not media_items:
                continue
            target, is_video = _media_from_node(
                media_items[0] if isinstance(media_items[0], dict) else {}
            )
            if isinstance(target, str) and target.startswith("http"):
                return _emit(target, is_video, "https://www.instagram.com/")

    return json.dumps(
        {
            "ok": False,
            "error": "instagram: all public access lanes failed (embed, graphql, api) —"
            " the post is private, deleted, or this network requires login",
        }
    )
