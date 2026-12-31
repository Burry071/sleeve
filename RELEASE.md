# Release Safety

Repo: `Burry071/sleeve`. Application ID: `com.sleeve.app` (debug variant appends `.debug`).

The rules below are also embedded as a comment block at the top of
`.github/workflows/ci.yml`. Treat them as mandatory for every manual and
automated release.

## Rules

1. never delete a published GitHub release or its APK asset as part of routine development;
   - Operational meaning: a shipped release and its asset stay in place; fixes ship as a new release.
2. never reuse a published version name or version code;
   - Operational meaning: once a name/code has been distributed, it is permanently spent.
3. every new release's version code must be greater than every previously distributed build, including other channels;
   - Operational meaning: compare against the highest code ever distributed, not just the last stable.
4. preserve application ID and signing identity;
   - Operational meaning: keep `com.sleeve.app` and the existing keystore; changing either breaks updates.
5. verify final APK exists, non-empty, installs, expected package metadata;
   - Operational meaning: inspect the produced APK, do not assume the build step succeeded.
6. verify GitHub release asset URL returns success and supports expected download behavior;
   - Operational meaning: the asset URL must actually serve bytes, including redirect and range handling.
7. verify Orion Store can discover and fetch the exact new release asset;
   - Operational meaning: the Orion entry must resolve to this specific asset, not an older one.
8. never publish before Orion distribution compatibility has been checked;
   - Operational meaning: Orion compatibility is validated before the release goes public, not after.
9. never allow Orion to select a deleted/stale/unavailable release;
   - Operational meaning: Orion must never be able to point at a release or asset that no longer resolves.
10. retain the previous working release as a recovery option;
    - Operational meaning: the last known-good release remains published and downloadable.
11. record version, version code, commit, every published artifact's APK SHA-256, signing certificate fingerprint, asset URL;
    - Operational meaning: every release has a durable record sufficient to audit and re-verify it.
12. do not claim a release successful until the actual distribution path is verified.
    - Operational meaning: success means an end-to-end fetch through the real distribution path.

## Version naming and numbering

Version names are `X.Y.Z`, `X.Y.Z-alpha.N`, `X.Y.Z-beta.N` or `X.Y.Z-rc.N`. The
tag is the name with a `v` prefix, and `currentVersion` in
`buildSrc/src/main/kotlin/Version.kt` is the only place either is written.

- **Hard cap on N.** A pre-release line stops at **9**: `alpha.1`–`alpha.9`,
  `beta.1`–`beta.9`, `rc.1`–`rc.9`. `Version.kt` refuses to construct anything
  outside `1..9`, and `scripts/release_guard.py` rejects such a `currentVersion`
  before CI builds. If a line reaches 9, cut the next version instead of
  shipping a tenth build.
- **For any stable after 2.1.0**, drop the pre-release suffixes and pick the digit by the change
  that is shipping:
  - **PATCH** (`2.1.1`) — a fix with no new behaviour to configure.
  - **MINOR** (`2.2.0`) — a backward-compatible feature.
  - **MAJOR** (`3.0.0`) — a change that breaks something a user relies on
    (settings, storage format, update path).
- **Never** ship a pre-release build of a version that already went stable, and
  never reuse a version name or code that was ever distributed — rule 2.
- **Version codes follow the name.** `Version.kt` computes the code from
  major/minor/patch/build plus a channel offset (alpha 100, beta 200, rc 300,
  stable 400, build step 10), and `app/build.gradle.kts` must carry that same
  literal (`check(versionCode == currentVersionCode)`). Do not hand-pick codes.

## Release artifacts

Every tag ships three signed standalone APKs:

| Asset | ABIs | Used by |
|---|---|---|
| `Sleeve-arm64-release.apk` | arm64-v8a | most phones; the README default download |
| `Sleeve-x86_64-release.apk` | x86_64 | x86_64 devices and emulators |
| `Sleeve-generic-release.apk` | arm64-v8a + x86_64 | one file for either device (larger) |

All three carry the **same versionCode** for the release and the same signing
certificate. The ABI is never encoded in the versionCode: an installer rejects
an APK whose code is lower than the installed one, so staggering codes per ABI
would make switching artifacts look like a downgrade. Each release attaches all
three APKs plus `SHA256SUMS`.

## Release asset URL and the Orion mirror

A published asset URL is a public interface. Third parties cache it and fetch it
long after publication, and one of them is the Orion Store mirror
(`github::github.com::burry071/sleeve`) behind the store listing. Deleting or
replacing an asset breaks every cached consumer, and the failure surfaces as a
download that sits at 0% rather than as an error. That is why rules 1, 2 and 9
exist, and why remediation is forward-only.

The repository's read-only verifier is the check:

```bash
python scripts/verify_release.py --channel beta --limit 30 --expect-tag vX.Y.Z
```

