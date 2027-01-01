# Changelog

What changed in each Sleeve release, newest first. The same notes, for the
version that's current, are on the
[Releases page](https://github.com/Burry071/sleeve/releases). Per-release
store notes live in `fastlane/metadata/android/en-US/changelogs/`.

## v2.5.1 (2027-01-01)

Spotify playlists past the 100-row cap, steadier metadata matching, and live N_m3u8DL-RE progress. From PRs #142-#147.

- **Spotify playlist paging:** playlists resolve through Spotify's Pathfinder `fetchPlaylist` query in 200-row pages, with a persisted-query hash ring that refreshes itself from the web-player bundle when a hash rotates, and falls back to the embed page on `PersistedQueryNotFound`. The anonymous `/v1` fallback is gone, since those calls are what earn the long 429 bans; `/v1` stays only behind user-supplied credentials and the canary fails on any credential-free request to `api.spotify.com`.
- **Spotify embed fetch:** the embed page is memoized per resolve so one track lookup makes a single request, and transient 5xx and 504 responses are retried. The 429 message says how long to wait.
- **Spotify pathfinder canary:** a new `sleeve-spotify-pathfinder` lane checks page 1, hash liveness, and row and album coverage within a 2-request budget, and runs Tuesdays and Fridays at 05:30 UTC under its own `canary: spotify pathfinder` issue prefix.
- **Metadata enrichment:** Deezer queries lead with the title so South Asian and Pakistani catalog songs are not hidden behind an artist prefix, iTunes pins the US storefront and upgrades artwork to 1200px, and an album cache seeded by `/lookup` keeps hits for 30 days and misses for 24 hours. Matching tightens to a 3-second duration tolerance and refuses remix, live, and slowed variants.
- **N_m3u8DL-RE progress and cancel:** real status lines (` 40.2% 249.9MB/621.2MB 1.31MB/s`) are parsed so the card shows bytes, speed, and ETA. A 25-second stall watchdog kills silent non-live transfers and fails over to `yt-dlp`, and Cancel escalates to `destroyForcibly` so cancelled tasks stop downloading.

## v2.5.0 (2026-12-31)

Faster Ghost resume, multi-link share, cleaner music matching, and stricter release signing. From PRs #130-#138.

- **Ghost journal and pause:** the `.sleeve.meta.json` journal is rewritten after about 4 MB of new bytes instead of on a one-second timer, routine journal writes no longer sync the data file (it is synced once before the final rename), and a resume also requires the saved URL hash to match. Pause now keeps the checkpoint for Ghost and `N_m3u8DL-RE`; only Cancel or Delete removes it, and a checkpoint is discarded as soon as a later engine finishes the same download.
- **Share, headers, and detection:** every http or https link in shared text is queued, `HTTPS://` is accepted, and a link wrapped in balanced parentheses is kept whole. HLS and DASH are recognised by file extension, manifest query keys, or Content-Type, so plain files such as `.../dashboard/clip.mp4` stay on Ghost. Captured Referer and Cookie headers can be passed to `yt-dlp` with any `Authorization` or `Proxy-Authorization` line stripped; those two headers are never passed to `yt-dlp` and are masked in logs and tool output.
- **Spotify playlists:** playlists over 100 tracks load up to 1000 tracks from Spotify's playlist API and the public embed pages, and the track picker says "Showing 100 of 150" when a playlist is capped. The v1 playlist read uses `/v1/playlists/{id}/items` with a fallback to the embed page, and an HTTP 429 honours `Retry-After`.
- **ISRC identity:** song rows with an ISRC are pinned through one Deezer lookup (`/track/isrc:{ISRC}`) that fills album, runtime, and cover; the runtime adds a strict 4-second guard in matching, and the bare-ISRC YouTube Music search is gone.
- **YouTube Music rate limits:** Songs search sends a `visitorData` and is paced (a free burst of 3, then 1.2 s plus or minus 0.4 s). A 403 refreshes `visitorData` once; a second 403 or any 429 fails the row as a rate limit with "The site is rate-limiting requests. Wait a moment, then retry." instead of widening to a YouTube search, and three consecutive bot-check or rate-limit failures pause the rest of the playlist. Metadata matching runs at most two songs at a time.
- **Signing and release checks:** release APKs are signed with APK Signature Scheme v2 and v3 by one signer (`CN=Sleeve, O=Burry071`); the tag-only CI release job fails unless `apksigner` reports both schemes, exactly one signer matching the pinned certificate, and no Play dependency-metadata block. Generated release notes now list the certificate fingerprint and a SHA-256 table for every APK.
- **UI and CI:** progress percentages use a dot in every language, and the canary workflow check now requires every `uses:` entry to be pinned to a full 40-character commit SHA.

## v2.4.1

Android 15 16 KB page-size support, bundled QuickJS-ng runtime, Cookie WebView hardening, and Gradle 8.14.4. From PRs #116-#124.

- **16 KB page-size support:** rebuilt `libnm3u8dlre.so` (`arm64-v8a` and `x86_64`) from upstream `v0.6.0-beta` with `0x4000` LOAD alignment, added a blocking CI ELF alignment gate, guarded direct FFmpeg spawn sites (`EngineSupport`, `CatalogArt`, `M4bExport`, `Nm3u8TransferEngine`), and overrode `yt-dlp`'s `--ffmpeg-location` on 16 KB devices so downloads finish with `Metadata could not be embedded; the file was saved` instead of crashing in the linker. Verified on `api35_16kb` (`SIGSEGV=0`, `bsfs=0`).
- **16 KB format & clip fallbacks:** blank-format video downloads pick a single muxed stream (`-f b[ext=mp4]/b`), blank-format audio downloads pick `-f bestaudio/best` regardless of convert-audio setting, and clips/chapter-split are skipped cleanly on 16 KB devices.
- **QuickJS-ng `0.19.0` bundled:** 16 KB-aligned `libqjs.so` wired into `yt-dlp` via `--js-runtimes` with SHA-256 verification on `preBuild`.
- **Cookie WebView & retry fixes:** host allowlist including Google OAuth/consent hosts, disabled JS popups and mixed content, blank profile URL guard, in-place `retryWithCookies`, `"Cookies required"` subtitle, and Downloads bottom padding.
- **Build & CI:** bumped Gradle wrapper to `8.14.4` and scoped `THIRD_PARTY.md` SHA-256 parsing in the canary check.

## v2.4.0-rc.1

A release candidate, published as a GitHub prerelease, so the in-app updater
offers it only on the Pre-release channel. From PR #97, #98 and #101.

- In-app updates now check the signing certificate before any download starts.
  A fork, a debug build, or a build with unreadable signing info stops there.
- A broken QuickJS runtime is reported when every YouTube client fails.
  Sleeve doesn't bundle one, so this does nothing today.
- Ghost no longer puts the query string of a redirect into error text.
- The Sniff and Grab browser pauses the page when you leave it.
- A YouTube bot check now offers **Retry with cookies** as the main button. It
  used to show the rate-limit message and tell you to wait.
- A failed card shows one filled button, not three retry controls.
  **Clear canceled** only appears when a download is actually canceled.
- The "could not fetch" sheet leads with one plain line. The raw `yt-dlp`
  output is behind **Details**.
- `yt-dlp` info requests give their output template an explicit extension, so
  the deprecation warning is gone.
- The Spotify picker drops rows with no title or artist and no duration
  instead of pre-checking them.
- Format cards that looked identical now show the codec and bitrate.
- Settings and General lists clear the gesture bar. Folders read
  `Downloads/Sleeve`.
- FFmpeg runs that Sleeve starts itself now start. Their library path was
  missing `libc++_shared.so` and the other libraries FFmpeg links from the
  Python package, so FFmpeg failed to link and the app logged a warning and
  moved on. This covers the metadata embed after Ghost and N_m3u8DL-RE
  downloads, Audible `.m4b` export, Spotify cover and tag embedding, and
  N_m3u8DL-RE muxing. v2.3.0 has the same bug. yt-dlp's own merges were not
  affected.
- Removed the arm64 `libc++_shared.so` from `jniLibs/`. Nothing loaded it: the
  copy FFmpeg needs comes from the Python package.
- Added `scripts/check_elf_alignment.py`. It isn't a CI step: `libnm3u8dlre.so`
  and `libmmkv.so` still have 4 KB alignment.

## v2.3.0

Playlists, browser and matching fixes.

- Playlists work the same on every site: pick Audio or Video and every song or
  video in the list downloads in that format.
- The in-app browser blocks ads with EasyList and EasyPrivacy, and lists each
  video once in Detected streams.
- Better Spotify matching, including titles like "Song - Remastered".
- Dailymotion works again (`yt-dlp` 2026.12.12).
- Long titles keep the video id in the file name, so two videos never overwrite
  each other.
- A video post opened from the Pictures tab goes to the normal download sheet.
- Removed two settings that did nothing.

## v2.2.2

A fix release. The private-network (SSRF) guard now fails closed: `yt-dlp`
downloads, playlists, cookie runs, custom commands, and `gallery-dl` all go
through the local `GuardProxy`, which checks the resolved addresses and stops
the download if the check cannot run. Proxy credentials are masked in logs and
error messages, and a link opened from another app starts a download only when
it is a single-line `http` or `https` address. The Sniff & Grab address bar and
in-page links accept normal `https` addresses again (a DNS lookup on the UI
thread was rejecting every hostname, and a pasted trailing newline is now
trimmed). Music matching searches the YouTube Music search page, which `yt-dlp`
supports, instead of an unsupported `ytmsearch` key.

## v2.2.1

Refreshes the built-in `yt-dlp` baseline (SHA-256 pinned, so a fresh install
works before any update runs) and moves to FFmpeg 7.1. The `yt-dlp` update check
now waits for the first frame and can never swap the engine under a running
download. The About page shows the installed `yt-dlp` version, and automatic
GitHub update checks are on by default (never in F-Droid builds).

## v2.2.0

Added an in-app stream sniffer, a pre-flight stream classifier with timed live
DVR recording, atomic checkpoint resume with adaptive throttling recovery in
Ghost, and an M3 Expressive UI polish pass.
