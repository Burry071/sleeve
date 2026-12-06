#!/usr/bin/env python3
"""Pin and verify the yt-dlp payload that ships inside the APK.

youtubedl-android bundles its own copy of yt-dlp as ``res/raw/ytdlp``, and that
copy is whatever the library author last released. Sleeve overrides it with
``app/src/main/res/raw/ytdlp`` (the app's resource wins the merge), so a fresh
install can extract a current yt-dlp before any runtime update has run, even
offline.

The payload is the unmodified ``yt-dlp`` release asset (a Python zipapp). Its
version and SHA-256 live in ``VENDOR_MANIFEST.json``; the Gradle build refuses
to compile when the file on disk disagrees with the manifest.

Usage::

    python scripts/vendor_ytdlp.py verify
    python scripts/vendor_ytdlp.py fetch 2026.12.06

``verify`` is offline. ``fetch`` downloads the release asset and its
``SHA2-256SUMS``, requires the two digests to agree, checks the version stamped
inside the zipapp, and only then writes the payload and the manifest entry.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import sys
import tempfile
import urllib.request
import zipfile

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MANIFEST_PATH = os.path.join(REPO_ROOT, "VENDOR_MANIFEST.json")
PAYLOAD_PATH = os.path.join(REPO_ROOT, "app", "src", "main", "res", "raw", "ytdlp")
RELEASE_URL = "https://github.com/yt-dlp/yt-dlp/releases/download/{tag}/{name}"
# yt-dlp release tags are YYYY.MM.DD with an optional .N suffix for a re-release.
TAG_RE = re.compile(r"^\d{4}\.\d{2}\.\d{2}(\.\d+)?$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")


class VendorError(Exception):
    """The payload, the manifest or a download is not what it must be."""


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def parse_sums(text: str, name: str) -> str:
    """The digest ``SHA2-256SUMS`` lists for ``name`` (``<hex>  <name>`` lines)."""
    for line in text.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1].lstrip("*") == name:
            digest = parts[0].lower()
            if not SHA_RE.match(digest):
                raise VendorError(f"malformed digest for {name}: {parts[0]!r}")
            return digest
    raise VendorError(f"{name} is not listed in SHA2-256SUMS")


def zipapp_version(data: bytes) -> str:
    """``__version__`` stamped in ``yt_dlp/version.py`` inside the zipapp."""
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            source = archive.read("yt_dlp/version.py").decode("utf-8")
    except (zipfile.BadZipFile, KeyError) as exc:
        raise VendorError(f"payload is not a yt-dlp zipapp: {exc}") from exc
    match = re.search(r"^__version__\s*=\s*['\"]([^'\"]+)['\"]", source, re.M)
    if not match:
        raise VendorError("yt_dlp/version.py has no __version__")
    return match.group(1)


def load_entry(manifest_text: str) -> dict:
    manifest = json.loads(manifest_text)
    for entry in manifest.get("nativeBinaries", []):
        if entry.get("name") == "yt-dlp":
            return entry
    raise VendorError("VENDOR_MANIFEST.json has no yt-dlp entry in nativeBinaries")


def check_payload(entry: dict, data: bytes) -> list[str]:
    """Every way ``data`` disagrees with the manifest entry; empty when it matches."""
    problems = []
    version = entry.get("version", "")
    pinned = entry.get("sha256", "")
    if not TAG_RE.match(version):
        problems.append(f"manifest version {version!r} is not a yt-dlp release tag")
    if not SHA_RE.match(pinned):
        problems.append("manifest sha256 is missing or not 64 lowercase hex digits")
    actual = sha256_hex(data)
    if SHA_RE.match(pinned) and actual != pinned:
        problems.append(f"payload sha256 {actual} != manifest {pinned}")
    try:
        stamped = zipapp_version(data)
    except VendorError as exc:
        problems.append(str(exc))
    else:
        if stamped != version:
            problems.append(f"payload reports yt-dlp {stamped}, manifest pins {version}")
    return problems


def rewrite_entry(manifest_text: str, tag: str, digest: str) -> str:
    """Set version, sha256 and sourceUrl in the yt-dlp entry, leaving every other
    byte of the hand-formatted manifest alone."""
    start = manifest_text.find('"name": "yt-dlp"')
    if start < 0:
        raise VendorError("VENDOR_MANIFEST.json has no yt-dlp entry")
    end = manifest_text.find("}", start)
    block = manifest_text[start:end]
    source_url = RELEASE_URL.format(tag=tag, name="yt-dlp")
    block, n_version = re.subn(r'("version":\s*")[^"]*(")', rf"\g<1>{tag}\g<2>", block, count=1)
    block, n_sha = re.subn(r'("sha256":\s*")[^"]*(")', rf"\g<1>{digest}\g<2>", block, count=1)
    block, n_url = re.subn(r'("sourceUrl":\s*")[^"]*(")', rf"\g<1>{source_url}\g<2>", block, count=1)
    if (n_version, n_sha, n_url) != (1, 1, 1):
        raise VendorError("yt-dlp manifest entry must already carry version, sha256 and sourceUrl")
    return manifest_text[:start] + block + manifest_text[end:]


def _read(path: str) -> bytes:
    with open(path, "rb") as handle:
        return handle.read()


def _download(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "sleeve-vendor-ytdlp"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def cmd_verify(manifest_path: str = MANIFEST_PATH, payload_path: str = PAYLOAD_PATH) -> int:
    with open(manifest_path, encoding="utf-8") as handle:
        entry = load_entry(handle.read())
    if not os.path.isfile(payload_path):
        print(f"missing payload: {payload_path}", file=sys.stderr)
        return 1
    problems = check_payload(entry, _read(payload_path))
    for problem in problems:
        print(f"yt-dlp payload: {problem}", file=sys.stderr)
    if not problems:
        print(f"yt-dlp {entry['version']} sha256 {entry['sha256']} OK")
    return 1 if problems else 0


def cmd_fetch(
    tag: str,
    manifest_path: str = MANIFEST_PATH,
    payload_path: str = PAYLOAD_PATH,
    download=_download,
) -> int:
    if not TAG_RE.match(tag):
        raise VendorError(f"{tag!r} is not a yt-dlp release tag (YYYY.MM.DD[.N])")
    data = download(RELEASE_URL.format(tag=tag, name="yt-dlp"))
    sums = download(RELEASE_URL.format(tag=tag, name="SHA2-256SUMS")).decode("utf-8")
    digest = sha256_hex(data)
    published = parse_sums(sums, "yt-dlp")
    if digest != published:
        raise VendorError(f"download sha256 {digest} != published {published}")
    stamped = zipapp_version(data)
    if stamped != tag:
        raise VendorError(f"asset reports yt-dlp {stamped}, expected {tag}")
    with open(manifest_path, encoding="utf-8", newline="") as handle:
        manifest_text = handle.read()
    updated = rewrite_entry(manifest_text, tag, digest)
    os.makedirs(os.path.dirname(payload_path), exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(payload_path))
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
        os.replace(tmp, payload_path)
    except BaseException:
        if os.path.exists(tmp):
            os.unlink(tmp)
        raise
    with open(manifest_path, "w", encoding="utf-8", newline="") as handle:
        handle.write(updated)
    print(f"vendored yt-dlp {tag} sha256 {digest}")
    return cmd_verify(manifest_path, payload_path)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("verify", help="offline: payload on disk matches VENDOR_MANIFEST.json")
    fetch = sub.add_parser("fetch", help="download a release, check it, and pin it")
    fetch.add_argument("tag", help="yt-dlp release tag, for example 2026.12.06")
    args = parser.parse_args(argv)
    try:
        if args.command == "verify":
            return cmd_verify()
        return cmd_fetch(args.tag)
    except VendorError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
