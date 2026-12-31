#!/usr/bin/env python3
"""Unit tests for app/src/main/python/sleeve_engine.py.

Three lifecycle promises: a settled task is evicted so a long session cannot
grow without bound, cancel() wakes a blocked socket read instead of waiting for
the next chunk, and gallery-dl's process-global cookie path is reset on every
resolve so an authenticated call cannot leak into an anonymous one.
"""

from __future__ import annotations

import ipaddress
import hashlib
import json
import os
import re
import socket
import sys
import tempfile
import threading
import time
import types
import unittest
import urllib.parse
from unittest import mock

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(_ROOT, "app", "src", "main", "python"))

import sleeve_engine

# The Ghost step now resolves and pins every connect (SSRF rebinding guard).
# Tests use fictional public hosts (cdn.example.com, example.invalid, ...) with
# mocked connections, so answer those with a stable public address; literal IPs
# and localhost still go to the real resolver for the loopback test servers.
_REAL_GETADDRINFO = socket.getaddrinfo
_FAKE_PUBLIC_IP = "93.184.216.34"
_DNS_PATCH = None


def _fake_getaddrinfo(host, port, *args, **kwargs):
    import ipaddress as _ip

    try:
        _ip.ip_address(str(host).split("%", 1)[0])
        return _REAL_GETADDRINFO(host, port, *args, **kwargs)
    except ValueError:
        pass
    if host in ("localhost",):
        return _REAL_GETADDRINFO(host, port, *args, **kwargs)
    return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (_FAKE_PUBLIC_IP, port or 0))]


def setUpModule():
    global _DNS_PATCH
    _DNS_PATCH = mock.patch.object(sleeve_engine.socket, "getaddrinfo", side_effect=_fake_getaddrinfo)
    _DNS_PATCH.start()


def tearDownModule():
    if _DNS_PATCH is not None:
        _DNS_PATCH.stop()


class FakeSock:
    def __init__(self):
        self.shutdown_calls = []

    def shutdown(self, how):
        self.shutdown_calls.append(how)


class TrackedConn:
    def __init__(self, with_sock=True):
        self.sock = FakeSock() if with_sock else None
        self.close_calls = 0
        self.closed = threading.Event()

    def close(self):
        self.close_calls += 1
        self.closed.set()


class BlockingResp:
    """read() blocks like a socket waiting on the next chunk of the body."""

    status = 200

    def __init__(self, conn):
        self.conn = conn
        self.reading = threading.Event()

    def getheader(self, name):
        return None

    def read(self, n=-1):
        self.reading.set()
        self.conn.closed.wait(5.0)
        raise OSError("socket closed")

    def close(self):
        pass


