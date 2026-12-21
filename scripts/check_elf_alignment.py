#!/usr/bin/env python3
"""Fail when a native library in an APK is not 16 KB page aligned.

Android 15+ devices may use 16 KB memory pages. A shared object whose PT_LOAD
segments are aligned to less than 0x4000 cannot be mapped there, so every
`lib/arm64-v8a/*.so` and `lib/x86_64/*.so` in the APK must report a LOAD
alignment of at least 0x4000. Archive payloads named `*.zip.so` are zip files
that youtubedl-android unpacks at runtime, not ELF objects, and are skipped.

    python3 scripts/check_elf_alignment.py app/build/outputs/apk/generic/debug/*.apk

Exit status: 0 all aligned, 1 at least one library is under-aligned, 2 the
check itself could not run (no readelf, unreadable APK, unparsable output).
Requires `readelf` (GNU binutils or LLVM) on PATH.
"""
from __future__ import annotations

import os
import re
import subprocess
import sys
import tempfile
import zipfile
from dataclasses import dataclass
from typing import Callable, Iterable, Optional

MIN_ALIGNMENT = 0x4000
CHECKED_ABIS = ("arm64-v8a", "x86_64")

# `readelf -lW` prints one row per program header; for LOAD rows the last
# column is the alignment in hex, e.g. `LOAD 0x000000 0x... R E 0x4000`.
_LOAD_ROW = re.compile(r"^\s*LOAD\s+(?P<columns>.+)$")
_HEX = re.compile(r"^0x[0-9a-fA-F]+$")


class ReadelfParseError(ValueError):
    """readelf output did not contain parsable LOAD segments."""


@dataclass(frozen=True)
class LibResult:
    apk: str
    name: str
    alignments: tuple[int, ...]

    @property
    def minimum(self) -> int:
        return min(self.alignments)

    @property
    def ok(self) -> bool:
        return self.minimum >= MIN_ALIGNMENT


def parse_load_alignments(readelf_output: str) -> tuple[int, ...]:
    """Alignment of every LOAD segment in `readelf -lW` output, in file order."""
    alignments = []
    for line in readelf_output.splitlines():
        match = _LOAD_ROW.match(line)
        if match is None:
            continue
        last = match.group("columns").split()[-1]
        if not _HEX.match(last):
            raise ReadelfParseError(f"LOAD row without a hex alignment: {line.strip()!r}")
        alignments.append(int(last, 16))
    if not alignments:
        raise ReadelfParseError("no LOAD segments in readelf output")
    return tuple(alignments)


def native_lib_entries(names: Iterable[str]) -> list[str]:
    """APK entries to inspect: ELF objects under the checked ABIs, never `*.zip.so`."""
    wanted = []
    for name in names:
        parts = name.split("/")
        if len(parts) != 3 or parts[0] != "lib" or parts[1] not in CHECKED_ABIS:
            continue
        if not parts[2].endswith(".so") or parts[2].endswith(".zip.so"):
            continue
        wanted.append(name)
    return sorted(wanted)


def run_readelf(path: str) -> str:
    try:
        proc = subprocess.run(
            ["readelf", "-lW", path],
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )
    except FileNotFoundError as exc:
        raise ReadelfParseError("readelf is not installed") from exc
    if proc.returncode != 0:
        raise ReadelfParseError(f"readelf exited {proc.returncode}: {proc.stderr.strip()[:200]}")
    return proc.stdout


def check_apk(
    apk_path: str,
    readelf: Callable[[str], str] = run_readelf,
) -> list[LibResult]:
    results = []
    with zipfile.ZipFile(apk_path) as apk, tempfile.TemporaryDirectory() as scratch:
        for entry in native_lib_entries(apk.namelist()):
            extracted = apk.extract(entry, scratch)
            try:
                alignments = parse_load_alignments(readelf(extracted))
            except ReadelfParseError as exc:
                raise ReadelfParseError(f"{apk_path}!{entry}: {exc}") from exc
            results.append(LibResult(os.path.basename(apk_path), entry, alignments))
    return results


def format_table(results: list[LibResult]) -> str:
    width = max((len(r.name) for r in results), default=10)
    lines = [f"{'library'.ljust(width)}  {'min LOAD align':>14}  status"]
    for r in results:
        status = "ok" if r.ok else f"FAIL (< {MIN_ALIGNMENT:#x})"
        lines.append(f"{r.name.ljust(width)}  {r.minimum:>#14x}  {status}")
    return "\n".join(lines)


def main(argv: Optional[list[str]] = None, readelf: Callable[[str], str] = run_readelf) -> int:
    apks = sys.argv[1:] if argv is None else argv
    if not apks:
        print("usage: check_elf_alignment.py APK [APK ...]", file=sys.stderr)
        return 2
    failed = False
    for apk_path in apks:
        try:
            results = check_apk(apk_path, readelf)
        except (ReadelfParseError, OSError, zipfile.BadZipFile) as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 2
        if not results:
            print(f"error: {apk_path} has no lib/arm64-v8a or lib/x86_64 libraries", file=sys.stderr)
            return 2
        print(f"== {apk_path}")
        print(format_table(results))
        failed = failed or any(not r.ok for r in results)
    if failed:
        print(f"\nFAILED: libraries above are not aligned to {MIN_ALIGNMENT:#x} (16 KB).", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
