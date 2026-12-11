#!/usr/bin/env python3
"""Unit tests for the proxy gallery_resolve hands to gallery-dl.

gallery-dl cannot pin DNS, so the app passes it the GuardProxy URL (or the
user's own proxy). Its config is process-global, like the cookie path, so a
proxy set for one call must be undone before the next call that wants none, and
an error that echoes the proxy URL must not carry its credentials out.
"""
from __future__ import annotations

import base64
import json
import os
import sys
import types
import unittest

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(_ROOT, "app", "src", "main", "python"))

import sleeve_engine

# Repeating on purpose: a random-looking literal here trips the repository's
# secret scan, and the tests only need a 32-character stand-in.
PW = "ab12cd34" * 4
GUARD = "http://any:%s@127.0.0.1:41234" % PW
USER_PROXY = "socks5://127.0.0.1:1080"


class GalleryProxyTest(unittest.TestCase):
    def setUp(self):
        self.calls = []
        self.find_calls = []
        self.find_error = None
        outer = self

        def find(url):
            outer.calls.append(("find", url))
            if outer.find_error is not None:
                raise outer.find_error
            return None

        fake = types.ModuleType("gallery_dl")
        fake.config = types.SimpleNamespace(
            set=lambda path, key, value: self.calls.append((path, key, value))
        )
        fake.extractor = types.SimpleNamespace(find=find)
        self.saved = sys.modules.get("gallery_dl")
        sys.modules["gallery_dl"] = fake
        sleeve_engine._gallery_proxy_applied = False

        def restore():
            if self.saved is not None:
                sys.modules["gallery_dl"] = self.saved
            else:
                sys.modules.pop("gallery_dl", None)
            # Module state outlives the test: later tests expect a clean slate.
            sleeve_engine._gallery_proxy_applied = False

        self.addCleanup(restore)

    def config_calls(self):
        return [c for c in self.calls if c[0] != "find"]

    def test_the_proxy_is_set_before_the_site_module_is_looked_up(self):
        sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        self.assertEqual(
            [
                (("extractor",), "cookies", None),
                (("extractor",), "proxy", GUARD),
                (("extractor",), "proxy-env", False),
                ("find", "https://example.invalid/a"),
            ],
            self.calls,
        )

    def test_environment_proxies_are_switched_off_while_a_proxy_is_set(self):
        sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        self.assertIn((("extractor",), "proxy-env", False), self.calls)

    def test_a_user_proxy_is_passed_through_untouched(self):
        sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, USER_PROXY)
        self.assertIn((("extractor",), "proxy", USER_PROXY), self.calls)

    def test_the_next_call_without_a_proxy_clears_the_previous_one(self):
        sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        self.calls.clear()
        sleeve_engine.gallery_resolve("https://example.invalid/b")
        self.assertEqual(
            [
                (("extractor",), "cookies", None),
                (("extractor",), "proxy", None),
                (("extractor",), "proxy-env", True),
                ("find", "https://example.invalid/b"),
            ],
            self.calls,
        )

    def test_the_clear_happens_once_not_on_every_later_call(self):
        sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        sleeve_engine.gallery_resolve("https://example.invalid/b")
        self.calls.clear()
        sleeve_engine.gallery_resolve("https://example.invalid/c")
        self.assertEqual(
            [(("extractor",), "cookies", None), ("find", "https://example.invalid/c")],
            self.calls,
        )

    def test_a_call_that_never_had_a_proxy_writes_no_proxy_config(self):
        sleeve_engine.gallery_resolve("https://example.invalid/a", "/tmp/cookies.txt")
        keys = [c[1] for c in self.config_calls()]
        self.assertEqual(["cookies"], keys)

    def test_a_proxy_is_reapplied_on_every_call_that_has_one(self):
        for _ in range(2):
            sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        proxies = [c for c in self.calls if c[1] == "proxy"]
        self.assertEqual(2, len(proxies))

    def test_an_error_that_echoes_the_proxy_url_is_masked(self):
        self.find_error = RuntimeError("ProxyError: cannot reach %s via tunnel" % GUARD)
        result = json.loads(
            sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        )
        self.assertFalse(result["ok"])
        self.assertNotIn(PW, result["error"])
        self.assertNotIn("127.0.0.1:41234", result["error"])
        self.assertIn("RuntimeError", result["error"])

    def test_an_error_that_echoes_only_the_password_or_basic_auth_is_masked(self):
        pair = base64.b64encode(("any:%s" % PW).encode()).decode()
        self.find_error = RuntimeError(
            "bad header Proxy-Authorization: Basic %s and password %s" % (pair, PW)
        )
        result = json.loads(
            sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        )
        self.assertNotIn(pair, result["error"])
        self.assertNotIn(PW, result["error"])
        self.assertIn("Proxy-Authorization: Basic ***", result["error"])

    def test_an_error_without_a_proxy_is_left_as_it_was(self):
        self.find_error = ValueError("plain failure")
        result = json.loads(sleeve_engine.gallery_resolve("https://example.invalid/a"))
        self.assertEqual({"ok": False, "error": "ValueError: plain failure"}, result)


