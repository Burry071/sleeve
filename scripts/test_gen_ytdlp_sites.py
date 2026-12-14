import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import gen_ytdlp_sites as gen


class HostsFromPatternTest(unittest.TestCase):
    def test_literal_domains_are_kept_without_www(self):
        pattern = r"https?://(?:www\.)?vimeo\.com/(?P<id>\d+)"
        self.assertEqual(gen.hosts_from_pattern(pattern), {"vimeo.com"})

    def test_file_extensions_are_not_hosts(self):
        pattern = r"https?://example\.org/embed\.php\?id=(?P<id>\d+)"
        self.assertEqual(gen.hosts_from_pattern(pattern), {"example.org"})

    def test_subdomains_survive(self):
        pattern = r"https?://player\.example\.tv/(?P<id>\w+)"
        self.assertEqual(gen.hosts_from_pattern(pattern), {"player.example.tv"})

    def test_tld_alternation_expands(self):
        pattern = r"https?://(?:www\.)?example\.(?:com|net)/v/(?P<id>\d+)"
        self.assertEqual(gen.hosts_from_pattern(pattern), {"example.com", "example.net"})

    def test_any_tld_falls_back_to_com(self):
        pattern = r"https?://(?:www\.)?dailymotion\.[a-z]{2,3}/video/(?P<id>\w+)"
        self.assertIn("dailymotion.com", gen.hosts_from_pattern(pattern))

    def test_hosts_without_a_real_tld_are_dropped(self):
        pattern = r"https?://mp3\.zing/(?P<id>\w+)|https?://zingmp3\.vn/(?P<id2>\w+)"
        self.assertEqual(gen.hosts_from_pattern(pattern), {"zingmp3.vn"})


if __name__ == "__main__":
    unittest.main()
