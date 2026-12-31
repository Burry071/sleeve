# Store images

These files feed the fastlane listing used by F-Droid and IzzyOnDroid.

- `icon.png`: 512x512 app icon.
- `phoneScreenshots/*.png`: phone screenshots. Capture new ones at 1080x2160.
  IzzyOnDroid enforces a 2:1 maximum edge ratio (longest edge at most twice the
  shortest), so 1080x2400 is rejected; 1080x2160 is the target size.
- `featureGraphic.png`: 1024x500. Currently missing from this tree and still
  needs to be added before the IzzyOnDroid / F-Droid submission.

Check the set (or pass new screenshot paths before copying them in):

```bash
python3 fastlane/check_store_assets.py
python3 fastlane/check_store_assets.py path/to/new-screenshot.png
```

Add `--require-feature-graphic` to fail instead of warn while `featureGraphic.png`
is still missing.
