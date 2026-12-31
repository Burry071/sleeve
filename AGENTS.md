# Sleeve: guide for contributors and AI agents

Read this before you change anything. It's short on purpose. Every rule below
comes from a bug we already fixed, so none of them are decoration.

| | |
| --- | --- |
| Project | Sleeve, an Android media downloader (GPL-3.0, `com.sleeve.app`) |
| Stack | Kotlin and Jetpack Compose (Material 3 Expressive), Chaquopy Python 3.13, `yt-dlp`, `N_m3u8DL-RE`, FFmpeg 7.1, `gallery-dl` |
| Integration branch | `main` |

**Rule 0: Sleeve is a plain utility.** Paste a link, pick a format, get the
file. No ads, accounts, analytics, telemetry, remote config, or second signing
identity. If a change adds weight the user never asked for, drop it.

**Rule 1: Nothing is done until the real checks pass.** A green build isn't
evidence that the behavior is right. Run the checks in [docs/testing.md](docs/testing.md),
paste the real counts, and say plainly what you didn't run (R8 release build,
a real phone).

## Repo map

| Path | What's in it |
| --- | --- |
| `app/src/main/java/com/sleeve/app/` | The Kotlin app: UI under `ui/`, the queue and engines under `download/`, Python bridges under `pythonbridge/`, helpers under `util/` |
| `app/src/main/python/` | Our Python engines (`sleeve_engine.py`, `sleeve_spotify.py`, `sleeve_audible.py`) and vendored `gallery_dl` |
| `app/src/main/jniLibs/` | Prebuilt native binaries (`libnm3u8dlre.so` and friends). Pins live in [THIRD_PARTY.md](THIRD_PARTY.md) |
| `scripts/` | Release tooling and the Python tests (`test_*.py`) |
| `docs/` | Reader-facing docs, plus `index.html` for GitHub Pages |
| `.github/workflows/` | CI. `ci.yml` runs the checks and the tag-only release |

## Doc index

| File | Read it when |
| --- | --- |
| [docs/architecture.md](docs/architecture.md) | You need to know how a link becomes a file |
| [docs/design.md](docs/design.md) | You're touching UI or user-facing text |
| [docs/testing.md](docs/testing.md) | You need the exact check commands, and what each one doesn't prove |
| [docs/screenshots/README.md](docs/screenshots/README.md) | You're retaking the README screenshots |
| [docs/NATIVE_BINARIES.md](docs/NATIVE_BINARIES.md) | You're touching anything in `jniLibs/` |
| [docs/DEPENDENCY_UPGRADES.md](docs/DEPENDENCY_UPGRADES.md) | You're bumping a dependency |
| [SIGNING.md](SIGNING.md) | You're near the keystore or the signing identity |
| [SECURITY.md](SECURITY.md) | You're touching the network guard, updates, or secrets |
| [RELEASE.md](RELEASE.md) | You're cutting a release |
| [CONTRIBUTING.md](CONTRIBUTING.md) | You're opening a pull request |

## Reality rules

1. **No DRM bypass.** Sleeve fails fast on encrypted streams
   (`StreamClassifier`). Spotify and Audible are metadata only: the audio comes
   from a YouTube match, never from those services.

2. **One source of truth for errors and states.** Don't copy a regex into a
   second screen. `DownloadStateCopy.kt` once carried its own rate-limit regex
   that also matched "not a bot", so a YouTube bot check told people to wait
   when it needed cookies. `DownloadErrorMessages.classify` decides the
   family now. Screens map its answer and never re-match text.

3. **Redact secrets in stored failures.** Never write a URL with its query, a
   cookie, or a header into a journal, a log, or an error message. Ghost's
   failure text once carried the query string of a redirect; it goes through
   `redactUrls` in `GhostHttpTransferEngine.kt` now, and the resume journal
   `.sleeve.meta.json` holds a URL hash, not the URL.

4. **The checks are the definition of done.** `:app:testGenericDebugUnitTest`
   (1,495 JVM tests as of v2.5.0; `python3 scripts/sync_release_docs.py --count-tests`
   prints the current numbers), `:app:lintGenericDebug`, and
   `python3 -m unittest discover -s scripts -p "test_*.py"` (459 Python tests).
   On Windows the Python run needs WSL, because the Ghost engine tests use
   `os.pwrite` and `os.statvfs`. Always list what you didn't run. CI doesn't
   run R8 on pull requests and nothing runs on a phone.

