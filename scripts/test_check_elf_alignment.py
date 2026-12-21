#!/usr/bin/env python3
"""Offline tests for scripts/check_elf_alignment.py."""
from __future__ import annotations

import contextlib
import io
import os
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_elf_alignment as elf

ALIGNED = """\
Elf file type is DYN (Shared object file)
Program Headers:
  Type           Offset   VirtAddr           PhysAddr           FileSiz  MemSiz   Flg Align
  PHDR           0x000040 0x0000000000000040 0x0000000000000040 0x000230 0x000230 R   0x8
  LOAD           0x000000 0x0000000000000000 0x0000000000000000 0x150b70 0x150b70 R E 0x4000
  LOAD           0x150b70 0x0000000000154b70 0x0000000000154b70 0x00a0e8 0x00b490 RW  0x4000
  GNU_STACK      0x000000 0x0000000000000000 0x0000000000000000 0x000000 0x000000 RW  0x0
"""

FOUR_KB = """\
Program Headers:
  LOAD           0x000000 0x0000000000000000 0x0000000000000000 0x5d2190 0x5d2190 R   0x1000
  LOAD           0x5d2190 0x00000000005d3190 0x00000000005d3190 0x72f7a0 0x72f7a0 R E 0x1000
  LOAD           0xd04090 0x0000000000d07090 0x0000000000d07090 0x0250c8 0x3247e8 RW  0x1000
"""

MIXED = FOUR_KB.replace("0x1000\n  LOAD           0x5d2190", "0x4000\n  LOAD           0x5d2190", 1)


def make_apk(directory: str, names: list[str]) -> str:
    path = os.path.join(directory, "test.apk")
    with zipfile.ZipFile(path, "w") as apk:
        for name in names:
            apk.writestr(name, b"\x7fELF")
    return path


class ParseTest(unittest.TestCase):
    def test_every_load_segment_is_read_in_order(self):
        self.assertEqual((0x4000, 0x4000), elf.parse_load_alignments(ALIGNED))

    def test_non_load_rows_are_ignored(self):
        # PHDR 0x8 and GNU_STACK 0x0 must not drag the minimum down.
        self.assertGreaterEqual(min(elf.parse_load_alignments(ALIGNED)), elf.MIN_ALIGNMENT)

    def test_four_kb_segments_are_reported_as_four_kb(self):
        self.assertEqual((0x1000, 0x1000, 0x1000), elf.parse_load_alignments(FOUR_KB))

    def test_larger_alignments_are_kept(self):
        text = "  LOAD 0x0 0x0 0x0 0x10 0x10 R E 0x10000\n"
        self.assertEqual((0x10000,), elf.parse_load_alignments(text))

    def test_one_under_aligned_segment_among_good_ones_fails_the_library(self):
        result = elf.LibResult("a.apk", "lib/x86_64/libx.so", elf.parse_load_alignments(MIXED))
        self.assertEqual(0x1000, result.minimum)
        self.assertFalse(result.ok)

    def test_empty_output_is_an_error_not_a_pass(self):
        with self.assertRaises(elf.ReadelfParseError):
            elf.parse_load_alignments("")

    def test_output_without_load_rows_is_an_error(self):
        with self.assertRaises(elf.ReadelfParseError):
            elf.parse_load_alignments("There are no program headers in this file.\n")

    def test_a_load_row_without_a_hex_alignment_is_an_error(self):
        with self.assertRaises(elf.ReadelfParseError):
            elf.parse_load_alignments("  LOAD 0x0 0x0 0x0 0x10 0x10 R E four-kb\n")

    def test_a_truncated_load_row_is_an_error(self):
        with self.assertRaises(elf.ReadelfParseError):
            elf.parse_load_alignments("  LOAD\n")