class SocketCancelTest(unittest.TestCase):
    def make_step(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        return sleeve_engine.SegmentedHttpStep(
            "https://example.invalid/file.bin", os.path.join(tmp, "file.bin")
        )

    def test_connect_tracks_the_connection(self):
        step = self.make_step()
        conn = TrackedConn()

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", return_value=conn):
            returned = step._connect(urllib.parse.urlsplit("https://example.invalid/x"))

        self.assertIs(conn, returned)
        self.assertEqual({conn}, step._conns)

        step.cancel()

        self.assertEqual([socket.SHUT_RDWR], conn.sock.shutdown_calls)
        self.assertEqual(0, len(step._conns))
        self.assertTrue(conn.closed.is_set())

    def test_cancel_wakes_a_read_blocked_mid_body(self):
        step = self.make_step()
        conn = TrackedConn()
        resp = BlockingResp(conn)
        step.probe = lambda: (-1, False)  # force the single-stream lane
        step._request_range = lambda url, start, end: (conn, "/x", url, resp)
        step._conns.add(conn)

        worker = threading.Thread(target=step.run, daemon=True)
        worker.start()
        self.assertTrue(resp.reading.wait(2.0), "the fake reader never blocked")
        started = time.monotonic()
        step.cancel()
        worker.join(2.0)

        self.assertFalse(worker.is_alive(), "cancel did not wake the blocked read")
        self.assertLess(time.monotonic() - started, 2.0)
        self.assertEqual(sleeve_engine.CANCELLED, step.state)
        self.assertEqual("", step.error)


class FakeStep:
    def __init__(self, state):
        self.state = state
        self.cancel_calls = 0

    def snapshot(self):
        return {
            "state": self.state,
            "downloaded": 3,
            "total": 9,
            "speedBps": 0,
            "error": "",
        }

    def cancel(self):
        self.cancel_calls += 1


class FakeTask:
    def __init__(self, state):
        self.step = FakeStep(state)


class EngineRegistryTest(unittest.TestCase):
    def setUp(self):
        with sleeve_engine._ENGINE_LOCK:
            self.saved_tasks = dict(sleeve_engine._TASKS)
            self.saved_history = dict(sleeve_engine._TASK_HISTORY)
            sleeve_engine._TASKS.clear()
            sleeve_engine._TASK_HISTORY.clear()

    def tearDown(self):
        with sleeve_engine._ENGINE_LOCK:
            sleeve_engine._TASKS.clear()
            sleeve_engine._TASKS.update(self.saved_tasks)
            sleeve_engine._TASK_HISTORY.clear()
            sleeve_engine._TASK_HISTORY.update(self.saved_history)

    def register(self, task_id, state):
        with sleeve_engine._ENGINE_LOCK:
            sleeve_engine._TASKS[task_id] = FakeTask(state)

    def test_a_settled_task_is_evicted_after_its_verdict_is_read(self):
        self.register("t1", sleeve_engine.COMPLETED)

        snap = json.loads(sleeve_engine.progress("t1"))

        self.assertEqual("t1", snap["taskId"])
        self.assertEqual(sleeve_engine.COMPLETED, snap["state"])
        self.assertNotIn("t1", sleeve_engine._TASKS)
        self.assertIn("t1", sleeve_engine._TASK_HISTORY)

    def test_a_running_task_stays_registered(self):
        self.register("t2", sleeve_engine.RUNNING)

        sleeve_engine.progress("t2")

        self.assertIn("t2", sleeve_engine._TASKS)
        self.assertNotIn("t2", sleeve_engine._TASK_HISTORY)

    def test_a_late_poll_after_eviction_still_gets_the_verdict(self):
        self.register("t3", sleeve_engine.ERROR)
        first = json.loads(sleeve_engine.progress("t3"))

        second = json.loads(sleeve_engine.progress("t3"))

        self.assertEqual(first, second)
        self.assertEqual(sleeve_engine.ERROR, second["state"])

    def test_the_history_keeps_only_the_newest_entries(self):
        for i in range(10):
            self.register("task-%d" % i, sleeve_engine.COMPLETED)
            sleeve_engine.progress("task-%d" % i)

        self.assertEqual(sleeve_engine._TASK_HISTORY_MAX, len(sleeve_engine._TASK_HISTORY))
        self.assertEqual(
            ["task-%d" % i for i in range(2, 10)],
            list(sleeve_engine._TASK_HISTORY.keys()),
        )

    def test_cancel_after_eviction_succeeds_with_the_final_state(self):
        self.register("t4", sleeve_engine.CANCELLED)
        sleeve_engine.progress("t4")

        reply = json.loads(sleeve_engine.cancel("t4"))

        self.assertTrue(reply["ok"])
        self.assertEqual(sleeve_engine.CANCELLED, reply["state"])

    def test_cancel_of_an_unknown_task_still_fails(self):
        self.assertEqual({"ok": False}, json.loads(sleeve_engine.cancel("nope")))

    def test_progress_of_an_unknown_task_is_an_error(self):
        snap = json.loads(sleeve_engine.progress("nope"))
        self.assertEqual(sleeve_engine.ERROR, snap["state"])
        self.assertEqual("unknown task", snap["error"])


class GalleryCookieResetTest(unittest.TestCase):
    def setUp(self):
        self.calls = []
        fake = types.ModuleType("gallery_dl")
        fake.config = types.SimpleNamespace(
            set=lambda path, key, value: self.calls.append((path, key, value))
        )
        fake.extractor = types.SimpleNamespace(find=lambda url: None)
        self.saved = sys.modules.get("gallery_dl")
        sys.modules["gallery_dl"] = fake

    def tearDown(self):
        if self.saved is not None:
            sys.modules["gallery_dl"] = self.saved
        else:
            sys.modules.pop("gallery_dl", None)

    def test_an_anonymous_call_clears_the_previous_session(self):
        first = json.loads(
            sleeve_engine.gallery_resolve("https://example.invalid/a", "/tmp/cookies.txt")
        )
        second = json.loads(sleeve_engine.gallery_resolve("https://example.invalid/b", ""))

        self.assertEqual({"ok": False, "error": "no site module matched"}, first)
        self.assertEqual({"ok": False, "error": "no site module matched"}, second)
        self.assertEqual(
            [
                (("extractor",), "cookies", "/tmp/cookies.txt"),
                (("extractor",), "cookies", None),
            ],
            self.calls,
        )

    def test_every_call_sets_the_path_exactly_once(self):
        sleeve_engine.gallery_resolve("https://example.invalid/c")
        self.assertEqual([(("extractor",), "cookies", None)], self.calls)


class FakeHttpResp:
    def __init__(self, status=200, headers=None, body=b"", max_read=None):
        self.status = status
        self._headers = {k.lower(): v for k, v in (headers or {}).items()}
        self._body = body
        self._pos = 0
        self._max_read = max_read
        self.read_args = []
        self.closed = False

    def getheader(self, name, default=None):
        return self._headers.get(name.lower(), default)

    def read(self, n=-1):
        self.read_args.append(n)
        if self._max_read is not None and (n is None or n < 0 or n > self._max_read):
            raise AssertionError(f"unbounded or oversized read({n!r})")
        if n is None or n < 0:
            chunk = self._body[self._pos :]
            self._pos = len(self._body)
            return chunk
        chunk = self._body[self._pos : self._pos + n]
        self._pos += len(chunk)
        return chunk

    def close(self):
        self.closed = True


class RecordingConn:
    def __init__(self, host, port, scheme, responses, recorded):
        self.host = host
        self.port = port
        self.scheme = scheme
        self._responses = responses
        self._recorded = recorded
        self.sock = None
        self.closed = False

    def request(self, method, target, headers=None):
        self._recorded.append(
            {
                "scheme": self.scheme,
                "host": self.host,
                "port": self.port,
                "method": method,
                "target": target,
                "headers": dict(headers or {}),
            }
        )

    def getresponse(self):
        return self._responses.pop(0)

    def close(self):
        self.closed = True


class UrlSafetyTest(unittest.TestCase):
    def test_allows_public_http_and_https_urls(self):
        for url in (
            "https://example.com/file.mp4",
            "http://cdn.example.org:8080/a/b?x=1",
            "https://93.184.216.34/video.mp4",
            "https://[2606:4700:4700::1111]/media",
        ):
            with self.subTest(url=url):
                self.assertTrue(sleeve_engine._is_safe_http_url(url, allow_local=False))

    def test_rejects_non_http_schemes(self):
        for url in (
            "file:///etc/passwd",
            "FILE:///etc/passwd",
            "ftp://example.com/a.bin",
            "gopher://example.com/1",
            "data:text/html,<h1>hi</h1>",
            "javascript:alert(1)",
            "",
            "https://example.com/a\r\nX-Bad: 1",
        ):
            with self.subTest(url=url):
                self.assertFalse(sleeve_engine._is_safe_http_url(url, allow_local=False))
                self.assertFalse(sleeve_engine._is_safe_http_url(url, allow_local=True))

    def test_rejects_private_loopback_link_local_and_obfuscated_ips(self):
        blocked = (
            "http://127.0.0.1/",
            "http://127.0.0.2:8080/secret",
            "http://[::1]/",
            "http://[::]/",
            "http://0.0.0.0/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[fe80::1]/",
            "http://[fe80::1%25eth0]/",
            "http://10.0.0.1/",
            "http://172.16.0.1/",
            "http://172.31.255.255/",
            "http://192.168.1.1/",
            "http://[fc00::1]/",
            "http://[fd12:3456::1]/",
            "http://100.64.0.1/",
            "http://240.0.0.1/",
            "http://224.0.0.1/",
            "http://[::ffff:127.0.0.1]/",
            "http://[::ffff:169.254.169.254]/",
            "http://[::ffff:8.8.8.8]/",
            "http://2130706433/",
            "http://0x7f000001/",
            "http://0177.0.0.1/",
            "http://0o177.0.0.1/",
            "http://127.1/",
            "http://localhost/",
            "http://localhost./",
            "http://api.localhost/",
            "http://nas.local/video.mp4",
        )
        for url in blocked:
            with self.subTest(url=url):
                self.assertFalse(sleeve_engine._is_safe_http_url(url, allow_local=False))

    def test_allow_local_permits_loopback_http_only(self):
        self.assertTrue(sleeve_engine._is_safe_http_url("http://127.0.0.1:8080/a", allow_local=True))
        self.assertFalse(sleeve_engine._is_safe_http_url("file:///etc/passwd", allow_local=True))


class ProbeRangeTest(unittest.TestCase):
    def _make_step(self, url="https://cdn.example.com/file.bin"):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        return sleeve_engine.SegmentedHttpStep(url, os.path.join(tmp, "file.bin"))

    def test_probe_sends_bytes_0_to_0_when_head_omits_length_and_ranges(self):
        step = self._make_step()
        recorded = []
        responses = [
            FakeHttpResp(status=200, headers={}),
            FakeHttpResp(
                status=206,
                headers={"Content-Range": "bytes 0-0/1048576"},
                body=b"x",
                max_read=16,
            ),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            total, accept_ranges = step.probe()

        self.assertEqual(1048576, total)
        self.assertTrue(accept_ranges)
        self.assertEqual("HEAD", recorded[0]["method"])
        self.assertEqual("GET", recorded[1]["method"])
        self.assertEqual("bytes=0-0", recorded[1]["headers"]["Range"])

    def test_probe_caps_body_drain_when_server_ignores_range_with_200(self):
        step = self._make_step()
        recorded = []
        huge_resp = FakeHttpResp(
            status=200,
            headers={"Content-Length": "1073741824"},
            body=b"A" * 65536,
            max_read=16,
        )
        responses = [
            FakeHttpResp(status=200, headers={}),
            huge_resp,
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            total, accept_ranges = step.probe()

        self.assertEqual("bytes=0-0", recorded[1]["headers"]["Range"])
        self.assertEqual([16], huge_resp.read_args)
        self.assertTrue(huge_resp.closed)
        self.assertFalse(accept_ranges)
        self.assertEqual(1073741824, total)


class RedirectSafetyTest(unittest.TestCase):
    def _make_step(self, url, headers=None):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        return sleeve_engine.SegmentedHttpStep(
            url,
            os.path.join(tmp, "file.bin"),
            headers=headers,
            user_agent="SleeveTest/1.0",
        )

    def test_cross_origin_redirect_strips_sensitive_headers_in_resolve_and_range(self):
        step = self._make_step(
            "https://origin.example.com/start",
            headers={
                "Authorization": "Bearer secret",
                "Cookie": "sid=abc",
                "Proxy-Authorization": "Basic xyz",
                "Referer": "https://origin.example.com/page",
            },
        )
        recorded = []
        responses = [
            FakeHttpResp(status=302, headers={"Location": "https://cdn.other.example/file.bin"}),
            FakeHttpResp(status=200, headers={"Accept-Ranges": "bytes", "Content-Length": "100"}),
            FakeHttpResp(status=206, headers={"Content-Range": "bytes 0-9/100"}, body=b"0123456789"),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            total, accept_ranges = step.probe()
            conn, _, _, resp = step._request_range(step._final_url, 0, 9)
            step._release(conn, resp)

        self.assertEqual((100, True), (total, accept_ranges))
        # Hop 1 to original origin still has credentials.
        self.assertEqual("Bearer secret", recorded[0]["headers"]["Authorization"])
        self.assertEqual("sid=abc", recorded[0]["headers"]["Cookie"])
        self.assertEqual("https://origin.example.com/page", recorded[0]["headers"]["Referer"])
        # Hop 2 (redirected HEAD) and Hop 3 (range GET on _final_url) must strip all sensitive headers.
        for req in (recorded[1], recorded[2]):
            self.assertEqual("cdn.other.example", req["host"])
            lowered = {k.lower() for k in req["headers"]}
            self.assertNotIn("authorization", lowered)
            self.assertNotIn("cookie", lowered)
            self.assertNotIn("proxy-authorization", lowered)
            self.assertNotIn("referer", lowered)
            self.assertEqual("SleeveTest/1.0", req["headers"]["User-Agent"])

    def test_retried_range_on_a_cross_origin_host_never_carries_credentials(self):
        step = sleeve_engine.SegmentedHttpStep(
            "https://origin.example.com/start",
            os.path.join(tempfile.mkdtemp(), "file.bin"),
            headers={
                "Authorization": "Bearer secret",
                "Cookie": "sid=abc",
                "Proxy-Authorization": "Basic xyz",
            },
            user_agent="SleeveTest/1.0",
            step_down_base_delay=0.0,
            step_down_max_delay=0.0,
        )
        self.addCleanup(
            lambda: __import__("shutil").rmtree(
                os.path.dirname(step.output_path), ignore_errors=True
            )
        )
        data_path = step.output_path + ".data"
        with open(data_path, "wb") as fh:
            fh.write(b"\0" * 10)
        data_fd = os.open(data_path, os.O_RDWR)
        self.addCleanup(os.close, data_fd)
        step.total = 10
        step._active_workers = 4
        step._segment_bounds = [(0, 9)]
        step._segments = [{"index": 0, "downloaded": 0, "total": 10, "active": False}]
        recorded = []
        responses = [
            FakeHttpResp(status=429, headers={"Retry-After": "0"}),
            FakeHttpResp(status=206, headers={"Content-Range": "bytes 0-9/10"}, body=b"0123456789"),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            step._run_segment(0, "https://cdn.other.example/file.bin", 0, 9, data_fd)

        self.assertEqual(2, len(recorded))
        for req in recorded:
            self.assertEqual("cdn.other.example", req["host"])
            lowered = {k.lower() for k in req["headers"]}
            self.assertFalse(lowered & {"authorization", "cookie", "proxy-authorization"})
            self.assertEqual("SleeveTest/1.0", req["headers"]["User-Agent"])

    def test_https_to_http_downgrade_strips_sensitive_headers(self):
        step = self._make_step(
            "https://media.example.com/start",
            headers={
                "Authorization": "Bearer secret",
                "Cookie": "sid=abc",
                "Referer": "https://media.example.com/",
            },
        )
        recorded = []
        responses = [
            FakeHttpResp(status=302, headers={"Location": "http://media.example.com/start"}),
            FakeHttpResp(status=206, headers={"Content-Range": "bytes 0-3/4"}, body=b"abcd"),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        def fake_http(host, port, **kwargs):
            return RecordingConn(host, port, "http", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https), \
             mock.patch.object(sleeve_engine.http.client, "HTTPConnection", side_effect=fake_http):
            conn, _, final_url, resp = step._request_range(step.url, 0, 3)
            step._release(conn, resp)

        self.assertEqual("http://media.example.com/start", final_url)
        self.assertEqual("https", recorded[0]["scheme"])
        self.assertIn("Authorization", recorded[0]["headers"])
        self.assertEqual("http", recorded[1]["scheme"])
        lowered = {k.lower() for k in recorded[1]["headers"]}
        self.assertNotIn("authorization", lowered)
        self.assertNotIn("cookie", lowered)
        self.assertNotIn("referer", lowered)

    def test_same_origin_redirect_preserves_headers(self):
        step = self._make_step(
            "https://media.example.com/a",
            headers={"Authorization": "Bearer secret", "Cookie": "sid=abc"},
        )
        recorded = []
        responses = [
            FakeHttpResp(status=302, headers={"Location": "/b"}),
            FakeHttpResp(status=200, headers={"Accept-Ranges": "bytes", "Content-Length": "10"}),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            step.probe()

        self.assertEqual("Bearer secret", recorded[1]["headers"]["Authorization"])
        self.assertEqual("sid=abc", recorded[1]["headers"]["Cookie"])

    def test_public_to_private_and_file_redirects_are_blocked(self):
        targets = (
            "file:///etc/passwd",
            "ftp://example.com/file.bin",
            "http://127.0.0.1/admin",
            "http://[::1]/admin",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/internal",
            "http://192.168.1.1/router",
            "http://172.16.0.1/internal",
            "http://localhost/secret",
            "http://2130706433/secret",
            "http://[::ffff:127.0.0.1]/secret",
        )
        for bad_target in targets:
            with self.subTest(method="resolve", target=bad_target):
                step = self._make_step("https://public.example.com/dl")
                recorded = []
                responses = [FakeHttpResp(status=302, headers={"Location": bad_target})]

                def fake_https(host, port, **kwargs):
                    return RecordingConn(host, port, "https", responses, recorded)

                with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https), \
                     mock.patch.object(sleeve_engine.http.client, "HTTPConnection", side_effect=AssertionError("must not connect")):
                    with self.assertRaises(OSError):
                        step._resolve()
                self.assertEqual(1, len(recorded))

            with self.subTest(method="request_range", target=bad_target):
                step = self._make_step("https://public.example.com/dl")
                recorded = []
                responses = [FakeHttpResp(status=302, headers={"Location": bad_target})]

                def fake_https(host, port, **kwargs):
                    return RecordingConn(host, port, "https", responses, recorded)

                with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https), \
                     mock.patch.object(sleeve_engine.http.client, "HTTPConnection", side_effect=AssertionError("must not connect")):
                    with self.assertRaises(OSError):
                        step._request_range(step.url, 0, 10)
                self.assertEqual(1, len(recorded))


class SniffMediaSecurityTest(unittest.TestCase):
    def test_rejects_file_and_private_urls_without_opening_network_or_files(self):
        blocked = (
            "file:///etc/passwd",
            "data:text/html,<video src='https://example.com/a.mp4'>",
            "ftp://example.com/page.html",
            "http://127.0.0.1/",
            "http://[::1]/",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/",
            "http://192.168.1.1/",
            "http://172.16.0.1/",
            "http://localhost/",
            "http://2130706433/",
            "http://[::ffff:127.0.0.1]/",
        )
        with mock.patch("urllib.request.build_opener", side_effect=AssertionError("must not open blocked url")):
            for url in blocked:
                with self.subTest(url=url):
                    res = json.loads(sleeve_engine.sniff_media(url))
                    self.assertFalse(res["ok"])
                    self.assertIn("blocked", res["error"].lower())

    def test_safe_redirect_handler_blocks_private_and_file_and_strips_headers(self):
        import urllib.error
        import urllib.request

        handler = sleeve_engine._make_safe_redirect_handler()
        req = urllib.request.Request(
            "https://origin.example.com/page",
            headers={
                "Authorization": "Bearer secret",
                "Cookie": "sid=1",
                "Proxy-Authorization": "Basic abc",
                "Referer": "https://origin.example.com/",
                "User-Agent": "SleeveTest",
            },
        )
        for bad in (
            "file:///etc/passwd",
            "ftp://example.com/a",
            "http://127.0.0.1/secret",
            "http://[::1]/secret",
            "http://169.254.169.254/latest/meta-data/",
            "http://localhost/admin",
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(urllib.error.URLError):
                    handler.redirect_request(req, None, 302, "Found", {}, bad)

        new_req = handler.redirect_request(
            req, None, 302, "Found", {}, "https://cdn.other.example/page"
        )
        self.assertEqual("https://cdn.other.example/page", new_req.full_url)
        lowered = {k.lower() for k in new_req.headers} | {k.lower() for k in new_req.unredirected_hdrs}
        self.assertNotIn("authorization", lowered)
        self.assertNotIn("cookie", lowered)
        self.assertNotIn("proxy-authorization", lowered)
        self.assertNotIn("referer", lowered)

    def test_sniff_media_blocks_redirect_to_private_or_file_url(self):
        import io
        import urllib.request
        from email.message import Message

        for target in ("http://127.0.0.1/secret", "file:///etc/passwd"):
            with self.subTest(target=target):
                class RedirectToBlockedHandler(urllib.request.BaseHandler):
                    handler_order = 100

                    def https_open(self, req):
                        headers = Message()
                        headers["Location"] = target
                        return self.parent.error(
                            "https", req, io.BytesIO(b""), 302, "Found", headers
                        )

                    def http_open(self, req):
                        raise AssertionError(f"must never connect to {req.full_url}")

                    def file_open(self, req):
                        raise AssertionError(f"must never open local file {req.full_url}")

                real_build_opener = urllib.request.build_opener

                def fake_build_opener(*handlers):
                    return real_build_opener(RedirectToBlockedHandler(), *handlers)

                with mock.patch("urllib.request.build_opener", side_effect=fake_build_opener):
                    res = json.loads(sleeve_engine.sniff_media("https://public.example.com/watch"))

                self.assertFalse(res["ok"])

    def test_sniff_media_extracts_public_candidates_and_skips_unsafe_ones(self):
        html = (
            b'<html><head>'
            b'<meta property="og:video" content="https://cdn.example.com/clip.mp4?a=1&amp;b=2">'
            b'</head><body>'
            b'<video src="file:///etc/passwd"></video>'
            b'<video src="http://127.0.0.1/private.mp4"></video>'
            b'<source src="/relative/video.mp4">'
            b'</body></html>'
        )

        class FakeResp:
            headers = type("H", (), {"get_content_charset": staticmethod(lambda: "utf-8")})()

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def geturl(self):
                return "https://public.example.com/watch/1"

            def read(self, n=-1):
                return html[:n] if n >= 0 else html

        fake_opener = mock.Mock()
        fake_opener.open.return_value = FakeResp()
        with mock.patch("urllib.request.build_opener", return_value=fake_opener):
            res = json.loads(sleeve_engine.sniff_media("https://public.example.com/watch/1"))

        self.assertTrue(res["ok"])
        urls = [item["url"] for item in res["items"]]
        self.assertEqual(
            [
                "https://cdn.example.com/clip.mp4?a=1&b=2",
                "https://public.example.com/relative/video.mp4",
            ],
            urls,
        )


class SegmentedRunSafetyTest(unittest.TestCase):
    def _start_server(self, payload, fail_range_from=None):
        import http.server

        class RangeHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()

            def do_GET(self):
                rng = self.headers.get("Range")
                if rng and rng.startswith("bytes="):
                    spec = rng[6:]
                    start_s, _, end_s = spec.partition("-")
                    start = int(start_s)
                    end = int(end_s) if end_s else len(payload) - 1
                    if fail_range_from is not None and start >= fail_range_from:
                        self.send_response(500)
                        self.end_headers()
                        return
                    chunk = payload[start : end + 1]
                    self.send_response(206)
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                    self.send_header("Content-Length", str(len(chunk)))
                    self.end_headers()
                    self.wfile.write(chunk)
                else:
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), RangeHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_address[1]

    def test_tiny_files_smaller_than_subworkers_download_cleanly(self):
        for payload in (b"X", b"abc"):
            with self.subTest(size=len(payload)):
                port = self._start_server(payload)
                tmp = tempfile.mkdtemp()
                self.addCleanup(lambda d=tmp: __import__("shutil").rmtree(d, ignore_errors=True))
                out = os.path.join(tmp, "tiny.bin")
                step = sleeve_engine.SegmentedHttpStep(
                    f"http://127.0.0.1:{port}/tiny.bin", out, subworkers=8
                )
                step.run()
                self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
                with open(out, "rb") as fh:
                    self.assertEqual(payload, fh.read())
                self.assertEqual(["tiny.bin"], os.listdir(tmp))

    def test_segmented_failure_cleans_up_parts_directory(self):
        payload = b"0123456789abcdef" * 4
        port = self._start_server(payload, fail_range_from=16)
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda d=tmp: __import__("shutil").rmtree(d, ignore_errors=True))
        out = os.path.join(tmp, "fail.bin")
        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port}/fail.bin", out, subworkers=4
        )
        step.run()
        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual([], os.listdir(tmp))

    def test_segmented_cancel_cleans_up_parts_directory(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda d=tmp: __import__("shutil").rmtree(d, ignore_errors=True))
        out = os.path.join(tmp, "cancelled.bin")
        step = sleeve_engine.SegmentedHttpStep(
            "https://cdn.example.com/cancelled.bin", out, subworkers=4
        )
        step.probe = lambda: (1024, True)
        step.total = 1024
        started = threading.Event()

        def fake_fetch(url, start, end, data_fd, done=0):
            os.pwrite(data_fd, b"partial", start)
            if start == 0:
                started.set()
                step._cancel.wait(2.0)
            raise sleeve_engine.Cancelled()

        step._fetch_range = fake_fetch
        worker = threading.Thread(target=step.run, daemon=True)
        worker.start()
        self.assertTrue(started.wait(2.0))
        step.cancel()
        worker.join(2.0)

        self.assertFalse(worker.is_alive())
        self.assertEqual(sleeve_engine.CANCELLED, step.state)
        self.assertEqual([], os.listdir(tmp))


class SegmentedRangeIntegrityTest(unittest.TestCase):
    def _make_step(self, url="https://cdn.example.com/file.bin", subworkers=4):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        return tmp, sleeve_engine.SegmentedHttpStep(
            url, os.path.join(tmp, "file.bin"), subworkers=subworkers
        )

    def test_fetch_range_rejects_http_200_and_closes_response(self):
        tmp, step = self._make_step()
        data_path = os.path.join(tmp, "data.part")
        with open(data_path, "wb") as fh:
            fh.write(b"\0" * 16)
        data_fd = os.open(data_path, os.O_RDWR)
        self.addCleanup(os.close, data_fd)
        resp = FakeHttpResp(status=200, headers={"Content-Length": "100"}, body=b"A" * 100)
        recorded = []
        conns = []

        def fake_https(host, port, **kwargs):
            c = RecordingConn(host, port, "https", [resp], recorded)
            conns.append(c)
            return c

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            with self.assertRaises(RuntimeError) as ctx:
                step._fetch_range(step.url, 0, 15, data_fd)

        self.assertIn("200", str(ctx.exception))
        self.assertTrue(resp.closed)
        self.assertTrue(conns[0].closed)
        self.assertEqual(0, len(step._conns))
        with open(data_path, "rb") as fh:
            self.assertEqual(b"\0" * 16, fh.read())

    def test_fetch_range_rejects_mismatched_content_range_start(self):
        cases = (
            (b"", 0, 15, "bytes 4-15/64"),
            (b"0123", 0, 15, "bytes 0-15/64"),
            (b"", 16, 31, "bytes */64"),
        )
        for existing, start, end, bad_cr in cases:
            with self.subTest(existing_len=len(existing), start=start, bad_cr=bad_cr):
                tmp, step = self._make_step()
                data_path = os.path.join(tmp, "data.part")
                with open(data_path, "wb") as fh:
                    fh.write(b"\0" * 64)
                    if existing:
                        fh.seek(start)
                        fh.write(existing)
                data_fd = os.open(data_path, os.O_RDWR)
                self.addCleanup(os.close, data_fd)
                resp = FakeHttpResp(
                    status=206,
                    headers={"Content-Range": bad_cr},
                    body=b"X" * (end - start + 1),
                )
                recorded = []

                def fake_https(host, port, **kwargs):
                    return RecordingConn(host, port, "https", [resp], recorded)

                with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
                    with self.assertRaises(RuntimeError) as ctx:
                        step._fetch_range(step.url, start, end, data_fd, len(existing))

                self.assertIn("Content-Range", str(ctx.exception))
                self.assertTrue(resp.closed)

    def test_probe_captures_strong_etag_sends_if_range_and_fails_on_drift(self):
        tmp, step = self._make_step(subworkers=2)
        recorded = []
        responses = [
            FakeHttpResp(
                status=200,
                headers={
                    "Accept-Ranges": "bytes",
                    "Content-Length": "32",
                    "ETag": '"v1-strong"',
                },
            ),
            # Simulate server returning HTTP 200 when ETag drifted.
            FakeHttpResp(status=200, headers={"Content-Length": "32"}, body=b"B" * 32),
            FakeHttpResp(status=200, headers={"Content-Length": "32"}, body=b"B" * 32),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            step.run()

        self.assertEqual('"v1-strong"', step._if_range)
        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertIn("200", step.error)
        range_reqs = [r for r in recorded if r["method"] == "GET"]
        self.assertGreaterEqual(len(range_reqs), 1)
        for req in range_reqs:
            self.assertEqual('"v1-strong"', req["headers"].get("If-Range"))
        self.assertEqual([], os.listdir(tmp))

    def test_probe_ignores_weak_etag_and_falls_back_to_last_modified(self):
        _, step = self._make_step()
        recorded = []
        last_mod = "Wed, 21 Oct 2015 07:28:00 GMT"
        responses = [
            FakeHttpResp(status=200, headers={"ETag": 'W/"weak-1"'}),
            FakeHttpResp(
                status=206,
                headers={
                    "Content-Range": "bytes 0-0/64",
                    "ETag": 'W/"weak-1"',
                    "Last-Modified": last_mod,
                },
                body=b"x",
            ),
        ]

        def fake_https(host, port, **kwargs):
            return RecordingConn(host, port, "https", responses, recorded)

        with mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=fake_https):
            total, accept_ranges = step.probe()

        self.assertEqual((64, True), (total, accept_ranges))
        self.assertEqual(last_mod, step._if_range)
        # Initial 0-0 probe must not send If-Range.
        self.assertNotIn("If-Range", recorded[1]["headers"])

    def test_first_worker_failure_cancels_slow_sibling_promptly(self):
        tmp, step = self._make_step(subworkers=2)
        sibling_reading = threading.Event()
        sibling_conn = TrackedConn()
        sibling_resp = BlockingResp(sibling_conn)
        sibling_resp.status = 206
        sibling_resp.getheader = lambda name, default=None: (
            "bytes 0-511/1024" if name.lower() == "content-range" else default
        )
        orig_read = sibling_resp.read

        def blocked_read(n=-1):
            sibling_reading.set()
            return orig_read(n)

        sibling_resp.read = blocked_read

        fail_conn = TrackedConn()
        fail_resp = FakeHttpResp(status=200, headers={"Content-Length": "1024"}, body=b"Z" * 1024)

        step.probe = lambda: (1024, True)
        step.total = 1024

        def fake_request_range(url, start, end):
            if start == 0:
                with step._lock:
                    step._conns.add(sibling_conn)
                return sibling_conn, "/file.bin", url, sibling_resp
            # Wait until sibling is blocked inside read() before failing,
            # proving fail-fast cancellation actively wakes the sibling.
            sibling_reading.wait(2.0)
            with step._lock:
                step._conns.add(fail_conn)
            return fail_conn, "/file.bin", url, fail_resp

        step._request_range = fake_request_range

        started = time.monotonic()
        step.run()
        elapsed = time.monotonic() - started

        self.assertLess(elapsed, 2.0, "slow sibling was not aborted promptly")
        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertIn("200", step.error)
        self.assertTrue(step._cancel.is_set())
        self.assertTrue(sibling_conn.closed.is_set())
        self.assertEqual([], os.listdir(tmp))


class InstagramEmbedTest(unittest.TestCase):
    def test_shortcode_to_pk_uses_base64url_alphabet(self):
        # RFC 4648 base64url: '-' == 62, '_' == 63
        self.assertEqual(62, sleeve_engine._shortcode_to_pk("-"))
        self.assertEqual(63, sleeve_engine._shortcode_to_pk("_"))
        self.assertEqual(62 * 64 + 63, sleeve_engine._shortcode_to_pk("-_"))
        self.assertEqual(63 * 64 + 62, sleeve_engine._shortcode_to_pk("_-"))
        self.assertEqual(0 * 64 + 62, sleeve_engine._shortcode_to_pk("A-"))
        self.assertEqual(0 * 64 + 63, sleeve_engine._shortcode_to_pk("A_"))
        self.assertIsNone(sleeve_engine._shortcode_to_pk(""))
        self.assertIsNone(sleeve_engine._shortcode_to_pk("abc!"))

    def test_lane3_requests_correct_pk_for_dash_and_underscore_shortcode(self):
        requested = []
        expected_pk = sleeve_engine._shortcode_to_pk("B-_9")
        expected_url = f"https://www.instagram.com/api/v1/media/{expected_pk}/info/"

        class FakeUrlopenResp:
            def __init__(self, body):
                self._body = body

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, n=-1):
                return self._body[:n] if n >= 0 else self._body

        def fake_urlopen(req, timeout=None):
            requested.append((req.full_url, timeout))
            if "/api/v1/media/" in req.full_url:
                payload = json.dumps(
                    {"items": [{"video_versions": [{"url": "https://cdn.example.com/v.mp4"}]}]}
                ).encode("utf-8")
                return FakeUrlopenResp(payload)
            return FakeUrlopenResp(b"<html>no media</html>")

        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen), \
             mock.patch.object(sleeve_engine.time, "sleep"):
            res = json.loads(
                sleeve_engine.instagram_embed("https://www.instagram.com/reel/B-_9/")
            )

        self.assertTrue(res["ok"])
        self.assertEqual("https://cdn.example.com/v.mp4", res["items"][0]["url"])
        api_urls = [u for u, _ in requested if "/api/v1/media/" in u]
        self.assertEqual([expected_url], api_urls)

    def test_instagram_embed_stops_immediately_on_404_and_401(self):
        import urllib.error

        for status_code in (404, 401):
            with self.subTest(status_code=status_code):
                calls = []

                def fake_urlopen(req, timeout=None):
                    calls.append(req.full_url)
                    raise urllib.error.HTTPError(
                        req.full_url, status_code, "Error", {}, None
                    )

                with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen), \
                     mock.patch.object(sleeve_engine.time, "sleep") as sleep_mock:
                    res = json.loads(
                        sleeve_engine.instagram_embed(
                            "https://www.instagram.com/p/C1234567890/"
                        )
                    )

                self.assertFalse(res["ok"])
                self.assertEqual(1, len(calls))
                sleep_mock.assert_not_called()

    def test_instagram_embed_honors_deadline_budget(self):
        now = [100.0]
        timeouts = []

        def fake_monotonic():
            return now[0]

        def fake_urlopen(req, timeout=None):
            timeouts.append(timeout)
            # Simulate each request consuming 1.5s of wall time.
            now[0] += 1.5
            raise OSError("timed out")

        def fake_sleep(seconds):
            now[0] += seconds

        with mock.patch.object(sleeve_engine.time, "monotonic", side_effect=fake_monotonic), \
             mock.patch.object(sleeve_engine.time, "sleep", side_effect=fake_sleep), \
             mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            res = json.loads(
                sleeve_engine.instagram_embed(
                    "https://www.instagram.com/p/C1234567890/",
                    max_seconds=2.5,
                )
            )

        self.assertFalse(res["ok"])
        # With max_seconds=2.5 and 1.5s per request, at most 2 calls can run
        # (far fewer than the full 9 endpoints x 2 attempts = 18 calls).
        self.assertLessEqual(len(timeouts), 2)
        self.assertGreaterEqual(len(timeouts), 1)
        for t in timeouts:
            self.assertLessEqual(t, 2.5)
            self.assertGreater(t, 0.0)


