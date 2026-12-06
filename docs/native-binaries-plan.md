# Native binaries in git (plan only — not done in this PR)

`app/src/main/jniLibs/` currently checks in about 30MB of ABI-specific
binaries (`libnm3u8dlre.so`, `libc++_shared.so`, …). Leaving them in git
keeps builds reproducible today, but it slows clones and makes reviews noisy.

## Recommended follow-up (pick one)

1. **Build-time fetch with pinned SHA-256 (preferred)**
   - Host each ABI artifact on GitHub Releases (or a mirror you control).
   - Record `url + sha256 + version` in `VENDOR_MANIFEST.json` (same pattern as
     the existing yt-dlp payload pin).
   - Add a Gradle task that downloads into `jniLibs` before `preBuild` and
     fails hard on hash mismatch.
   - Delete the binaries from git once CI proves the fetch path.

2. **Git LFS**
   - Track `app/src/main/jniLibs/**/*.so` with LFS.
   - Simpler migration, but every clone still pulls the blobs and CI runners
     need LFS enabled.

Do **not** rewrite history to remove the existing blobs in the same change
that switches the fetch path — land the fetcher first, then remove the
checked-in files in a later PR.