`--channel auto` checks the stable channel once one exists. `--json` is the form CI
gates on: the release job verifies the universal, arm64 and x86_64 asset this way,
retries ten times, and fails the release if any run is not green.

`mirror status` in the output means:

| Status | Meaning | Action |
| --- | --- | --- |
| `OK (tag)` | Mirror's newest entry is the verified live release and serves bytes | none |
| `BEHIND (tag)` | Mirror still lists an older release | normal for up to about a day after publishing; escalate if longer |
| `AHEAD (tag)` | Mirror lists a release the API does not return | re-run with `--limit 100`; usually a draft or a deleted release |
| `STALE_MIRROR (tag -> HTTP nnn)` | Mirror's URL does not serve APK bytes; this is the incident shape | release-blocking; fix forward |
| `UNREACHABLE` | Mirror JSON could not be fetched | retry; external outage, publish nothing |
| `KEY_MISSING` / `NO_URL` | Entry missing or carrying no URL | escalate to the Orion maintainer |

Escalation, and anything that touches Orion-Data, is an approval-gated action
rather than routine maintenance. If the mirror is still behind 24 hours after a
live, verified release, send the maintainer both URLs and both status codes so the
stale entry can be identified without ambiguity.

A remediation is complete only when the mirror's newest tag equals a live release,
that asset returns `200` (`302` allowed) and answers a range request with `206`,
the verifier exits `0` with `mirror status: OK`, the APK's SHA-256 and signer match
`release-record.json`, and the previous working release is still downloadable. A
mirror refresh alone is not evidence: the asset URL has to serve bytes for the
exact tag the mirror selects.

## Pre-publish checklist

- [ ] Version code is monotonic. Base `versionCode` in `app/build.gradle.kts` equals `currentVersion.code`
      (`check(versionCode == currentVersionCode)`); it must exceed the highest previously distributed code
      on every channel, including the per-ABI offsets used before the flat scheme.
- [ ] One versionCode for every artifact. No ABI offset is added anywhere; the arm64, x86_64 and universal
      APKs must badge the same code. CI enforces this with `scripts/apk_gate.py` on the built bytes.
- [ ] Git tag matches `currentVersion.name` in `buildSrc/src/main/kotlin/Version.kt`
      (tag `vX.Y.Z[-pre.N]` ↔ version name `X.Y.Z[-pre.N]`).
- [ ] Fastlane changelog exists and is not empty:
      `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`. CI fails the release without it.
- [ ] Each APK exists and is non-zero: `dist/Sleeve-arm64-release.apk`, `dist/Sleeve-x86_64-release.apk`,
      `dist/Sleeve-generic-release.apk` all present and non-empty.
- [ ] Package metadata verified: `applicationId` is `com.sleeve.app`, `versionName`/`versionCode` as intended,
      APK installs on a device or emulator.
- [ ] APK SHA-256 and signing certificate fingerprint recorded for every artifact (SHA-256 of each APK file;
      SHA-256 fingerprint of the signing certificate), together with version, version code, commit and
      asset URLs.
- [ ] CI proves every APK verifies with APK Signature Scheme v2 and v3, has exactly one signer matching the
      pinned certificate, and carries no Play dependency-metadata block (`0x504B4453`).
- [ ] Release notes carry the signing certificate fingerprint and a SHA-256 table for every APK.
- [ ] Asset URL verified for every published asset: each download URL redirects (302) to storage and resolves
      to 200, supports `Accept-Ranges` and answers a range request with 206.
- [ ] Orion mirror entry points at an existing asset of this release (correct tag, correct asset name —
      currently the universal `Sleeve-generic-release.apk`), and the asset URL resolves.
- [ ] Previous working release retained and still downloadable as the recovery option.

Recorded per release (rule 11): version, version code, commit, the APK SHA-256 of every published artifact,
signing certificate fingerprint, asset URLs.

## Signing identity

The signing identity is preserved through the existing repository secrets, consumed by the `release` job:

- `SLEEVE_KEYSTORE_BASE64`
- `SLEEVE_STORE_PASSWORD`
- `SLEEVE_KEY_ALIAS`
- `SLEEVE_KEY_PASSWORD`

Do not rotate, regenerate or replace these for a routine release, and never commit their values.

## Release failure recovery

- Prefer a NEW release with a higher version code over re-publishing or deleting anything.
- Never reuse a version code, and never reuse a published version name.
- Never force-delete a release or its asset to "fix" a routine problem; ship a new version instead.
- Keep the previous working release published until the new one is verified end to end.
- If the published APK, asset URL or Orion entry is wrong, fix forward with a higher version code and
  re-run the full checklist; leave the broken release in place unless it actively misleads users,
  in which case update its notes to point at the working release.
