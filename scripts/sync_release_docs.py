#!/usr/bin/env python3
"""Keep the public docs in step with the latest published release.

The facts come from two committed files, so the script is offline and
deterministic:

* ``release-record.json``: the newest stable release with ``published: true``
  (tag, versionCode, publish date, signing certificate, every APK's URL, size and
  SHA-256, and the test counts recorded when it shipped).
* ``VENDOR_MANIFEST.json``: the bundled yt-dlp, FFmpeg and gallery-dl versions.

``buildSrc/src/main/kotlin/Version.kt`` is cross-checked: it may be ahead of the
record (a release being prepared, docs follow once it is recorded) but never
behind it.

The managed text is a fixed set of patterns in README.md, llms.txt,
docs/index.html and docs/sitemap.xml. Everything else in those files is left
alone, so prose that describes an older release stays as written.

Usage::

    python scripts/sync_release_docs.py --write   # rewrite the managed text
    python scripts/sync_release_docs.py --check   # exit 1 with a diff if stale
    python scripts/sync_release_docs.py --count-tests   # numbers for the record

Run ``--write`` in the same commit that records a release. A release record
needs a ``tests`` object (``{"jvm": N, "python": N}``); ``--count-tests`` prints
the current values for it.

Exit codes: ``0`` in sync / written, ``1`` out of sync, ``2`` facts unusable.
"""

from __future__ import annotations

import argparse
import difflib
import glob
import json
import os
import re
import sys
import unittest
from dataclasses import dataclass
from typing import Optional

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import release_guard  # noqa: E402  (shares the Version.kt parser and the record format)

REPO_ROOT = os.path.dirname(HERE)
VERSION_FILE = os.path.join("buildSrc", "src", "main", "kotlin", "Version.kt")
RECORD_FILE = "release-record.json"
MANIFEST_FILE = "VENDOR_MANIFEST.json"
DOC_FILES = ("README.md", "llms.txt", os.path.join("docs", "index.html"), os.path.join("docs", "sitemap.xml"))
STABLE_TAG_RE = re.compile(r"^v\d+\.\d+\.\d+$")
APK_NAMES = ("Sleeve-arm64-release.apk", "Sleeve-x86_64-release.apk", "Sleeve-generic-release.apk")
JSON_LD_RE = re.compile(r'<script type="application/ld\+json">(.*?)</script>', re.S)


class FactsError(Exception):
    """The record, manifest or Version.kt cannot support a sync."""


@dataclass(frozen=True)
class Apk:
    name: str
    size: int
    sha256: str
    url: str

    @property
    def mb(self) -> str:
        # Decimal megabytes, one place: how the landing page has always shown sizes.
        return f"{self.size / 1_000_000:.1f}"


@dataclass(frozen=True)
class Facts:
    tag: str
    version: str
    code: int
    date: str
    cert: str
    apks: dict
    jvm_tests: int
    python_tests: int
    ytdlp: str
    ffmpeg: str
    gallery_dl: str
    repo_url: str
    pending: Optional[str] = None

    def template_values(self) -> dict:
        values = {
            "tag": self.tag,
            "version": self.version,
            "code": self.code,
            "date": self.date,
            "jvm": self.jvm_tests,
            "python": self.python_tests,
            "ytdlp": self.ytdlp,
            "ffmpeg": self.ffmpeg,
            "gallery_dl": self.gallery_dl,
            "repo": self.repo_url,
            "release_url": f"{self.repo_url}/releases/tag/{self.tag}",
            "sums_url": f"{self.repo_url}/releases/download/{self.tag}/SHA256SUMS",
        }
        for key, apk in (("arm64", self.apks[APK_NAMES[0]]), ("x86_64", self.apks[APK_NAMES[1]]), ("generic", self.apks[APK_NAMES[2]])):
            values[f"{key}_url"] = apk.url
            values[f"{key}_size"] = f"{apk.size:,}"
            values[f"{key}_mb"] = apk.mb
            values[f"{key}_sha"] = apk.sha256
        return values


def _read_text(path: str) -> str:
    with open(path, "rb") as handle:
        return handle.read().decode("utf-8")


def _first_number(text: str) -> str:
    match = re.match(r"\s*(\d+(?:\.\d+)*)", text)
    if not match:
        raise FactsError(f"no version number in {text!r}")
    return match.group(1)


