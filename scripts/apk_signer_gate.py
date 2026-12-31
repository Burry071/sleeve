#!/usr/bin/env python3
"""Gate ``apksigner verify --verbose --print-certs`` output for a release APK.

The tag-only release job picks the newest build-tools on the runner. apksigner
36 and earlier name the signer ``Signer #1``; apksigner 37 names it
``V3.0 Signer`` and also prints ``Number of signers``. Both forms must pass,
and a public-key digest line must never be read as the certificate.

Usage::

    python scripts/apk_signer_gate.py --expect-cert HEX --apk dist/Sleeve-arm64-release.apk verify.txt

Exit codes: ``0`` pass, ``1`` failed check, ``2`` usage error.
"""

from __future__ import annotations

import argparse
import re
import sys
from typing import Optional

V2_LINE = "Verified using v2 scheme (APK Signature Scheme v2): true"
V3_LINE = "Verified using v3 scheme (APK Signature Scheme v3): true"
NUMBER_OF_SIGNERS = re.compile(r"^Number of signers: ([0-9]+)$")
# Certificate digest only. "public key SHA-256 digest" must not match.
CERT_DIGEST = re.compile(
    r"^(?:Signer #[0-9]+|V[0-9.]+ Signer):? certificate SHA-256 digest: "
    r"([0-9A-Fa-f]{64})$"
)


class GateError(Exception):
    """A failed signing check. The message is safe to print."""


def parse_signer_report(text: str) -> tuple[Optional[int], list[str]]:
    """Return ``(reported_signer_count, unique_certificate_sha256s)``.

    ``reported_signer_count`` is ``None`` when apksigner did not print
    ``Number of signers``. Certificate digests are lower-cased and unique,
    in first-seen order.
    """
    reported: Optional[int] = None
    certs: list[str] = []
    seen: set[str] = set()
    for raw in text.splitlines():
        line = raw.strip()
        count_match = NUMBER_OF_SIGNERS.match(line)
        if count_match:
            reported = int(count_match.group(1))
            continue
        cert_match = CERT_DIGEST.match(line)
        if not cert_match:
            continue
        digest = cert_match.group(1).lower()
        if digest not in seen:
            seen.add(digest)
            certs.append(digest)
    return reported, certs


def check_signer_report(text: str, expect_cert: str, apk: str = "APK") -> str:
    """Return the matching certificate SHA-256, or raise ``GateError``."""
    lines = {line.strip() for line in text.splitlines()}
    if V2_LINE not in lines:
        raise GateError(f"{apk} is not signed with APK Signature Scheme v2")
    if V3_LINE not in lines:
        raise GateError(f"{apk} is not signed with APK Signature Scheme v3")

    reported, certs = parse_signer_report(text)
    if reported is not None:
        signers = reported
    else:
        signers = len(certs)
    if signers != 1:
        raise GateError(f"{apk} must have exactly one signer, found {signers}")
    if len(certs) != 1:
        raise GateError(
            f"{apk} must have exactly one signer certificate, found {len(certs)}"
        )

    actual = certs[0]
    expected = expect_cert.strip().lower()
    if actual != expected:
        raise GateError(
            f"{apk} signer {actual} does not match the pinned certificate {expected}"
        )
    return actual


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--expect-cert",
        required=True,
        help="pinned signing certificate SHA-256",
    )
    parser.add_argument(
        "--apk",
        default="APK",
        help="artifact name used in error messages",
    )
    parser.add_argument(
        "verify_output",
        help="file containing apksigner verify --verbose --print-certs output",
    )
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        with open(args.verify_output, encoding="utf-8") as handle:
            text = handle.read()
    except OSError as exc:
        print(f"error: cannot read {args.verify_output}: {exc}", file=sys.stderr)
        return 2
    try:
        actual = check_signer_report(text, args.expect_cert, apk=args.apk)
    except GateError as exc:
        print(f"::error::{exc}", file=sys.stderr)
        print(text, file=sys.stderr, end="" if text.endswith("\n") else "\n")
        return 1
    print(actual)
    return 0


if __name__ == "__main__":
    sys.exit(main())