class SegmentTelemetryAndFailoverTest(unittest.TestCase):
    def _start_range_server(self, payload, head_status=200, range_status=None, accept_ranges=True):
        import http.server

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(head_status)
                if head_status == 200:
                    if accept_ranges:
                        self.send_header("Accept-Ranges", "bytes")
                    self.send_header("Content-Length", str(len(payload)))
                self.end_headers()

            def do_GET(self):
                if range_status is not None:
                    self.send_response(range_status)
                    self.end_headers()
                    return
                rng = self.headers.get("Range")
                if rng and accept_ranges and rng.startswith("bytes="):
                    spec = rng[6:]
                    s_str, e_str = spec.split("-", 1)
                    start = int(s_str)
                    end = int(e_str) if e_str else len(payload) - 1
                    chunk = payload[start : end + 1]
                    self.send_response(206)
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                    self.send_header("Content-Length", str(len(chunk)))
                    self.end_headers()
                    self.wfile.write(chunk)
                else:
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_address[1]

    def test_eight_segment_download_emits_per_segment_telemetry_and_engine_name(self):
        payload = bytes(range(256)) * 32  # 8192 bytes across 8 segments
        port = self._start_range_server(payload)
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "eight.bin")
        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port}/eight.bin", out, subworkers=8
        )
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        snap = step.snapshot()
        self.assertEqual("Ghost 8x", snap["engine"])
        self.assertEqual("", snap["failoverReason"])
        self.assertEqual(8, len(snap["segments"]))
        self.assertEqual(list(range(8)), [s["index"] for s in snap["segments"]])
        self.assertEqual(len(payload), sum(s["total"] for s in snap["segments"]))
        for seg in snap["segments"]:
            self.assertEqual(seg["total"], seg["downloaded"])
            self.assertFalse(seg["active"])
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())

    def test_single_stream_emits_ghost_engine_and_single_segment(self):
        payload = b"single-stream-body" * 64
        port = self._start_range_server(payload, accept_ranges=False)
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "single.bin")
        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port}/single.bin", out, subworkers=8
        )
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        snap = step.snapshot()
        self.assertEqual("Ghost", snap["engine"])
        self.assertEqual(1, len(snap["segments"]))
        self.assertEqual(0, snap["segments"][0]["index"])
        self.assertEqual(len(payload), snap["segments"][0]["downloaded"])
        self.assertEqual(len(payload), snap["segments"][0]["total"])
        self.assertFalse(snap["segments"][0]["active"])

    def test_mid_transfer_snapshot_exposes_active_segment_progress(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "mid.bin")
        step = sleeve_engine.SegmentedHttpStep(
            "https://cdn.example.com/mid.bin", out, subworkers=4
        )
        step.probe = lambda: (400, True)
        step.total = 400
        seg0_mid = threading.Event()
        release = threading.Event()
        observed = []

        def fake_fetch(url, start, end, data_fd, done=0):
            expected = end - start + 1
            half = expected // 2
            os.pwrite(data_fd, b"a" * half, start)
            step._add_bytes(half)
            if start == 0:
                observed.append(step.snapshot())
                seg0_mid.set()
                release.wait(2.0)
            os.pwrite(data_fd, b"b" * (expected - half), start + half)
            step._add_bytes(expected - half)

        step._fetch_range = fake_fetch
        worker = threading.Thread(target=step.run, daemon=True)
        worker.start()
        self.assertTrue(seg0_mid.wait(2.0))
        release.set()
        worker.join(2.0)

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertEqual(1, len(observed))
        mid_snap = observed[0]
        self.assertEqual("Ghost 4x", mid_snap["engine"])
        self.assertEqual(4, len(mid_snap["segments"]))
        seg0 = mid_snap["segments"][0]
        self.assertTrue(seg0["active"])
        self.assertEqual(50, seg0["downloaded"])
        self.assertEqual(100, seg0["total"])

    def test_403_and_429_trigger_failover_hook_and_clean_scratch(self):
        for status in (403, 429, 503):
            with self.subTest(status=status):
                port = self._start_range_server(b"x" * 1024, head_status=200, range_status=status)
                tmp = tempfile.mkdtemp()
                self.addCleanup(lambda d=tmp: __import__("shutil").rmtree(d, ignore_errors=True))
                out = os.path.join(tmp, "blocked.bin")
                reasons = []
                step = sleeve_engine.SegmentedHttpStep(
                    f"http://127.0.0.1:{port}/blocked.bin",
                    out,
                    subworkers=4,
                    on_failover=reasons.append,
                )
                step.run()

                self.assertEqual(sleeve_engine.ERROR, step.state)
                self.assertEqual(f"HTTP {status}", step.failover_reason)
                self.assertEqual([f"HTTP {status}"], reasons)
                self.assertEqual(f"HTTP {status}", step.snapshot()["failoverReason"])
                self.assertEqual([], os.listdir(tmp))

    def test_head_403_still_succeeds_when_get_range_is_allowed(self):
        payload = b"signed-get-only!" * 128
        port = self._start_range_server(payload, head_status=403, range_status=None)
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "signed.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port}/signed.bin",
            out,
            subworkers=4,
            on_failover=reasons.append,
        )
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertEqual([], reasons)
        self.assertEqual("", step.failover_reason)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())

    def test_sustained_throttling_triggers_auto_failover(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "slow.bin")
        now = [100.0]
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            "https://cdn.example.com/slow.bin",
            out,
            subworkers=1,
            throttle_bps=10_000,
            throttle_grace_seconds=3.0,
            throttle_min_bytes=100,
            on_failover=reasons.append,
        )

        class SlowResp:
            status = 200

            def __init__(self):
                self.calls = 0
                self.closed = False

            def getheader(self, name, default=None):
                if name.lower() == "content-length":
                    return "10000"
                return default

            def read(self, n=-1):
                self.calls += 1
                # Advance 1.0s per 100-byte read (~100 B/s << 10_000 B/s).
                now[0] += 1.0
                if self.calls > 20:
                    return b""
                return b"x" * 100

            def close(self):
                self.closed = True

        slow_resp = SlowResp()
        conn = TrackedConn()
        step.probe = lambda: (10000, False)
        step.total = 10000
        step._request_range = lambda url, start, end: (conn, "/slow.bin", url, slow_resp)

        with mock.patch.object(sleeve_engine.time, "monotonic", side_effect=lambda: now[0]):
            step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual("throttled", step.failover_reason)
        self.assertEqual(["throttled"], reasons)
        self.assertEqual("throttled", step.snapshot()["failoverReason"])
        self.assertEqual([], os.listdir(tmp))

    def test_should_failover_to_fallback_classifier(self):
        self.assertTrue(sleeve_engine.should_failover_to_fallback("", "HTTP 403"))
        self.assertTrue(sleeve_engine.should_failover_to_fallback("HTTP 403 for range 0-100"))
        self.assertTrue(sleeve_engine.should_failover_to_fallback("HTTP 429"))
        self.assertTrue(sleeve_engine.should_failover_to_fallback("HTTP 503"))
        self.assertTrue(sleeve_engine.should_failover_to_fallback("throttled"))
        self.assertTrue(
            sleeve_engine.should_failover_to_fallback("server ignored Range (HTTP 200)")
        )
        self.assertFalse(sleeve_engine.should_failover_to_fallback("HTTP 404"))
        self.assertFalse(sleeve_engine.should_failover_to_fallback("disk full"))

    def test_slow_64k_chunks_exceeding_speed_window_trigger_throttle_without_holding_lock(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "slow64k.bin")
        now = [100.0]
        reasons = []
        lock_was_free = []

        def check_callback(reason):
            reasons.append(reason)
            # Probe from a second thread: RLock is re-entrant on the same thread,
            # so only another thread can prove self._lock is released during callback.
            acquired = []

            def probe_lock():
                got = step._lock.acquire(blocking=False)
                acquired.append(got)
                if got:
                    step._lock.release()

            t = threading.Thread(target=probe_lock)
            t.start()
            t.join(2.0)
            lock_was_free.append(acquired == [True])

        step = sleeve_engine.SegmentedHttpStep(
            "https://cdn.example.com/slow64k.bin",
            out,
            subworkers=1,
            throttle_bps=32 * 1024,
            throttle_grace_seconds=8.0,
            throttle_min_bytes=256 * 1024,
            on_failover=check_callback,
        )

        class Chunk64kSlowResp:
            status = 200

            def __init__(self):
                self.calls = 0
                self.closed = False

            def getheader(self, name, default=None):
                if name.lower() == "content-length":
                    return str(1024 * 1024)
                return default

            def read(self, n=-1):
                self.calls += 1
                # 65,536 bytes every 4.0s (~16 KiB/s < 32 KiB/s) exceeds _SPEED_WINDOW (3.0s).
                now[0] += 4.0
                if self.calls > 16:
                    return b""
                return b"y" * 65536

            def close(self):
                self.closed = True

        slow_resp = Chunk64kSlowResp()
        conn = TrackedConn()
        step.probe = lambda: (1024 * 1024, False)
        step.total = 1024 * 1024
        step._request_range = lambda url, start, end: (conn, "/slow64k.bin", url, slow_resp)

        with mock.patch.object(sleeve_engine.time, "monotonic", side_effect=lambda: now[0]):
            step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual("throttled", step.failover_reason)
        self.assertEqual(["throttled"], reasons)
        self.assertEqual([True], lock_was_free)
        self.assertEqual([], os.listdir(tmp))


