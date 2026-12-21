#!/usr/bin/env python3
"""Offline tests for scripts/sync_release_docs.py."""

from __future__ import annotations

import contextlib
import io
import json
import os
import re
import shutil
import socket
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import release_guard
import sync_release_docs as sync

REPO = sync.REPO_ROOT
COPIED = (
    "README.md",
    "llms.txt",
    os.path.join("docs", "index.html"),
    os.path.join("docs", "sitemap.xml"),
    sync.VERSION_FILE,
    sync.RECORD_FILE,
    sync.MANIFEST_FILE,
)

# The scratch copies are pinned to this release, so these tests exercise the sync tool against a
# fixed starting point (and a fictional next release) instead of whatever the repo shipped last.
# The checked-in docs are gated separately by test_the_checked_in_docs_match_the_latest_recorded_release.
PINNED_TAG = "v2.2.1"
# Matches the currentVersion call whatever channel the checkout is on, so pinning a scratch copy
# to a stable release still works while the real Version.kt carries a release candidate.
CURRENT_VERSION_CALL = r"Version\.(?:Alpha|Beta|ReleaseCandidate|Stable)\([^)]*\)"

NEXT_SHA = {
    "Sleeve-arm64-release.apk": "a1" * 32,
    "Sleeve-x86_64-release.apk": "b2" * 32,
    "Sleeve-generic-release.apk": "c3" * 32,
}
NEXT_SIZE = {
    "Sleeve-arm64-release.apk": 90_000_001,
    "Sleeve-x86_64-release.apk": 91_000_002,
    "Sleeve-generic-release.apk": 160_000_003,
}


def run(root: str, *flags: str):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = sync.main(["--root", root, *flags])
    return code, out.getvalue(), err.getvalue()