def load_facts(root: str = REPO_ROOT) -> Facts:
    try:
        version = release_guard.parse_version_kt(_read_text(os.path.join(root, VERSION_FILE)))
        record = json.loads(_read_text(os.path.join(root, RECORD_FILE)))
        manifest = json.loads(_read_text(os.path.join(root, MANIFEST_FILE)))
    except (OSError, ValueError, release_guard.GuardError) as exc:
        raise FactsError(str(exc)) from exc

    stable = [
        entry
        for entry in record.get("releases", [])
        if entry.get("published") and STABLE_TAG_RE.match(entry.get("tag", ""))
    ]
    if not stable:
        raise FactsError(f"{RECORD_FILE} has no published stable release")
    latest = max(stable, key=lambda entry: entry.get("shipped_version_code", 0))
    code = latest["shipped_version_code"]

    pending = None
    if version.code < code:
        raise FactsError(
            f"Version.kt is {version.name} ({version.code}) but {RECORD_FILE} already records "
            f"{latest['tag']} ({code})"
        )
    if version.code > code:
        pending = (
            f"Version.kt is {version.name}, ahead of the latest recorded release "
            f"{latest['tag']}; docs follow once {version.tag} is recorded"
        )

    repo = record.get("repo") or release_guard.DEFAULT_REPO
    repo_url = f"https://github.com/{repo}"
    apks = {}
    for artifact in latest.get("artifacts", []):
        apks[artifact["name"]] = Apk(
            artifact["name"], int(artifact["size"]), artifact["sha256"].lower(), artifact["asset_url"]
        )
    missing = [name for name in APK_NAMES if name not in apks]
    if missing:
        raise FactsError(f"{latest['tag']} record is missing artifacts: {', '.join(missing)}")
    for apk in apks.values():
        if not re.fullmatch(r"[0-9a-f]{64}", apk.sha256):
            raise FactsError(f"{apk.name} sha256 is not 64 hex digits")

    tests = latest.get("tests") or {}
    if not isinstance(tests.get("jvm"), int) or not isinstance(tests.get("python"), int):
        raise FactsError(
            f"{latest['tag']} record has no tests counts; add "
            '"tests": {"jvm": N, "python": N} (see --count-tests)'
        )

    binaries = {entry.get("name"): entry for entry in manifest.get("nativeBinaries", [])}
    packages = {entry.get("name"): entry for entry in manifest.get("pythonPackages", [])}
    try:
        ytdlp = binaries["yt-dlp"]["version"]
        ffmpeg = _first_number(binaries["FFmpeg"]["version"])
        gallery_dl = packages["gallery_dl"]["version"]
    except KeyError as exc:
        raise FactsError(f"{MANIFEST_FILE} lacks an entry for {exc}") from exc

    cert = latest.get("cert_sha256") or ""
    if not re.fullmatch(r"[0-9a-f]{64}", cert):
        raise FactsError(f"{latest['tag']} record has no signing certificate sha256")

    return Facts(
        tag=latest["tag"],
        version=latest["version_name"],
        code=code,
        date=latest["published_at"][:10],
        cert=cert,
        apks=apks,
        jvm_tests=tests["jvm"],
        python_tests=tests["python"],
        ytdlp=ytdlp,
        ffmpeg=ffmpeg,
        gallery_dl=gallery_dl,
        repo_url=repo_url,
        pending=pending,
    )


# Counting tests

def count_jvm_tests(root: str = REPO_ROOT) -> int:
    """Every ``@Test`` under app/src/test, matching what Gradle reports (skips included)."""
    total = 0
    pattern = os.path.join(root, "app", "src", "test", "**", "*.kt")
    for path in glob.glob(pattern, recursive=True):
        total += len(re.findall(r"^\s*@Test\b", _read_text(path), re.M))
    return total


def count_python_tests(root: str = REPO_ROOT) -> int:
    suite = unittest.TestLoader().discover(os.path.join(root, "scripts"), pattern="test_*.py")
    return suite.countTestCases()


# Managed text

# A rule is (pattern, template). The template may use \g<n> back-references and
# {fact} fields from Facts.template_values().


def _release_urls(facts: Facts) -> list:
    """Links to this project's release pages and assets, whatever version they name."""
    slug = re.escape(facts.repo_url.removeprefix("https://github.com/"))
    return [(rf"(github\.com/{slug}/releases/(?:tag|download)/)v\d+\.\d+\.\d+", r"\g<1>{tag}")]


