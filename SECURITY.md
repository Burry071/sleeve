# Security

Sleeve downloads media from sites you choose and keeps your cookie sessions on
the device, so security reports get priority. This page covers what is in
scope, how to report a problem privately, and what the release pipeline already
guarantees.

## Supported versions

Security fixes ship in the latest release only. Older releases are not patched;
update to the current one. Only builds of `com.sleeve.app` signed with the
project certificate are supported, so reports against re-signed or modified
builds from other sources are out of scope.

## Reporting a vulnerability

Use GitHub's private security advisory for this repository:

https://github.com/Burry071/sleeve/security/advisories/new

Private Vulnerability Reporting is enabled on this repo, so the Security tab
also shows a **Report a vulnerability** button that opens the same private
advisory. If neither is reachable, open a public issue that says only "security
report, please contact me privately" and wait — do not put the details in it.

Please do not open a public issue for an unfixed vulnerability. A useful report
includes the app version and version code (Settings → About copies them), what
you did, what happened, and a proof of concept if you have one. You will get a
reply on the advisory, and any fix ships in a new release.

## In scope

- **The update pipeline.** Update discovery, the APK download, the digest and
  signing checks, and the handoff to the system installer.
- **Cookie storage.** The cookies file, saved profiles, and anything that could
  expose a signed-in session to another app or to shared storage.
- **The share and quick-download surface.** Share targets, quick-download
  intents, the activity that receives them, and notifications with actions.
- **Request targeting.** A way to make Sleeve issue a request to a host of an
  attacker's choosing — including the local network or the device itself — when
  the link you gave it did not name that host.

## What Sleeve already guarantees

- **No telemetry and no accounts.** No analytics, no account, no identifiers
  sent anywhere. Apart from the requests implied by the link you asked to
  download and the update check against GitHub, nothing leaves the device.
- **Update APKs are verified before install.** When GitHub publishes a SHA-256
  digest for the asset, the downloaded APK must match it, and in every case the
  APK's signing certificate must match the installed app's before the installer
  is shown. Before any bytes are downloaded, the running build itself must be signed
  with the pinned release certificate (RELEASE_CERT_SHA256, or a key rotated from
  it), so forks, CI artifacts and debug installs stop without fetching an APK.
- **One signing identity.** Releases are signed with the certificate
  `CN=Sleeve, O=Burry071` using APK Signature Scheme v2 and v3, and CI verifies
  both schemes, exactly one signer matching that certificate, and no Play
  dependency-metadata block on every artifact, plus a byte-identical
  re-download of each published asset. Release notes publish the certificate
  fingerprint and a SHA-256 table for every APK. The certificate digest is
  documented in the README and never changes.
- **Cookies stay app-private.** Your imported session lives in the app's
  private storage, not on shared storage, and is only used for download
  requests you start.
- **A forged quick-download launch cannot use your session.** Quick mode runs
  without cookies, and share launches stop at a confirmation sheet instead of
  queueing directly.
- **URLs taken from page content are screened.** When Sleeve follows a media URL
  it pulled out of a page, the URL must be `http`/`https` and every resolved
  address for its host must be public: loopback, link-local, private,
  carrier-grade NAT, cloud metadata, IPv4-mapped, and IPv6 unique-local ranges
  are rejected after DNS lookup (not just by hostname text). Upstream yt-dlp and
  gallery-dl make their own requests, so their network behaviour is theirs, not
  this guard's.
- **Secret scanning in CI.** Pull requests and pushes run gitleaks against the
  working tree so hardcoded credentials cannot land in new commits.

## Historical note (inherited Seal token)

An old unused `SponsorUtil` (inherited from Seal) embedded a GitHub personal
access token as split base64. That dead code is removed from the tree. The
token string still exists in git history. Safe options, in order:

1. **Assume the token is burned.** Revoke/rotate it at GitHub if it was ever
   valid for any account that still matters (even if Sleeve never called it).
2. **Do not rewrite public history lightly.** `git filter-repo` / BFG would
   force-push every fork and break existing clones; only do that with a
   coordinated announcement if the token is known to still be live and
   sensitive after rotation is impossible.
3. **Keep scanning the working tree** (what CI does) so a new secret cannot
   reappear even while old blobs remain reachable.

## Not a vulnerability

- **DRM-protected content is unsupported by design.** Netflix, Disney+, and
  Widevine streams are out of scope, and a bypass for them will not be added.
- **A site refusing to serve a download.** Extractor behavior follows upstream
  yt-dlp and gallery-dl; a broken extractor on one site is a bug to report
  through the issue tracker, not a security issue.
