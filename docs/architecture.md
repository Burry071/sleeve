# Architecture

How a link becomes a file, where the state lives, and the guards in the way.
Class names are real; grep for them.

## The path of one download

```
Compose UI
  DownloadDialogViewModel   reads the link (yt-dlp, gallery-dl, Spotify, Audible)
        |
        v
  DownloaderV2.enqueue ----> TaskStore (the queue and its state)
                                   |
                  DownloadService  |  keeps the process alive (foreground service)
                                   v
                              TaskWorker
                                   |
                  StreamClassifier (1 KB range peek, SSRF check)
                                   |
     +-----------------+-----------+-------------+------------------+
     | DRM             | HLS / DASH  | plain file  | anything else    |
     | fail with a     | manifest    | with ranges |                  |
     | message         |             |             |                  |
     |                 v             v             v                  |
     |          N_m3u8DL-RE      Ghost        yt-dlp  <--------------+
     |                           (8 connections)  ^
     |                              | on failure  |
     |                              +-------------+
```

1. **The UI.** `DownloadDialogViewModel` resolves the link into a choice
   (formats, a playlist, a Spotify track list) and posts an action. Nothing in
   the UI touches an engine.
2. **The service.** `DownloadService` is a foreground service with type
   `specialUse`. It owns the notification and a wake lock so Android keeps the
   process alive. It doesn't move bytes.
3. **The worker.** `TaskWorker` runs on `Dispatchers.IO`. It classifies the
   link, then walks `TransferLadder`:
   1. `Nm3u8TransferEngine` takes HLS and DASH manifests. If it claims the job,
      the ladder ends there, success or not. It shares `ManifestDetection`, and
      a paused run keeps its scratch work dir.
   2. `GhostHttpTransferEngine` takes plain files that support ranges, through
      `sleeve_engine.py` in Chaquopy. Its `.sleeve.meta.json` journal is
      rewritten after about 4 MB of new bytes (not on a timer), routine
      journal writes do not fsync the data file (it is synced once before the
      final rename and once before a checkpoint is preserved), and a resume
      requires the saved `urlHash` to match the URL. Manifest candidates come
      from `ManifestDetection` (extension, manifest query keys, Content-Type),
      not substring matching. If Ghost fails, the ladder hands the job to
      `yt-dlp`, unless the failure is an SSRF block or a DNS miss (see below).
   3. `YtDlpTransferEngine` takes everything else, and it's the last rung.

   Pause stops the active rung and keeps its on-disk checkpoint (`.parts-*`
   and `.sleeve.meta.json` for Ghost, the scratch work dir for
   `N_m3u8DL-RE`); Cancel deletes it. When Ghost fails and a later rung
   (`yt-dlp`) succeeds, `TransferLadder` discards Ghost's kept checkpoint
   (`discardOnSupersededSuccess`), and deleting a task removes preserved Ghost
   and N_m3u8DL-RE artifacts. The 7-day startup sweeper still cleans orphans.
4. **Extraction.** `YtDlpExtractor` builds the `yt-dlp` requests that read
   titles and formats. YouTube walks a ladder of player clients
   (`extractionLadder`). Every `-o` template ends in `.%(ext)s`.
5. **Images.** `gallery-dl` runs inside Chaquopy through `GalleryBridge` and
   lists the image URLs. Ghost saves the files.
6. **FFmpeg 7.1.** It comes from the `youtubedl-android` package. `yt-dlp` and
   `N_m3u8DL-RE` use it to merge and mux, and Sleeve calls it directly to embed
   metadata (`EngineSupport.embedMetadataWithFfmpeg`) and to build `.m4b` files
   (`M4bExport`).
7. **Spotify and Audible.** Sleeve reads Spotify's public embed page, takes
   the anonymous session token from that same page, and calls
   `api.spotify.com/v1/playlists/{id}/items` (legacy `tracks` replies are
   accepted; a 403 or 404 falls back to the embed page). Playlists past 100
   rows are completed from `spclient` `playlist/v2` track ids plus 4-worker
   `embed/track` fetches, up to 1000 tracks, and the ordered track-id list is
   cached for 30 days in the app cache dir. Each row goes through
   `MetadataEnricher`: when a row has an ISRC, one Deezer
   `https://api.deezer.com/track/isrc:{ISRC}` lookup (fail-open) fills album,
   runtime, and cover. YouTube Music Songs search sends a `visitorData`
   bootstrapped from `music.youtube.com` (in memory only) and is paced: a free
   burst of 3, then 1.2 s plus or minus 0.4 s jitter. A 403 refreshes
   `visitorData` once; a second 403 or a 429 returns a `rate_limited` reply,
   the row fails with `ErrorReason.RATE_LIMIT` without widening to the
   `yt-dlp` YouTube leg, and `BatchCircuitBreaker` pauses the remaining batch
   after three consecutive bot-check or rate-limit failures. Metadata
   matching runs at most 2 songs at a time (`METADATA_MATCH_CONCURRENCY`). The
   ranker scores title, artist, and duration with live and remix penalties and
   rejects a candidate more than 4 s away from `deezerDurationMs`; the winner
   downloads through the same ladder. Nothing comes from Spotify or Audible
   themselves.

