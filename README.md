<div align="center">

<img src="app/src/main/res/drawable-nodpi/seal_mascot.png" width="96" alt="Sleeve app icon">

# Sleeve

**Paste a link. Pick a format. Get the file.**

Sleeve downloads video, audio, and images from 1,380+ sites (1,750+ extractors), 270+ image hosts, and direct links on Android 7.0+ (API 24). It's free and GPL-3.0, with no ads, telemetry, or accounts. It started as a fork of [Seal](https://github.com/JunkFood02/Seal) and picks the right engine for each link: Ghost for plain files, N_m3u8DL-RE for HLS and DASH, `yt-dlp` for most sites, `gallery-dl` for image hosts, and a built-in browser for pages with no extractor.

[![Download latest APK](https://img.shields.io/badge/Download-APK-0B5D57?logo=github)](https://github.com/Burry071/sleeve/releases/latest)
[![Release v2.4.1](https://img.shields.io/badge/release-v2.4.1-0B5D57)](https://github.com/Burry071/sleeve/releases/tag/v2.4.1)
[![License: GPL-3.0](https://img.shields.io/github/license/Burry071/sleeve)](LICENSE)
[![Platform: Android API 24+](https://img.shields.io/badge/Android-API%2024%2B-3DDC84)](https://developer.android.com)
[![CI](https://img.shields.io/github/actions/workflow/status/Burry071/sleeve/ci.yml?branch=main&label=build)](https://github.com/Burry071/sleeve/actions/workflows/ci.yml)
[![Downloads](https://img.shields.io/github/downloads/Burry071/sleeve/total?label=downloads&color=3DDC84)](https://github.com/Burry071/sleeve/releases)

[<img src="assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="72">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.sleeve.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FBurry071%2Fsleeve%22%2C%22author%22%3A%22Burry071%22%2C%22name%22%3A%22Sleeve%22%7D)
[<img src="https://raw.githubusercontent.com/RookieEnough/Orion-Store/refs/heads/main/assets/orion-badge.png" alt="Get it on Orion Store" height="72">](https://rookieenough.github.io/Orion-Data/app/?id=sleeve)

</div>

- **8-lane Ghost HTTP engine:** plain files download over up to 8 parallel range connections with a live segment bar, a byte-threshold checkpoint journal, and automatic step-down before `yt-dlp` failover.
- **Built-in sniff browser, gallery-dl, and Spotify/Audible matching:** capture streams on sites with no extractor, pull galleries from 270+ image hosts, and turn playlists or audiobooks into finished files.
- **Verifiable signed builds:** every release APK is signed with the pinned project certificate and published with SHA-256 checksums you can verify with `sha256sum` and `apksigner`.

## How it works

Sleeve peeks at the link, then picks an engine:

```
link ──► check the host (no private addresses)
          ├─ DRM stream ─────────────► stop with a message
          ├─ HLS / DASH manifest ────► N_m3u8DL-RE
          ├─ plain file with ranges ─► Ghost (up to 8 connections) ──fails──► yt-dlp
          └─ anything else ──────────► yt-dlp
image hosts ► gallery-dl lists the files, Ghost saves them
Spotify / Audible ► read the metadata, match it on YouTube, download that match
```

More in [docs/architecture.md](docs/architecture.md).

## Screenshots
<div align="center">
  <img src="docs/screenshots/downloads.png" alt="Downloads queue with two finished Big Buck Bunny videos and the filter chips" width="31%">
  <img src="docs/screenshots/configure.png" alt="Configure before download sheet with Audio, Video, and Playlist modes" width="31%">
  <img src="docs/screenshots/formats.png" alt="Format selection showing resolution, container, and size for each format" width="31%">
</div>
<div align="center">
  <img src="docs/screenshots/spotify.png" alt="Spotify playlist track picker before matching on YouTube" width="31%">
  <img src="docs/screenshots/browser.png" alt="Built-in browser with one stream found and the ad blocker on" width="31%">
  <img src="docs/screenshots/settings.png" alt="Settings screen scrolled to the end, clear of the gesture bar" width="31%">
</div>

<p align="center"><sub>Film still: <em>Big Buck Bunny</em> © Blender Foundation, CC BY 3.0. How these are made: <a href="docs/screenshots/README.md">docs/screenshots/README.md</a>.</sub></p>

## What's New in v2.4.1 & Core Capabilities

Sleeve v2.4.1 (`versionCode 204010400`) bundles `yt-dlp` 2026.12.12, FFmpeg 7.1, and `gallery-dl` 1.32.18, and is backed by 1467 JVM unit tests and 439 Python unit tests.

Notes for this and earlier releases are in [CHANGELOG.md](CHANGELOG.md) and on the [Releases page](https://github.com/Burry071/sleeve/releases).

### Ghost Segmented HTTP Engine & Checkpoint Resume

Ghost splits direct file downloads into up to 8 parallel HTTP range connections and displays each segment live on the download card. When a connection drops or a host rate-limits requests, Ghost preserves progress safely on disk and steps concurrency down automatically before failing over to `yt-dlp`.

- **Live 8-segment visualizer:** Shows per-segment byte progress directly inside Active Downloads.
- **Atomic checkpoint journal (`.sleeve.meta.json`):** Writes segment offsets via temp-file replace. The file holds a hash of the URL, the `ETag` or `Last-Modified` validator, the length, and the segment offsets, and no headers, cookies, or URL query strings.
- **Strict resume validation:** Resumes partial files only when `Content-Length` and a strong `ETag` (weak `W/` tags rejected) or `Last-Modified` header match the current probe, preventing corrupted merges.
- **Connection step-down:** After HTTP 429, HTTP 503, or throttling, Ghost drops from 8 to 4, 2, then 1 connection, and hands the download to `yt-dlp` if a single connection still fails.
- **7-day startup orphan sweeper:** Cleans stale `.parts-*` and `.sleeve.meta.json` files older than 7 days on startup with canonical-path symlink checks.

### Pre-Flight Stream Classifier, Multi-Track Audio & Timed Live DVR

Before starting an unknown link, `StreamClassifier` runs a bounded 1 KB HTTP range peek to detect the real media type. Progressive files route straight to Ghost, HLS/DASH manifests route to bundled `N_m3u8DL-RE`, DRM streams fail fast with a clear message, and slow-host timeouts fall back to `yt-dlp`.

- **SSRF & DRM fail-fast:** Rejects private, loopback, and link-local hosts before downloading, and stops immediately on encrypted Widevine/PlayReady/FairPlay manifests.
- **Multi-track muxing:** `N_m3u8DL-RE` supports keeping all audio tracks (`-sv best -sa all`) with automatic `.mp4` or `.mkv` muxing through bundled FFmpeg.
- **Timed live DVR:** Record live HLS/DASH broadcasts with `--live-record-limit` presets (`30m`, `1h`, or `2h`).
- **Free-space safety guard:** Blocks or pauses downloads when free storage drops below `500 MB`.

### In-App "Sniff & Grab" Mini-Browser

Open public pages directly inside Sleeve from the Top App Bar globe icon or Navigation Drawer to capture public, unencrypted video and audio streams (HLS, DASH, MP4, audio) on sites without a dedicated extractor. The WebView stays isolated and releases its memory when closed.

- **Strict navigation & SSRF guard:** Allows `http` and `https` schemes only and blocks private-network subresources.
- **Built-in Shield ad-blocker:** Filters ad and tracker requests during browsing.
- **Ranked `Detected streams` sheet:** Surfaces the primary media stream at the top and collapses small clips or pre-rolls under `Other detected files`, with one-tap handoff to Ghost or `N_m3u8DL-RE`.
- **In-memory-only `SessionHeaderVault`:** Keeps the `Cookie`, `Authorization`, and `Proxy-Authorization` headers captured while sniffing in a bounded per-task memory vault, sends them only to the same origin, and evicts them when the task ends. They are never written to disk, the saved task list, or logs.
- **Explicit WebView teardown:** Stops loading, clears history, pauses the page, and destroys the WebView on screen exit.

### Material 3 Expressive UI, Playlists & Galleries

Sleeve organizes active, queued, completed, playlist, and canceled items in a single queue with urgency-first sorting and direct recovery controls. Alongside the 1,380+ sites (1,750+ extractors) that `yt-dlp` covers, embedded `gallery-dl` and Spotify/Audible matchers cover image hosts, playlists, and audiobooks.

- **Queue ergonomics:** Top App Bar Mini-Browser button leaves one floating Download FAB; filter chips run `All | Downloading | Finished | Playlist | Canceled` with live counts and auto-scroll.
- **Urgency sorting & bulk actions:** `All` sorts `Active -> Needs Action -> Finished -> Canceled`; `Canceled` adds `Clear canceled` and `Retry all`; `Playlist` adds `Clear inactive` with cleaner `Unmatched`, `Review`, and `Retry` controls.
- **Readable fallbacks & errors:** Unfetched or failed URLs show clean host/path titles and 1-line error summaries with tap-to-inspect details.
- **Spotify & Audible matching:** Reads public metadata, ranks YouTube matches by title, artist, duration, and remix/live penalties, and muxes matched Audible chapters into one `.m4b` file with chapter markers.
- **Image galleries:** Embedded `gallery-dl` covers Instagram, Reddit, Pixiv, Imgur, and 270+ image hosts, including anonymous resolution for most public Reddit and Instagram posts.

## Sleeve vs. Seal vs. YTDLnis

All three apps are free, GPL-3.0 Android downloaders built around `yt-dlp` with strictly non-DRM policies. The table below compares shipping capabilities across Sleeve v2.4.1, [Seal](https://github.com/JunkFood02/Seal) (1.13.1), and [YTDLnis](https://github.com/deniscerri/ytdlnis).

| Capability | Sleeve (v2.4.1) | Seal | YTDLnis |
| --- | --- | --- | --- |
| Segmented HTTP & Live Chunk Bar | Yes (Ghost 8-connection engine, live 8-segment bar, `8 -> 4 -> 2 -> 1` step-down) | Optional `aria2c` (no live segment bar) | Optional `aria2c` (no live segment bar) |
| HLS/DASH Multi-Track & Live DVR | Yes (bundled `N_m3u8DL-RE`: `-sv best -sa all`, `.mp4`/`.mkv`, timed live DVR) | Via `yt-dlp` / FFmpeg | Via `yt-dlp` / FFmpeg |
| Built-in Stream Sniffer | Yes (Sniff & Grab WebView, Shield ad-blocker, ranked stream sheet) | No | No (in-app browser is for login/cookies) |
| Image Galleries | Yes (embedded `gallery-dl`, 270+ hosts, anonymous Reddit/Instagram) | No (`yt-dlp` only) | No (`yt-dlp` only) |
| Spotify & Audible Matching | Yes (public metadata, ranked YouTube match, single `.m4b` chapter mux) | No | No |
| Atomic Checkpoint Resume | Yes (`.sleeve.meta.json` with strong `ETag`/`Last-Modified` + `Content-Length` check) | `yt-dlp` `.part` resume | `yt-dlp` / `aria2c` `.part` resume |
| DRM Policy | Strictly non-DRM (fails fast on DRM) | Strictly non-DRM | Strictly non-DRM |
| License | GPL-3.0 | GPL-3.0 | GPL-3.0 |

## Install & Verify v2.4.1

Sleeve ships three signed APKs per release carrying identical `versionCode` (`204010400` in v2.4.1) and the same signing certificate (`CN=Sleeve, O=Burry071`), so switching between APKs never triggers an Android downgrade error. Only install builds from GitHub Releases, Obtainium, or Orion Store.

### Download Options

- **GitHub Releases (recommended):** [v2.4.1 Release Page](https://github.com/Burry071/sleeve/releases/tag/v2.4.1)
  - Most phones (`arm64-v8a`): [`Sleeve-arm64-release.apk`](https://github.com/Burry071/sleeve/releases/download/v2.4.1/Sleeve-arm64-release.apk) (default) — 84.9 MB, SHA-256 `d4c23aa64dcf7f59f5c70fc5bff7ecb9134bf8ef602160f961c360596b4a0fd4`
  - `x86_64` devices and emulators: [`Sleeve-x86_64-release.apk`](https://github.com/Burry071/sleeve/releases/download/v2.4.1/Sleeve-x86_64-release.apk) — 88.3 MB, SHA-256 `b7ced1cd058f40f398dd12829b2badc72cc7a0f207002fcf2808c522db3f43af`
  - Universal (`arm64-v8a` + `x86_64`): [`Sleeve-generic-release.apk`](https://github.com/Burry071/sleeve/releases/download/v2.4.1/Sleeve-generic-release.apk) — 154.7 MB, SHA-256 `8b429881884dc708cdefec6c2ab22941c4ae2fdc1a87695a4f56ca7772d00627`
  - Checksums: [`SHA256SUMS`](https://github.com/Burry071/sleeve/releases/download/v2.4.1/SHA256SUMS)
- **Obtainium:** [Add Sleeve to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.sleeve.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FBurry071%2Fsleeve%22%2C%22author%22%3A%22Burry071%22%2C%22name%22%3A%22Sleeve%22%7D)
- **Orion Store:** [Sleeve on Orion Store](https://rookieenough.github.io/Orion-Data/app/?id=sleeve)

**Why the APKs are big.** Each one carries its own tools: FFmpeg, `N_m3u8DL-RE`, `aria2c`, a `yt-dlp` runtime with its own Python 3.12, and a second Python 3.13 (through Chaquopy) for `gallery-dl` and the Ghost, Spotify, and Audible engines. The universal APK holds both ABIs, so it is roughly twice the size of one ABI's build. Pick the one for your phone.

### Cryptographic Verification

Verify any downloaded APK against the release `SHA256SUMS` file and the permanent project signing certificate:

```bash
sha256sum -c SHA256SUMS --ignore-missing

apksigner verify --print-certs Sleeve-arm64-release.apk
# Signer #1 certificate DN: CN=Sleeve, O=Burry071
# Signer #1 certificate SHA-256 digest:
# 2d5fd54b83c2b24d5fc267b8d082c936c44fd113db4267eb1c2f573a36adcad3
```

You can also run the repository's read-only release verifier to check the live GitHub asset metadata, byte range response, APK header, and recorded `versionCode` (add `--download ./apk-out` to also download and inspect the APK locally):

```bash
python3 scripts/verify_release.py --channel auto --expect-tag v2.4.1
```

### Security, Provenance & Project Docs

- [SECURITY.md](SECURITY.md): Threat model, SSRF rules, in-app update verification, and private vulnerability reporting.
- [SIGNING.md](SIGNING.md): Signing identity, local keystore setup, and CI release-signing rules.
- [VENDOR_MANIFEST.json](VENDOR_MANIFEST.json): Exact versions of bundled Python packages, `yt-dlp`, FFmpeg, and `N_m3u8DL-RE`.
- [THIRD_PARTY.md](THIRD_PARTY.md): Full license table and SHA-256 pins for upstream `N_m3u8DL-RE` binaries.
- [CONTRIBUTING.md](CONTRIBUTING.md): Build setup, coding conventions, and pull request guidelines.
- [AGENTS.md](AGENTS.md): The rules for contributors and AI agents, each tied to a bug we fixed.
- [docs/architecture.md](docs/architecture.md): How a link becomes a file, where state lives, and the network guard.
- [docs/design.md](docs/design.md): UI rules and the copy voice.
- [docs/testing.md](docs/testing.md): Every check, its command, and what it doesn't prove.
- [CHANGELOG.md](CHANGELOG.md): What changed in each release.
- **Automated verification:** `1467` JVM unit tests (`./gradlew :app:testGenericDebugUnitTest`) and `439` Python unit tests (`python3 -m unittest discover -s scripts -p "test_*.py"`).

## FAQ

**1. What is Sleeve and how is it different from Seal and YTDLnis?**
Sleeve is a GPL-3.0 Android 7.0+ fork of Seal that keeps Seal's `yt-dlp` workflow and adds five engines: Ghost 8-connection segmented HTTP with live segment progress and checkpoint resume, `N_m3u8DL-RE` for multi-track HLS/DASH and timed live DVR, a Sniff & Grab mini-browser, embedded `gallery-dl` for 270+ image hosts, and Spotify/Audible `.m4b` matching.

**2. How do I verify that a Sleeve APK is authentic?**
Download from GitHub Releases, Obtainium, or Orion Store, check the file hash against the release's `SHA256SUMS` asset, and run `apksigner verify --print-certs`. Every official Sleeve release is signed with `CN=Sleeve, O=Burry071` and certificate SHA-256 `2d5fd54b83c2b24d5fc267b8d082c936c44fd113db4267eb1c2f573a36adcad3`.

**3. How does Ghost resume interrupted downloads without corrupting files?**
Ghost writes segment offsets atomically to `.sleeve.meta.json` (storing no headers, cookies, or URL query strings). On resume, it verifies that `Content-Length` and a strong `ETag` or `Last-Modified` value match the server response; if they differ, Ghost restarts cleanly instead of stitching mismatched bytes.

**4. Can Sleeve grab streams from websites that yt-dlp does not support?**
Yes, for public, unencrypted streams. Open the page in Sleeve's Sniff & Grab mini-browser (Top App Bar globe icon) and start playback. Sleeve filters ads with Shield, ranks detected HLS, DASH, MP4, and audio streams in the `Detected streams` sheet, and hands the selected URL to Ghost or `N_m3u8DL-RE` while keeping any session headers strictly in memory.

**5. Does Sleeve support DRM-protected services like Netflix, Disney+, or Widevine?**
No. DRM-protected content is unsupported by design, and `StreamClassifier` fails fast when it detects encrypted DRM manifests. Sleeve will not add DRM decryption or key extraction.

**6. How does Sleeve download Spotify playlists and Audible audiobooks?**
Sleeve reads public track or chapter metadata, ranks matching audio streams on YouTube using title, artist, duration, and live/remix penalties, and downloads the best match. Matched Audible chapters are muxed into a single `.m4b` file with chapter markers, and match strictness is configurable in Settings.

## Build from Source

Requirements: JDK 21, Android SDK (`compileSdk 35`), and Python 3.13 for Chaquopy.

```bash
./gradlew :app:assembleGenericDebug -PnoSplits -PABI_FILTERS="arm64-v8a;x86_64"
./gradlew :app:testGenericDebugUnitTest
python3 -m unittest discover -s scripts -p "test_*.py"
```

Release builds sign automatically when `keystore.properties` is present at the repo root (see [SIGNING.md](SIGNING.md)).

## License & Credits

Sleeve is licensed under [GPL-3.0](LICENSE). It builds on [Seal](https://github.com/JunkFood02/Seal) (GPL-3.0), [Ghost Downloader](https://github.com/XiaoYouChR/Ghost-Downloader-3) (GPL-3.0), [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense), [gallery-dl](https://github.com/mikf/gallery-dl) (GPL-2.0), [N_m3u8DL-RE](https://github.com/nilaoda/N_m3u8DL-RE) (MIT), and FFmpeg (LGPL-2.1+). See [THIRD_PARTY.md](THIRD_PARTY.md) for full notices. Sleeve is an independent project and is not endorsed by any upstream project.
