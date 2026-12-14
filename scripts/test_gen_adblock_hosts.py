import gzip
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import gen_adblock_hosts as gen

ROOT = os.path.join(os.path.dirname(__file__), "..")
ASSET = os.path.join(ROOT, "app", "src", "main", "assets", "adblock_hosts.bin")


def _bundled():
    lines = gzip.decompress(open(ASSET, "rb").read()).decode().splitlines()
    blocked = {l for l in lines if not l.startswith(("@@", "|"))}
    allowed = {l[2:] for l in lines if l.startswith("@@")}
    return lines, blocked, allowed


def _blocks(host, blocked, allowed):
    hit = False
    while True:
        if host in allowed:
            return False
        if host in blocked:
            hit = True
        if "." not in host:
            return hit
        host = host.split(".", 1)[1]


class GenAdblockHostsTest(unittest.TestCase):
    def test_keeps_host_rules_and_exceptions_only(self):
        blocked, third_party, allowed = gen.parse_rules([
            "! comment",
            "||ads.example.com^",
            "||track.net^$third-party",
            "@@||ok.track.net^",
            "||site.com^$domain=foo.com",
            "example.org##.banner",
            "||bad.com/path^",
        ])
        self.assertEqual(blocked, {"ads.example.com"})
        self.assertEqual(third_party, {"track.net"})
        self.assertEqual(allowed, {"ok.track.net"})

    def test_rules_limited_by_options_are_not_widened(self):
        blocked, third_party, _ = gen.parse_rules([
            "||soundcloud.com^$ping",
            "||a.com^$script",
            "||b.com^$popup",
            "||c.com^$script,third-party",
            "||d.com^$important",
            "||e.com^$third-party,important",
        ])
        self.assertEqual(blocked, {"d.com"})
        self.assertEqual(third_party, {"e.com"})

    def test_render_is_gzipped_sorted_and_reproducible(self):
        data = gen.render({"b.com", "a.com"}, {"t.com"}, {"ok.a.com"})
        self.assertEqual(data, gen.render({"a.com", "b.com"}, {"t.com"}, {"ok.a.com"}))
        self.assertEqual(gzip.decompress(data).decode().splitlines(), ["a.com", "b.com", "|t.com", "@@ok.a.com"])

    def test_bundled_asset_is_present_and_large(self):
        lines, _, _ = _bundled()
        self.assertGreater(len(lines), 90000)
        self.assertIn("g.doubleclick.net", lines)

    def test_no_ytdlp_site_is_blocked_by_the_bundled_table(self):
        _, blocked, allowed = _bundled()
        with open(os.path.join(ROOT, "app", "src", "main", "assets", "ytdlp_sites.txt")) as fh:
            sites = [l.strip() for l in fh if l.strip() and not l.startswith("#")]
        self.assertGreater(len(sites), 1000)
        self.assertEqual([s for s in sites if _blocks(s, blocked, allowed)], [])

    def test_soundcloud_loads(self):
        _, blocked, allowed = _bundled()
        self.assertFalse(_blocks("soundcloud.com", blocked, allowed))
        self.assertFalse(_blocks("api.soundcloud.com", blocked, allowed))


if __name__ == "__main__":
    unittest.main()
