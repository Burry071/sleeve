# Release signing

Release builds sign automatically when `keystore.properties` exists at the repo
root (already gitignored). CI reads the same values from repository secrets.

## Local

1. Generate a keystore once (keep it private, back it up — losing it means a
   new app identity on stores):

   ```bash
   keytool -genkeypair -v -keystore keystore.jks \
     -alias sleeve -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Create `keystore.properties` at the repo root:

   ```properties
   storeFile=keystore.jks
   storePassword=<your store password>
   keyAlias=sleeve
   keyPassword=<your key password>
   ```

3. `./gradlew :app:assembleGenericRelease` now produces a signed APK.

## Pinned certificate

The app compares its own signer with `RELEASE_CERT_SHA256` in `UpdateVerifier.kt` before it
downloads an update. The value is the newest published `cert_sha256` in `release-record.json`
(`ReleaseSignerGateTest` fails when they differ). If the signing key is ever rotated, ship the
new lineage and update the pin in the same release.

## GitHub Actions (tagged releases)

Set four repository secrets (Settings → Secrets and variables → Actions):

| Secret | Value |
| --- | --- |
| `SLEEVE_KEYSTORE_BASE64` | `base64 -w0 keystore.jks` output |
| `SLEEVE_STORE_PASSWORD` | store password |
| `SLEEVE_KEY_ALIAS` | `sleeve` |
| `SLEEVE_KEY_PASSWORD` | key password |

Pushing a tag (`v2.0.0-beta.1`) builds, signs, verifies and publishes a GitHub
Release with the APK attached. The release job refuses to run when any of the
four secrets is missing: an unsigned APK is never published (RELEASE.md
rule 4). The tag must match `Version.kt`, and the new version code must exceed
every code already distributed in `release-record.json`; the `preflight` job
enforces both before the build starts.

Before publishing, the release job runs `apksigner verify --verbose --print-certs`
on every APK and fails unless both APK Signature Scheme v2 and v3 verify, there
is exactly one signer and its certificate SHA-256 matches the pinned value, and
the APK Signing Block carries no Play dependency-metadata entry (`0x504B4453`).
`scripts/apk_signer_gate.py` reads the certificate from either
`Signer #1 certificate SHA-256 digest:` (apksigner 36 and earlier) or
`V3.0 Signer: certificate SHA-256 digest:` (apksigner 37).
The generated release notes list the signing certificate fingerprint and a
SHA-256 table for every APK. v3 also carries the key-rotation lineage that
`UpdateVerifier` reads.
