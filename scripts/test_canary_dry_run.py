#!/usr/bin/env python3
"""Offline unit tests for .github/canary/dry_run.py, the extractor canary
workflow, and the spotify pathfinder canary workflow."""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import urllib.error
from unittest import mock

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_DRY_RUN_PATH = os.path.join(_ROOT, ".github", "canary", "dry_run.py")

_SPEC = importlib.util.spec_from_file_location("sleeve_canary_dry_run", _DRY_RUN_PATH)
assert _SPEC is not None and _SPEC.loader is not None
dry_run = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(dry_run)


# The pre-music-URL probes. The fake yt-dlp runners below still exercise the generic probe
# handling (OK, bot check, unsupported key, schema break) with them, so those cases stay covered.
LEGACY_SEARCH_PROBES = ("ytsearch3:test", "ytmsearch3:Daft Punk")


class ClassificationTest(unittest.TestCase):
    def test_429_and_bot_check_classify_as_bot_check_or_429(self):
        err_429 = urllib.error.HTTPError(
            "https://example.com", 429, "Too Many Requests", {}, None
        )
        self.assertEqual(dry_run.CLASS_BOT_429, dry_run.classify_error(err_429))
        self.assertEqual(
            dry_run.CLASS_BOT_429,
            dry_run.classify_error("ERROR: Sign in to confirm you're not a bot"),
        )
        self.assertEqual(
            dry_run.CLASS_BOT_429,
            dry_run.classify_error("HTTP 429 rate limited"),
        )

    def test_403_classifies_as_http_403(self):
        err_403 = urllib.error.HTTPError(
            "https://example.com", 403, "Forbidden", {}, None
        )
        self.assertEqual(dry_run.CLASS_HTTP_403, dry_run.classify_error(err_403))
        self.assertEqual(
            dry_run.CLASS_HTTP_403,
            dry_run.classify_error("HTTP Error 403: Forbidden"),
        )

    def test_import_error_classifies_as_import_error(self):
        self.assertEqual(
            dry_run.CLASS_IMPORT,
            dry_run.classify_error(ImportError("No module named 'gallery_dl'")),
        )
        self.assertEqual(
            dry_run.CLASS_IMPORT,
            dry_run.classify_error(ModuleNotFoundError("missing pkg")),
        )
        self.assertEqual(
            dry_run.CLASS_IMPORT,
            dry_run.classify_error("gallery-dl import failed: broken"),
        )

    def test_timeout_classifies_as_timeout(self):
        self.assertEqual(
            dry_run.CLASS_TIMEOUT,
            dry_run.classify_error(TimeoutError("read timed out")),
        )
        self.assertEqual(
            dry_run.CLASS_TIMEOUT,
            dry_run.classify_error(subprocess.TimeoutExpired(["yt-dlp"], 60)),
        )
        self.assertEqual(
            dry_run.CLASS_TIMEOUT,
            dry_run.classify_error("request timed out after 15s"),
        )

    def test_schema_mismatch_classifies_as_schema_break(self):
        self.assertEqual(
            dry_run.CLASS_SCHEMA,
            dry_run.classify_error(json.JSONDecodeError("bad", "{", 1)),
        )
        self.assertEqual(
            dry_run.CLASS_SCHEMA,
            dry_run.classify_error(KeyError("tracks")),
        )
        self.assertEqual(
            dry_run.CLASS_SCHEMA,
            dry_run.classify_error("unexpected payload shape"),
        )


class ExitCodeAndReportTest(unittest.TestCase):
    def test_blocking_pass_with_advisory_warn_exits_zero(self):
        records = [
            dry_run.make_record("manifest-integrity", "blocking", "PASS", "OK", 0.1, "1.0", "ok"),
            dry_run.make_record("reddit-json", "advisory", "WARN", "HTTP_403", 0.2, "urllib", "403"),
        ]
        self.assertEqual(0, dry_run.compute_exit_code(records))
        report = dry_run.build_report(records, offline_only=False, versions={"python": "3.13"})
        self.assertTrue(report["ok"])
        self.assertEqual(0, report["blocking_failures"])
        self.assertEqual(1, report["advisory_warnings"])
        self.assertFalse(report["immediate_alert"])

        md = dry_run.render_summary_markdown(report)
        self.assertIn("## Extractor Canary Report (PASS)", md)
        self.assertIn("| Lane | Tier | Status | Classification | Duration (s) | Version | Detail |", md)
        self.assertIn("`manifest-integrity`", md)
        self.assertIn("`reddit-json`", md)
        self.assertIn("`HTTP_403`", md)

    def test_blocking_fail_bot_check_exits_one_without_immediate_alert(self):
        records = [
            dry_run.make_record("yt-dlp-ladder", "blocking", "FAIL", "BOT_CHECK_OR_429", 1.2, "2026", "bot"),
        ]
        self.assertEqual(1, dry_run.compute_exit_code(records))
        report = dry_run.build_report(records, offline_only=False)
        self.assertFalse(report["ok"])
        self.assertEqual(1, report["blocking_failures"])
        self.assertFalse(report["immediate_alert"])
        self.assertEqual(["yt-dlp-ladder"], report["failing_lanes"])

    def test_blocking_fail_import_or_schema_triggers_immediate_alert(self):
        for cls in (dry_run.CLASS_IMPORT, dry_run.CLASS_SCHEMA):
            with self.subTest(classification=cls):
                records = [
                    dry_run.make_record("sleeve-spotify", "blocking", "FAIL", cls, 0.3, "in-repo", "broken"),
                ]
                self.assertEqual(1, dry_run.compute_exit_code(records))
                report = dry_run.build_report(records, offline_only=False)
                self.assertFalse(report["ok"])
                self.assertTrue(report["immediate_alert"])

    def test_run_lane_catches_exceptions_and_classifies_advisory_vs_blocking(self):
        def _boom_429():
            raise urllib.error.HTTPError("https://example.com", 429, "Too Many", {}, None)

        adv = dry_run.run_lane("reddit-json", dry_run.TIER_ADVISORY, _boom_429)
        self.assertEqual(dry_run.STATUS_WARN, adv["status"])
        self.assertEqual(dry_run.CLASS_BOT_429, adv["classification"])

        blk = dry_run.run_lane("sleeve-spotify", dry_run.TIER_BLOCKING, _boom_429)
        self.assertEqual(dry_run.STATUS_FAIL, blk["status"])
        self.assertEqual(dry_run.CLASS_BOT_429, blk["classification"])

        def _boom_import():
            raise ImportError("missing gallery_dl")

        imp = dry_run.run_lane("gallery-dl-vendored", dry_run.TIER_BLOCKING, _boom_import)
        self.assertEqual(dry_run.STATUS_FAIL, imp["status"])
        self.assertEqual(dry_run.CLASS_IMPORT, imp["classification"])