5. **Don't silence native or security gates.** No `continue-on-error`, no
   allowlist, no skipped test to get past `scripts/check_elf_alignment.py` or
   the pins in `UpdateVerifier.kt`. `libnm3u8dlre.so` (both ABIs) is `0x4000`
   since it was rebuilt from upstream `v0.6.0-beta` via
   `.github/workflows/rebuild-nm3u8dlre.yml` with `-Wl,-z,max-page-size=16384`;
   `libmmkv.so` passes at `0x4000` since PR #115; every other top-level library
   is `0x4000`. The script is a blocking step in the `build` job of
   `.github/workflows/ci.yml` since PR #120.
   `ReleaseSignerGateTest` keeps `RELEASE_CERT_SHA256` equal to the newest
   release record. Never edit one without the other.

6. **No made-up values and no silent drops.** An unknown size or duration stays
   blank or is left out; it never shows as `0:00` or `0 MB`. A row the catalogue
   returned with no title or artist and a zero duration is dropped before the
   Spotify picker builds its selection, so it can't ship pre-checked and
   inflate the count (`partitionSelectableTracks`). When we drop rows, say how many.

7. **Settings must reach the code they control.** No dead toggles; v2.3.0
   removed two that did nothing. If a row points somewhere else, link to it.
   A static "In General settings" line is not a link.

8. **Plain-English UI copy.** No "spotDL pattern", no "MP4 container", no raw
   `yt-dlp` stderr above the fold. One summary line and one primary action on
   top; the raw output stays behind `Details`. The word list is in
   [docs/design.md](docs/design.md).

Two more that came from bugs:

- **Pause a WebView before you destroy it.** `SniffBrowserPage` never paused
  the page on dispose; `wv.onPause()` is there now and `WebViewTeardownTest`
  scans for it. Don't use `pauseTimers()`: it's process-wide and would freeze
  the next browser.
- **Run the binary you configure.** Sleeve's own FFmpeg runs (metadata embed,
  `.m4b` export, Spotify tags, N_m3u8DL-RE muxing) had a library path with only
  the FFmpeg package on it. FFmpeg also needs `libc++_shared.so`, `libcrypto.so.3`
  and the `libandroid-*` shims from the Python package, so every run died with
  "CANNOT LINK EXECUTABLE" and the app logged a warning and moved on. A comment
  claimed the libraries were there; nobody had run it. Use `ffmpegLibraryPath()`
  and check `logcat` for a link error after any change to a native path.

## Release and git

- Never push, tag, merge, publish a release, delete a release or its asset, or
  rewrite published history unless the owner asked for that exact action in the
  current conversation.
- Never reuse a version name or version code. Pre-release builds stop at 9:
  `alpha.N`, `beta.N`, `rc.N` with N in `1..9`, and `Version.kt` refuses
  anything else. The full scheme is in [RELEASE.md](RELEASE.md).
- `buildSrc/src/main/kotlin/Version.kt` is the only place a version is written.
  The Gradle literal must match what it computes.
- Use Conventional Commits (`fix:`, `feat:`, `docs:`) and stage files by name.
  No `git add -A`.

## Identity and legal

- Keep the `com.sleeve.app` application id and namespace, the keystore, the
  signing identity, the GPL-3.0 licence, and the Seal copyright headers.
- Signing material (`keystore.jks`, `keystore.properties`, CI secrets) never
  goes into a new file, a log, a commit, or chat output.
- No analytics, telemetry, accounts, remote config, or second signing identity.

## Working rules

- Match the formatting around your edit by hand. Don't run `ktfmtFormat`.
- On every release bump or release-record commit, run
  `python3 scripts/sync_release_docs.py --write`, then `--check`, and commit the
  changes to `README.md`, `llms.txt`, `docs/index.html`, and `docs/sitemap.xml`
  in the same commit. A new record entry needs
  `"tests": {"jvm": N, "python": N}`; `--count-tests` prints the values.
  `release_guard.py` and the Python tests fail when the docs lag the record.
- Docs are for readers. They describe what the code does today. Research notes,
  review reports, and scratch plans stay out of the repo.
- Don't remove FFmpeg 7.1 or N_m3u8DL-RE live DVR. Don't turn off
  `isMinifyEnabled`, `isShrinkResources`, `jniLibs.useLegacyPackaging`, or the
  `specialUse` foreground service type.