class CheckpointResumeJournalTest(unittest.TestCase):
    def _start_checkpoint_server(
        self,
        payload,
        etag=None,
        last_modified=None,
        drop_rule=None,
        recorded_ranges=None,
        on_get=None,
    ):
        import http.server

        lock = threading.Lock()

        class CheckpointHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _send_validators(self):
                if etag is not None:
                    self.send_header("ETag", etag)
                if last_modified is not None:
                    self.send_header("Last-Modified", last_modified)

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self._send_validators()
                self.end_headers()

            def do_GET(self):
                rng = self.headers.get("Range")
                if rng and rng.startswith("bytes="):
                    spec = rng[6:]
                    s_str, _, e_str = spec.partition("-")
                    start = int(s_str)
                    end = int(e_str) if e_str else len(payload) - 1
                    if recorded_ranges is not None:
                        with lock:
                            recorded_ranges.append((start, end, self.headers.get("If-Range")))
                    if on_get is not None:
                        on_get(start, end)
                    chunk = payload[start : end + 1]
                    cutoff = drop_rule(start, end) if drop_rule is not None else None
                    self.send_response(206)
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                    self.send_header("Content-Length", str(len(chunk)))
                    self._send_validators()
                    self.end_headers()
                    if cutoff is not None:
                        if cutoff > 0:
                            self.wfile.write(chunk[:cutoff])
                            self.wfile.flush()
                        self.close_connection = True
                        return
                    self.wfile.write(chunk)
                else:
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(payload)))
                    self._send_validators()
                    self.end_headers()
                    self.wfile.write(payload)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), CheckpointHandler)
        thread = threading.Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_address[1]

    def _make_payload(self, size=16384, seed=37):
        return bytes(((i * seed) + (i // 251) + 11) % 256 for i in range(size))

    def _retarget_journal_url(self, meta_path, url):
        """Point a saved checkpoint at the same logical URL on the next test server's port."""
        with open(meta_path, "r", encoding="utf-8") as fh:
            journal = json.load(fh)
        journal["urlHash"] = hashlib.sha256(url.encode("utf-8")).hexdigest()
        with open(meta_path, "w", encoding="utf-8") as fh:
            json.dump(journal, fh)

    def test_interrupted_download_preserves_journal_and_resumes_from_exact_offsets(self):
        payload = self._make_payload(16384)
        etag = '"v1-strong-checkpoint"'
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "video.bin")
        meta_path = out + ".sleeve.meta.json"

        seg01_done = threading.Barrier(2)

        def drop_rule(start, end):
            # Let segments 0 and 1 complete; drop segment 2 midway and segment 3 midway.
            if start < 8192:
                return None
            # Small pause so segments 0/1 finish cleanly before segment 2 triggers drop.
            try:
                seg01_done.wait(timeout=0.5)
            except threading.BrokenBarrierError:
                pass
            return 2048 if start == 8192 else 1024

        port1 = self._start_checkpoint_server(payload, etag=etag, drop_rule=drop_rule)
        step1 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port1}/video.bin", out, subworkers=4
        )
        step1.run()

        self.assertEqual(sleeve_engine.ERROR, step1.state)
        self.assertEqual("", step1.failover_reason)
        self.assertTrue(os.path.isfile(meta_path))
        self.assertFalse(os.path.exists(meta_path + ".tmp"))
        self.assertFalse(os.path.exists(out + ".tmp"))

        with open(meta_path, "r", encoding="utf-8") as fh:
            journal = json.load(fh)
        self.assertEqual(2, journal["version"])
        self.assertEqual(etag, journal["etag"])
        self.assertEqual(len(payload), journal["contentLength"])
        part_dir = os.path.join(tmp, journal["partDir"])
        self.assertTrue(os.path.isdir(part_dir))
        saved_segments = journal["segments"]
        self.assertEqual(4, len(saved_segments))
        resumed_total = sum(s["downloaded"] for s in saved_segments)
        self.assertGreater(resumed_total, 0)
        self.assertLess(resumed_total, len(payload))
        # Ensure at least one segment has partial (>0 and <len) progress to prove offset resume.
        partial_segs = [
            s for s in saved_segments if 0 < s["downloaded"] < (s["end"] - s["start"] + 1)
        ]
        self.assertGreaterEqual(len(partial_segs), 1)

        # Second run resumes from exact saved byte offsets.
        run2_ranges = []
        first_snap = []

        def capture_first_snap(start, end):
            if not first_snap:
                first_snap.append(step2.snapshot())

        port2 = self._start_checkpoint_server(
            payload,
            etag=etag,
            recorded_ranges=run2_ranges,
            on_get=capture_first_snap,
        )
        self._retarget_journal_url(meta_path, f"http://127.0.0.1:{port2}/video.bin")
        step2 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port2}/video.bin", out, subworkers=4
        )
        step2.run()

        self.assertEqual(sleeve_engine.COMPLETED, step2.state, step2.error)
        self.assertEqual(1, len(first_snap))
        # Resumed snapshot immediately reflects pre-existing progress without double-counting.
        self.assertGreaterEqual(first_snap[0]["downloaded"], resumed_total)
        self.assertLessEqual(first_snap[0]["downloaded"], len(payload))

        # Verify Range headers only fetched remaining bytes past saved offsets.
        expected_ranges = {
            (s["start"] + s["downloaded"], s["end"])
            for s in saved_segments
            if s["downloaded"] < (s["end"] - s["start"] + 1)
        }
        actual_ranges = {(s, e) for s, e, _ in run2_ranges}
        self.assertEqual(expected_ranges, actual_ranges)
        for _, _, if_range in run2_ranges:
            self.assertEqual(etag, if_range)

        # Final file matches byte-for-byte and telemetry shows exact total.
        final_snap = step2.snapshot()
        self.assertEqual(len(payload), final_snap["downloaded"])
        for seg in final_snap["segments"]:
            self.assertEqual(seg["total"], seg["downloaded"])
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(["video.bin"], os.listdir(tmp))

    def test_last_modified_only_checkpoint_resumes_cleanly(self):
        payload = self._make_payload(8192, seed=53)
        last_mod = "Wed, 21 Oct 2015 07:28:00 GMT"
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "lm.bin")
        meta_path = out + ".sleeve.meta.json"

        port1 = self._start_checkpoint_server(
            payload,
            etag=None,
            last_modified=last_mod,
            drop_rule=lambda s, e: 512 if s >= 4096 else None,
        )
        step1 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port1}/lm.bin", out, subworkers=4
        )
        step1.run()
        self.assertEqual(sleeve_engine.ERROR, step1.state)
        self.assertTrue(os.path.isfile(meta_path))
        with open(meta_path, "r", encoding="utf-8") as fh:
            journal = json.load(fh)
        self.assertIsNone(journal["etag"])
        self.assertEqual(last_mod, journal["lastModified"])

        run2_ranges = []
        port2 = self._start_checkpoint_server(
            payload, etag=None, last_modified=last_mod, recorded_ranges=run2_ranges
        )
        self._retarget_journal_url(meta_path, f"http://127.0.0.1:{port2}/lm.bin")
        step2 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port2}/lm.bin", out, subworkers=4
        )
        step2.run()
        self.assertEqual(sleeve_engine.COMPLETED, step2.state, step2.error)
        self.assertTrue(any(s > 0 and s % 2048 != 0 for s, _, _ in run2_ranges))
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(["lm.bin"], os.listdir(tmp))

    def test_unjournaled_trailing_bytes_truncated_to_checkpoint_offset_on_resume(self):
        payload = self._make_payload(8192, seed=71)
        etag = '"v1-trunc"'
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "trunc.bin")
        meta_path = out + ".sleeve.meta.json"

        port1 = self._start_checkpoint_server(
            payload, etag=etag, drop_rule=lambda s, e: 500 if s == 4096 else None
        )
        step1 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port1}/trunc.bin", out, subworkers=4
        )
        step1.run()
        self.assertEqual(sleeve_engine.ERROR, step1.state)
        with open(meta_path, "r", encoding="utf-8") as fh:
            journal = json.load(fh)
        part_dir = os.path.join(tmp, journal["partDir"])
        data_path = os.path.join(part_dir, "data.part")
        recorded_d = journal["segments"][2]["downloaded"]
        self.assertLess(recorded_d, 2048 - 100)
        # Unjournaled garbage right past segment 2's offset (within the segment)
        # simulates a crash mid-write.
        with open(data_path, "r+b") as fh:
            fh.seek(journal["segments"][2]["start"] + recorded_d)
            fh.write(b"\xff" * 64)

        port2 = self._start_checkpoint_server(payload, etag=etag)
        self._retarget_journal_url(meta_path, f"http://127.0.0.1:{port2}/trunc.bin")
        step2 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port2}/trunc.bin", out, subworkers=4
        )
        step2.run()
        self.assertEqual(sleeve_engine.COMPLETED, step2.state, step2.error)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(["trunc.bin"], os.listdir(tmp))

    def test_strict_validator_rejections_wipe_stale_checkpoint_and_restart_from_zero(self):
        cases = (
            "changed_strong_etag",
            "weak_etag_on_probe",
            "weak_etag_in_journal",
            "changed_content_length",
            "corrupted_truncated_json",
            "missing_part_file",
            "oversized_part_file",
            "symlink_part_file",
            "old_journal_version",
            "mismatched_url_hash",
        )
        for case in cases:
            with self.subTest(case=case):
                payload1 = self._make_payload(8192, seed=19)
                payload2 = (
                    self._make_payload(6144, seed=29)
                    if case == "changed_content_length"
                    else self._make_payload(8192, seed=29)
                )
                etag1 = '"strong-v1"'
                tmp = tempfile.mkdtemp()
                self.addCleanup(lambda d=tmp: __import__("shutil").rmtree(d, ignore_errors=True))
                out = os.path.join(tmp, "asset.bin")
                meta_path = out + ".sleeve.meta.json"

                # Run 1 creates a valid interrupted checkpoint.
                port1 = self._start_checkpoint_server(
                    payload1,
                    etag=etag1,
                    drop_rule=lambda s, e: 512 if s >= 2048 else None,
                )
                step1 = sleeve_engine.SegmentedHttpStep(
                    f"http://127.0.0.1:{port1}/asset.bin", out, subworkers=4
                )
                step1.run()
                self.assertEqual(sleeve_engine.ERROR, step1.state)
                self.assertTrue(os.path.isfile(meta_path))
                with open(meta_path, "r", encoding="utf-8") as fh:
                    journal = json.load(fh)
                old_part_dir = os.path.join(tmp, journal["partDir"])
                self.assertTrue(os.path.isdir(old_part_dir))

                etag2 = etag1
                last_mod2 = None
                external_dir = None
                external_file = None

                if case == "changed_strong_etag":
                    etag2 = '"strong-v2"'
                elif case == "weak_etag_on_probe":
                    etag2 = 'W/"strong-v1"'
                    last_mod2 = "Wed, 21 Oct 2015 07:28:00 GMT"
                elif case == "weak_etag_in_journal":
                    journal["etag"] = 'W/"strong-v1"'
                    with open(meta_path, "w", encoding="utf-8") as fh:
                        json.dump(journal, fh)
                elif case == "corrupted_truncated_json":
                    with open(meta_path, "w", encoding="utf-8") as fh:
                        fh.write('{"version": 1, "etag":')
                elif case == "old_journal_version":
                    # A checkpoint from the per-part layout (version 1).
                    journal["version"] = 1
                    with open(meta_path, "w", encoding="utf-8") as fh:
                        json.dump(journal, fh)
                elif case == "missing_part_file":
                    # Progress is journaled, but the data file it lives in is gone.
                    self.assertTrue(any(seg["downloaded"] > 0 for seg in journal["segments"]))
                    os.remove(os.path.join(old_part_dir, "data.part"))
                elif case == "oversized_part_file":
                    part0 = os.path.join(old_part_dir, "data.part")
                    with open(part0, "ab") as fh:
                        fh.write(b"Z" * 100)
                elif case == "symlink_part_file":
                    external_dir = tempfile.mkdtemp()
                    self.addCleanup(
                        lambda d=external_dir: __import__("shutil").rmtree(d, ignore_errors=True)
                    )
                    external_file = os.path.join(external_dir, "keep.txt")
                    with open(external_file, "wb") as fh:
                        fh.write(b"untouched-secret")
                    part0 = os.path.join(old_part_dir, "data.part")
                    if os.path.exists(part0):
                        os.remove(part0)
                    try:
                        os.symlink(external_file, part0)
                    except OSError:
                        self.skipTest("symlinks unsupported in this environment")

                run2_ranges = []
                port2 = self._start_checkpoint_server(
                    payload2,
                    etag=etag2,
                    last_modified=last_mod2,
                    recorded_ranges=run2_ranges,
                )
                # Each case must be rejected for its own reason, so the URL hash
                # matches the second server unless the case is the hash itself.
                if case not in ("mismatched_url_hash", "corrupted_truncated_json"):
                    self._retarget_journal_url(
                        meta_path, f"http://127.0.0.1:{port2}/asset.bin"
                    )
                step2 = sleeve_engine.SegmentedHttpStep(
                    f"http://127.0.0.1:{port2}/asset.bin", out, subworkers=4
                )
                step2.run()

                self.assertEqual(sleeve_engine.COMPLETED, step2.state, step2.error)
                # Restarted cleanly from byte 0 across all 4 segments.
                starts = sorted(s for s, _, _ in run2_ranges)
                span2 = len(payload2) // 4
                self.assertEqual([0, span2, 2 * span2, 3 * span2], starts)
                with open(out, "rb") as fh:
                    self.assertEqual(payload2, fh.read())
                if case == "symlink_part_file":
                    with open(external_file, "rb") as fh:
                        self.assertEqual(b"untouched-secret", fh.read())
                else:
                    self.assertEqual(["asset.bin"], os.listdir(tmp))
                    self.assertFalse(os.path.exists(old_part_dir))

    def test_journal_never_persists_secrets_or_query_tokens(self):
        import hashlib

        payload = self._make_payload(8192, seed=41)
        etag = '"sec-v1"'
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "secret.mp4")
        meta_path = out + ".sleeve.meta.json"

        port = self._start_checkpoint_server(
            payload, etag=etag, drop_rule=lambda s, e: 512 if s >= 4096 else None
        )
        url = f"http://127.0.0.1:{port}/media/secret.mp4?token=secret123&sig=xyz#fragToken"
        step = sleeve_engine.SegmentedHttpStep(
            url,
            out,
            headers={
                "Cookie": "sid=cookieSecretValue",
                "Authorization": "Bearer authSecretValue",
                "Proxy-Authorization": "Basic proxySecretValue",
                "Referer": "https://private.example.com/refSecret?x=1",
            },
            subworkers=4,
        )
        step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertTrue(os.path.isfile(meta_path))
        with open(meta_path, "r", encoding="utf-8") as fh:
            raw = fh.read()
        for forbidden in (
            "secret123",
            "sig=xyz",
            "fragToken",
            "cookieSecretValue",
            "authSecretValue",
            "proxySecretValue",
            "refSecret",
            "Cookie",
            "Authorization",
            "Proxy-Authorization",
            "Referer",
        ):
            self.assertNotIn(forbidden, raw)

        parsed = json.loads(raw)
        self.assertEqual(
            {
                "version",
                "urlHash",
                "etag",
                "lastModified",
                "contentLength",
                "partDir",
                "segments",
                "updatedAt",
            },
            set(parsed.keys()),
        )
        expected_hash = hashlib.sha256(
            f"http://127.0.0.1:{port}/media/secret.mp4".encode("utf-8")
        ).hexdigest()
        self.assertEqual(expected_hash, parsed["urlHash"])

    def test_explicit_cancel_removes_journal_and_parts_even_with_strong_etag(self):
        payload = self._make_payload(8192, seed=61)
        etag = '"cancel-v1"'
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "cancelled.bin")

        wrote_partial = threading.Event()
        release = threading.Event()

        import http.server

        class SlowStrongHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("ETag", etag)
                self.end_headers()

            def do_GET(self):
                rng = self.headers.get("Range", "bytes=0-0")[6:]
                s_str, _, e_str = rng.partition("-")
                start, end = int(s_str), int(e_str)
                chunk = payload[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("ETag", etag)
                self.end_headers()
                try:
                    self.wfile.write(chunk[:256])
                    self.wfile.flush()
                    wrote_partial.set()
                    release.wait(3.0)
                    self.wfile.write(chunk[256:])
                    self.wfile.flush()
                except OSError:
                    pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), SlowStrongHandler)
        thread = threading.Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.addCleanup(release.set)

        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/cancelled.bin",
            out,
            subworkers=4,
            journal_bytes=0,
        )
        worker = threading.Thread(target=step.run, daemon=True)
        worker.start()
        self.assertTrue(wrote_partial.wait(2.0))
        time.sleep(0.05)
        step.cancel()
        release.set()
        worker.join(3.0)

        self.assertFalse(worker.is_alive())
        self.assertEqual(sleeve_engine.CANCELLED, step.state)
        self.assertEqual([], os.listdir(tmp))

    def test_pause_preserves_journal_and_parts_and_resume_continues(self):
        payload = self._make_payload(16384, seed=67)
        etag = '"pause-v1"'
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "paused.bin")
        meta_path = out + ".sleeve.meta.json"

        wrote_partial = threading.Event()
        release = threading.Event()

        import http.server

        class SlowStrongHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("ETag", etag)
                self.end_headers()

            def do_GET(self):
                rng = self.headers.get("Range", "bytes=0-0")[6:]
                s_str, _, e_str = rng.partition("-")
                start, end = int(s_str), int(e_str)
                chunk = payload[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("ETag", etag)
                self.end_headers()
                try:
                    self.wfile.write(chunk[:256])
                    self.wfile.flush()
                    wrote_partial.set()
                    release.wait(3.0)
                except OSError:
                    pass
                # Drop the rest of the segment so the range stays partial
                # whichever side wakes up first.
                self.close_connection = True

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), SlowStrongHandler)
        thread = threading.Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.addCleanup(release.set)

        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/paused.bin",
            out,
            subworkers=4,
        )
        worker = threading.Thread(target=step.run, daemon=True)
        worker.start()
        self.assertTrue(wrote_partial.wait(2.0))
        time.sleep(0.05)
        step.pause()
        # The bridge tears a paused task down through cancel(); that must not
        # turn the pause into a wipe.
        step.cancel()
        release.set()
        worker.join(3.0)

        self.assertFalse(worker.is_alive())
        self.assertEqual(sleeve_engine.CANCELLED, step.state)
        self.assertTrue(os.path.isfile(meta_path))
        self.assertFalse(os.path.exists(out))
        self.assertFalse(os.path.exists(out + ".tmp"))
        parts_dirs = [n for n in os.listdir(tmp) if n.startswith("paused.bin.parts-")]
        self.assertEqual(1, len(parts_dirs))
        with open(meta_path, "r", encoding="utf-8") as fh:
            journal = json.load(fh)
        self.assertEqual(etag, journal["etag"])
        self.assertGreater(sum(s["downloaded"] for s in journal["segments"]), 0)

        run2_ranges = []
        port2 = self._start_checkpoint_server(
            payload, etag=etag, recorded_ranges=run2_ranges
        )
        self._retarget_journal_url(meta_path, f"http://127.0.0.1:{port2}/paused.bin")
        step2 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port2}/paused.bin", out, subworkers=4
        )
        step2.run()

        self.assertEqual(sleeve_engine.COMPLETED, step2.state, step2.error)
        self.assertTrue(any(s > 0 for s, _, _ in run2_ranges))
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(["paused.bin"], os.listdir(tmp))

    def test_mismatched_url_hash_rejects_resume_and_restarts_from_zero(self):
        payload = self._make_payload(8192, seed=23)
        etag = '"v1-urlhash"'
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "same-name.bin")
        meta_path = out + ".sleeve.meta.json"

        port1 = self._start_checkpoint_server(
            payload, etag=etag, drop_rule=lambda s, e: 512 if s >= 2048 else None
        )
        step1 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port1}/same-name.bin", out, subworkers=4
        )
        step1.run()
        self.assertEqual(sleeve_engine.ERROR, step1.state)
        self.assertTrue(os.path.isfile(meta_path))
        with open(meta_path, "r", encoding="utf-8") as fh:
            saved = json.load(fh)
        self.assertTrue(any(seg["downloaded"] > 0 for seg in saved["segments"]))

        run2_ranges = []
        port2 = self._start_checkpoint_server(payload, etag=etag, recorded_ranges=run2_ranges)
        step2 = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{port2}/same-name.bin", out, subworkers=4
        )
        step2.run()

        self.assertEqual(sleeve_engine.COMPLETED, step2.state, step2.error)
        self.assertEqual([0, 2048, 4096, 6144], sorted(s for s, _, _ in run2_ranges))
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(["same-name.bin"], os.listdir(tmp))

    def test_clear_checkpoint_helper_removes_only_target_artifacts_and_guards_paths(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        for name in (
            "target.mp4",
            "target.mp4.sleeve.meta.json",
            "target.mp4.sleeve.meta.json.tmp",
            "target.mp4.tmp",
            "other.mp4.sleeve.meta.json",
        ):
            with open(os.path.join(tmp, name), "wb") as fh:
                fh.write(b"data")
        pdir = os.path.join(tmp, "target.mp4.parts-abcd1234")
        os.makedirs(pdir)
        with open(os.path.join(pdir, "000.part"), "wb") as fh:
            fh.write(b"part")

        bad = json.loads(sleeve_engine.clear_checkpoint(tmp, "../escape.mp4"))
        self.assertFalse(bad["ok"])
        self.assertEqual(0, bad["removed"])

        res = json.loads(sleeve_engine.clear_checkpoint(tmp, "target.mp4"))
        self.assertTrue(res["ok"])
        self.assertEqual(4, res["removed"])
        self.assertEqual(sorted(["target.mp4", "other.mp4.sleeve.meta.json"]), sorted(os.listdir(tmp)))


class AdaptiveWorkerStepDownTest(unittest.TestCase):
    def test_step_down_workers_ladder(self):
        self.assertEqual(4, sleeve_engine._step_down_workers(16))
        self.assertEqual(4, sleeve_engine._step_down_workers(8))
        self.assertEqual(4, sleeve_engine._step_down_workers(5))
        self.assertEqual(2, sleeve_engine._step_down_workers(4))
        self.assertEqual(2, sleeve_engine._step_down_workers(3))
        self.assertEqual(1, sleeve_engine._step_down_workers(2))
        self.assertEqual(0, sleeve_engine._step_down_workers(1))
        self.assertEqual(0, sleeve_engine._step_down_workers(0))

    def test_429_and_503_step_down_monotonically_and_finish_byte_for_byte(self):
        import http.server

        payload = bytes(((i * 43) + 7) % 256 for i in range(16384))
        for status in (429, 503):
            with self.subTest(status=status):
                tmp = tempfile.mkdtemp()
                self.addCleanup(lambda d=tmp: __import__("shutil").rmtree(d, ignore_errors=True))
                out = os.path.join(tmp, "adaptive.bin")
                observed_workers = []
                observed_engines = []
                obs_lock = threading.Lock()
                step_holder = [None]
                reasons = []

                class AdaptiveHandler(http.server.BaseHTTPRequestHandler):
                    def log_message(self, *args):
                        pass

                    def do_HEAD(self):
                        self.send_response(200)
                        self.send_header("Accept-Ranges", "bytes")
                        self.send_header("Content-Length", str(len(payload)))
                        self.send_header("ETag", '"adaptive-v1"')
                        self.end_headers()

                    def do_GET(self):
                        step_obj = step_holder[0]
                        snap = step_obj.snapshot()
                        with step_obj._lock:
                            active = step_obj._active_workers
                        with obs_lock:
                            observed_workers.append(active)
                            observed_engines.append(snap["engine"])
                        if active > 2:
                            self.send_response(status)
                            self.end_headers()
                            return
                        rng = self.headers.get("Range", "bytes=0-0")[6:]
                        s_str, _, e_str = rng.partition("-")
                        start = int(s_str)
                        end = int(e_str) if e_str else len(payload) - 1
                        chunk = payload[start : end + 1]
                        self.send_response(206)
                        self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                        self.send_header("Content-Length", str(len(chunk)))
                        self.send_header("ETag", '"adaptive-v1"')
                        self.end_headers()
                        self.wfile.write(chunk)

                server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), AdaptiveHandler)
                thread = threading.Thread(
                    target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
                )
                thread.start()
                self.addCleanup(server.server_close)
                self.addCleanup(server.shutdown)

                step = sleeve_engine.SegmentedHttpStep(
                    f"http://127.0.0.1:{server.server_address[1]}/adaptive.bin",
                    out,
                    subworkers=8,
                    on_failover=reasons.append,
                    step_down_base_delay=0.005,
                    step_down_max_delay=0.02,
                )
                step_holder[0] = step
                step.run()

                self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
                self.assertEqual([], reasons)
                self.assertEqual("", step.failover_reason)
                self.assertEqual("Ghost 2x", step.snapshot()["engine"])
                # Verify step-down ladder emitted Ghost 4x and Ghost 2x and never scaled back up.
                self.assertIn("Ghost 4x", observed_engines)
                self.assertIn("Ghost 2x", observed_engines)
                for prev, curr in zip(observed_workers, observed_workers[1:]):
                    self.assertLessEqual(curr, prev, f"workers scaled back up: {observed_workers}")
                with open(out, "rb") as fh:
                    self.assertEqual(payload, fh.read())
                self.assertEqual(["adaptive.bin"], os.listdir(tmp))

    def test_429_down_to_one_worker_triggers_single_failover_and_cleans_scratch(self):
        import http.server

        payload = b"z" * 8192
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "always429.bin")
        observed_workers = []
        observed_engines = []
        obs_lock = threading.Lock()
        step_holder = [None]
        reasons = []

        class Always429Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("ETag", '"always-429"')
                self.end_headers()

            def do_GET(self):
                step_obj = step_holder[0]
                snap = step_obj.snapshot()
                with step_obj._lock:
                    active = step_obj._active_workers
                with obs_lock:
                    observed_workers.append(active)
                    observed_engines.append(snap["engine"])
                self.send_response(429)
                self.end_headers()

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Always429Handler)
        thread = threading.Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/always429.bin",
            out,
            subworkers=8,
            on_failover=reasons.append,
            step_down_base_delay=0.005,
            step_down_max_delay=0.02,
        )
        step_holder[0] = step
        step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual("HTTP 429", step.failover_reason)
        self.assertEqual(["HTTP 429"], reasons)
        # Observed monotonic descent through 8 -> 4 -> 2 -> 1 before failover.
        distinct_levels = []
        for w in observed_workers:
            if not distinct_levels or distinct_levels[-1] != w:
                distinct_levels.append(w)
        self.assertEqual([8, 4, 2, 1], distinct_levels)
        self.assertIn("Ghost 4x", observed_engines)
        self.assertIn("Ghost 2x", observed_engines)
        self.assertIn("Ghost", observed_engines)
        self.assertEqual([], os.listdir(tmp))

    def test_failover_leaves_no_journal_and_reports_no_url_query_or_header_secrets(self):
        import http.server

        payload = b"z" * 8192
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "secret429.bin")
        reasons = []

        class Always429Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("ETag", '"secret-429"')
                self.end_headers()

            def do_GET(self):
                self.send_response(429)
                self.end_headers()

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Always429Handler)
        thread = threading.Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/secret429.bin?token=secret123&sig=xyz",
            out,
            headers={
                "Cookie": "sid=cookieSecretValue",
                "Authorization": "Bearer authSecretValue",
                "Proxy-Authorization": "Basic proxySecretValue",
            },
            subworkers=8,
            on_failover=reasons.append,
            step_down_base_delay=0.005,
            step_down_max_delay=0.02,
        )
        step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual(["HTTP 429"], reasons)
        # A failover hands the URL to yt-dlp, so nothing may be left to resume from.
        self.assertEqual([], os.listdir(tmp))
        surfaced = json.dumps(step.snapshot(), default=str) + str(step.failover_reason)
        for forbidden in (
            "secret123",
            "sig=xyz",
            "cookieSecretValue",
            "authSecretValue",
            "proxySecretValue",
        ):
            self.assertNotIn(forbidden, surfaced)
    def test_sustained_throttling_steps_down_segmented_workers_before_failover(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "throttled-seg.bin")
        now = [100.0]
        now_lock = threading.Lock()
        reasons = []
        observed_workers = []

        step = sleeve_engine.SegmentedHttpStep(
            "https://cdn.example.com/throttled-seg.bin",
            out,
            subworkers=4,
            throttle_bps=10_000,
            throttle_grace_seconds=2.0,
            throttle_min_bytes=100,
            on_failover=reasons.append,
            step_down_base_delay=0.0,
            step_down_max_delay=0.0,
        )
        step.probe = lambda: (40_000, True)
        step.total = 40_000

        class SlowRangeResp:
            status = 206

            def __init__(self, start, end):
                self._start = start
                self._end = end
                self._sent = 0
                self.closed = False

            def getheader(self, name, default=None):
                if name.lower() == "content-range":
                    return f"bytes {self._start}-{self._end}/40000"
                return default

            def read(self, n=-1):
                if self.closed:
                    raise OSError("closed")
                with now_lock:
                    now[0] += 1.0
                rem = (self._end - self._start + 1) - self._sent
                if rem <= 0:
                    return b""
                chunk_len = min(50, rem)
                self._sent += chunk_len
                return b"s" * chunk_len

            def close(self):
                self.closed = True

        def fake_request_range(url, start, end):
            with step._lock:
                observed_workers.append(step._active_workers)
            conn = TrackedConn()
            resp = SlowRangeResp(start, end)
            with step._lock:
                step._conns.add(conn)
            return conn, "/throttled-seg.bin", url, resp

        step._request_range = fake_request_range

        def fake_monotonic():
            with now_lock:
                return now[0]

        with mock.patch.object(sleeve_engine.time, "monotonic", side_effect=fake_monotonic):
            step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual("throttled", step.failover_reason)
        self.assertEqual(["throttled"], reasons)
        distinct_levels = []
        for w in observed_workers:
            if not distinct_levels or distinct_levels[-1] != w:
                distinct_levels.append(w)
        self.assertEqual([4, 2, 1], distinct_levels)
        self.assertEqual([], os.listdir(tmp))

    def test_cancel_during_step_down_backoff_exits_promptly_and_cleans_scratch(self):
        import http.server

        payload = b"k" * 4096
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        out = os.path.join(tmp, "backoff-cancel.bin")
        got_429 = threading.Event()

        class BackoffHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("ETag", '"backoff-cancel"')
                self.end_headers()

            def do_GET(self):
                got_429.set()
                self.send_response(429)
                self.end_headers()

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), BackoffHandler)
        thread = threading.Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/backoff-cancel.bin",
            out,
            subworkers=4,
            step_down_base_delay=5.0,
            step_down_max_delay=5.0,
        )
        worker = threading.Thread(target=step.run, daemon=True)
        worker.start()
        self.assertTrue(got_429.wait(2.0))
        time.sleep(0.05)
        started = time.monotonic()
        step.cancel()
        worker.join(2.0)

        self.assertFalse(worker.is_alive())
        self.assertLess(time.monotonic() - started, 1.5)
        self.assertEqual(sleeve_engine.CANCELLED, step.state)
        self.assertEqual([], os.listdir(tmp))


