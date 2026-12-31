# Testing

Every check we have, the exact command, what a pass proves, and what it doesn't.
Counts are a snapshot of `main` at v2.5.0. `python3 scripts/sync_release_docs.py --count-tests`
prints the current numbers.

A green check is not the same as a working app. When you report a change,
paste the real counts and list what you didn't run.

## Checks that run in CI

CI (`.github/workflows/ci.yml`) runs on every pull request and on pushes to `main`.

| Check | Command | Passes at | Proves | Doesn't prove |
| --- | --- | --- | --- | --- |
| JVM unit tests | `./gradlew :app:testGenericDebugUnitTest` | 1,495 tests | Pure logic: error classification, queue rules, format labels, the Ghost journal, the signer gate. Also source-scan tests that pin an invariant in a file, such as `WebViewTeardownTest` and `SpeedAdvancedTest`. | Compose layout, insets, or real Android behavior. There's no Robolectric. Two symlink tests skip on Windows. |
| Python unit tests | `python3 -m unittest discover -s scripts -p "test_*.py"` | 459 tests, 4 skipped in CI (6 on some hosts) | The Ghost, Spotify, and Audible engines, the release scripts, and the docs sync. | The Chaquopy packaging, or a real network. |
| Lint | `./gradlew :app:lintGenericDebug -PnoSplits -PABI_FILTERS="arm64-v8a;x86_64"` | no errors | Resources compile and no lint error fires. A bad `strings.xml` fails here. | Behavior. Missing translations are switched off on purpose. |
| Debug build | `./gradlew :app:assembleGenericDebug -PnoSplits -PABI_FILTERS="arm64-v8a;x86_64"` | builds | The app compiles and packages for both ABIs. | That it runs. R8 is off in debug. |
| 16 KB ELF alignment | `python3 scripts/check_elf_alignment.py app/build/outputs/apk/generic/debug/*.apk` | clean | Every top-level `lib/arm64-v8a` and `lib/x86_64` library has `LOAD` alignment of at least `0x4000`, which Android 15+ needs on 16 KB-page devices. Needs `readelf` on PATH. | The payloads inside `*.zip.so` files. They're zip archives that `youtubedl-android` unpacks at runtime, and the script skips them. |
| Secret scan | `gitleaks detect --source . --no-git --config .gitleaks.toml` | clean | No known secret pattern in the tree. | That a secret you wrote in a new format is safe. |

On Windows the Python run needs WSL: the Ghost engine tests use `os.pwrite` and
`os.statvfs`, which Windows doesn't have. From PowerShell:
`wsl -d Ubuntu -- bash script.sh`, with the command inside `script.sh`.

## Checks that exist but don't gate a pull request

| Check | Command | Status | Proves | Doesn't prove |
| --- | --- | --- | --- | --- |
| Release docs match the record | `python3 scripts/sync_release_docs.py --check` | Runs inside the Python tests | README, `llms.txt`, and `docs/index.html` name the same version, APK sizes, and certificate as `release-record.json`. | That the prose around those numbers is right. |
| Release guard | `python3 scripts/release_guard.py --tag vX.Y.Z --repo Burry071/sleeve` | CI, on tag pushes only | The tag, `Version.kt`, the `versionCode`, and the release record agree. | Anything about the code. |
| R8 release build | `./gradlew :app:assembleGenericRelease -PnoSplits -PABI_FILTERS="arm64-v8a;x86_64"` | CI, in the tag-only `release` job. **Not on pull requests.** | Minified and shrunk code builds. | That the minified app works. A keep rule can be missing and the build still passes. |
| APK identity | `python3 scripts/apk_gate.py ...` | CI, in the `release` job | Every ABI artifact carries the same package and `versionCode`. | The code inside. |
| APK signing schemes and signer | `apksigner verify --verbose --print-certs` plus `scripts/apk_signer_gate.py` and the Signing Block check | CI, in the `release` job. The parser's unit tests run with the Python suite. | Every APK verifies with APK Signature Scheme v2 and v3, has exactly one signer matching the pinned certificate, and carries no Play dependency-metadata block (`0x504B4453`). The parser accepts both the `Signer #1` lines from apksigner 36 and the `V3.0 Signer` lines from apksigner 37. | That the APK behaves correctly. |
| Store asset check | `python3 fastlane/check_store_assets.py` | Local, not in CI | Fastlane screenshots and feature graphic meet the store image size and ratio limits. | App behavior. |
| `verify.sh` | n/a | A maintainer-local script. **It isn't in the repo and CI doesn't run it.** | n/a | Don't cite it as a check in a pull request. |

The ELF script passes for every top-level library: `libnm3u8dlre.so` (both ABIs)
is `0x4000`-aligned since it was rebuilt from upstream `v0.6.0-beta` via
`.github/workflows/rebuild-nm3u8dlre.yml` with `-Wl,-z,max-page-size=16384`, and
`libmmkv.so` is `0x4000` since MMKV 1.3.14 (PR #115). It runs as a blocking step
in the `build` job of `.github/workflows/ci.yml`, right after the debug APK is
built. Don't add `continue-on-error` or an allowlist to get past it; fix the
library instead.

## Checks only a person with a phone can do

Nothing automated covers these. If your change touches one, say you did or
didn't check it, and on which device and Android version.

- **FFmpeg on arm64.** Download a direct file (Ghost) and an audiobook, then
  check `logcat` for `CANNOT LINK EXECUTABLE`, and for `ffmpeg: metadata
  embedded` from the Ghost file. The JVM tests pin the library path, but only
  a phone proves the linker finds every library. It has been checked on the
  x86_64 emulator, not on an arm64 phone.
- **Insets and the gesture bar.** Whether the last row of General and Settings
  clears the bar, and whether the Downloads empty view waits for a card to
  leave.
- **Share intents.** Share a link from another app, and open one with a
  trailing newline.
- **The browser.** Leave Sniff and Grab and confirm the page stops playing.
- **A signed install.** The update gate only passes on a build signed with the
  release key.

## Before you open a pull request

1. Run the three CI checks above and paste the counts in the PR.
2. If you changed the release record or the version, run
   `python3 scripts/sync_release_docs.py --write`, then `--check`.
3. Fill in the "what I did not run" line in the PR template.