class OfflineEndToEndCanaryTest(unittest.TestCase):
    def test_dry_run_offline_only_end_to_end_against_real_repo(self):
        tmpdir = tempfile.mkdtemp(prefix="sleeve_test_canary_")
        try:
            json_out = os.path.join(tmpdir, "canary-report.json")
            md_out = os.path.join(tmpdir, "canary-summary.md")
            proc = subprocess.run(
                [
                    sys.executable,
                    _DRY_RUN_PATH,
                    "--offline-only",
                    "--json",
                    json_out,
                    "--summary-md",
                    md_out,
                ],
                cwd=_ROOT,
                capture_output=True,
                text=True,
                timeout=60,
                check=False,
            )
            self.assertEqual(
                0,
                proc.returncode,
                f"dry_run.py --offline-only failed:\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
            )
            self.assertTrue(os.path.isfile(json_out))
            self.assertTrue(os.path.isfile(md_out))

            with open(json_out, encoding="utf-8") as fh:
                report = json.load(fh)
            self.assertTrue(report["ok"])
            self.assertEqual("offline", report["mode"])
            self.assertEqual(0, report["blocking_failures"])
            self.assertFalse(report["immediate_alert"])

            lanes_by_name = {rec["lane"]: rec for rec in report["lanes"]}
            expected_lanes = {
                "manifest-integrity",
                "sleeve-segmented-http",
                "sleeve-sniff",
                "gallery-dl-vendored",
                "sleeve-audible",
            }
            self.assertEqual(expected_lanes, set(lanes_by_name.keys()))

            for name, rec in lanes_by_name.items():
                with self.subTest(lane=name):
                    self.assertEqual(dry_run.TIER_BLOCKING, rec["tier"])
                    self.assertEqual(dry_run.STATUS_PASS, rec["status"], rec)
                    self.assertEqual(dry_run.CLASS_OK, rec["classification"], rec)
                    self.assertIsInstance(rec["duration_s"], (int, float))
                    self.assertGreaterEqual(rec["duration_s"], 0.0)
                    self.assertTrue(rec["version"])
                    self.assertTrue(rec["detail"])

            with open(md_out, encoding="utf-8") as fh:
                md = fh.read()
            self.assertIn("## Extractor Canary Report (PASS)", md)
            for name in expected_lanes:
                self.assertIn(f"`{name}`", md)
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)

    def test_manifest_integrity_detects_elf_and_sha256_tampering(self):
        tmpdir = tempfile.mkdtemp(prefix="sleeve_test_manifest_")
        fake_mod_name = "_sleeve_canary_fake_pkg"
        try:
            py_dir = os.path.join(tmpdir, "app", "src", "main", "python")
            pkg_dir = os.path.join(py_dir, fake_mod_name)
            os.makedirs(pkg_dir)
            with open(os.path.join(pkg_dir, "__init__.py"), "w", encoding="utf-8") as fh:
                fh.write('__version__ = "1.2.3"\n')

            with open(os.path.join(tmpdir, "VENDOR_MANIFEST.json"), "w", encoding="utf-8") as fh:
                json.dump(
                    {
                        "pythonPackages": [
                            {"name": fake_mod_name, "version": "1.2.3"}
                        ]
                    },
                    fh,
                )

            def _make_elf(machine: int) -> bytes:
                return (
                    b"\x7fELF\x02\x01\x01"
                    + b"\x00" * 9
                    + struct.pack("<HH", 3, machine)
                    + b"\x00" * 16
                )

            arm_bytes = _make_elf(183)
            bad_x64_bytes = _make_elf(3)  # EM_386 instead of EM_X86_64 (62)
            for abi, data in (("arm64-v8a", arm_bytes), ("x86_64", bad_x64_bytes)):
                d = os.path.join(tmpdir, "app", "src", "main", "jniLibs", abi)
                os.makedirs(d, exist_ok=True)
                with open(os.path.join(d, "libnm3u8dlre.so"), "wb") as fh:
                    fh.write(data)

            arm_sha = hashlib.sha256(arm_bytes).hexdigest()
            x64_sha = hashlib.sha256(bad_x64_bytes).hexdigest()
            with open(os.path.join(tmpdir, "THIRD_PARTY.md"), "w", encoding="utf-8") as fh:
                fh.write(
                    "## Bundled N_m3u8DL-RE binaries\n\n"
                    "| ABI | Upstream asset | SHA-256 |\n"
                    "|---|---|---|\n"
                    f"| arm64-v8a | `a.tar.gz` | `{arm_sha}` |\n"
                    f"| x86_64 | `b.tar.gz` | `{x64_sha}` |\n"
                )

            # 1. ELF machine mismatch detected
            status, cls, _, detail = dry_run.check_manifest_integrity(tmpdir)
            self.assertEqual(dry_run.STATUS_FAIL, status)
            self.assertEqual(dry_run.CLASS_SCHEMA, cls)
            self.assertIn("ELF mismatch", detail)

            # 2. Fix ELF machine to 62, keep stale SHA-256 -> SHA-256 mismatch detected
            good_x64_bytes = _make_elf(62)
            with open(
                os.path.join(tmpdir, "app", "src", "main", "jniLibs", "x86_64", "libnm3u8dlre.so"),
                "wb",
            ) as fh:
                fh.write(good_x64_bytes)
            status, cls, _, detail = dry_run.check_manifest_integrity(tmpdir)
            self.assertEqual(dry_run.STATUS_FAIL, status)
            self.assertEqual(dry_run.CLASS_SCHEMA, cls)
            self.assertIn("SHA-256 mismatch", detail)
        finally:
            sys.modules.pop(fake_mod_name, None)
            shutil.rmtree(tmpdir, ignore_errors=True)

    def test_manifest_integrity_scopes_sha256_pins_to_nm3u8dlre_section(self):
        tmpdir = tempfile.mkdtemp(prefix="sleeve_test_manifest_sections_")
        fake_mod_name = "_sleeve_canary_fake_pkg_sections"
        try:
            py_dir = os.path.join(tmpdir, "app", "src", "main", "python")
            pkg_dir = os.path.join(py_dir, fake_mod_name)
            os.makedirs(pkg_dir)
            with open(os.path.join(pkg_dir, "__init__.py"), "w", encoding="utf-8") as fh:
                fh.write('__version__ = "1.2.3"\n')

            with open(os.path.join(tmpdir, "VENDOR_MANIFEST.json"), "w", encoding="utf-8") as fh:
                json.dump(
                    {
                        "pythonPackages": [
                            {"name": fake_mod_name, "version": "1.2.3"}
                        ]
                    },
                    fh,
                )

            def _make_elf(machine: int) -> bytes:
                return (
                    b"\x7fELF\x02\x01\x01"
                    + b"\x00" * 9
                    + struct.pack("<HH", 3, machine)
                    + b"\x00" * 16
                )

            arm_bytes = _make_elf(183)
            x64_bytes = _make_elf(62)
            for abi, data in (("arm64-v8a", arm_bytes), ("x86_64", x64_bytes)):
                d = os.path.join(tmpdir, "app", "src", "main", "jniLibs", abi)
                os.makedirs(d, exist_ok=True)
                with open(os.path.join(d, "libnm3u8dlre.so"), "wb") as fh:
                    fh.write(data)

            arm_sha = hashlib.sha256(arm_bytes).hexdigest()
            x64_sha = hashlib.sha256(x64_bytes).hexdigest()
            other_arm_sha = "0" * 64
            other_x64_sha = "1" * 64
            with open(os.path.join(tmpdir, "THIRD_PARTY.md"), "w", encoding="utf-8") as fh:
                fh.write(
                    "# Third-party components\n\n"
                    "## Bundled earlier binaries\n\n"
                    "| ABI | File | SHA-256 |\n"
                    "|---|---|---|\n"
                    f"| arm64-v8a | `earlier.so` | `{other_arm_sha}` |\n"
                    f"| x86_64 | `earlier.so` | `{other_x64_sha}` |\n\n"
                    "## Bundled N_m3u8DL-RE binaries\n\n"
                    "| ABI | Upstream asset | SHA-256 |\n"
                    "|---|---|---|\n"
                    f"| arm64-v8a | `a.tar.gz` | `{arm_sha}` |\n"
                    f"| x86_64 | `b.tar.gz` | `{x64_sha}` |\n\n"
                    "## Bundled QuickJS-ng binaries\n\n"
                    "| ABI | File | SHA-256 |\n"
                    "|---|---|---|\n"
                    f"| arm64-v8a | `libqjs.so` | `{other_arm_sha}` |\n"
                    f"| x86_64 | `libqjs.so` | `{other_x64_sha}` |\n"
                )

            pins = dry_run._parse_third_party_sha256(
                os.path.join(tmpdir, "THIRD_PARTY.md")
            )
            self.assertEqual({"arm64-v8a": arm_sha, "x86_64": x64_sha}, pins)

            status, cls, _, detail = dry_run.check_manifest_integrity(tmpdir)
            self.assertEqual(dry_run.STATUS_PASS, status, detail)
            self.assertEqual(dry_run.CLASS_OK, cls, detail)
        finally:
            sys.modules.pop(fake_mod_name, None)
            shutil.rmtree(tmpdir, ignore_errors=True)

    def test_parse_third_party_sha256_returns_empty_when_heading_missing(self):
        tmpdir = tempfile.mkdtemp(prefix="sleeve_test_manifest_noheading_")
        try:
            path = os.path.join(tmpdir, "THIRD_PARTY.md")
            with open(path, "w", encoding="utf-8") as fh:
                fh.write(
                    "## Bundled QuickJS-ng binaries\n\n"
                    "| ABI | File | SHA-256 |\n"
                    "|---|---|---|\n"
                    f"| arm64-v8a | `libqjs.so` | `{'f' * 64}` |\n"
                    f"| x86_64 | `libqjs.so` | `{'e' * 64}` |\n"
                )
            self.assertEqual({}, dry_run._parse_third_party_sha256(path))
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)