class SsrfPinnedConnectTest(unittest.TestCase):
    """Ghost dials only the addresses it validated, and a private answer is a
    typed, fail-closed SSRF block (not a retryable network error)."""

    def _make_step(self, url):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        return sleeve_engine.SegmentedHttpStep(url, os.path.join(tmp, "file.bin"))

    @staticmethod
    def _answers(*ips):
        def resolver(host, port, *args, **kwargs):
            out = []
            for ip in ips:
                if ":" in ip:
                    out.append((socket.AF_INET6, socket.SOCK_STREAM, 6, "", (ip, port, 0, 0)))
                else:
                    out.append((socket.AF_INET, socket.SOCK_STREAM, 6, "", (ip, port)))
            return out

        return resolver

    def test_rebind_to_loopback_is_blocked_before_any_connection(self):
        for answer in (("127.0.0.1",), ("10.0.0.7",), ("169.254.169.254",), ("::1",), ("93.184.216.34", "192.168.1.1")):
            with self.subTest(answer=answer):
                step = self._make_step("https://rebind.example.com/a.mp4")
                with mock.patch.object(sleeve_engine.socket, "getaddrinfo", side_effect=self._answers(*answer)), \
                     mock.patch.object(sleeve_engine.http.client, "HTTPSConnection", side_effect=AssertionError("must not connect")):
                    with self.assertRaises(sleeve_engine.SsrfBlocked):
                        step._connect(urllib.parse.urlsplit("https://rebind.example.com/a.mp4"))
                self.assertTrue(step.ssrf_blocked)
                self.assertTrue(step.snapshot()["ssrfBlocked"])

    def test_dns_failure_is_unresolved_not_an_ssrf_block_and_not_a_fallback(self):
        step = self._make_step("https://missing.example.com/a.mp4")

        def nxdomain(*_args, **_kwargs):
            raise socket.gaierror(socket.EAI_NONAME, "Name or service not known")

        with mock.patch.object(sleeve_engine.socket, "getaddrinfo", side_effect=nxdomain):
            with self.assertRaises(sleeve_engine.DnsUnresolved) as ctx:
                step._connect(urllib.parse.urlsplit("https://missing.example.com/a.mp4"))
        self.assertIn("Unable to resolve host", str(ctx.exception))
        self.assertNotIsInstance(ctx.exception, sleeve_engine.SsrfBlocked)
        snap = step.snapshot()
        # Kotlin keys off these: stop (no yt-dlp), but show a network error.
        self.assertTrue(snap["dnsUnresolved"])
        self.assertFalse(snap["ssrfBlocked"])

    def test_empty_dns_answer_is_unresolved(self):
        step = self._make_step("https://empty.example.com/a.mp4")
        with mock.patch.object(sleeve_engine.socket, "getaddrinfo", return_value=[]):
            with self.assertRaises(sleeve_engine.DnsUnresolved):
                step._connect(urllib.parse.urlsplit("https://empty.example.com/a.mp4"))
        self.assertTrue(step.snapshot()["dnsUnresolved"])

    def test_non_http_redirect_target_is_a_block_so_yt_dlp_is_not_retried(self):
        step = self._make_step("https://public.example.com/dl")
        for bad in ("file:///etc/passwd", "ftp://example.com/f.bin"):
            with self.subTest(target=bad):
                step.ssrf_blocked = False
                with self.assertRaises(sleeve_engine.SsrfBlocked):
                    step._validate_url(bad)
                self.assertTrue(step.snapshot()["ssrfBlocked"])

    def test_pinned_connect_walks_every_validated_address_without_reresolving(self):
        step = self._make_step("http://cdn.example.com/a.mp4")
        dialed = []
        lookups = []

        class FakeSocket:
            def __init__(self, family, _type):
                self.family = family

            def settimeout(self, _t):
                pass

            def connect(self, peer):
                dialed.append(peer)
                if peer[0] == "2606:2800:220:1::1":
                    raise OSError("dead AAAA")

            def close(self):
                pass

        resolver = self._answers("2606:2800:220:1::1", "93.184.216.34")

        def counting_resolver(*args, **kwargs):
            lookups.append(args[0])
            return resolver(*args, **kwargs)

        with mock.patch.object(sleeve_engine.socket, "getaddrinfo", side_effect=counting_resolver), \
             mock.patch.object(sleeve_engine.socket, "socket", FakeSocket):
            conn = step._connect(urllib.parse.urlsplit("http://cdn.example.com/a.mp4"))
            conn.connect()
        self.assertEqual(["cdn.example.com"], lookups)
        self.assertEqual(
            [("2606:2800:220:1::1", 80, 0, 0), ("93.184.216.34", 80)],
            dialed,
        )
        self.assertEqual("cdn.example.com", conn.host)
        self.assertFalse(step.ssrf_blocked)

    def test_redirect_to_private_literal_marks_ssrf_blocked(self):
        step = self._make_step("https://public.example.com/dl")
        with self.assertRaises(sleeve_engine.SsrfBlocked):
            step._validate_url("http://127.0.0.1/admin")
        self.assertTrue(step.snapshot()["ssrfBlocked"])

    def test_explicit_local_start_url_is_not_pinned_to_public(self):
        step = self._make_step("http://127.0.0.1:8080/a.bin")
        with mock.patch.object(sleeve_engine.socket, "getaddrinfo", side_effect=self._answers("127.0.0.1")):
            conn = step._connect(urllib.parse.urlsplit("http://127.0.0.1:8080/a.bin"))
        self.assertIsNotNone(conn)
        self.assertFalse(step.ssrf_blocked)


