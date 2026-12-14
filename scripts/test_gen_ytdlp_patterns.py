import os
import re
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import gen_ytdlp_patterns as gen


class FakeIE:
    def __init__(self, key, valid):
        self._key = key
        self._VALID_URL = valid

    def ie_key(self):
        return self._key


class StripVerboseTest(unittest.TestCase):
    def test_whitespace_and_comments_go_but_classes_and_escapes_stay(self):
        pattern = "https?://x\\.com/ # host\n  [a b]+ \\ end"
        self.assertEqual(gen.strip_verbose(pattern), "https?://x\\.com/[a b]+\\ end")


class ToJavaTest(unittest.TestCase):
    def test_named_groups_and_open_ended_counts_convert(self):
        java = gen.to_java(r"https?://x\.com/(?P<id>\d{,3})")
        self.assertIsNotNone(java)
        self.assertIn("{0,3}", java)
        self.assertTrue(re.match(java.replace("(?<id>", "(?P<id>"), "https://x.com/12"))

    def test_back_references_have_no_java_form(self):
        self.assertIsNone(gen.to_java(r"(?P<q>['\"])x(?P=q)"))

    def test_verbose_flag_is_dropped(self):
        java = gen.to_java("(?x) https?://x\\.com/ (?P<id>\\d+)")
        self.assertNotIn("(?x", java)
        self.assertNotIn(" ", java)


class CollectTest(unittest.TestCase):
    def keys(self, *classes):
        return {row.split("\t")[0] for row in gen.collect(classes)}

    def test_site_patterns_are_kept(self):
        self.assertEqual(self.keys(FakeIE("Vimeo", r"https?://vimeo\.com/(\d+)")), {"Vimeo"})

    def test_generic_listing_and_drm_only_extractors_are_left_out(self):
        classes = [
            FakeIE("Generic", r"https?://.+"),
            FakeIE("YoutubeSearchURL", r"https?://x\.com/results"),
            FakeIE("YoutubeFeed", r"https?://x\.com/feed"),
            FakeIE("KnownDRM", r"https?://drm\.example/(\d+)"),
        ]
        self.assertEqual(self.keys(*classes), set())

    def test_a_pattern_that_accepts_any_address_is_left_out(self):
        self.assertEqual(self.keys(FakeIE("Loose", r"https?://[^/]+/.*")), set())

    def test_list_patterns_each_produce_a_row(self):
        rows = gen.collect([FakeIE("Multi", [r"https?://a\.com/(\d+)", r"https?://b\.com/(\d+)"])])
        self.assertEqual(len(rows), 2)


class ShippedTableTest(unittest.TestCase):
    def setUp(self):
        path = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "ytdlp_patterns.txt")
        with open(path, encoding="utf-8") as handle:
            self.rows = [line.split("\t", 1) for line in handle.read().splitlines() if line]

    def test_no_drm_only_or_generic_rows_ship(self):
        keys = {k for k, _ in self.rows}
        self.assertNotIn("KnownDRM", keys)
        self.assertNotIn("Generic", keys)

    def test_every_row_is_a_key_and_a_pattern_and_the_table_is_large(self):
        self.assertGreater(len(self.rows), 1000)
        self.assertTrue(all(len(row) == 2 and row[0] and row[1] for row in self.rows))


if __name__ == "__main__":
    unittest.main()