class MockedOnlineLaneContractTest(unittest.TestCase):
    def test_spotify_lane_passes_and_reports_anon_v1_absent(self):
        import sleeve_spotify

        valid_pl = {
            "ok": True,
            "kind": "playlist",
            "title": "Hits",
            "tracks": [{"title": "Song", "artist": "Art", "album": "", "durationMs": 180000, "isrc": ""}],
            "totalTracks": 1,
            "truncated": False,
        }
        valid_tr = {
            "ok": True,
            "kind": "track",
            "title": "Song",
            "tracks": [{"title": "Song", "artist": "Art", "album": "", "durationMs": 180000, "isrc": ""}],
            "totalTracks": 1,
            "truncated": False,
        }

        with (
            mock.patch.object(
                sleeve_spotify,
                "resolve",
                side_effect=[json.dumps(valid_pl), json.dumps(valid_tr)],
            ),
            mock.patch.object(sleeve_spotify, "_via_embed", return_value=valid_pl),
        ):
            status, cls, _, detail = dry_run.check_spotify()
            self.assertEqual(dry_run.STATUS_PASS, status)
            self.assertEqual(dry_run.CLASS_OK, cls)
            self.assertIn("anon_v1=absent", detail)

    def test_spotify_lane_fails_when_credentials_free_resolve_touches_api_spotify(self):
        import sleeve_spotify

        valid_pl = {
            "ok": True,
            "kind": "playlist",
            "title": "Hits",
            "tracks": [{"title": "Song", "artist": "Art", "album": "", "durationMs": 180000, "isrc": ""}],
            "totalTracks": 1,
            "truncated": False,
        }
        valid_tr = {
            "ok": True,
            "kind": "track",
            "title": "Song",
            "tracks": [{"title": "Song", "artist": "Art", "album": "", "durationMs": 180000, "isrc": ""}],
            "totalTracks": 1,
            "truncated": False,
        }

        def regressed_resolve(url, client_id="", client_secret="", mode=None):
            # Simulate the removed anonymous /v1 fallback coming back.
            sleeve_spotify._http_get("https://api.spotify.com/v1/tracks/XYZ")
            if "/playlist/" in url:
                return json.dumps(valid_pl)
            return json.dumps(valid_tr)

        with (
            mock.patch.object(sleeve_spotify, "resolve", side_effect=regressed_resolve),
            mock.patch.object(sleeve_spotify, "_http_get", return_value="{}"),
            mock.patch.object(sleeve_spotify, "_via_embed", return_value=valid_pl),
        ):
            status, cls, _, detail = dry_run.check_spotify()
            self.assertEqual(dry_run.STATUS_FAIL, status)
            self.assertEqual(dry_run.CLASS_SCHEMA, cls)
            self.assertIn("anon_v1 regression", detail)
            self.assertIn("api.spotify.com", detail)

    # --- sleeve-spotify-pathfinder lane ---

    def _embed_page_html(self, entity, token):
        payload = {
            "props": {
                "pageProps": {
                    "status": 200,
                    "state": {"data": {"entity": entity}, "settings": {"session": {"accessToken": token}}},
                }
            }
        }
        return (
            '<html><body><script id="__NEXT_DATA__" type="application/json">'
            + json.dumps(payload)
            + "</script></body></html>"
        )

    def _pf_page(self, offset, limit, total):
        items = []
        for i in range(offset, min(offset + limit, total)):
            is_lamhay = i == 7
            items.append(
                {
                    "itemV2": {
                        "__typename": "TrackResponseWrapper",
                        "data": {
                            "uri": "spotify:track:PF%d" % i,
                            "name": "Lamhay" if is_lamhay else "Song %d" % i,
                            "trackNumber": i + 1,
                            "trackDuration": {"totalMilliseconds": 180000 + i},
                            "artists": {"items": [{"profile": {"name": "Jal -The Band" if is_lamhay else "Artist"}}]},
                            "albumOfTrack": {
                                "name": "Aadat" if is_lamhay else "Album %d" % (i % 20),
                                "coverArt": {"sources": [{"url": "https://cover.example/%d.jpg" % i, "width": 640}]},
                            },
                        },
                    }
                }
            )
        return {
            "data": {
                "playlistV2": {
                    "name": "Pathfinder Canary Mix",
                    "content": {"totalCount": total, "items": items},
                }
            }
        }

    def test_pathfinder_lane_passes_within_budget(self):
        import sleeve_spotify

        def fake_get(url, headers=None):
            self.assertIn("/embed/playlist/", url)
            return self._embed_page_html({}, token="canary-tok")

        def fake_post(url, payload, headers=None, timeout=15):
            self.assertIn("api-partner.spotify.com/pathfinder/v1/query", url)
            self.assertIn("Bearer canary-tok", (headers or {}).get("Authorization"))
            offset = payload["variables"]["offset"]
            return json.dumps(self._pf_page(offset, 200, dry_run.SPOTIFY_PATHFINDER_TOTAL_TRACKS))

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post):
            status, cls, version, detail = dry_run.check_spotify_pathfinder()

        self.assertEqual(dry_run.STATUS_PASS, status, detail)
        self.assertEqual(dry_run.CLASS_OK, cls)
        self.assertEqual("in-repo", version)
        self.assertIn(f"page1={dry_run.SPOTIFY_PATHFINDER_TOTAL_TRACKS}/{dry_run.SPOTIFY_PATHFINDER_TOTAL_TRACKS} rows", detail)
        self.assertIn("requests=2", detail)
        self.assertIn("hash_live=OK", detail)
        self.assertIn("lamhay=Aadat", detail)

    def test_pathfinder_lane_warns_when_ring_retries_burn_budget(self):
        import sleeve_spotify

        post_calls = []

        def fake_post(url, payload, headers=None, timeout=15):
            post_calls.append(payload["extensions"]["persistedQuery"]["sha256Hash"])
            if len(post_calls) == 1:
                return json.dumps({"errors": [{"message": "PersistedQueryNotFound"}]})
            return json.dumps(self._pf_page(0, 200, dry_run.SPOTIFY_PATHFINDER_TOTAL_TRACKS))

        with mock.patch.object(
            sleeve_spotify, "_http_get", return_value=self._embed_page_html({}, token="canary-tok")
        ), mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post):
            status, cls, _, detail = dry_run.check_spotify_pathfinder()

        self.assertEqual(dry_run.STATUS_WARN, status, detail)
        self.assertEqual(dry_run.CLASS_OK, cls)
        self.assertIn("spent 3 requests", detail)

    def test_pathfinder_lane_fails_on_total_count_drift(self):
        import sleeve_spotify

        with mock.patch.object(
            sleeve_spotify, "_http_get", return_value=self._embed_page_html({}, token="canary-tok")
        ), mock.patch.object(
            sleeve_spotify,
            "_http_post_json",
            return_value=json.dumps(self._pf_page(0, 200, dry_run.SPOTIFY_PATHFINDER_TOTAL_TRACKS - 1)),
        ):
            status, cls, _, detail = dry_run.check_spotify_pathfinder()

        self.assertEqual(dry_run.STATUS_FAIL, status)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)
        self.assertIn("totalCount drift", detail)

    def test_pathfinder_lane_fails_when_the_strategy_loses_to_embed(self):
        import sleeve_spotify

        def fake_get(url, headers=None):
            return self._embed_page_html(
                {
                    "name": "Embed Won",
                    "trackList": [{"title": "E", "artists": [{"name": "A"}], "duration": 1000}],
                },
                token="canary-tok",
            )

        def fake_post(url, payload, headers=None, timeout=15):
            return json.dumps({"errors": [{"message": "field 'playlistV2' does not exist"}]})

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post):
            status, cls, _, detail = dry_run.check_spotify_pathfinder()

        self.assertEqual(dry_run.STATUS_FAIL, status)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)
        self.assertIn("pathfinder strategy did not win", detail)
        self.assertIn("embed", detail)

    def test_pathfinder_lane_fails_on_hash_rotation(self):
        import sleeve_spotify

        healed = "f" * 64
        home_html = '<html><body><script src="https://open.spotify.com/web-player/web-player.js"></script></body></html>'
        bundle_js = '{"queries":{"fetchPlaylist","sha256Hash":"%s"}};' % healed

        def fake_get(url, headers=None):
            if url == "https://open.spotify.com/":
                return home_html
            if url == "https://open.spotify.com/web-player/web-player.js":
                return bundle_js
            return self._embed_page_html({}, token="canary-tok")

        def fake_post(url, payload, headers=None, timeout=15):
            h = payload["extensions"]["persistedQuery"]["sha256Hash"]
            if h == healed:
                return json.dumps(self._pf_page(0, 200, dry_run.SPOTIFY_PATHFINDER_TOTAL_TRACKS))
            return json.dumps({"errors": [{"message": "PersistedQueryNotFound"}]})

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post):
            status, cls, _, detail = dry_run.check_spotify_pathfinder()

        self.assertEqual(dry_run.STATUS_FAIL, status)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)
        self.assertIn("hash rotation", detail)

    def test_pathfinder_lane_warns_on_429(self):
        import sleeve_spotify

        def fake_post(url, payload, headers=None, timeout=15):
            raise urllib.error.HTTPError(url, 429, "Too Many Requests", {}, None)

        with mock.patch.object(
            sleeve_spotify, "_http_get", return_value=self._embed_page_html({}, token="canary-tok")
        ), mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post):
            status, cls, _, detail = dry_run.check_spotify_pathfinder()

        self.assertEqual(dry_run.STATUS_WARN, status, detail)
        self.assertEqual(dry_run.CLASS_BOT_429, cls)
        self.assertIn("HTTP 429", detail)

    def test_yt_dlp_ladder_tests_all_three_rungs_and_both_searches(self):
        calls: list[list[str]] = []

        def _fake_run(args, **kwargs):
            calls.append(list(args))
            if "--version" in args:
                return subprocess.CompletedProcess(args, 0, stdout="2026.11.01\n", stderr="")
            target = args[-1]
            if target.startswith(("ytsearch3:", "ytmsearch3:")):
                payload = {"entries": [{"id": "abc", "title": "Track"}]}
                return subprocess.CompletedProcess(args, 0, stdout=json.dumps(payload), stderr="")
            if "youtube:player_client=visionos" in args:
                return subprocess.CompletedProcess(
                    args, 1, stdout="", stderr="ERROR: Sign in to confirm you're not a bot"
                )
            payload = {
                "id": dry_run.YOUTUBE_VIDEO_ID,
                "formats": [
                    {"format_id": "18", "url": "https://cdn.example/v.mp4", "vcodec": "avc1", "acodec": "mp4a"},
                    {"format_id": "sb0", "url": "https://cdn.example/sb.jpg", "vcodec": "none", "acodec": "none"},
                ],
            }
            return subprocess.CompletedProcess(args, 0, stdout=json.dumps(payload), stderr="")

        with (
            mock.patch("subprocess.run", side_effect=_fake_run),
            mock.patch.object(dry_run, "SEARCH_PROBES", LEGACY_SEARCH_PROBES),
        ):
            status, cls, version, detail = dry_run.check_yt_dlp_ladder()

        self.assertEqual(dry_run.STATUS_PASS, status, detail)
        self.assertEqual(dry_run.CLASS_OK, cls)
        self.assertEqual("yt-dlp=2026.11.01", version)
        self.assertIn("default=OK(1 fmts)", detail)
        self.assertIn("tv,web_embedded=OK(1 fmts)", detail)
        self.assertIn("visionos=FAIL(BOT_CHECK_OR_429)", detail)
        self.assertIn("ytsearch3:test=OK(1)", detail)
        self.assertIn("ytmsearch3:Daft Punk=OK(1)", detail)

    def test_reddit_advisory_classifies_403_as_warn_and_bad_json_as_fail(self):
        err_403 = urllib.error.HTTPError(dry_run.REDDIT_JSON_URL, 403, "Blocked", {}, None)
        with mock.patch("urllib.request.urlopen", side_effect=err_403):
            status, cls, _, _ = dry_run.check_reddit_json()
        self.assertEqual(dry_run.STATUS_WARN, status)
        self.assertEqual(dry_run.CLASS_HTTP_403, cls)

        class _FakeResp:
            def read(self, n=-1):
                return b"not-json-at-all"

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        with mock.patch("urllib.request.urlopen", return_value=_FakeResp()):
            status, cls, _, _ = dry_run.check_reddit_json()
        self.assertEqual(dry_run.STATUS_FAIL, status)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)

    def test_instagram_advisory_classifies_datacenter_block_vs_schema_break(self):
        import sleeve_engine

        with mock.patch.object(
            sleeve_engine,
            "instagram_embed",
            return_value=json.dumps({"ok": False, "error": "no media found (HTTP 429)"}),
        ):
            status, cls, _, _ = dry_run.check_instagram_embed()
        self.assertEqual(dry_run.STATUS_WARN, status)
        self.assertEqual(dry_run.CLASS_BOT_429, cls)

        with mock.patch.object(sleeve_engine, "instagram_embed", return_value="{broken"):
            status, cls, _, _ = dry_run.check_instagram_embed()
        self.assertEqual(dry_run.STATUS_FAIL, status)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)


