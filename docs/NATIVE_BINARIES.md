# Native binaries in git (~26 MB)

`app/src/main/jniLibs/` currently vendors:

| ABI | Files (approx) |
| --- | --- |
| `arm64-v8a` | `libnm3u8dlre.so` |
| `x86_64` | `libnm3u8dlre.so` |

Together they are roughly 26 MB of checked-in ELF blobs. This PR does **not**
move or rewrite them (history and clone cost stay as they are). Recommended
follow-up, in order of preference:

## Option A — Fetch at build time with pinned SHA-256 (preferred)

1. Host each `.so` (or a per-ABI zip) on a release asset or immutable CDN URL.
2. Record `url`, `sha256`, and ABI in `VENDOR_MANIFEST.json` next to the existing
   `yt-dlp` pin.
3. Add a Gradle task (same pattern as `verifyYtdlpPayload` /
   `scripts/vendor_ytdlp.py`) that downloads into
   `app/src/main/jniLibs/<abi>/` before `preBuild` when the digest mismatches.
4. Keep the files in `.gitignore` (or only commit a tiny stub) so clones stay
   small; CI and local builds still get bit-identical natives.

Pros: reproducible, no Git LFS required, matches how Sleeve already pins
`yt-dlp`. Cons: first build needs network once.

## Option B — Git LFS

Track `app/src/main/jniLibs/**/*.so` with Git LFS and migrate existing blobs
with `git lfs migrate`. Pros: simple developer UX. Cons: every host (GitHub,
mirrors, CI images, Obtainium builders) must speak LFS; history rewrite or
duplicate storage until old blobs age out.

## Option C — Leave as-is

Accept the clone tax until A or B lands. Do not strip ABIs from the APK without
updating `ABI_FILTERS` / Chaquopy / release matrix together.

## Out of scope for the hardening PR

- No `git filter-repo` / LFS migrate here (would rewrite history).
- No ABI set changes (would break existing update channels and emulator CI).
## Why there is no `libc++_shared.so` here

An arm64-only `libc++_shared.so` (NDK r28, unstripped) used to sit beside `libnm3u8dlre.so`. It was
removed because nothing loads it:

- `libnm3u8dlre.so` has no `libc++_shared.so` in its `DT_NEEDED` (`readelf -d`: `libdl`, `libz`,
  `liblog`, `libm`, `libc`), on both ABIs.
- The only shipped library that needs it, `libaria2c.so`, runs as a child process whose search path
  is youtubedl-android's extracted `usr/lib` directories (`LD_LIBRARY_PATH`), never the app's
  native library directory. The aria2c and python payloads (`libaria2c.zip.so`,
  `libpython.zip.so`) each carry their own `usr/lib/libc++_shared.so` for arm64-v8a and x86_64.
- x86_64 never had a copy and runs the same way.
- FFmpeg is the same: `librubberband.so` in the FFmpeg package needs `libc++_shared.so`, and the
  linker finds it through `LD_LIBRARY_PATH`, never `jniLibs/`. When Sleeve starts FFmpeg itself,
  `ffmpegLibraryPath()` puts the FFmpeg package's `usr/lib` first and the Python package's second.
  The Python package also supplies `libcrypto.so.3`, `libexpat.so.1` and the `libandroid-*` shims
  that FFmpeg links.

## `libqjs.so`

The app does not bundle `libqjs.so` (no QuickJS binary is in `jniLibs/` or in the
youtubedl-android 0.18.0 archives). `JsEngineProbe` runs `libqjs.so --help` once per process if the
file is ever present in the native library directory. A missing file is "not bundled" and is never
reported; a file that cannot run is reported when a YouTube read fails.

## 16 KB page alignment

`scripts/check_elf_alignment.py <apk>` exits 1 when a `lib/arm64-v8a` or `lib/x86_64` library in the
APK has a LOAD segment aligned below `0x4000`. It is not a CI step yet. Today `libnm3u8dlre.so`
(both ABIs) and `libmmkv.so` (from the MMKV dependency) have LOAD alignment `0x1000` and fail it.
`libnm3u8dlre.so` has to be rebuilt with `-Wl,-z,max-page-size=16384`; `libmmkv.so` needs a
dependency release built for 16 KB pages. Add the script to the `build` job once both pass.
