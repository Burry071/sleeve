# Native binaries in git (~29 MB)

`app/src/main/jniLibs/` currently vendors:

| ABI | Files (approx) |
| --- | --- |
| `arm64-v8a` | `libnm3u8dlre.so` (13.8 MB), `libqjs.so` (1.2 MB) |
| `x86_64` | `libnm3u8dlre.so` (13.4 MB), `libqjs.so` (1.3 MB) |

Together they are roughly 29 MB of checked-in ELF blobs. This PR does **not**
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

Sleeve bundles the QuickJS-ng `qjs` CLI (renamed `libqjs.so` so Android extracts it to
`nativeLibraryDir`) for `arm64-v8a` and `x86_64` as a JavaScript runtime for `yt-dlp`'s YouTube
challenge solver. `youtubedl-android` 0.18.0 does not ship a JavaScript runtime, and QuickJS-ng's
official releases have no Android binaries, so the binary is built from the upstream `v0.19.0`
tag sources (MIT license):

- Source URL: `https://github.com/quickjs-ng/quickjs/archive/refs/tags/v0.19.0.tar.gz`
- Source tarball SHA-256: `99e20b45dc75293abad3a795957de1a5302e16bdbc707c93550aaf20c9891baf`
- Built with: Android NDK `26.1.10909125` (`clang`, host `windows-x86_64`), API 24, `-O2 -D_GNU_SOURCE -DQJS_BUILD_LIBC -fPIE -pie -Wl,-z,max-page-size=16384 -Wl,--export-dynamic`, linked against `libdl` and `libm`, stripped with `llvm-strip --strip-unneeded`.
- SHA-256 of `app/src/main/jniLibs/arm64-v8a/libqjs.so`: `9f6daeee420bfe16e09f58415191873cee181e5fceef3ca3aa947804ee987ec6`
- SHA-256 of `app/src/main/jniLibs/x86_64/libqjs.so`: `1b3bb2cbccbafb27f81a6632a144434a062a7c8fdbfcfa55215357f1ab7f4533`
- License text: `app/src/main/res/raw/quickjs_license.txt` (also in `THIRD_PARTY.md`).

The exact clang invocation (run inside the unpacked `quickjs-0.19.0` directory, with
`NDK_BIN` set to `<ndk>/toolchains/llvm/prebuilt/<host>/bin`):

```sh
"$NDK_BIN/clang" --target=aarch64-linux-android24 --sysroot="$NDK_BIN/../sysroot" \
  -O2 -D_GNU_SOURCE -DQJS_BUILD_LIBC -fPIE -pie -Wno-unused-parameter -Wno-sign-compare \
  -Wl,-z,max-page-size=16384 -Wl,--export-dynamic \
  quickjs.c libregexp.c libunicode.c dtoa.c quickjs-libc.c qjs.c gen/repl.c gen/standalone.c \
  -o libqjs.so -ldl -lm
"$NDK_BIN/llvm-strip" --strip-unneeded libqjs.so
```

For `x86_64`, pass `--target=x86_64-linux-android24` instead of `aarch64-linux-android24`.
Both binaries link only `libdl.so`,
`libm.so`, and `libc.so`, have `PIE` enabled, and report `0x4000` on every `LOAD` segment.
They were run on the `api35_16kb` emulator (`PAGE_SIZE = 16384`): `--help` printed
`QuickJS-ng version 0.19.0` with exit code `0`, and `--script <file.js>` exited `0`.

`VENDOR_MANIFEST.json` records the per-ABI hashes under `nativeBinaries` -> `QuickJS-ng` ->
`sha256ByAbi`, and Gradle's `verifyQjsPins` task checks both files before `preBuild`.

At runtime `JsEngineProbe` runs `libqjs.so --help` once per process (3 s timeout, 4,096-character
output cap). Only when the probe reports `Ready` does `JsEngineProbe.qjsPath` return the executable
path; `YtDlpExtractor` and `YtDlpTransferEngine` then pass `--js-runtimes quickjs:<path>` to
`yt-dlp` (at most once per request). When the file is missing or fails the probe, the flag is
omitted so `yt-dlp` behaves as it did before.

## 16 KB page alignment

`scripts/check_elf_alignment.py <apk>` exits 1 when a `lib/arm64-v8a` or `lib/x86_64` library in the
APK has a LOAD segment aligned below `0x4000`. It runs as a blocking step in the `build` job of
`.github/workflows/ci.yml`. `libnm3u8dlre.so` (both ABIs) is now `0x4000`-aligned, rebuilt from
upstream `v0.6.0-beta` via `.github/workflows/rebuild-nm3u8dlre.yml` with
`-Wl,-z,max-page-size=16384`; `libmmkv.so` passes at `0x4000` since MMKV 1.3.14 (PR #115), and
every other top-level library is `0x4000`.