class DnsFlagReflectsFatalErrorTest(unittest.TestCase):
    """dnsUnresolved must describe the error that ended the run, so Kotlin
    neither relabels a 403 as a DNS failure nor wipes a DNS miss's checkpoint."""

    def _step(self, url):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        step = sleeve_engine.SegmentedHttpStep(
            url,
            os.path.join(tmp, "file.bin"),
            subworkers=4,
            step_down_base_delay=0.0,
            step_down_max_delay=0.0,
        )
        step.probe = lambda: (400, True)
        step.total = 400
        return step

    def test_dns_miss_swallowed_during_step_down_then_403_reports_the_403(self):
        step = self._step("https://cdn.example.com/a.bin")
        stepped_down = threading.Event()
        rounds = {"n": 0}
        lock = threading.Lock()

        def fake_fetch(url, start, end, data_fd, done=0):
            with lock:
                if start == 0:
                    rounds["n"] += 1
                current = rounds["n"]
            if current <= 1:
                if start == 0:
                    stepped_down.set()
                    raise sleeve_engine._StepDownSignal("HTTP 429")
                stepped_down.wait(2.0)
                time.sleep(0.05)
                step._mark_dns_unresolved()
                raise sleeve_engine.DnsUnresolved("Unable to resolve host cdn.example.com")
            step._notify_failover("HTTP 403")
            raise sleeve_engine.FailoverTrigger(f"HTTP 403 for range {start}-{end}")

        step._fetch_range = fake_fetch
        step.run()

        snap = step.snapshot()
        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertIn("HTTP 403", snap["error"])
        self.assertEqual("HTTP 403", snap["failoverReason"])
        self.assertFalse(snap["dnsUnresolved"])
        self.assertFalse(snap["ssrfBlocked"])

    def test_dns_miss_that_ends_the_run_is_reported_as_dns(self):
        step = self._step("https://missing.example.com/a.bin")

        def nxdomain(*_args, **_kwargs):
            raise socket.gaierror(socket.EAI_NONAME, "Name or service not known")

        with mock.patch.object(sleeve_engine.socket, "getaddrinfo", side_effect=nxdomain):
            step.run()

        snap = step.snapshot()
        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertTrue(snap["dnsUnresolved"])
        self.assertFalse(snap["ssrfBlocked"])
        self.assertEqual("", snap["failoverReason"])


