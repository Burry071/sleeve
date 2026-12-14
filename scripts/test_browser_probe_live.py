#!/usr/bin/env python3
"""Runs the in-app browser's player probe in a real headless Chrome.

A fake DOM cannot tell a real 1x1 tracking frame from a player, because the browser adds a
border to every iframe. Skipped when Chrome is not installed.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_PROBE_KT = os.path.join(
    _ROOT, "app", "src", "main", "java", "com", "sleeve", "app", "download", "engine", "BrowserPlayerProbe.kt"
)
_CHROME = shutil.which("google-chrome") or shutil.which("chromium") or shutil.which("chromium-browser")

_PAGE = """<html><body>
<iframe src="https://www.youtube.com/embed/SHOWN" width="560" height="315" allowfullscreen></iframe>
<iframe src="https://www.youtube.com/embed/ZERO" width="0" height="0"></iframe>
<iframe src="https://www.youtube.com/embed/NONE" style="display:none" width="300" height="200"></iframe>
<iframe src="https://accounts.google.com/RotateCookiesPage" style="visibility:hidden" width="300" height="200"></iframe>
<iframe src="https://ads.example.com/pixel" width="1" height="1"></iframe>
<pre id="out"></pre>
<script>window.addEventListener('load', function () {
  var found = %s;
  document.getElementById('out').textContent = 'RESULT:' + JSON.stringify(found);
});</script>
</body></html>"""


def _probe_js():
    with open(_PROBE_KT, encoding="utf-8") as handle:
        body = handle.read().split('"""')[1]
    return "\n".join(line[4:] if line.startswith("    ") else line for line in body.split("\n"))


@unittest.skipUnless(_CHROME, "Chrome is not installed")
class PlayerProbeInChromeTest(unittest.TestCase):
    def run_page(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "page.html")
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(_PAGE % _probe_js())
            out = subprocess.run(
                [_CHROME, "--headless=new", "--no-sandbox", "--disable-gpu", "--virtual-time-budget=3000",
                 "--dump-dom", "file://" + path],
                capture_output=True, text=True, timeout=90,
            ).stdout
        found = re.search(r"RESULT:(\[.*?\])</pre>", out, re.S)
        self.assertIsNotNone(found, out[:300])
        return json.loads(found.group(1))

    def test_only_the_frame_the_user_can_see_is_offered(self):
        urls = [e["url"] for e in self.run_page() if e["url"]]
        self.assertEqual(urls, ["https://www.youtube.com/embed/SHOWN"])

    def test_the_visible_frame_marks_a_player(self):
        self.assertIn("player", [e["type"] for e in self.run_page()])


if __name__ == "__main__":
    unittest.main()
