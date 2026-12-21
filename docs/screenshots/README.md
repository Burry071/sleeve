# Screenshots

The six cards in the main README come from real captures of the debug build on
an emulator. `raw/` holds the captures exactly as `adb` took them (recompressed
losslessly, so the pixels are identical). `scripts/render_screenshots.py` turns
each one into the card beside it.

Don't edit a capture or a card by hand. If a screen changes, capture it again.

## What's in the current set

| Card | Screen | Link used |
| --- | --- | --- |
| `downloads.png` | Downloads queue with two finished videos | the two links below |
| `configure.png` | Configure before download | `https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_1MB.mp4` |
| `formats.png` | Format selection | `https://archive.org/details/BigBuckBunny_124` |
| `spotify.png` | Spotify track picker | `https://open.spotify.com/playlist/2fy0lkvMkKB1GLLXBiQVzY` |
| `browser.png` | Browse & grab with one stream found | `https://test-videos.co.uk/bigbuckbunny/mp4-h264`, then the 1 MB link |
| `settings.png` | Settings, scrolled to the end | none |

Captured on the `cashfold_api35` emulator: Pixel 7 profile, 1080×2400 at 420 dpi,
Android 15 (API 35, Google APIs, x86_64), light theme, debug build `2.3.0-debug`.

YouTube answers an emulator with a bot check, so the formats card uses the same
film from archive.org. The bot check is the real error sheet, so don't stage
around it with cookies from a personal account.

## Rules

- One theme for every shot (light), one device, one build.
- No personal accounts, cookies, or private links. Spotify and other links keep
  their canonical form, with no `?si=` or `utm_` parameters.
- Nothing half-loaded: no spinners, toasts, or keyboards in frame.
- No fake frames, mockups, or edited pixels. The renderer only scales the capture
  and rounds its corners.
- Each card stays under 350 KB, losslessly. The script fails instead of dropping
  to a palette, which once turned a red badge maroon.

## Capture

Clean status bar first (Demo Mode). Run these once per session:

```bash
adb shell settings put global sysui_demo_allowed 1
adb shell am broadcast -a com.android.systemui.demo -e command enter
adb shell am broadcast -a com.android.systemui.demo -e command clock -e hhmm 0900
adb shell am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false
adb shell am broadcast -a com.android.systemui.demo -e command notifications -e visible false
adb shell am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e fully true -e mobile show -e level 4 -e datatype none
```

Without `-e fully true` the Wi-Fi icon shows an exclamation mark.

Install the build and capture each screen:

```bash
./gradlew :app:installGenericDebug -PnoSplits -PABI_FILTERS="x86_64"
adb exec-out screencap -p > docs/screenshots/raw/<name>.png
```

In Windows PowerShell, `>` can re-encode binary output and corrupt the PNG. Use
this instead:

```powershell
adb shell screencap -p /sdcard/shot.png
adb pull /sdcard/shot.png docs/screenshots/raw/<name>.png
adb shell rm /sdcard/shot.png
```

Leave Demo Mode when you're done:

```bash
adb shell am broadcast -a com.android.systemui.demo -e command exit
```

## Render

```bash
pip install Pillow
python3 scripts/render_screenshots.py            # all six cards
python3 scripts/render_screenshots.py browser    # one card
```

The headlines and subtitles live in `CARDS` at the top of the script. The colors
are the app's own: the surface sampled from the Downloads screen, and the
headline in `DEFAULT_SEED_COLOR` from `ui/theme/ColorScheme.kt`. The output is
byte-identical for the same inputs and Pillow version.

`scripts/test_render_screenshots.py` checks the layout without Pillow. Its render
tests skip when Pillow isn't installed, which is the case in CI.

## Using the cards elsewhere

The README links them by relative path, for example
`docs/screenshots/downloads.png`. `docs/index.html` is served from `docs/`, so a
page there would use `screenshots/downloads.png`. It doesn't show these cards
today. If it ever does, re-render and commit both in the same PR so they can't
drift.