## Two Pythons, on purpose

- **Chaquopy, Python 3.13.** Runs our engines and `gallery-dl`. Every call goes
  through `ChaquopyGateway`, so no `PyObject` leaves a bridge.
- **`youtubedl-android`, Python 3.12.** Runs `yt-dlp` as a child process.
  That's why a stuck `yt-dlp` can be killed on cancel without taking the app
  down.

The duplicate runtime costs about 12 MiB of APK. Dropping it would put
`yt-dlp` in the app process, which loses the kill-on-cancel. We haven't done
that. The APK also carries FFmpeg, `N_m3u8DL-RE`, and `aria2c`, which is why
it's large. See [NATIVE_BINARIES.md](NATIVE_BINARIES.md).

## Where state lives

| State | Owner | Notes |
| --- | --- | --- |
| The queue (`Task` and its `Task.State`) | `TaskStore`, a `SnapshotStateMap` | Compose reads it through `DownloaderV2.getTaskStateMap()`. Changes are serialised under `stateLock`. |
| The queue across a restart | MMKV, through `PreferenceUtil` | `TaskStore` writes a debounced backup and caps finished items. After a restore the failure's throwable is blank, so persisted reasons (`ErrorReason`) carry the meaning. |
| Settings | MMKV, through `PreferenceUtil` | A transfer reads a `DownloadSettingsSnapshot` taken when the task enters the ladder, never live preferences. |
| Ghost resume | `.sleeve.meta.json` beside the file | A URL hash, a validator, a length, and segment offsets. Journal rewritten every ~4 MB, the URL hash is checked on resume, and the checkpoint is kept on Pause and removed on Cancel, finish, superseded success, or task delete. No headers, cookies, or query strings. |
| Sniffed session headers | `SessionHeaderVault`, in memory | Never written to disk, to the saved task list, or to a log. |
| Playlist track ids | `<app cache>/sleeve-playlist-uris/<playlistId>.json` | 30-day TTL. Ordered Spotify track ids only, no secrets or cookies. |

## The SSRF guard

Sleeve refuses to fetch private, loopback, and link-local addresses.

- `StreamClassifier` and `checkRemoteUrl` check the host before anything is
  fetched. Ghost pins the addresses that passed.
- `yt-dlp`, `aria2c`, `N_m3u8DL-RE`, and `gallery-dl` can't pin DNS, so a host
  could pass the check and then resolve to `127.0.0.1` on the tool's own
  lookup. They go through `GuardProxy`, a loopback proxy that does the lookup itself, checks
  every address, and dials only the ones that passed. It uses credentials so
  other apps on the phone can't relay through it.
- The guard fails closed: if the check can't run, the download stops.
- `GuardProxy` masks `Authorization:` and `Proxy-Authorization:` header values
  in everything the tools print. `yt-dlp` is only handed captured Referer and
  Cookie headers, with any credential header line stripped, never
  `Authorization`.
- That's also why the ladder won't retry a Ghost SSRF block or DNS miss in
  `yt-dlp`. Its lookup isn't pinned.

More in [SECURITY.md](../SECURITY.md).

## `JsEngineProbe` and the bundled QuickJS runtime

Sleeve bundles `libqjs.so` (the QuickJS-ng `qjs` CLI) in `jniLibs/` for
`arm64-v8a` and `x86_64` (provenance and build command in
[docs/NATIVE_BINARIES.md](NATIVE_BINARIES.md)). `JsEngineProbe` runs
`libqjs.so --help` once per process (3 s timeout, 4,096-character cap) and
caches the result.

Only when the probe reports `Ready` does `JsEngineProbe.qjsPath` return the
binary's path. `YtDlpExtractor` (video/playlist info builders) and
`YtDlpTransferEngine` then pass `--js-runtimes quickjs:<path>` to `yt-dlp`, at
most once per request, so YouTube's signature and `n` challenge have a
JavaScript solver. When the runtime is missing or not `Ready`, `qjsPath` is
null and the flag is omitted, leaving `yt-dlp` on its previous behavior.

When every YouTube client still fails, `YtDlpExtractor` asks `JsEngineProbe`
whether `libqjs.so` is present but broken (`brokenReason`), so we don't blame
`yt-dlp` for a runtime fault. A missing file stays silent.

## Updates

`UpdateVerifier` blocks an in-app update unless the running build is signed
with the pinned release certificate (`RELEASE_CERT_SHA256`), and it runs before
any bytes download. Debug builds, forks, and builds with unreadable signing
info stop there. Details are in [SIGNING.md](../SIGNING.md).

Release APKs are signed with APK Signature Scheme v2 and v3 by one signer
(`CN=Sleeve, O=Burry071`). The tag-only CI release job fails unless
`apksigner` reports both schemes, exactly one signer matching the pinned
certificate, and no Play dependency-metadata block in the APK Signing Block,
and the generated release notes list the certificate fingerprint and a SHA-256
table for every APK.
