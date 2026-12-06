# Native binaries in git (~30 MB)

`app/src/main/jniLibs/` currently vendors:

| ABI | Files (approx) |
| --- | --- |
| `arm64-v8a` | `libnm3u8dlre.so`, `libc++_shared.so` |
| `x86_64` | `libnm3u8dlre.so` |

Together they are roughly 30 MB of checked-in ELF blobs. This PR does **not**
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
