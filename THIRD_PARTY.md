# Third-party components

Sleeve is a fork of Seal (GPL-3.0) and includes code derived from the projects
below. The combined work is distributed under GPL-3.0 (see LICENSE). This fork
is published as "Sleeve" and is not endorsed by any upstream project.

| Component | Source | License | Used for |
|---|---|---|---|
| Seal | github.com/JunkFood02/Seal | GPL-3.0 | App shell: UI, download flow, database |
| Ghost Downloader | github.com/XiaoYouChR/Ghost-Downloader-3 | GPL-3.0 | Segmented download engine design |
| yt-dlp | github.com/yt-dlp/yt-dlp | Unlicense | Site extraction |
| youtubedl-android | github.com/JunkFood02/youtubedl-android | Apache-2.0 / LGPL-2.1 | yt-dlp runtime on Android |
| gallery-dl | github.com/mikf/gallery-dl | GPL-2.0 | Image/media site extraction |
| N_m3u8DL-RE | github.com/nilaoda/N_m3u8DL-RE | MIT | HLS/DASH engine (`libnm3u8dlre.so`), upstream v0.6.0-beta android-bionic builds, unmodified |
| FFmpeg | ffmpeg.org | LGPL-2.1+ | Merge and metadata (`libffmpeg.so`) |
| Chaquopy | github.com/chaquo/chaquopy | MIT | Embedded Python 3.13 runtime |
| QuickJS-ng | github.com/quickjs-ng/quickjs | MIT | JavaScript runtime for `yt-dlp` (`libqjs.so`) |
| requests | github.com/psf/requests | Apache-2.0 | HTTP for gallery-dl (vendored) |
| urllib3 | github.com/urllib3/urllib3 | MIT | vendored |
| certifi | github.com/certifi/python-certifi | MPL-2.0 | vendored CA bundle |
| idna | github.com/jd/idna | BSD-3-Clause | vendored |
| charset_normalizer | github.com/Ousret/charset_normalizer | MIT | vendored |
| Jetpack Compose / Kotlin | androidx, jetbrains | Apache-2.0 | Android app stack |
| monet | github.com/Kyant0/monet | Apache-2.0 | Dynamic color |
| Space Grotesk | Florian Karsten | SIL OFL 1.1 | Typography |

## Bundled N_m3u8DL-RE binaries

Sleeve ships the upstream executables unmodified, renamed to
`libnm3u8dlre.so` so Android extracts them as executable native payloads.
Both files come from the same upstream release and build pipeline:

| ABI | Upstream asset | SHA-256 |
|---|---|---|
| arm64-v8a | `N_m3u8DL-RE_v0.6.0-beta_android-bionic-arm64_20260629.tar.gz` | `9f1b1c17f6f91b4af41918448eb3d5429ec317b982a0ecd46ac2d116ff1606a2` |
| x86_64 | `N_m3u8DL-RE_v0.6.0-beta_android-bionic-x64_20260629.tar.gz` | `717cd81f9be69cd2687ee60f9643631d5a688d710854d19d1dbe6e4ada5b733d` |

Rebuilt from upstream `v0.6.0-beta` via `.github/workflows/rebuild-nm3u8dlre.yml` with `-Wl,-z,max-page-size=16384`.

Download URL pattern:
`https://github.com/nilaoda/N_m3u8DL-RE/releases/download/v0.6.0-beta/<asset>`.
Update this table whenever either binary is replaced.

## Bundled QuickJS-ng binaries

QuickJS-ng's official release has no Android binaries, so `libqjs.so` is the
`qjs` CLI built from the upstream `v0.19.0` tag sources with Android NDK
`26.1.10909125` and `-Wl,-z,max-page-size=16384` (16 KB page alignment), MIT
license. The exact build command is in [docs/NATIVE_BINARIES.md](docs/NATIVE_BINARIES.md).

| Field | Value |
|---|---|
| Source URL | `https://github.com/quickjs-ng/quickjs/archive/refs/tags/v0.19.0.tar.gz` |
| Source tarball SHA-256 | `99e20b45dc75293abad3a795957de1a5302e16bdbc707c93550aaf20c9891baf` |

| ABI | File | SHA-256 |
|---|---|---|
| arm64-v8a | `app/src/main/jniLibs/arm64-v8a/libqjs.so` | `9f6daeee420bfe16e09f58415191873cee181e5fceef3ca3aa947804ee987ec6` |
| x86_64 | `app/src/main/jniLibs/x86_64/libqjs.so` | `1b3bb2cbccbafb27f81a6632a144434a062a7c8fdbfcfa55215357f1ab7f4533` |

`VENDOR_MANIFEST.json` carries the same per-ABI hashes and Gradle's
`verifyQjsPins` task checks them before `preBuild`. The MIT license text is
bundled at `app/src/main/res/raw/quickjs_license.txt`. Update these hashes
whenever either binary is replaced.