def readme_rules(facts: Facts) -> list:
    rules = [
        (
            r"\[!\[Release v[\d.]+\]\(https://img\.shields\.io/badge/release-v[\d.]+-([0-9A-Fa-f]{6})\)\]\([^)]*\)",
            r"[![Release {tag}](https://img.shields.io/badge/release-{tag}-\g<1>)]({release_url})",
        ),
        (r"(## What's New in )v[\d.]+( & Core Capabilities)", r"\g<1>{tag}\g<2>"),
        (
            r"(?m)^Sleeve v[\d.]+ \(`versionCode \d+`\) bundles [^\r\n]*(?=\r?$)",
            "Sleeve {tag} (`versionCode {code}`) bundles `yt-dlp` {ytdlp}, FFmpeg {ffmpeg}, and "
            "`gallery-dl` {gallery_dl}, and is backed by {jvm} JVM unit tests and {python} Python unit tests.",
        ),
        (r"(across Sleeve )v[\d.]+(, \[Seal\])", r"\g<1>{tag}\g<2>"),
        (r"(\| Capability \| Sleeve \()v[\d.]+(\) \|)", r"\g<1>{tag}\g<2>"),
        (r"(## Install & Verify )v[\d.]+", r"\g<1>{tag}"),
        (r"(\(`)\d+(` in )v[\d.]+(\))", r"\g<1>{code}\g<2>{tag}\g<3>"),
        (r"(\[)v[\d.]+( Release Page\])", r"\g<1>{tag}\g<2>"),
        (r"(--expect-tag )v[\d.]+", r"\g<1>{tag}"),
        (
            r"(?m)^- \*\*Automated verification:\*\* `\d+` JVM unit tests \(([^)]*)\) and `\d+` Python unit tests",
            r"- **Automated verification:** `{jvm}` JVM unit tests (\g<1>) and `{python}` Python unit tests",
        ),
    ]
    entries = (
        ("Most phones \\(`arm64-v8a`\\)", APK_NAMES[0], "arm64", " (default)"),
        ("`x86_64` devices and emulators", APK_NAMES[1], "x86_64", ""),
        ("Universal \\(`arm64-v8a` \\+ `x86_64`\\)", APK_NAMES[2], "generic", ""),
    )
    for label, name, key, suffix in entries:
        link = rf"\[`{re.escape(name)}`\]\([^)\r\n]*\)"
        rules.append(
            (
                rf"(?m)^(  - {label}: {link})[^\r\n]*(?=\r?$)",
                r"\g<1>" + suffix + " \u2014 {" + key + "_mb} MB, SHA-256 `{" + key + "_sha}`",
            )
        )
    return rules + _release_urls(facts)


def llms_rules(facts: Facts) -> list:
    rules = [
        (
            r"(?m)^- Current stable release: v[\d.]+ \(versionCode \d+, published \d{4}-\d{2}-\d{2}\)(?=\r?$)",
            "- Current stable release: {tag} (versionCode {code}, published {date})",
        ),
        (r"(?m)^- Release APKs \(v[\d.]+\):(?=\r?$)", "- Release APKs ({tag}):"),
        (
            r"(?m)^(  - arm64-v8a \(default\): )\S+ \([\d,]+ bytes(?:, SHA-256 [0-9a-f]{64})?\)(?=\r?$)",
            r"\g<1>{arm64_url} ({arm64_size} bytes, SHA-256 {arm64_sha})",
        ),
        (
            r"(?m)^(  - x86_64: )\S+ \([\d,]+ bytes(?:, SHA-256 [0-9a-f]{64})?\)(?=\r?$)",
            r"\g<1>{x86_64_url} ({x86_64_size} bytes, SHA-256 {x86_64_sha})",
        ),
        (
            r"(?m)^(  - universal \(arm64-v8a \+ x86_64\): )\S+ \([\d,]+ bytes(?:, SHA-256 [0-9a-f]{64})?\)(?=\r?$)",
            r"\g<1>{generic_url} ({generic_size} bytes, SHA-256 {generic_sha})",
        ),
        (r"(?m)^(  - checksums: )\S+(?=\r?$)", r"\g<1>{sums_url}"),
        (
            r"(?m)^- Bundled engines: [^\r\n]*(?=\r?$)",
            "- Bundled engines: yt-dlp {ytdlp}, FFmpeg {ffmpeg}, gallery-dl {gallery_dl}",
        ),
        (
            r"(?m)^- Automated test suite: \d+ JVM unit tests \+ \d+ Python unit tests(?=\r?$)",
            "- Automated test suite: {jvm} JVM unit tests + {python} Python unit tests",
        ),
        (r"(## Six Engines & )v[\d.]+( Capabilities)", r"\g<1>{tag}\g<2>"),
        (r"(--expect-tag )v[\d.]+", r"\g<1>{tag}"),
        (r"(Overview, )v[\d.]+( features)", r"\g<1>{tag}\g<2>"),
        (r"(direct )v[\d.]+( download links)", r"\g<1>{tag}\g<2>"),
    ]
    return rules + _release_urls(facts)


