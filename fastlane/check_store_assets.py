#!/usr/bin/env python3
"""Validate fastlane store images before submitting to IzzyOnDroid or F-Droid.

IzzyOnDroid enforces a 2:1 maximum edge ratio on phone screenshots: the longest
edge may be at most twice the shortest. Capture new screenshots at 1080x2160,
not 1080x2400 (ratio 2.22, rejected).

The listing's featureGraphic.png (1024x500) is not in the tree yet; this check
reports it as missing and only fails on it with --require-feature-graphic.
"""

from __future__ import annotations

import argparse
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
IMAGES_DIR = os.path.join(HERE, "metadata", "android", "en-US", "images")
SCREENSHOT_DIR = os.path.join(IMAGES_DIR, "phoneScreenshots")
FEATURE_GRAPHIC = os.path.join(IMAGES_DIR, "featureGraphic.png")
MAX_EDGE_RATIO = 2.0
FEATURE_GRAPHIC_SIZE = (1024, 500)
SCREENSHOT_SUFFIXES = (".png", ".jpg", ".jpeg")


def image_size(path: str) -> tuple[int, int]:
    with open(path, "rb") as handle:
        head = handle.read(24)
        if head[:8] == b"\x89PNG\r\n\x1a\n":
            return struct.unpack(">II", head[16:24])
        if head[:2] == b"\xff\xd8":
            handle.seek(2)
            while True:
                byte = handle.read(1)
                if not byte:
                    break
                if byte != b"\xff":
                    continue
                marker = handle.read(1)
                while marker == b"\xff":
                    marker = handle.read(1)
                if marker in (
                    b"\xc0",
                    b"\xc1",
                    b"\xc2",
                    b"\xc3",
                    b"\xc5",
                    b"\xc6",
                    b"\xc7",
                    b"\xc9",
                    b"\xca",
                    b"\xcb",
                    b"\xcd",
                    b"\xce",
                    b"\xcf",
                ):
                    handle.read(3)
                    height, width = struct.unpack(">HH", handle.read(4))
                    return width, height
                length = struct.unpack(">H", handle.read(2))[0]
                handle.read(length - 2)
    raise ValueError(f"unsupported image format: {path}")


def check_screenshot(path: str) -> list[str]:
    width, height = image_size(path)
    if width <= 0 or height <= 0:
        return [f"{path}: invalid size {width}x{height}"]
    ratio = max(width, height) / min(width, height)
    if ratio > MAX_EDGE_RATIO + 1e-9:
        return [
            f"{path}: {width}x{height} has edge ratio {ratio:.3f} > 2:1; "
            "capture at 1080x2160 (not 1080x2400)"
        ]
    print(f"ok: {path} {width}x{height} (ratio {ratio:.3f})")
    return []


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("screenshots", nargs="*", help="new screenshot files to check")
    parser.add_argument(
        "--require-feature-graphic",
        action="store_true",
        help="fail when featureGraphic.png (1024x500) is missing",
    )
    args = parser.parse_args(argv)

    if args.screenshots:
        paths = args.screenshots
    else:
        paths = []
        if os.path.isdir(SCREENSHOT_DIR):
            paths = sorted(
                os.path.join(SCREENSHOT_DIR, name)
                for name in os.listdir(SCREENSHOT_DIR)
                if name.lower().endswith(SCREENSHOT_SUFFIXES)
            )
    if not paths:
        print(f"error: no screenshots found in {SCREENSHOT_DIR}", file=sys.stderr)
        return 1

    errors: list[str] = []
    for path in paths:
        errors.extend(check_screenshot(path))

    if os.path.isfile(FEATURE_GRAPHIC):
        width, height = image_size(FEATURE_GRAPHIC)
        if (width, height) != FEATURE_GRAPHIC_SIZE:
            errors.append(
                f"{FEATURE_GRAPHIC}: {width}x{height} must be "
                f"{FEATURE_GRAPHIC_SIZE[0]}x{FEATURE_GRAPHIC_SIZE[1]}"
            )
        else:
            print(f"ok: {FEATURE_GRAPHIC} {width}x{height}")
    else:
        message = (
            f"missing: featureGraphic.png (1024x500) is not in {IMAGES_DIR}; "
            "add it before the IzzyOnDroid/F-Droid submission"
        )
        if args.require_feature_graphic:
            errors.append(message)
        else:
            print(f"warning: {message}")

    for error in errors:
        print(f"error: {error}", file=sys.stderr)
    return 1 if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
