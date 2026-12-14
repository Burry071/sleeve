#!/usr/bin/env python3
"""Runs the in-app browser's page watch script under node with a fake DOM.

The script signals the app by flipping document.title to a marker. These pin
that the real title always comes back, that it installs once per document,
and that a noisy page cannot send more than 8 signals.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import unittest

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_PROBE_KT = os.path.join(
    _ROOT, "app", "src", "main", "java", "com", "sleeve", "app", "download", "engine", "BrowserPlayerProbe.kt"
)

_HARNESS = r"""
const titles = [];
let title = 'Movie night';
const listeners = {};
let observer = null;
global.window = {};
global.document = {
  get title() { return title; },
  set title(v) { title = v; titles.push(v); },
  documentElement: {},
  addEventListener(type, fn, capture) { (listeners[type] = listeners[type] || []).push({fn, capture}); },
};
global.MutationObserver = class {
  constructor(cb) { this.cb = cb; observer = this; }
  observe(target, opts) { this.opts = opts; }
};
const fire = (type) => (listeners[type] || []).forEach((l) => l.fn({}));
const mutate = (records) => observer.cb(records);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const SCRIPT = %s;
(async () => {
  eval(SCRIPT);
  eval(SCRIPT);
  const out = {};
  out.playListeners = (listeners.play || []).length;
  out.captureOnly = Object.values(listeners).flat().every((l) => l.capture === true);
  fire('play'); fire('playing');
  await wait(700);
  out.afterPlay = titles.slice();
  out.finalAfterPlay = title;
  mutate([{type: 'childList', addedNodes: [{tagName: 'DIV', querySelector: () => ({})}]}]);
  mutate([{type: 'attributes', target: {tagName: 'iframe'}}]);
  await wait(700);
  out.afterMedia = titles.slice(out.afterPlay.length);
  mutate([{type: 'childList', addedNodes: [{tagName: 'P', querySelector: () => null}]}]);
  await wait(700);
  out.ignoredText = titles.length - out.afterPlay.length - out.afterMedia.length;
  for (let i = 0; i < 20; i++) { fire('play'); await wait(560); }
  await wait(200);
  out.markers = titles.filter((t) => t.startsWith('\u2063sleeve:')).length;
  out.finalTitle = title;
  process.stdout.write(JSON.stringify(out));
})();
"""


def _watch_script() -> str:
    with open(_PROBE_KT, encoding="utf-8") as fh:
        source = fh.read()
    match = re.search(r'BROWSER_PAGE_WATCH_JS: String =\s*"""(.*?)"""\.trimIndent\(\)', source, re.S)
    if match is None:
        raise AssertionError("BROWSER_PAGE_WATCH_JS not found")
    return match.group(1)


@unittest.skipIf(shutil.which("node") is None, "node is not installed")
class BrowserWatchScriptTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        harness = _HARNESS % json.dumps(_watch_script())
        done = subprocess.run(
            ["node", "-e", harness], capture_output=True, text=True, timeout=60, check=True
        )
        cls.out = json.loads(done.stdout)

    def test_installs_once_with_capture_listeners(self):
        self.assertEqual(self.out["playListeners"], 1)
        self.assertTrue(self.out["captureOnly"])

    def test_play_flips_to_the_marker_once_then_restores_the_title(self):
        self.assertEqual(self.out["afterPlay"], ["\u2063sleeve:play", "Movie night"])
        self.assertEqual(self.out["finalAfterPlay"], "Movie night")

    def test_new_media_signals_once_and_plain_nodes_are_ignored(self):
        self.assertEqual(self.out["afterMedia"], ["\u2063sleeve:media", "Movie night"])
        self.assertEqual(self.out["ignoredText"], 0)

    def test_signals_are_capped_and_the_title_always_comes_back(self):
        self.assertEqual(self.out["markers"], 8)
        self.assertEqual(self.out["finalTitle"], "Movie night")


if __name__ == "__main__":
    unittest.main()
