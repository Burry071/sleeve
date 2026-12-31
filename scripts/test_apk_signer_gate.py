#!/usr/bin/env python3
"""Unit tests for scripts/apk_signer_gate.py (no Android SDK needed)."""

from __future__ import annotations

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import apk_signer_gate as gate

PINNED = "2d5fd54b83c2b24d5fc267b8d082c936c44fd113db4267eb1c2f573a36adcad3"
OTHER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"


def schemes(v2="true", v3="true"):
    return (
        "Verifies\n"
        "Verified using v1 scheme (JAR signing): false\n"
        f"Verified using v2 scheme (APK Signature Scheme v2): {v2}\n"
        f"Verified using v3 scheme (APK Signature Scheme v3): {v3}\n"
        "Verified using v3.1 scheme (APK Signature Scheme v3.1): false\n"
        "Verified using v4 scheme (APK Signature Scheme v4): false\n"
    )


def legacy_signer(digest=PINNED, index=1):
    return (
        f"Signer #{index} certificate DN: CN=Sleeve, O=Burry071\n"
        f"Signer #{index} certificate SHA-256 digest: {digest}\n"
        f"Signer #{index} certificate SHA-1 digest: {'b' * 40}\n"
        f"Signer #{index} public key SHA-256 digest: {'c' * 64}\n"
    )


def v37_signer(digest=PINNED, signers=1):
    return (
        f"Number of signers: {signers}\n"
        "V3.0 Signer: certificate DN: CN=Sleeve, OU=Sleeve, O=Burry071, L=Internet, C=US\n"
        f"V3.0 Signer: certificate SHA-256 digest: {digest}\n"
        "V3.0 Signer: certificate SHA-1 digest: 6fa2a3b6f8077475bc259d8ed3118da284f8dac9\n"
        "V3.0 Signer: public key SHA-256 digest: "
        "e141da3b6a66fe01a5aa62a591e4a1c3507e73152ff555057908c21404271180\n"
    )


class ParseSignerReportTest(unittest.TestCase):
    def test_legacy_signer_hash_line(self):
        reported, certs = gate.parse_signer_report(schemes() + legacy_signer())
        self.assertIsNone(reported)
        self.assertEqual(certs, [PINNED])

    def test_apksigner_37_v3_signer_line(self):
        reported, certs = gate.parse_signer_report(schemes() + v37_signer())
        self.assertEqual(reported, 1)
        self.assertEqual(certs, [PINNED])

    def test_public_key_digest_is_ignored(self):
        _, certs = gate.parse_signer_report(schemes() + v37_signer())
        self.assertEqual(certs, [PINNED])
        self.assertNotIn(
            "e141da3b6a66fe01a5aa62a591e4a1c3507e73152ff555057908c21404271180",
            certs,
        )


class CheckSignerReportTest(unittest.TestCase):
    def test_legacy_output_passes(self):
        actual = gate.check_signer_report(schemes() + legacy_signer(), PINNED)
        self.assertEqual(actual, PINNED)

    def test_apksigner_37_output_from_the_v2_5_0_release_passes(self):
        # Same wording GitHub's ubuntu-latest runner printed for the v2.5.0 tag.
        text = (
            schemes()
            + "Verified for SourceStamp: false\n"
            + v37_signer()
        )
        actual = gate.check_signer_report(text, PINNED, apk="dist/Sleeve-arm64-release.apk")
        self.assertEqual(actual, PINNED)

    def test_uppercase_digest_matches_the_pin(self):
        actual = gate.check_signer_report(
            schemes() + v37_signer(PINNED.upper()), PINNED
        )
        self.assertEqual(actual, PINNED)

    def test_missing_v2_fails(self):
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(schemes(v2="false") + v37_signer(), PINNED)
        self.assertIn("v2", str(raised.exception))

    def test_missing_v3_fails(self):
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(schemes(v3="false") + v37_signer(), PINNED)
        self.assertIn("v3", str(raised.exception))

    def test_v3_1_true_does_not_satisfy_v3(self):
        text = (
            "Verified using v2 scheme (APK Signature Scheme v2): true\n"
            "Verified using v3 scheme (APK Signature Scheme v3): false\n"
            "Verified using v3.1 scheme (APK Signature Scheme v3.1): true\n"
            + v37_signer()
        )
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(text, PINNED)
        self.assertIn("v3", str(raised.exception))

    def test_zero_legacy_signers_fails(self):
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(schemes(), PINNED, apk="dist/Sleeve-arm64-release.apk")
        self.assertIn("exactly one signer, found 0", str(raised.exception))

    def test_two_legacy_signers_fail(self):
        text = schemes() + legacy_signer(PINNED, 1) + legacy_signer(OTHER, 2)
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(text, PINNED)
        self.assertIn("exactly one signer, found 2", str(raised.exception))

    def test_two_apksigner_37_signers_fail(self):
        text = schemes() + v37_signer(signers=2)
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(text, PINNED)
        self.assertIn("exactly one signer, found 2", str(raised.exception))

    def test_wrong_certificate_fails(self):
        with self.assertRaises(gate.GateError) as raised:
            gate.check_signer_report(schemes() + v37_signer(OTHER), PINNED)
        self.assertIn("does not match the pinned certificate", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