def index_rules(facts: Facts) -> list:
    rules = [
        (r"(Sleeve )v\d+\.\d+\.\d+( \| Open-Source Media Downloader for Android)", r"\g<1>{tag}\g<2>"),
        (r'("softwareVersion": ")[^"]*(")', r"\g<1>{version}\g<2>"),
        (r'("datePublished": ")[^"]*(")', r"\g<1>{date}\g<2>"),
        (r'("downloadUrl": ")[^"]*(")', r"\g<1>{arm64_url}\g<2>"),
        (r'("releaseNotes": ")[^"]*(")', r"\g<1>{release_url}\g<2>"),
        (r'(<a href="#features">)v[\d.]+( Features</a>)', r"\g<1>{tag}\g<2>"),
        (r'(<span class="pill">)v[\d.]+( Stable &middot;)', r"\g<1>{tag}\g<2>"),
        (
            r'(<a class="btn btn-primary" href=")[^"]*(">Download )v[\d.]+( APK \(arm64\)</a>)',
            r"\g<1>{arm64_url}\g<2>{tag}\g<3>",
        ),
        (r"(<li><code>versionCode )\d+(</code></li>)", r"\g<1>{code}\g<2>"),
        (r'(aria-label=")v[\d.]+( release snapshot")', r"\g<1>{tag}\g<2>"),
        (r"(<dd>)v[\d.]+ \(\d+\)(</dd>)", r"\g<1>{tag} ({code})\g<2>"),
        (r"(<dd>)\d+ JVM \+ \d+ Python(</dd>)", r"\g<1>{jvm} JVM + {python} Python\g<2>"),
        (
            r"(<dt>Bundled Engines</dt>\s*<dd>)[^<]*(</dd>)",
            r"\g<1>yt-dlp {ytdlp} &middot; FFmpeg {ffmpeg} &middot; gallery-dl {gallery_dl}\g<2>",
        ),
        (r"(What's New in )v[\d.]+(</h2>)", r"\g<1>{tag}\g<2>"),
        (r'(<th scope="col">Sleeve \()v[\d.]+(\)</th>)', r"\g<1>{tag}\g<2>"),
        (
            r"(All three )v[\d.]+( APKs carry <code>versionCode )\d+(</code>)",
            r"\g<1>{tag}\g<2>{code}\g<3>",
        ),
        (r"(>)v[\d.]+( SHA256SUMS</a>)", r"\g<1>{tag}\g<2>"),
        (r"(# 1\. Verify file digest against )v[\d.]+( SHA256SUMS)", r"\g<1>{tag}\g<2>"),
        (r"(--expect-tag )v[\d.]+", r"\g<1>{tag}"),
    ]
    for name, key in ((APK_NAMES[0], "arm64"), (APK_NAMES[1], "x86_64"), (APK_NAMES[2], "generic")):
        rules.append(
            (
                r"(<p>[^<]*?)[\d.]+ MB\.(</p>\s*<p class=\"sha\">SHA-256 <code>)[0-9a-f]{64}(</code></p>"
                r"\s*</div>\s*<a class=\"btn btn-(?:primary|tonal)\" href=\")[^\"]*(\">"
                + re.escape(name)
                + r"</a>)",
                r"\g<1>{" + key + r"_mb} MB.\g<2>{" + key + r"_sha}\g<3>{" + key + r"_url}\g<4>",
            )
        )
    return rules + _release_urls(facts)


def sitemap_rules(facts: Facts) -> list:
    return [(r"(<lastmod>)\d{4}-\d{2}-\d{2}(</lastmod>)", r"\g<1>{date}\g<2>")]


MANAGED: dict = {
    "README.md": readme_rules,
    "llms.txt": llms_rules,
    os.path.join("docs", "index.html"): index_rules,
    os.path.join("docs", "sitemap.xml"): sitemap_rules,
}