class GalleryConfigUnavailableTest(unittest.TestCase):
    """gallery-dl's config module cannot be imported: a proxied run must not start."""

    def setUp(self):
        self.finds = []
        fake = types.ModuleType("gallery_dl")  # no `config` attribute
        fake.extractor = types.SimpleNamespace(find=lambda url: self.finds.append(url))
        self.saved = sys.modules.get("gallery_dl")
        sys.modules["gallery_dl"] = fake
        sleeve_engine._gallery_proxy_applied = False

        def restore():
            if self.saved is not None:
                sys.modules["gallery_dl"] = self.saved
            else:
                sys.modules.pop("gallery_dl", None)
            sleeve_engine._gallery_proxy_applied = False

        self.addCleanup(restore)

    def test_a_run_that_needs_a_proxy_is_refused_without_looking_anything_up(self):
        result = json.loads(
            sleeve_engine.gallery_resolve("https://example.invalid/a", "", None, GUARD)
        )
        self.assertFalse(result["ok"])
        self.assertIn("refusing to run without the proxy", result["error"])
        self.assertNotIn(PW, result["error"])
        self.assertEqual([], self.finds)

    def test_a_run_that_asked_for_no_proxy_still_proceeds(self):
        result = json.loads(sleeve_engine.gallery_resolve("https://example.invalid/a"))
        self.assertEqual({"ok": False, "error": "no site module matched"}, result)
        self.assertEqual(["https://example.invalid/a"], self.finds)


class RedactProxyTest(unittest.TestCase):
    def test_no_proxy_means_nothing_to_mask(self):
        self.assertEqual("text", sleeve_engine._redact_proxy("text", None))
        self.assertEqual("text", sleeve_engine._redact_proxy("text", ""))

    def test_non_text_is_returned_as_is(self):
        self.assertIsNone(sleeve_engine._redact_proxy(None, GUARD))

    def test_a_proxy_without_credentials_masks_only_the_url(self):
        self.assertEqual(
            "via <proxy> failed",
            sleeve_engine._redact_proxy("via %s failed" % USER_PROXY, USER_PROXY),
        )

    def test_a_percent_encoded_password_is_masked_in_every_spelling(self):
        proxy = "http://us%40er:p%40ss%2Fw@127.0.0.1:1"
        encoded_pair = base64.b64encode(b"us%40er:p%40ss%2Fw").decode()
        decoded_pair = base64.b64encode(b"us@er:p@ss/w").decode()
        text = (
            "encoded p%40ss%2Fw decoded p@ss/w "
            + "Basic " + encoded_pair + " and Basic " + decoded_pair + " via " + proxy
        )
        masked = sleeve_engine._redact_proxy(text, proxy)
        for leak in ("p%40ss%2Fw", "p@ss/w", encoded_pair, decoded_pair, "127.0.0.1:1"):
            self.assertNotIn(leak, masked)
        self.assertIn("Basic ***", masked)
        self.assertIn("<proxy>", masked)

    def test_the_longer_spelling_is_masked_first_so_no_fragment_survives(self):
        proxy = "http://u:a%2Fb@h:1"
        masked = sleeve_engine._redact_proxy("pw a/b or a%2Fb", proxy)
        self.assertEqual("pw *** or ***", masked)

    def test_a_malformed_proxy_url_does_not_raise(self):
        self.assertEqual("x", sleeve_engine._redact_proxy("x", "http://[bad"))


if __name__ == "__main__":
    unittest.main()
