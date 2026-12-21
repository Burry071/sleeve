#!/usr/bin/env python3
"""Wrap raw device captures in identical showcase cards for the README.

Reads ``docs/screenshots/raw/<name>.png`` (straight from ``adb screencap``) and
writes ``docs/screenshots/<name>.png``: a plain card in the app's own surface
color with a short headline, one subtitle line, and the capture scaled down with
rounded corners and a 1 px hairline. The capture is only resized and clipped to
rounded corners; nothing inside it is drawn over or edited.

    python3 scripts/render_screenshots.py            # every card in CARDS
    python3 scripts/render_screenshots.py downloads  # just one

Needs Pillow (``pip install Pillow``). The same inputs and Pillow version give
byte-identical output, so a re-run with no new captures leaves git clean.
"""
from __future__ import annotations

import argparse
import io
import os
import sys
from dataclasses import dataclass

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RAW_DIR = os.path.join(REPO_ROOT, "docs", "screenshots", "raw")
OUT_DIR = os.path.join(REPO_ROOT, "docs", "screenshots")
FONT = os.path.join(REPO_ROOT, "app", "src", "main", "res", "font", "space_grotesk.ttf")

# Colors come from the app, not a mockup. SURFACE was sampled from the Downloads
# screen of the debug build in the light theme; HEADLINE is DEFAULT_SEED_COLOR in
# ui/theme/ColorScheme.kt; SUBTITLE and HAIRLINE are the onSurfaceVariant and
# outlineVariant tones that seed produces.
SURFACE = (0xF4, 0xFB, 0xF8)
HEADLINE = (0x0B, 0x5D, 0x57)
SUBTITLE = (0x3F, 0x49, 0x47)
HAIRLINE = (0xBE, 0xC9, 0xC6)

# README cards sit three to a row at 31% width, about 280 px on GitHub, so a 700 px
# card is already more than twice what is shown. A bigger card only costs bytes, and
# a busy capture (a video frame) must still fit the budget without lossy encoding.
CARD_WIDTH = 700
SCREEN_WIDTH = 560
SIDE_MARGIN = (CARD_WIDTH - SCREEN_WIDTH) // 2
TOP_MARGIN = 64
HEADLINE_SIZE = 40
SUBTITLE_SIZE = 23
TEXT_GAP = 12
SCREEN_GAP = 42
BOTTOM_MARGIN = 70
CORNER_RADIUS = 30
MAX_BYTES = 350 * 1024


@dataclass(frozen=True)
class Card:
    name: str
    headline: str
    subtitle: str


CARDS = (
    Card("downloads", "One clean queue", "Videos, playlists, and direct files together"),
    Card("configure", "Pick before grabbing", "A quality preset, or choose formats yourself"),
    Card("formats", "Real format details", "Resolution, container, and size at a glance"),
    Card("spotify", "Spotify playlists", "Pick tracks, then match each one on YouTube"),
    Card("browser", "Browse & grab", "Built-in ad blocking and stream detection"),
    Card("settings", "Clear controls", "Direct paths, clean defaults, no clutter"),
)


@dataclass(frozen=True)
class Layout:
    card_size: tuple
    screen_box: tuple
    headline_y: int
    subtitle_y: int


def layout(raw_size: tuple) -> Layout:
    """Where everything goes for a capture of ``raw_size``. Pure, so it is testable without Pillow."""
    raw_w, raw_h = raw_size
    if raw_w <= 0 or raw_h <= 0:
        raise ValueError(f"capture has no pixels: {raw_size}")
    screen_h = round(raw_h * SCREEN_WIDTH / raw_w)
    headline_y = TOP_MARGIN
    subtitle_y = headline_y + HEADLINE_SIZE + TEXT_GAP
    screen_top = subtitle_y + SUBTITLE_SIZE + SCREEN_GAP
    card_h = screen_top + screen_h + BOTTOM_MARGIN
    return Layout(
        card_size=(CARD_WIDTH, card_h),
        screen_box=(SIDE_MARGIN, screen_top, SIDE_MARGIN + SCREEN_WIDTH, screen_top + screen_h),
        headline_y=headline_y,
        subtitle_y=subtitle_y,
    )


def _font(size: int, weight: int):
    from PIL import ImageFont

    font = ImageFont.truetype(FONT, size)
    font.set_variation_by_axes([weight])
    return font


def _encode(image) -> bytes:
    # Lossless only. A 256-color palette shifted real UI colors (a red badge came out
    # maroon), so a card over budget fails the run instead of being quietly degraded.
    buf = io.BytesIO()
    image.save(buf, format="PNG", optimize=True)
    return buf.getvalue()


def render(card: Card, raw_path: str) -> bytes:
    from PIL import Image, ImageDraw

    with Image.open(raw_path) as source:
        raw = source.convert("RGB")
    plan = layout(raw.size)
    canvas = Image.new("RGB", plan.card_size, SURFACE)
    draw = ImageDraw.Draw(canvas)

    center = CARD_WIDTH // 2
    draw.text((center, plan.headline_y), card.headline, font=_font(HEADLINE_SIZE, 700), fill=HEADLINE, anchor="mt")
    draw.text((center, plan.subtitle_y), card.subtitle, font=_font(SUBTITLE_SIZE, 400), fill=SUBTITLE, anchor="mt")

    left, top, right, bottom = plan.screen_box
    screen = raw.resize((right - left, bottom - top), Image.Resampling.LANCZOS)
    mask = Image.new("L", screen.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, screen.width - 1, screen.height - 1), CORNER_RADIUS, fill=255)
    canvas.paste(screen, (left, top), mask)
    # The hairline sits just outside the capture, so no screen pixel is painted over.
    draw.rounded_rectangle((left - 1, top - 1, right, bottom), CORNER_RADIUS + 1, outline=HAIRLINE, width=1)
    return _encode(canvas)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("names", nargs="*", help="cards to render (default: all)")
    args = parser.parse_args(argv)
    try:
        import PIL  # noqa: F401
    except ImportError:
        print("error: Pillow is not installed (pip install Pillow)", file=sys.stderr)
        return 2

    known = {card.name: card for card in CARDS}
    unknown = [name for name in args.names if name not in known]
    if unknown:
        print(f"error: unknown card(s): {', '.join(unknown)}", file=sys.stderr)
        return 2

    status = 0
    for card in [known[name] for name in args.names] or CARDS:
        raw_path = os.path.join(RAW_DIR, card.name + ".png")
        if not os.path.exists(raw_path):
            print(f"missing capture: {os.path.relpath(raw_path, REPO_ROOT)}", file=sys.stderr)
            status = 1
            continue
        data = render(card, raw_path)
        out_path = os.path.join(OUT_DIR, card.name + ".png")
        with open(out_path, "wb") as handle:
            handle.write(data)
        flag = "" if len(data) <= MAX_BYTES else "  (over budget)"
        print(f"{os.path.relpath(out_path, REPO_ROOT)}: {len(data) // 1024} KB{flag}")
        if len(data) > MAX_BYTES:
            status = 1
    return status


if __name__ == "__main__":
    sys.exit(main())
