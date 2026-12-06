#!/usr/bin/env python3
"""Unit tests for scripts/vendor_ytdlp.py (no network)."""

from __future__ import annotations

import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import vendor_ytdlp as vendor

MANIFEST = """{
  "nativeBinaries": [
    {
      "name": "yt-dlp",
      "version": "2026.01.01",
      "sha256": "%s",
      "sourceUrl": "https://example.invalid/old",
      "evidence": "kept"
    },
    {
      "name": "FFmpeg",
      "version": "7.1 line"
    }
  ]
}
"""


def make_zipapp(version: str) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as archive:
        archive.writestr("yt_dlp/version.py", f"__version__ = '{version}'\n")
    return b"#!/usr/bin/env python3\n" + buf.getvalue()


class PureHelpersTest(unittest.TestCase):
    def test_zipapp_version_reads_the_stamp_behind_a_shebang(self):
        self.assertEqual(vendor.zipapp_version(make_zipapp("2026.12.06")), "2026.12.06")

    def test_zipapp_version_rejects_a_non_zip(self):
        with self.assertRaises(vendor.VendorError):
            vendor.zipapp_version(b"not a zip")

    def test_zipapp_version_rejects_a_zip_without_the_stamp(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as archive:
            archive.writestr("other.py", "x = 1")
        with self.assertRaises(vendor.VendorError):
            vendor.zipapp_version(buf.getvalue())

    def test_parse_sums_finds_the_named_asset(self):
        digest = "a" * 64
        sums = f"{'b' * 64}  yt-dlp.exe\n{digest}  yt-dlp\n"
        self.assertEqual(vendor.parse_sums(sums, "yt-dlp"), digest)

    def test_parse_sums_does_not_match_a_longer_name(self):
        with self.assertRaises(vendor.VendorError):
            vendor.parse_sums(f"{'b' * 64}  yt-dlp_linux\n", "yt-dlp")

    def test_parse_sums_rejects_a_malformed_digest(self):
        with self.assertRaises(vendor.VendorError):
            vendor.parse_sums("zz  yt-dlp\n", "yt-dlp")


class CheckPayloadTest(unittest.TestCase):
    def entry(self, data: bytes, version: str) -> dict:
        return {"name": "yt-dlp", "version": version, "sha256": vendor.sha256_hex(data)}

    def test_matching_payload_has_no_problems(self):
        data = make_zipapp("2026.12.06")
        self.assertEqual(vendor.check_payload(self.entry(data, "2026.12.06"), data), [])

    def test_a_changed_byte_is_a_sha_mismatch(self):
        data = make_zipapp("2026.12.06")
        entry = self.entry(data, "2026.12.06")
        problems = vendor.check_payload(entry, data + b"\x00")
        self.assertTrue(any("sha256" in p for p in problems))

    def test_version_stamp_must_match_the_pin(self):
        data = make_zipapp("2026.12.06")
        problems = vendor.check_payload(self.entry(data, "2026.12.07"), data)
        self.assertTrue(any("reports yt-dlp 2026.12.06" in p for p in problems))

    def test_missing_pin_is_reported(self):
        data = make_zipapp("2026.12.06")
        problems = vendor.check_payload({"name": "yt-dlp", "version": "2026.12.06"}, data)
        self.assertTrue(any("sha256 is missing" in p for p in problems))

    def test_a_non_release_tag_is_reported(self):
        data = make_zipapp("2026.12.06")
        problems = vendor.check_payload(self.entry(data, "latest"), data)
        self.assertTrue(any("not a yt-dlp release tag" in p for p in problems))


class RewriteEntryTest(unittest.TestCase):
    def test_only_the_yt_dlp_entry_changes(self):
        text = MANIFEST % ("0" * 64)
        out = vendor.rewrite_entry(text, "2026.12.06", "f" * 64)
        entry = vendor.load_entry(out)
        self.assertEqual(entry["version"], "2026.12.06")
        self.assertEqual(entry["sha256"], "f" * 64)
        self.assertTrue(entry["sourceUrl"].endswith("/2026.12.06/yt-dlp"))
        self.assertEqual(entry["evidence"], "kept")
        self.assertEqual(json.loads(out)["nativeBinaries"][1]["version"], "7.1 line")

    def test_missing_fields_are_an_error_not_a_silent_skip(self):
        text = '{"nativeBinaries": [{"name": "yt-dlp", "version": "2026.01.01"}]}'
        with self.assertRaises(vendor.VendorError):
            vendor.rewrite_entry(text, "2026.12.06", "f" * 64)


class QuietTestCase(unittest.TestCase):
    """Keeps the script's progress lines out of the test log."""

    def setUp(self):
        stdout = contextlib.redirect_stdout(io.StringIO())
        stdout.__enter__()
        self.addCleanup(stdout.__exit__, None, None, None)


class FetchAndVerifyTest(QuietTestCase):
    def setUp(self):
        super().setUp()
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.manifest = os.path.join(self.tmp.name, "VENDOR_MANIFEST.json")
        self.payload = os.path.join(self.tmp.name, "res", "raw", "ytdlp")
        with open(self.manifest, "w", encoding="utf-8", newline="") as handle:
            handle.write(MANIFEST % ("0" * 64))

    def downloader(self, data: bytes, listed: str | None = None):
        sums = f"{listed or vendor.sha256_hex(data)}  yt-dlp\n".encode()

        def download(url: str) -> bytes:
            return sums if url.endswith("SHA2-256SUMS") else data

        return download

    def test_fetch_writes_payload_and_pins_manifest_then_verify_passes(self):
        data = make_zipapp("2026.12.06")
        code = vendor.cmd_fetch(
            "2026.12.06", self.manifest, self.payload, self.downloader(data)
        )
        self.assertEqual(code, 0)
        with open(self.payload, "rb") as handle:
            self.assertEqual(handle.read(), data)
        self.assertEqual(vendor.cmd_verify(self.manifest, self.payload), 0)

    def test_fetch_refuses_a_digest_the_release_does_not_publish(self):
        data = make_zipapp("2026.12.06")
        with self.assertRaises(vendor.VendorError):
            vendor.cmd_fetch(
                "2026.12.06", self.manifest, self.payload, self.downloader(data, "c" * 64)
            )
        self.assertFalse(os.path.exists(self.payload))

    def test_fetch_refuses_an_asset_that_is_a_different_version(self):
        data = make_zipapp("2026.12.05")
        with self.assertRaises(vendor.VendorError):
            vendor.cmd_fetch(
                "2026.12.06", self.manifest, self.payload, self.downloader(data)
            )
        self.assertFalse(os.path.exists(self.payload))

    def test_fetch_refuses_a_branch_name_as_the_tag(self):
        with self.assertRaises(vendor.VendorError):
            vendor.cmd_fetch("master", self.manifest, self.payload, lambda url: b"")

    def test_verify_fails_when_the_payload_is_missing(self):
        self.assertEqual(vendor.cmd_verify(self.manifest, self.payload), 1)


class RepositoryPayloadTest(QuietTestCase):
    """The committed payload is the one the manifest pins."""

    def test_committed_payload_matches_the_manifest(self):
        self.assertEqual(vendor.cmd_verify(), 0)

    def test_committed_payload_is_not_the_library_default(self):
        with open(vendor.MANIFEST_PATH, encoding="utf-8") as handle:
            entry = vendor.load_entry(handle.read())
        # 2025.09.26 is what the unmodified youtubedl-android 0.18.0 AAR ships.
        self.assertGreater(entry["version"], "2025.09.26")


if __name__ == "__main__":
    unittest.main()