def apply_rules(text: str, rules: list, facts: Facts) -> str:
    values = facts.template_values()
    for pattern, template in rules:
        try:
            replacement = template.format(**values)
        except (KeyError, IndexError) as exc:
            raise FactsError(f"bad template {template!r}: {exc}") from exc
        # re.sub rejects stray backslashes in the replacement, so facts are escaped.
        text = re.sub(pattern, lambda m, r=replacement: m.expand(r), text)
    return text


def expected_texts(root: str, facts: Facts) -> dict:
    out = {}
    for rel, make_rules in MANAGED.items():
        path = os.path.join(root, rel)
        out[rel] = apply_rules(_read_text(path), make_rules(facts), facts)
    return out


def find_problems(root: str, facts: Facts, texts: dict) -> list:
    """Things a rewrite cannot fix: a managed field the file no longer has."""
    problems = []
    for rel, make_rules in MANAGED.items():
        original = _read_text(os.path.join(root, rel))
        for pattern, _template in make_rules(facts):
            if not re.search(pattern, original):
                if pattern.startswith("(github\\.com"):
                    continue  # a doc may legitimately link to no release page
                problems.append(f"{rel}: managed text not found (pattern {pattern[:70]!r}...)")
    for rel in ("README.md", "llms.txt", os.path.join("docs", "index.html")):
        if facts.cert not in texts[rel]:
            problems.append(f"{rel}: signing certificate {facts.cert} is not mentioned")
    index = texts[os.path.join("docs", "index.html")]
    blocks = JSON_LD_RE.findall(index)
    if not blocks:
        problems.append("docs/index.html: no JSON-LD block")
    versions = []
    for block in blocks:
        try:
            data = json.loads(block)
        except ValueError as exc:
            problems.append(f"docs/index.html: JSON-LD does not parse: {exc}")
            continue
        for node in data.get("@graph", [data]):
            if node.get("@type") == "SoftwareApplication":
                versions.append(node.get("softwareVersion"))
    if blocks and versions != [facts.version]:
        problems.append(f"docs/index.html: JSON-LD softwareVersion {versions} != {facts.version}")
    return problems


def diff_text(rel: str, old: str, new: str) -> str:
    lines = difflib.unified_diff(
        old.splitlines(), new.splitlines(), f"{rel} (current)", f"{rel} (expected)", lineterm="", n=0
    )
    return "\n".join(lines)


def run(root: str, write: bool, out=None, err=None) -> int:
    out = out or sys.stdout
    err = err or sys.stderr
    try:
        facts = load_facts(root)
        texts = expected_texts(root, facts)
    except (FactsError, OSError) as exc:
        print(f"sync_release_docs: {exc}", file=err)
        return 2
    problems = find_problems(root, facts, texts)
    if problems:
        for problem in problems:
            print(f"sync_release_docs: {problem}", file=err)
        return 2
    if facts.pending:
        print(f"note: {facts.pending}", file=out)

    stale = []
    for rel, new in texts.items():
        path = os.path.join(root, rel)
        old = _read_text(path)
        if old == new:
            continue
        stale.append(rel)
        if write:
            with open(path, "wb") as handle:
                handle.write(new.encode("utf-8"))
        else:
            print(diff_text(rel, old, new), file=out)
    if write:
        print(
            f"synced {facts.tag} (versionCode {facts.code}): "
            + (", ".join(stale) if stale else "already up to date"),
            file=out,
        )
        return 0
    if stale:
        print(
            f"\nDocs are out of sync with {facts.tag} ({', '.join(stale)}). "
            "Run: python3 scripts/sync_release_docs.py --write",
            file=err,
        )
        return 1
    print(f"docs match {facts.tag} (versionCode {facts.code})", file=out)
    return 0


def main(argv: Optional[list] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", action="store_true", help="rewrite the managed text")
    mode.add_argument("--check", action="store_true", help="exit 1 with a diff if the docs are stale")
    mode.add_argument("--count-tests", action="store_true", help="print the test counts for a release record")
    parser.add_argument("--root", default=REPO_ROOT, help="repository root (default: this checkout)")
    args = parser.parse_args(argv)
    if args.count_tests:
        print(json.dumps({"jvm": count_jvm_tests(args.root), "python": count_python_tests(args.root)}))
        return 0
    return run(args.root, write=args.write)


if __name__ == "__main__":
    sys.exit(main())