class YtDlpLadderDatacenterTest(unittest.TestCase):
    """A datacenter bot check is a WARN; every other break still fails the lane."""

    BOT = "ERROR: [youtube] x: Sign in to confirm you're not a bot"
    NO_KEY = 'ERROR: Unable to handle request: Unsupported url scheme: "ytmsearch3" (requests, urllib)'

    def _run(self, rungs, searches):
        """rungs: label -> 'ok' | 'bot' | 'badjson' | 'timeout'; searches: prefix -> 'ok' | 'bot' | 'nokey' | 'schema'."""

        def fake_run(args, **kwargs):
            if "--version" in args:
                return subprocess.CompletedProcess(args, 0, stdout="2026.12.06\n", stderr="")
            target = args[-1]
            if target == dry_run.YOUTUBE_URL:
                if "youtube:player_client=visionos" in args:
                    label = "visionos"
                elif "youtube:player_client=tv,web_embedded" in args:
                    label = "tv,web_embedded"
                else:
                    label = "default"
                kind = rungs[label]
                if kind == "timeout":
                    raise subprocess.TimeoutExpired(args, 60)
                if kind == "bot":
                    return subprocess.CompletedProcess(args, 1, stdout="", stderr=self.BOT)
                if kind == "badjson":
                    return subprocess.CompletedProcess(args, 0, stdout="not json", stderr="")
                payload = {
                    "id": dry_run.YOUTUBE_VIDEO_ID,
                    "formats": [
                        {"format_id": "18", "url": "https://cdn.example/v.mp4", "vcodec": "avc1", "acodec": "mp4a"}
                    ],
                }
                return subprocess.CompletedProcess(args, 0, stdout=json.dumps(payload), stderr="")
            kind = searches["ytm" if target.startswith("ytm") else "yt"]
            if kind == "bot":
                return subprocess.CompletedProcess(args, 1, stdout="", stderr=self.BOT)
            if kind == "nokey":
                return subprocess.CompletedProcess(args, 1, stdout="", stderr=self.NO_KEY)
            if kind == "schema":
                return subprocess.CompletedProcess(args, 0, stdout="not json", stderr="")
            payload = {"entries": [{"id": "abc", "title": "Track"}]}
            return subprocess.CompletedProcess(args, 0, stdout=json.dumps(payload), stderr="")

        with (
            mock.patch("subprocess.run", side_effect=fake_run),
            mock.patch.object(dry_run, "SEARCH_PROBES", LEGACY_SEARCH_PROBES),
        ):
            return dry_run.check_yt_dlp_ladder()

    ALL_BOT = {"default": "bot", "tv,web_embedded": "bot", "visionos": "bot"}
    ALL_OK = {"default": "ok", "tv,web_embedded": "ok", "visionos": "ok"}

    def test_every_rung_bot_checked_is_a_warn_not_a_failure(self):
        status, cls, _, detail = self._run(self.ALL_BOT, {"yt": "ok", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_WARN, status, detail)
        self.assertEqual(dry_run.CLASS_BOT_429, cls)
        self.assertIn("datacenter", detail)
        self.assertIn("default=FAIL(BOT_CHECK_OR_429)", detail)

    def test_the_warn_keeps_the_blocking_exit_code_at_zero_and_raises_no_alert(self):
        status, cls, version, detail = self._run(self.ALL_BOT, {"yt": "ok", "ytm": "ok"})
        record = dry_run.make_record("yt-dlp-ladder", "blocking", status, cls, 1.0, version, detail)
        self.assertEqual(0, dry_run.compute_exit_code([record]))
        report = dry_run.build_report([record], offline_only=False)
        self.assertTrue(report["ok"])
        self.assertEqual(0, report["blocking_failures"])
        self.assertEqual(1, report["advisory_warnings"])
        self.assertFalse(report["immediate_alert"])

    def test_a_bot_check_mixed_with_another_rung_failure_is_still_a_failure(self):
        rungs = {"default": "bot", "tv,web_embedded": "badjson", "visionos": "bot"}
        status, cls, _, _ = self._run(rungs, {"yt": "ok", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_FAIL, status)

    def test_a_timeout_among_bot_checks_is_still_a_failure(self):
        rungs = {"default": "bot", "tv,web_embedded": "timeout", "visionos": "bot"}
        status, cls, _, _ = self._run(rungs, {"yt": "ok", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_FAIL, status)

    def test_a_real_search_break_beside_a_bot_check_is_still_a_failure(self):
        status, cls, _, _ = self._run(self.ALL_BOT, {"yt": "schema", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_FAIL, status)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)

    def test_a_bot_checked_search_is_a_warn(self):
        status, cls, _, detail = self._run(self.ALL_OK, {"yt": "bot", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_WARN, status, detail)
        self.assertEqual(dry_run.CLASS_BOT_429, cls)

    def test_one_working_rung_still_passes_when_the_others_are_bot_checked(self):
        rungs = {"default": "bot", "tv,web_embedded": "ok", "visionos": "bot"}
        status, cls, _, _ = self._run(rungs, {"yt": "ok", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_PASS, status)
        self.assertEqual(dry_run.CLASS_OK, cls)

    def test_a_missing_ytmsearch_key_is_a_named_warn_not_a_schema_break(self):
        status, cls, _, detail = self._run(self.ALL_OK, {"yt": "ok", "ytm": "nokey"})
        self.assertEqual(dry_run.STATUS_WARN, status, detail)
        self.assertEqual(dry_run.CLASS_UNSUPPORTED, cls)
        self.assertIn("ytmsearch3:Daft Punk=UNSUPPORTED_KEY", detail)
        self.assertIn("ytsearch3:test=OK(1)", detail)
        self.assertNotIn(dry_run.CLASS_UNSUPPORTED, dry_run.IMMEDIATE_ALERT_CLASSES)
        record = dry_run.make_record("yt-dlp-ladder", "blocking", status, cls, 1.0, "v", detail)
        self.assertFalse(dry_run.build_report([record], offline_only=False)["immediate_alert"])

    def test_the_unsupported_key_warn_does_not_hide_a_datacenter_block(self):
        status, cls, _, _ = self._run(self.ALL_BOT, {"yt": "ok", "ytm": "nokey"})
        self.assertEqual(dry_run.STATUS_WARN, status)
        self.assertEqual(dry_run.CLASS_BOT_429, cls)

    def test_only_the_music_probe_may_report_an_unsupported_key(self):
        # ytsearch itself failing with an unsupported scheme would mean yt-dlp broke.
        status, cls, _, _ = self._run(self.ALL_OK, {"yt": "nokey", "ytm": "ok"})
        self.assertEqual(dry_run.STATUS_FAIL, status)

    def test_the_unsupported_class_is_a_valid_classification(self):
        self.assertIn(dry_run.CLASS_UNSUPPORTED, dry_run.VALID_CLASSIFICATIONS)


_SHA_PIN_RE = re.compile(r"^[0-9a-f]{40}$")
_USES_LINE_RE = re.compile(r"^-?\s*uses:\s+(?P<action>[^@\s]+)@(?P<ref>[^\s#]+)")


def unpinned_uses_entries(workflow_text: str) -> list[str]:
    """Return one problem string for every `uses:` entry not pinned to a 40-char SHA.

    Dependabot updates pinned SHAs weekly, so tests must validate the shape of
    every pin instead of hardcoding one expected SHA per action.
    """
    problems: list[str] = []
    for lineno, line in enumerate(workflow_text.splitlines(), 1):
        stripped = line.strip()
        if not re.match(r"^-?\s*uses:\s+", stripped):
            continue
        match = _USES_LINE_RE.match(stripped)
        if match is None:
            problems.append(f"line {lineno}: malformed uses entry: {stripped!r}")
            continue
        action, ref = match.group("action"), match.group("ref")
        if not _SHA_PIN_RE.match(ref):
            problems.append(
                f"line {lineno}: {action} is not pinned to a 40-char hex commit SHA: {stripped!r}"
            )
    return problems


class _WorkflowYamlHygieneMixin:
    """Shared workflow-file hygiene: SHA pins, YAML shape, embedded bash."""

    workflow_file = ""
    workflow_name = ""

    def setUp(self):
        self.workflow_path = os.path.join(_ROOT, ".github", "workflows", self.workflow_file)
        with open(self.workflow_path, encoding="utf-8") as fh:
            self.raw = fh.read()
        self.lines = self.raw.splitlines()

    def test_yaml_basic_syntax_and_optional_pyyaml_parse(self):
        # No hard tabs anywhere in YAML indentation.
        for idx, line in enumerate(self.lines, 1):
            self.assertFalse(
                line.startswith("\t"),
                f"tab indentation at {self.workflow_path}:{idx}",
            )
        # Required top-level workflow keys.
        for key in ("name:", "on:", "permissions:", "concurrency:", "jobs:"):
            self.assertTrue(
                any(line.startswith(key) for line in self.lines),
                f"missing top-level key {key!r}",
            )
        # If PyYAML is available in the environment, parse strictly with safe_load.
        try:
            import yaml  # type: ignore[import-not-found]
        except ImportError:
            yaml = None
        if yaml is not None:
            doc = yaml.safe_load(self.raw)
            self.assertIsInstance(doc, dict)
            self.assertEqual(self.workflow_name, doc.get("name"))

    def test_all_actions_are_sha_pinned_with_no_unpinned_tags(self):
        uses_lines = [
            line.strip()
            for line in self.lines
            if re.match(r"^\s*-?\s*uses:\s+", line)
        ]
        self.assertGreaterEqual(len(uses_lines), 3)
        self.assertEqual([], unpinned_uses_entries(self.raw))
        for line in uses_lines:
            match = _USES_LINE_RE.match(line)
            self.assertIsNotNone(match, f"malformed uses line: {line!r}")
            assert match is not None
            self.assertRegex(
                match.group("ref"),
                r"^[0-9a-f]{40}$",
                f"action {match.group('action')} is not pinned to a 40-char commit SHA: {line!r}",
            )
        # Ensure zero unpinned @v4 / @v5 references remain anywhere in uses: lines.
        self.assertNotRegex(self.raw, r"uses:\s+\S+@v\d+")

    def test_unpinned_floating_and_malformed_refs_fail_closed(self):
        for bad_line in (
            "      - uses: actions/checkout@v4",
            "      - uses: actions/setup-python@main",
            "      - uses: actions/upload-artifact@11d5960a326750d5838078e36cf38b85af67726",
            "      - uses: actions/checkout@11d5960a326750d5838078e36cf38b85af67726g",
            "      - uses: actions/checkout",
        ):
            workflow = f"jobs:\n  test:\n    steps:\n{bad_line}\n"
            problems = unpinned_uses_entries(workflow)
            self.assertEqual(1, len(problems), f"{bad_line!r} should fail: {problems}")
            self.assertIn("line 4", problems[0])

    def test_dependabot_style_40_char_sha_passes(self):
        dependabot = (
            "jobs:\n"
            "  test:\n    steps:\n"
            "      - uses: actions/checkout@11d5960a326750d5838078e36cf38b85af677262 # v4\n"
            "      - uses: actions/upload-artifact@ea165f8d65b6e75b540449e92b4886f43607fa02 # v4\n"
        )
        self.assertEqual([], unpinned_uses_entries(dependabot))

    def test_embedded_bash_scripts_pass_bash_n_syntax_check(self):
        # Extract every multiline `run: |` block and validate syntax with `bash -n`.
        blocks: list[str] = []
        i = 0
        while i < len(self.lines):
            m = re.match(r"^(\s*)run:\s*\|\s*$", self.lines[i])
            if not m:
                i += 1
                continue
            key_indent = len(m.group(1))
            i += 1
            block_lines: list[str] = []
            body_indent: int | None = None
            while i < len(self.lines):
                line = self.lines[i]
                if line.strip() == "":
                    block_lines.append("")
                    i += 1
                    continue
                cur_indent = len(line) - len(line.lstrip(" "))
                if cur_indent <= key_indent:
                    break
                if body_indent is None:
                    body_indent = cur_indent
                block_lines.append(line[body_indent:] if len(line) >= body_indent else line.lstrip(" "))
                i += 1
            blocks.append("\n".join(block_lines) + "\n")

        self.assertGreaterEqual(len(blocks), 3)
        for idx, script in enumerate(blocks):
            with self.subTest(block_index=idx):
                proc = subprocess.run(
                    ["bash", "-n"],
                    input=script,
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(
                    0,
                    proc.returncode,
                    f"bash -n failed for run block #{idx}:\n{proc.stderr}\nSCRIPT:\n{script}",
                )


class WorkflowYamlHygieneTest(_WorkflowYamlHygieneMixin, unittest.TestCase):
    workflow_file = "extractor-canary.yml"
    workflow_name = "extractor-canary"

    def test_timeouts_reporting_and_debounce_hygiene_present(self):
        self.assertRegex(self.raw, r"(?m)^\s{4}timeout-minutes:\s*15\s*$")
        self.assertGreaterEqual(
            len(re.findall(r"(?m)^\s{8}timeout-minutes:\s*5\s*$", self.raw)),
            2,
            "expected timeout-minutes: 5 on network steps",
        )
        self.assertIn("--json canary-report.json", self.raw)
        self.assertIn("--summary-md canary-summary.md", self.raw)
        self.assertIn("GITHUB_STEP_SUMMARY", self.raw)
        self.assertIn("retention-days: 30", self.raw)
        self.assertIn('in:title "upstream-canary"', self.raw)
        self.assertIn("gh run list", self.raw)
        self.assertIn("--workflow extractor-canary.yml", self.raw)
        self.assertIn("--limit 2", self.raw)
        self.assertIn("--json conclusion", self.raw)
        self.assertIn("IMPORT_ERROR", self.raw)
        self.assertIn("SCHEMA_BREAK", self.raw)


class PathfinderWorkflowYamlHygieneTest(_WorkflowYamlHygieneMixin, unittest.TestCase):
    workflow_file = "spotify-pathfinder-canary.yml"
    workflow_name = "spotify-pathfinder-canary"

    def test_schedule_budget_and_issue_prefix_present(self):
        self.assertIn('cron: "30 5 * * 2,5"', self.raw)
        self.assertIn("--only sleeve-spotify-pathfinder", self.raw)
        self.assertIn("--json canary-report.json", self.raw)
        self.assertIn("--summary-md canary-summary.md", self.raw)
        self.assertIn("GITHUB_STEP_SUMMARY", self.raw)
        self.assertIn("retention-days: 30", self.raw)
        self.assertRegex(self.raw, r"(?m)^\s{4}timeout-minutes:\s*10\s*$")
        self.assertRegex(self.raw, r"(?m)^\s{8}timeout-minutes:\s*5\s*$")
        self.assertIn("SCHEMA_BREAK", self.raw)

    def test_issue_prefix_never_touches_the_upstream_canary_issue(self):
        self.assertIn('in:title "canary: spotify pathfinder"', self.raw)
        self.assertNotIn('in:title "upstream-canary"', self.raw)
        # The alert body talks hash rotation, not extractor lanes.
        self.assertIn("persisted-query", self.raw)

    def test_no_secrets_and_no_release_job(self):
        self.assertNotIn("secrets.", self.raw)
        self.assertNotIn("make-release", self.raw)
        self.assertNotIn("release.yml", self.raw)
        # Only the three standard low-risk actions are used.
        actions = {
            _USES_LINE_RE.match(line.strip()).group("action")  # type: ignore[union-attr]
            for line in self.lines
            if re.match(r"^\s*-?\s*uses:\s+", line)
        }
        self.assertEqual(
            {"actions/checkout", "actions/setup-python", "actions/upload-artifact"}, actions
        )

class YtDlpMusicSearchProbeTest(unittest.TestCase):
    """The production music probe is the music.youtube.com search page the app fetches."""

    MUSIC_URL = "https://music.youtube.com/search?q=Daft%20Punk"
    BOT = "ERROR: [youtube] x: Sign in to confirm you're not a bot"

    def _run(self, music="ok", calls=None):
        def fake_run(args, **kwargs):
            if calls is not None:
                calls.append(list(args))
            if "--version" in args:
                return subprocess.CompletedProcess(args, 0, stdout="2026.12.06\n", stderr="")
            target = args[-1]
            if target == dry_run.YOUTUBE_URL:
                payload = {
                    "id": dry_run.YOUTUBE_VIDEO_ID,
                    "formats": [
                        {"format_id": "18", "url": "https://cdn.example/v.mp4", "vcodec": "avc1", "acodec": "mp4a"}
                    ],
                }
                return subprocess.CompletedProcess(args, 0, stdout=json.dumps(payload), stderr="")
            if target == self.MUSIC_URL:
                if music == "bot":
                    return subprocess.CompletedProcess(args, 1, stdout="", stderr=self.BOT)
                if music == "schema":
                    return subprocess.CompletedProcess(args, 0, stdout="not json", stderr="")
                if music == "empty":
                    return subprocess.CompletedProcess(args, 0, stdout=json.dumps({"entries": []}), stderr="")
                if music == "timeout":
                    raise subprocess.TimeoutExpired(args, 60)
            payload = {"entries": [{"id": "abc", "title": "Track"}]}
            return subprocess.CompletedProcess(args, 0, stdout=json.dumps(payload), stderr="")

        with mock.patch("subprocess.run", side_effect=fake_run):
            return dry_run.check_yt_dlp_ladder()

    def test_the_default_probes_are_ytsearch_and_the_music_search_page(self):
        self.assertEqual(("ytsearch3:test", self.MUSIC_URL), dry_run.SEARCH_PROBES)
        self.assertEqual(self.MUSIC_URL, dry_run.MUSIC_SEARCH_PROBE)
        self.assertFalse(any(probe.startswith("ytm") for probe in dry_run.SEARCH_PROBES))

    def test_the_music_probe_passes_and_is_capped_like_the_apps_pool(self):
        calls: list[list[str]] = []
        status, cls, _, detail = self._run("ok", calls)
        self.assertEqual(dry_run.STATUS_PASS, status, detail)
        self.assertEqual(dry_run.CLASS_OK, cls)
        self.assertIn(f"{self.MUSIC_URL}=OK(1)", detail)
        self.assertIn("ytsearch3:test=OK(1)", detail)
        self.assertNotIn("ytmsearch", detail)
        music = [c for c in calls if c[-1] == self.MUSIC_URL]
        self.assertEqual(1, len(music))
        args = music[0]
        self.assertEqual("5", args[args.index("--playlist-end") + 1])
        self.assertIn("--flat-playlist", args)
        self.assertLess(args.index("--playlist-end"), args.index("--dump-single-json"))
        self.assertEqual("--", args[-2])
        plain = [c for c in calls if c[-1] == "ytsearch3:test"]
        self.assertEqual(1, len(plain))
        self.assertNotIn("--playlist-end", plain[0])

    def test_a_music_page_without_entries_is_a_failure(self):
        status, cls, _, detail = self._run("empty")
        self.assertEqual(dry_run.STATUS_FAIL, status, detail)
        self.assertIn(f"{self.MUSIC_URL}=0_entries", detail)

    def test_a_music_page_that_is_not_json_is_a_schema_break(self):
        status, cls, _, detail = self._run("schema")
        self.assertEqual(dry_run.STATUS_FAIL, status, detail)
        self.assertEqual(dry_run.CLASS_SCHEMA, cls)
        self.assertIn(f"{self.MUSIC_URL}=SCHEMA_BREAK", detail)

    def test_a_music_search_timeout_is_a_failure(self):
        status, _, _, detail = self._run("timeout")
        self.assertEqual(dry_run.STATUS_FAIL, status, detail)
        self.assertIn(f"{self.MUSIC_URL}=TIMEOUT", detail)

    def test_a_bot_checked_music_page_is_a_warn_not_a_failure(self):
        status, cls, _, detail = self._run("bot")
        self.assertEqual(dry_run.STATUS_WARN, status, detail)
        self.assertEqual(dry_run.CLASS_BOT_429, cls)


if __name__ == "__main__":
    unittest.main()