class Ipv6EdgeRangesTest(unittest.TestCase):
    def test_ipv6_edge_ranges_agree_with_kotlin(self):
        # Same table as `ipv6 edge ranges agree with the python pin` in SsrfDnsGuardTest.kt.
        blocked = (
            "fec0::1",
            "::ffff:0:7f00:1",
            "::ffff:0:a00:1",
            "2001:0:4136:e378:8000:63bf:3fff:fdd2",
            "2001::1",
            "::ffff:0:808:808",
        )
        allowed = ("2606:4700:4700::1111", "2a00:1450:4001::200e")
        for ip in blocked:
            with self.subTest(ip=ip):
                self.assertTrue(sleeve_engine._is_blocked_ip(ipaddress.ip_address(ip)))
                self.assertFalse(sleeve_engine._is_safe_http_url(f"https://[{ip}]/a.mp4"))
        for ip in allowed:
            with self.subTest(ip=ip):
                self.assertFalse(sleeve_engine._is_blocked_ip(ipaddress.ip_address(ip)))
                self.assertTrue(sleeve_engine._is_safe_http_url(f"https://[{ip}]/a.mp4"))


class _ScriptedRangeServer:
    """Local 206 server. `plan(start, end, nth)` picks what one GET gets:
    None serves it, ("status", code, headers) answers with a bare status, and
    ("reset",) drops the connection before any response."""

    def __init__(self, test, payload, plan=None, etag='"scripted-v1"'):
        import http.server

        self.payload = payload
        self.requests = []
        lock = threading.Lock()
        counts = {}
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("ETag", etag)
                self.end_headers()

            def do_GET(self):
                spec = self.headers.get("Range", "bytes=0-")[6:]
                s_str, _, e_str = spec.partition("-")
                start = int(s_str)
                end = int(e_str) if e_str else len(payload) - 1
                with lock:
                    nth = counts.get(start, 0)
                    counts[start] = nth + 1
                    outer.requests.append((start, end, time.monotonic()))
                action = plan(start, end, nth) if plan is not None else None
                if action is not None and action[0] == "reset":
                    self.close_connection = True
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    return
                if action is not None and action[0] == "status":
                    self.send_response(action[1])
                    for key, value in (action[2] if len(action) > 2 else {}).items():
                        self.send_header(key, value)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                chunk = payload[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("ETag", etag)
                self.end_headers()
                try:
                    self.wfile.write(chunk)
                except OSError:
                    pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(
            target=self.server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        thread.start()
        test.addCleanup(self.server.server_close)
        test.addCleanup(self.server.shutdown)
        self.url_base = f"http://127.0.0.1:{self.server.server_address[1]}"

    def starts(self):
        return [s for s, _, _ in self.requests]


def _scripted_payload(size, seed=7):
    return bytes(((i * seed) + (i // 509)) % 256 for i in range(size))


class RangeRetryAndInPlaceWriteTest(unittest.TestCase):
    """Per-range retries, throttle step-down and in-place writes."""

    def _tmp(self):
        tmp = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(tmp, ignore_errors=True))
        return tmp

    def test_one_429_retries_only_that_range_and_keeps_all_workers(self):
        payload = _scripted_payload(64 * 1024)
        span = len(payload) // 4

        def plan(start, end, nth):
            if start == 2 * span and nth == 0:
                return ("status", 429, {"Retry-After": "0"})
            return None

        srv = _ScriptedRangeServer(self, payload, plan)
        tmp = self._tmp()
        out = os.path.join(tmp, "one429.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/one429.bin",
            out,
            subworkers=4,
            on_failover=reasons.append,
            step_down_base_delay=0.01,
            step_down_max_delay=0.02,
        )
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertEqual([], reasons)
        self.assertEqual("Ghost 4x", step.snapshot()["engine"])
        starts = srv.starts()
        # Healthy ranges were never restarted; only the throttled one retried.
        for i in (0, 1, 3):
            self.assertEqual(1, starts.count(i * span), starts)
        self.assertEqual(2, starts.count(2 * span), starts)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(["one429.bin"], os.listdir(tmp))

    def test_retry_after_is_honored_before_the_range_is_retried(self):
        payload = _scripted_payload(16 * 1024)

        def plan(start, end, nth):
            if start == 0 and nth == 0:
                return ("status", 503, {"Retry-After": "1"})
            return None

        srv = _ScriptedRangeServer(self, payload, plan)
        tmp = self._tmp()
        out = os.path.join(tmp, "ra.bin")
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/ra.bin",
            out,
            subworkers=2,
            step_down_base_delay=0.0,
            step_down_max_delay=0.0,
        )
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        first, retry = [t for s, _, t in srv.requests if s == 0]
        self.assertGreaterEqual(retry - first, 0.9)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())

    def test_reset_and_handshake_timeout_are_retried_per_range(self):
        payload = _scripted_payload(32 * 1024)
        span = len(payload) // 4

        def plan(start, end, nth):
            if start == span and nth == 0:
                return ("reset",)
            return None

        srv = _ScriptedRangeServer(self, payload, plan)
        tmp = self._tmp()
        out = os.path.join(tmp, "flaky.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/flaky.bin",
            out,
            subworkers=4,
            on_failover=reasons.append,
            step_down_base_delay=0.01,
            step_down_max_delay=0.02,
        )
        real_request_range = step._request_range
        timed_out = []

        def handshake_timeout_once(url, start, end):
            if start == 3 * span and not timed_out:
                timed_out.append(start)
                raise OSError("connect failed for 127.0.0.1") from socket.timeout(
                    "_ssl.c:989: The handshake operation timed out"
                )
            return real_request_range(url, start, end)

        step._request_range = handshake_timeout_once
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertEqual([], reasons)
        self.assertEqual([3 * span], timed_out)
        self.assertEqual(2, srv.starts().count(span))
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())

    def test_a_range_that_keeps_failing_gives_up_and_keeps_the_others(self):
        payload = _scripted_payload(32 * 1024)
        span = len(payload) // 4

        def plan(start, end, nth):
            return ("reset",) if start == span else None

        srv = _ScriptedRangeServer(self, payload, plan)
        tmp = self._tmp()
        out = os.path.join(tmp, "dead.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/dead.bin",
            out,
            subworkers=4,
            on_failover=reasons.append,
            step_down_base_delay=0.0,
            step_down_max_delay=0.0,
        )
        step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual([], reasons)
        self.assertEqual("", step.failover_reason)
        self.assertEqual(sleeve_engine._RANGE_RETRIES + 1, srv.starts().count(span))
        with open(out + ".sleeve.meta.json", "r", encoding="utf-8") as fh:
            journal = json.load(fh)
        self.assertEqual(0, journal["segments"][1]["downloaded"])
        # Ranges that finished are journaled as finished; a resume skips them.
        for i in (0, 3):
            seg = journal["segments"][i]
            self.assertEqual(seg["end"] - seg["start"] + 1, seg["downloaded"])

    def test_repeated_429_steps_down_one_level_without_failing_over(self):
        payload = _scripted_payload(64 * 1024)
        span = len(payload) // 8
        seen_levels = []
        step_holder = []

        def plan(start, end, nth):
            with step_holder[0]._lock:
                seen_levels.append(step_holder[0]._active_workers)
            if start in (span, 5 * span) and nth == 0:
                return ("status", 429)
            return None

        srv = _ScriptedRangeServer(self, payload, plan)
        tmp = self._tmp()
        out = os.path.join(tmp, "twice.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/twice.bin",
            out,
            subworkers=8,
            on_failover=reasons.append,
            step_down_base_delay=0.01,
            step_down_max_delay=0.02,
        )
        step_holder.append(step)
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertEqual([], reasons)
        self.assertEqual(4, step._active_workers)
        self.assertNotIn(2, seen_levels)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())

    def test_a_range_throttled_further_apart_than_the_window_still_fails_over(self):
        # Retry-After is capped at 30 s, the same as the window, so on one
        # worker two 429s never landed in one window and the range retried forever.
        payload = _scripted_payload(16 * 1024)

        def plan(start, end, nth):
            return ("status", 429) if start == 0 else None

        srv = _ScriptedRangeServer(self, payload, plan)
        out = os.path.join(self._tmp(), "slow429.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/slow429.bin",
            out,
            subworkers=2,
            on_failover=reasons.append,
            step_down_base_delay=0.0,
            step_down_max_delay=0.0,
        )
        runner = threading.Thread(target=step.run, daemon=True)
        with mock.patch.object(sleeve_engine, "_THROTTLE_WINDOW_SECONDS", 0.0):
            runner.start()
            runner.join(10.0)
        if runner.is_alive():
            step.cancel()
            runner.join(5.0)
            self.fail("a range that stays throttled never failed over")
        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual(["HTTP 429"], reasons)
        self.assertEqual(4, srv.starts().count(0))

    def test_not_enough_free_space_fails_before_any_download(self):
        payload = _scripted_payload(64 * 1024)
        srv = _ScriptedRangeServer(self, payload)
        tmp = self._tmp()
        out = os.path.join(tmp, "full.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/full.bin", out, subworkers=4, on_failover=reasons.append
        )
        tiny = os.statvfs_result((4096, 4096, 100, 1, 1, 0, 0, 0, 0, 255))
        with mock.patch.object(sleeve_engine.os, "statvfs", return_value=tiny):
            step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertIn("not enough free space", step.error)
        self.assertEqual([], reasons)
        # No range was requested.
        self.assertEqual([], srv.starts())
        self.assertEqual([], os.listdir(tmp))

    def test_logs_name_the_host_never_the_url_or_its_token(self):
        import contextlib
        import io

        payload = _scripted_payload(32 * 1024)
        srv = _ScriptedRangeServer(self, payload)
        out = os.path.join(self._tmp(), "log.bin")
        step = sleeve_engine.SegmentedHttpStep(
            f"{srv.url_base}/log.bin?token=SECRETTOKEN&sig=abc", out, subworkers=4
        )
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed):
            step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertIn("step started: 127.0.0.1", printed.getvalue())
        self.assertNotIn("SECRETTOKEN", printed.getvalue())

    def test_ranges_land_in_place_and_publish_with_one_rename(self):
        payload = _scripted_payload(256 * 1024)
        srv = _ScriptedRangeServer(self, payload)
        tmp = self._tmp()
        out = os.path.join(tmp, "inplace.bin")
        step = sleeve_engine.SegmentedHttpStep(f"{srv.url_base}/inplace.bin", out, subworkers=4)
        events = []
        read_sizes = []
        real_replace = os.replace
        real_sync = sleeve_engine._sync_data
        real_request_range = step._request_range

        def recording_replace(src, dst):
            events.append(("replace", os.path.basename(str(src)), os.path.basename(str(dst))))
            return real_replace(src, dst)

        def recording_sync(fd):
            events.append(("sync",))
            return real_sync(fd)

        def recording_request_range(url, start, end):
            conn, target, final, resp = real_request_range(url, start, end)
            real_read1 = resp.read1

            def read1(n=-1):
                read_sizes.append(n)
                return real_read1(n)

            resp.read1 = read1
            return conn, target, final, resp

        step._request_range = recording_request_range
        with mock.patch.object(sleeve_engine.os, "replace", side_effect=recording_replace), mock.patch.object(
            sleeve_engine, "_sync_data", side_effect=recording_sync
        ):
            step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        # The output is the data file renamed, never a stitched copy.
        publishes = [e for e in events if e[0] == "replace" and e[2] == "inplace.bin"]
        self.assertEqual([("replace", "data.part", "inplace.bin")], publishes)
        # The data file is synced exactly once, right before the publish
        # rename. Journal writes are advisory and never sync the data file.
        sync_indexes = [i for i, event in enumerate(events) if event[0] == "sync"]
        publish_index = events.index(("replace", "data.part", "inplace.bin"))
        self.assertEqual([publish_index - 1], sync_indexes, events)
        self.assertTrue(
            any(
                event[0] == "replace" and event[2] == "inplace.bin.sleeve.meta.json"
                for event in events
            ),
            events,
        )
        self.assertGreaterEqual(min(read_sizes), 1)
        self.assertGreaterEqual(max(read_sizes), 64 * 1024)
        self.assertGreaterEqual(sleeve_engine._CHUNK, 256 * 1024)
        self.assertEqual(["inplace.bin"], os.listdir(tmp))

    def test_eight_worker_download_syncs_the_data_file_at_most_twice(self):
        payload = _scripted_payload(512 * 1024)
        srv = _ScriptedRangeServer(self, payload)
        tmp = self._tmp()
        out = os.path.join(tmp, "syncs.bin")
        step = sleeve_engine.SegmentedHttpStep(f"{srv.url_base}/syncs.bin", out, subworkers=8)
        syncs = []
        real_sync = sleeve_engine._sync_data

        def counting_sync(fd):
            syncs.append(1)
            return real_sync(fd)

        with mock.patch.object(sleeve_engine, "_sync_data", side_effect=counting_sync):
            step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())
        self.assertEqual(8, len(step.snapshot()["segments"]))
        # One sync before the publish rename; journal writes never sync the
        # whole data file and the last segment completion skips its write.
        self.assertLessEqual(len(syncs), 2)
        self.assertEqual(1, len(syncs))
        self.assertEqual(["syncs.bin"], os.listdir(tmp))

    def test_a_throttled_size_probe_is_retried_before_failing_over(self):
        import http.server

        payload = _scripted_payload(16 * 1024)
        probes = []

        class NoRangesHeadHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                # No Accept-Ranges and no length: the engine must ask with bytes=0-0.
                self.send_response(200)
                self.end_headers()

            def do_GET(self):
                spec = self.headers.get("Range", "bytes=0-")[6:]
                s_str, _, e_str = spec.partition("-")
                start, end = int(s_str), int(e_str) if e_str else len(payload) - 1
                if (start, end) == (0, 0):
                    probes.append(time.monotonic())
                    if len(probes) == 1:
                        self.send_response(429)
                        self.send_header("Retry-After", "0")
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                chunk = payload[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), NoRangesHeadHandler)
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        tmp = self._tmp()
        out = os.path.join(tmp, "probe.bin")
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/probe.bin",
            out,
            subworkers=4,
            on_failover=reasons.append,
            step_down_base_delay=0.01,
            step_down_max_delay=0.02,
        )
        step.run()

        self.assertEqual(sleeve_engine.COMPLETED, step.state, step.error)
        self.assertEqual([], reasons)
        self.assertEqual(2, len(probes))
        with open(out, "rb") as fh:
            self.assertEqual(payload, fh.read())

    def test_a_size_probe_that_stays_throttled_still_fails_over(self):
        import http.server

        class Always429Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                self.send_response(200)
                self.end_headers()

            def do_GET(self):
                self.send_response(429)
                self.send_header("Content-Length", "0")
                self.end_headers()

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Always429Handler)
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        tmp = self._tmp()
        reasons = []
        step = sleeve_engine.SegmentedHttpStep(
            f"http://127.0.0.1:{server.server_address[1]}/p.bin",
            os.path.join(tmp, "p.bin"),
            subworkers=4,
            on_failover=reasons.append,
            step_down_base_delay=0.01,
            step_down_max_delay=0.02,
        )
        step.run()

        self.assertEqual(sleeve_engine.ERROR, step.state)
        self.assertEqual(["HTTP 429"], reasons)
        self.assertEqual([], os.listdir(tmp))

    def test_retry_after_parsing(self):
        self.assertIsNone(sleeve_engine._retry_after_seconds(None))
        self.assertIsNone(sleeve_engine._retry_after_seconds(""))
        self.assertIsNone(sleeve_engine._retry_after_seconds("soon"))
        self.assertEqual(3.0, sleeve_engine._retry_after_seconds("3"))
        self.assertEqual(
            sleeve_engine._MAX_RETRY_AFTER_SECONDS, sleeve_engine._retry_after_seconds("86400")
        )
        # Date form: ignored, the normal backoff applies.
        self.assertIsNone(sleeve_engine._retry_after_seconds("Wed, 21 Oct 2015 07:28:00 GMT"))
        self.assertIsNone(sleeve_engine._retry_after_seconds("Fri, 31 Dec 2099 23:59:59 GMT"))

    def test_only_transient_network_errors_are_retried(self):
        transient = sleeve_engine._is_transient_network_error
        self.assertTrue(transient(socket.timeout("timed out")))
        self.assertTrue(transient(TimeoutError()))
        self.assertTrue(transient(ConnectionResetError()))
        self.assertTrue(transient(ConnectionRefusedError()))
        self.assertTrue(transient(sleeve_engine.http.client.RemoteDisconnected("closed")))
        self.assertTrue(transient(sleeve_engine.ssl.SSLError("handshake failure")))
        wrapped = OSError("connect failed for host")
        wrapped.__cause__ = socket.timeout("handshake timed out")
        self.assertTrue(transient(wrapped))
        self.assertFalse(transient(sleeve_engine.ssl.SSLCertVerificationError("bad cert")))
        self.assertFalse(transient(sleeve_engine.SsrfBlocked("blocked")))
        self.assertFalse(transient(sleeve_engine.DnsUnresolved("no dns")))
        self.assertFalse(transient(sleeve_engine.FailoverTrigger("HTTP 403")))
        self.assertFalse(transient(IOError("segment truncated: 1/2")))
        self.assertFalse(transient(OSError("connect failed for host")))


class LogRedactionTest(unittest.TestCase):
    """stdout goes to logcat on Android, so a print must never carry a full URL."""

    def test_no_print_includes_a_raw_url(self):
        path = os.path.join(_ROOT, "app", "src", "main", "python", "sleeve_engine.py")
        with open(path, encoding="utf-8") as fh:
            source = fh.read()
        raw = re.findall(r"print\(f[\"'][^\n]*\{(?:self\.)?url(?:\[[^\]]*\])?\}", source)
        self.assertEqual(raw, [])
        # netloc keeps user:password@ from the URL, hostname does not.
        self.assertEqual(re.findall(r"print\(f[^\n]*\.netloc", source), [])
        # A redirect Location is a full URL too.
        self.assertEqual(re.findall(r"print\(f[^\n]*\{location", source), [])


if __name__ == "__main__":
    unittest.main()