class EntrySelectionTest(unittest.TestCase):
    def test_only_elf_objects_under_the_checked_abis_are_selected(self):
        names = [
            "lib/arm64-v8a/libnm3u8dlre.so",
            "lib/x86_64/libmmkv.so",
            "lib/arm64-v8a/libpython.zip.so",
            "lib/x86_64/libffmpeg.zip.so",
            "lib/armeabi-v7a/libaria2c.so",
            "lib/x86/libaria2c.so",
            "lib/arm64-v8a/notes.txt",
            "lib/arm64-v8a/nested/libdeep.so",
            "assets/lib/arm64-v8a/libfake.so",
            "classes.dex",
        ]
        self.assertEqual(
            ["lib/arm64-v8a/libnm3u8dlre.so", "lib/x86_64/libmmkv.so"],
            elf.native_lib_entries(names),
        )


class CheckApkTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def fake_readelf(self, outputs: dict[str, str]):
        def run(path: str) -> str:
            return outputs[os.path.basename(path)]

        return run

    def test_reports_each_library_with_its_minimum_alignment(self):
        apk = make_apk(self.tmp.name, ["lib/arm64-v8a/libgood.so", "lib/x86_64/libbad.so"])
        results = elf.check_apk(
            apk, self.fake_readelf({"libgood.so": ALIGNED, "libbad.so": FOUR_KB})
        )
        self.assertEqual(
            [("lib/arm64-v8a/libgood.so", True), ("lib/x86_64/libbad.so", False)],
            [(r.name, r.ok) for r in results],
        )

    def test_unparsable_readelf_output_names_the_library(self):
        apk = make_apk(self.tmp.name, ["lib/arm64-v8a/libodd.so"])
        with self.assertRaises(elf.ReadelfParseError) as caught:
            elf.check_apk(apk, self.fake_readelf({"libodd.so": "garbage"}))
        self.assertIn("lib/arm64-v8a/libodd.so", str(caught.exception))

    def test_table_marks_failures(self):
        table = elf.format_table(
            [
                elf.LibResult("a.apk", "lib/arm64-v8a/libgood.so", (0x4000,)),
                elf.LibResult("a.apk", "lib/arm64-v8a/libbad.so", (0x1000,)),
            ]
        )
        self.assertIn("0x4000  ok", table)
        self.assertIn("0x1000  FAIL", table)


class MainTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def run_main(self, apk: str, outputs: dict[str, str]):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = elf.main([apk], readelf=lambda path: outputs[os.path.basename(path)])
        return code, out.getvalue(), err.getvalue()

    def test_exit_zero_when_every_library_is_aligned(self):
        apk = make_apk(self.tmp.name, ["lib/arm64-v8a/libgood.so"])
        code, out, _ = self.run_main(apk, {"libgood.so": ALIGNED})
        self.assertEqual(0, code)
        self.assertIn("libgood.so", out)

    def test_exit_one_and_the_library_is_named_when_one_is_not(self):
        apk = make_apk(
            self.tmp.name, ["lib/arm64-v8a/libgood.so", "lib/arm64-v8a/libnm3u8dlre.so"]
        )
        code, out, err = self.run_main(
            apk, {"libgood.so": ALIGNED, "libnm3u8dlre.so": FOUR_KB}
        )
        self.assertEqual(1, code)
        self.assertIn("libnm3u8dlre.so", out)
        self.assertIn("FAILED", err)

    def test_exit_two_when_readelf_output_is_malformed(self):
        apk = make_apk(self.tmp.name, ["lib/arm64-v8a/libodd.so"])
        code, _, err = self.run_main(apk, {"libodd.so": "not readelf output"})
        self.assertEqual(2, code)
        self.assertIn("libodd.so", err)

    def test_exit_two_when_the_apk_has_no_native_libraries_to_check(self):
        apk = make_apk(self.tmp.name, ["classes.dex", "lib/arm64-v8a/libpython.zip.so"])
        code, _, err = self.run_main(apk, {})
        self.assertEqual(2, code)
        self.assertIn("no lib/arm64-v8a or lib/x86_64", err)

    def test_exit_two_without_arguments(self):
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            self.assertEqual(2, elf.main([]))


if __name__ == "__main__":
    unittest.main()