class TempRepo(unittest.TestCase):
    """A scratch copy of the files the script reads, so no test touches the checkout."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = self.tmp.name
        for rel in COPIED:
            target = os.path.join(self.root, rel)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            shutil.copyfile(os.path.join(REPO, rel), target)
        # Nothing in the script may need the network.
        guard = mock.patch.object(socket, "socket", side_effect=AssertionError("network used"))
        guard.start()
        self.addCleanup(guard.stop)
        self.pin_to_release(PINNED_TAG)

    def path(self, rel: str) -> str:
        return os.path.join(self.root, rel)

    def read(self, rel: str) -> str:
        with open(self.path(rel), "rb") as handle:
            return handle.read().decode("utf-8")

    def write(self, rel: str, text: str) -> None:
        with open(self.path(rel), "wb") as handle:
            handle.write(text.encode("utf-8"))

    def edit_record(self, change) -> None:
        record = json.loads(self.read(sync.RECORD_FILE))
        change(record)
        self.write(sync.RECORD_FILE, json.dumps(record, indent=2, ensure_ascii=False) + "\n")

    def pin_to_release(self, tag: str) -> None:
        """Drop every later release from the scratch record, set Version.kt to [tag], regenerate docs."""
        def trim(record):
            tags = [release["tag"] for release in record["releases"]]
            record["releases"] = record["releases"][: tags.index(tag) + 1]

        self.edit_record(trim)
        major, minor, patch = (int(part) for part in tag.lstrip("v").split("."))
        version = re.sub(
            CURRENT_VERSION_CALL,
            f"Version.Stable(versionMajor = {major}, versionMinor = {minor}, versionPatch = {patch})",
            self.read(sync.VERSION_FILE),
        )
        self.write(sync.VERSION_FILE, version)
        code, out, err = run(self.root, "--write")
        self.assertEqual(code, 0, out + err)

    def release_next(self, tag="v2.2.2", code=202_020_400, stable=True) -> None:
        """Record a newer release and bump Version.kt to match."""
        name = tag.lstrip("v")

        def add(record):
            base = "https://github.com/Burry071/sleeve/releases/download/" + tag + "/"
            record["releases"].append(
                {
                    "tag": tag,
                    "version_name": name,
                    "base_version_code": code,
                    "shipped_version_code": code,
                    "cert_sha256": record["releases"][-1]["cert_sha256"],
                    "artifacts": [
                        {
                            "name": n,
                            "size": NEXT_SIZE[n],
                            "sha256": NEXT_SHA[n],
                            "asset_url": base + n,
                        }
                        for n in NEXT_SIZE
                    ],
                    "published_at": "2027-01-15T10:00:00Z",
                    "published": True,
                    "distributed": True,
                    "tests": {"jvm": 900, "python": 300},
                }
            )

        self.edit_record(add)
        version = self.read(sync.VERSION_FILE)
        major, minor, patch = (int(part) for part in name.split("."))
        version = re.sub(
            CURRENT_VERSION_CALL,
            f"Version.Stable(versionMajor = {major}, versionMinor = {minor}, versionPatch = {patch})",
            version,
        )
        self.write(sync.VERSION_FILE, version)


class WriteAndCheckTest(TempRepo):
    def test_the_checked_in_docs_match_the_latest_recorded_release(self):
        # This is the gate: a release bump or record commit that skips --write fails here.
        code, out, err = run(REPO, "--check")
        self.assertEqual(code, 0, out + err)

    def test_check_passes_on_a_synced_copy_and_writes_nothing(self):
        before = {rel: self.read(rel) for rel in COPIED}
        code, out, _ = run(self.root, "--check")
        self.assertEqual(code, 0)
        self.assertIn("docs match", out)
        self.assertEqual(before, {rel: self.read(rel) for rel in COPIED})

    def test_a_new_release_makes_check_fail_with_a_diff_and_the_fix(self):
        self.release_next()
        code, out, err = run(self.root, "--check")
        self.assertEqual(code, 1)
        self.assertIn("-[![Release v2.2.1]", out)
        self.assertIn("+[![Release v2.2.2]", out)
        self.assertIn("scripts/sync_release_docs.py --write", err)

    def test_write_brings_every_managed_field_to_the_new_release(self):
        self.release_next()
        code, out, _ = run(self.root, "--write")
        self.assertEqual(code, 0)
        self.assertIn("synced v2.2.2 (versionCode 202020400)", out)
        self.assertEqual(run(self.root, "--check")[0], 0)

        readme = self.read("README.md")
        llms = self.read("llms.txt")
        index = self.read(os.path.join("docs", "index.html"))
        sitemap = self.read(os.path.join("docs", "sitemap.xml"))

        self.assertIn("release-v2.2.2-0B5D57", readme)
        self.assertIn("`versionCode 202020400`", readme)
        self.assertIn("`900` JVM unit tests", readme)
        self.assertIn("`300` Python unit tests", readme)
        self.assertIn("--expect-tag v2.2.2", readme)
        self.assertIn("90.0 MB, SHA-256 `" + NEXT_SHA["Sleeve-arm64-release.apk"] + "`", readme)

        self.assertIn("Current stable release: v2.2.2 (versionCode 202020400, published 2027-01-15)", llms)
        self.assertIn("releases/download/v2.2.2/Sleeve-arm64-release.apk (90,000,001 bytes, SHA-256 ", llms)
        self.assertIn("900 JVM unit tests + 300 Python unit tests", llms)

        self.assertIn('"softwareVersion": "2.2.2"', index)
        self.assertIn('"datePublished": "2027-01-15"', index)
        self.assertIn("<dd>v2.2.2 (202020400)</dd>", index)
        self.assertIn("<dd>900 JVM + 300 Python</dd>", index)
        self.assertIn(NEXT_SHA["Sleeve-generic-release.apk"], index)
        self.assertIn("160.0 MB.", index)
        self.assertIn("<lastmod>2027-01-15</lastmod>", sitemap)

        # Links to the old release are gone from every managed file.
        for text in (readme, llms, index):
            self.assertNotRegex(text, r"sleeve/releases/(?:tag|download)/v2\.2\.1")
            self.assertNotIn("c13dc760f6b061d4b7b15ff00f3e6adaa238f76973f54fb81abdfb7493df21f7", text)

    def test_write_is_idempotent_byte_for_byte(self):
        self.release_next()
        run(self.root, "--write")
        first = {rel: self.read(rel) for rel in COPIED}
        code, out, _ = run(self.root, "--write")
        self.assertEqual(code, 0)
        self.assertIn("already up to date", out)
        self.assertEqual(first, {rel: self.read(rel) for rel in COPIED})

    def test_one_stale_number_is_caught(self):
        readme = self.read("README.md")
        self.write("README.md", readme.replace("`805` JVM unit tests", "`754` JVM unit tests"))
        code, out, _ = run(self.root, "--check")
        self.assertEqual(code, 1)
        self.assertIn("`754` JVM unit tests", out)
        self.assertIn("`805` JVM unit tests", out)

    def test_a_stale_apk_checksum_in_the_landing_page_is_caught(self):
        index_rel = os.path.join("docs", "index.html")
        index = self.read(index_rel)
        sha = "c13dc760f6b061d4b7b15ff00f3e6adaa238f76973f54fb81abdfb7493df21f7"
        self.assertIn(sha, index)
        self.write(index_rel, index.replace(sha, "0" * 64))
        code, out, _ = run(self.root, "--check")
        self.assertEqual(code, 1)
        self.assertIn(sha, out)

    def test_crlf_files_stay_crlf(self):
        for rel in ("README.md", "llms.txt", os.path.join("docs", "index.html"), os.path.join("docs", "sitemap.xml")):
            text = self.read(rel).replace("\r\n", "\n").replace("\n", "\r\n")
            self.write(rel, text)
        self.release_next()
        self.assertEqual(run(self.root, "--write")[0], 0)
        for rel in ("README.md", "llms.txt", os.path.join("docs", "index.html"), os.path.join("docs", "sitemap.xml")):
            text = self.read(rel)
            self.assertNotRegex(text, r"(?<!\r)\n", rel)
        self.assertEqual(run(self.root, "--check")[0], 0)

    def test_unmanaged_prose_is_left_alone(self):
        readme = self.read("README.md")
        marker = "The WebView stays isolated and releases its memory when closed."
        self.assertIn(marker, readme)
        self.release_next()
        run(self.root, "--write")
        self.assertIn(marker, self.read("README.md"))


class FactsTest(TempRepo):
    def test_a_beta_with_a_higher_code_does_not_become_the_latest_release(self):
        def add_beta(record):
            beta = dict(record["releases"][-1])
            beta.update(tag="v2.3.0-beta.1", version_name="2.3.0-beta.1", shipped_version_code=202_030_210)
            record["releases"].append(beta)

        self.edit_record(add_beta)
        self.assertEqual(sync.load_facts(self.root).tag, "v2.2.1")

    def test_an_unpublished_release_is_ignored(self):
        self.release_next()
        self.edit_record(lambda record: record["releases"][-1].update(published=False))
        self.assertEqual(sync.load_facts(self.root).tag, "v2.2.1")

    def test_a_record_without_test_counts_is_refused_with_the_fix(self):
        self.edit_record(lambda record: record["releases"][-1].pop("tests"))
        code, _, err = run(self.root, "--check")
        self.assertEqual(code, 2)
        self.assertIn("--count-tests", err)

    def test_a_record_missing_an_apk_is_refused(self):
        self.edit_record(lambda record: record["releases"][-1]["artifacts"].pop())
        code, _, err = run(self.root, "--check")
        self.assertEqual(code, 2)
        self.assertIn("missing artifacts", err)

    def test_version_kt_behind_the_record_is_refused(self):
        self.release_next(tag="v2.2.2", code=202_020_400)
        version = self.read(sync.VERSION_FILE)
        self.write(sync.VERSION_FILE, version.replace("versionPatch = 2", "versionPatch = 1"))
        code, _, err = run(self.root, "--check")
        self.assertEqual(code, 2)
        self.assertIn("already records", err)

    def test_version_kt_ahead_of_the_record_is_a_note_not_a_failure(self):
        version = self.read(sync.VERSION_FILE)
        self.write(sync.VERSION_FILE, version.replace("versionPatch = 1", "versionPatch = 2"))
        code, out, _ = run(self.root, "--check")
        self.assertEqual(code, 0)
        self.assertIn("ahead of the latest recorded release", out)

    def test_bundled_tool_versions_come_from_the_manifest(self):
        facts = sync.load_facts(self.root)
        manifest = json.loads(self.read(sync.MANIFEST_FILE))
        yt = next(e for e in manifest["nativeBinaries"] if e["name"] == "yt-dlp")["version"]
        self.assertEqual(facts.ytdlp, yt)
        self.assertEqual(facts.ffmpeg, "7.1")
        gallery = next(e for e in manifest["pythonPackages"] if e["name"] == "gallery_dl")["version"]
        self.assertEqual(facts.gallery_dl, gallery)

    def test_a_manifest_bump_flows_into_every_doc(self):
        manifest = self.read(sync.MANIFEST_FILE)
        current = next(e for e in json.loads(manifest)["nativeBinaries"] if e["name"] == "yt-dlp")["version"]
        bumped = manifest.replace('"version": "%s"' % current, '"version": "2027.01.02"')
        self.assertNotEqual(bumped, manifest)
        self.write(sync.MANIFEST_FILE, bumped)
        self.assertEqual(run(self.root, "--check")[0], 1)
        self.assertEqual(run(self.root, "--write")[0], 0)
        for rel in ("README.md", "llms.txt", os.path.join("docs", "index.html")):
            self.assertIn("2027.01.02", self.read(rel), rel)

    def test_broken_json_ld_is_refused(self):
        rel = os.path.join("docs", "index.html")
        self.write(rel, self.read(rel).replace('"softwareVersion"', '"softwareVersion" ,,', 1))
        code, _, err = run(self.root, "--check")
        self.assertEqual(code, 2)
        self.assertIn("JSON-LD does not parse", err)

    def test_a_doc_that_lost_a_managed_line_is_reported(self):
        llms = self.read("llms.txt")
        self.write("llms.txt", re.sub(r"(?m)^- Bundled engines:.*\n", "", llms))
        code, _, err = run(self.root, "--check")
        self.assertEqual(code, 2)
        self.assertIn("managed text not found", err)


class ReleaseGuardWiringTest(TempRepo):
    def record_path(self) -> str:
        return self.path(sync.RECORD_FILE)

    def test_the_guard_passes_when_the_docs_match(self):
        issues = release_guard.check_release_docs(self.record_path())
        self.assertEqual([(i.level) for i in issues], ["ok"])

    def test_the_guard_fails_when_a_new_release_is_recorded_but_docs_are_stale(self):
        self.release_next()
        issues = release_guard.check_release_docs(self.record_path())
        self.assertEqual([i.level for i in issues], ["fail"])
        self.assertIn("sync_release_docs.py --write", issues[0].message)

    def test_the_guard_passes_again_after_write(self):
        self.release_next()
        run(self.root, "--write")
        self.assertEqual([i.level for i in release_guard.check_release_docs(self.record_path())], ["ok"])

    def test_the_guard_skips_a_record_with_no_docs_beside_it(self):
        with tempfile.TemporaryDirectory() as bare:
            path = os.path.join(bare, "release-record.json")
            shutil.copyfile(os.path.join(REPO, sync.RECORD_FILE), path)
            self.assertEqual(release_guard.check_release_docs(path), [])


class CountTest(unittest.TestCase):
    def test_jvm_tests_are_counted_by_annotation(self):
        with tempfile.TemporaryDirectory() as root:
            tests = os.path.join(root, "app", "src", "test", "java", "x")
            os.makedirs(tests)
            with open(os.path.join(tests, "ATest.kt"), "w", encoding="utf-8") as handle:
                handle.write("class ATest {\n    @Test\n    fun a() {}\n    @Test fun b() {}\n    // @Test in a comment\n    @TestOnly fun c() {}\n}\n")
            self.assertEqual(sync.count_jvm_tests(root), 2)

    def test_python_tests_are_counted_with_the_unittest_loader(self):
        with tempfile.TemporaryDirectory() as root:
            scripts = os.path.join(root, "scripts")
            os.makedirs(scripts)
            with open(os.path.join(scripts, "test_one.py"), "w", encoding="utf-8") as handle:
                handle.write("import unittest\nclass T(unittest.TestCase):\n    def test_a(self): pass\n    def test_b(self): pass\n")
            self.assertEqual(sync.count_python_tests(root), 2)

    def test_count_tests_flag_prints_json(self):
        with tempfile.TemporaryDirectory() as root:
            os.makedirs(os.path.join(root, "scripts"))
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(sync.main(["--root", root, "--count-tests"]), 0)
            self.assertEqual(json.loads(out.getvalue()), {"jvm": 0, "python": 0})


if __name__ == "__main__":
    unittest.main()
