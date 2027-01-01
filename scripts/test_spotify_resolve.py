#!/usr/bin/env python3
"""Offline unit tests for app/src/main/python/sleeve_spotify.py resolve().

Verifies the credential-free strategies (pathfinder, embed) and the
user-credentials-only v1 leg (client-credentials) emit a JSON object with
{"ok", "kind", "title", "tracks"} matching SpotifyBridge.kt and
.github/canary/dry_run.py, and that no request reaches api.spotify.com
without user credentials.
"""

from __future__ import annotations

import datetime
import inspect
import json
import os
import sys
import tempfile
import unittest
import urllib.error
from unittest import mock

_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(_ROOT, "app", "src", "main", "python"))

import sleeve_spotify


def _embed_html(entity, token=""):
    payload = {
        "props": {
            "pageProps": {
                "status": 200,
                "state": {
                    "data": {"entity": entity},
                    "settings": {"session": {"accessToken": token}},
                },
            }
        }
    }
    return (
        '<html><body><script id="__NEXT_DATA__" type="application/json">'
        + json.dumps(payload)
        + "</script></body></html>"
    )


class SpotifyResolveTest(unittest.TestCase):
    def test_embed_track_returns_json_object(self):
        html = _embed_html(
            {
                "type": "track",
                "title": "Nights",
                "artists": [{"name": "Frank Ocean"}],
                "duration": 307151,
            }
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html):
            parsed = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/track/7eqoqGkKwgOaWNNHx90uEZ")
            )

        self.assertIsInstance(parsed, dict)
        self.assertTrue(parsed["ok"])
        self.assertEqual("track", parsed["kind"])
        self.assertEqual("Nights", parsed["title"])
        self.assertEqual(1, len(parsed["tracks"]))
        self.assertEqual(
            {
                "title": "Nights",
                "artist": "Frank Ocean",
                "album": "",
                "durationMs": 307151,
                "isrc": "",
                "cover": "",
                "trackNumber": 0,
                "trackId": "7eqoqGkKwgOaWNNHx90uEZ",
            },
            parsed["tracks"][0],
        )

    def test_embed_playlist_returns_json_object(self):
        html = _embed_html(
            {
                "name": "Focus Mix",
                "trackList": [
                    {
                        "title": "Track One",
                        "artists": [{"name": "Artist A"}, {"name": "Artist B"}],
                        "duration": 210000,
                    }
                ],
            }
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html):
            parsed = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M")
            )

        self.assertIsInstance(parsed, dict)
        self.assertTrue(parsed["ok"])
        self.assertEqual("playlist", parsed["kind"])
        self.assertEqual("Focus Mix", parsed["title"])
        self.assertEqual("Artist A, Artist B", parsed["tracks"][0]["artist"])

    def test_client_credentials_v1_returns_json_object_for_track_album_and_playlist(self):
        cases = (
            (
                "https://open.spotify.com/track/TRK123",
                "track",
                "Midnight City",
                {
                    "https://api.spotify.com/v1/tracks/TRK123": {
                        "name": "Midnight City",
                        "artists": [{"name": "M83"}],
                        "album": {"name": "Hurry Up, We're Dreaming"},
                        "duration_ms": 243960,
                        "external_ids": {"isrc": "USNO11100422"},
                    }
                },
                1,
            ),
            (
                "https://open.spotify.com/album/ALB456",
                "album",
                "Discovery",
                {
                    "https://api.spotify.com/v1/albums/ALB456": {
                        "name": "Discovery",
                        "tracks": {
                            "items": [
                                {
                                    "name": "One More Time",
                                    "artists": [{"name": "Daft Punk"}],
                                    "duration_ms": 320357,
                                }
                            ],
                            "next": "https://api.spotify.com/v1/albums/ALB456/tracks?offset=1",
                        },
                    },
                    "https://api.spotify.com/v1/albums/ALB456/tracks?offset=1": {
                        "items": [
                            {
                                "name": "Aerodynamic",
                                "artists": [{"name": "Daft Punk"}],
                                "duration_ms": 212546,
                            }
                        ],
                        "next": None,
                    },
                },
                2,
            ),
            (
                "https://open.spotify.com/playlist/PL789",
                "playlist",
                "Road Trip",
                {
                "https://api.spotify.com/v1/playlists/PL789/items?limit=100": {
                    "name": "Road Trip",
                    "total": 1,
                    "items": [
                        {
                            "track": {
                                "name": "Dreams",
                                "artists": [{"name": "Fleetwood Mac"}],
                                "album": {"name": "Rumours"},
                                "duration_ms": 257800,
                                "external_ids": {"isrc": "USWB10100123"},
                            }
                        }
                    ],
                    "next": None,
                },
                },
                1,
            ),
        )

        for url, expected_kind, expected_title, api_map, expected_count in cases:
            with self.subTest(kind=expected_kind):
                def fake_get(req_url, headers=None):
                    self.assertNotIn("get_access_token", req_url)
                    if "/embed/" in req_url:
                        # The embed page carries a name but no track rows, so
                        # the strategy fails and the v1 leg gets its turn.
                        return _embed_html({"name": expected_title}, token="dead-tok")
                    self.assertEqual("Bearer cc-v1-tok", (headers or {}).get("Authorization"))
                    return json.dumps(api_map[req_url])

                with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
                     mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=RuntimeError("offline")), \
                     mock.patch.object(
                         sleeve_spotify,
                         "_http_post_form",
                         return_value=json.dumps({"access_token": "cc-v1-tok"}),
                     ):
                    parsed = json.loads(
                        sleeve_spotify.resolve(url, client_id="my-id", client_secret="my-secret")
                    )

                self.assertIsInstance(parsed, dict)
                self.assertTrue(parsed["ok"])
                self.assertEqual(expected_kind, parsed["kind"])
                self.assertEqual(expected_title, parsed["title"])
                self.assertEqual(expected_count, len(parsed["tracks"]))
                for track in parsed["tracks"]:
                    self.assertIn("title", track)
                    self.assertIn("artist", track)
                    self.assertIn("album", track)
                    self.assertIn("durationMs", track)
                    self.assertIn("isrc", track)

    def test_client_credentials_fallback_returns_json_object(self):
        post_calls = []

        def fake_get(req_url, headers=None):
            self.assertNotIn("get_access_token", req_url)
            if "/embed/" in req_url:
                raise urllib.error.HTTPError(req_url, 403, "Forbidden", {}, None)
            self.assertEqual("Bearer cc-tok-999", (headers or {}).get("Authorization"))
            self.assertEqual("https://api.spotify.com/v1/tracks/CC123", req_url)
            return json.dumps(
                {
                    "name": "Time",
                    "artists": [{"name": "Pink Floyd"}],
                    "album": {"name": "The Dark Side of the Moon"},
                    "duration_ms": 413947,
                    "external_ids": {"isrc": "GBN9Y1100079"},
                }
            )

        def fake_post(req_url, fields, timeout=15):
            post_calls.append((req_url, fields))
            return json.dumps({"access_token": "cc-tok-999"})

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_form", side_effect=fake_post), \
             mock.patch.object(sleeve_spotify.time, "sleep"):
            parsed = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/track/CC123",
                    client_id="my-id",
                    client_secret="my-secret",
                )
            )

        self.assertIsInstance(parsed, dict)
        self.assertTrue(parsed["ok"])
        self.assertEqual("track", parsed["kind"])
        self.assertEqual("Time", parsed["title"])
        self.assertEqual(1, len(parsed["tracks"]))
        self.assertEqual("Pink Floyd", parsed["tracks"][0]["artist"])
        self.assertEqual("GBN9Y1100079", parsed["tracks"][0]["isrc"])
        self.assertEqual(
            [
                (
                    "https://accounts.spotify.com/api/token",
                    {
                        "grant_type": "client_credentials",
                        "client_id": "my-id",
                        "client_secret": "my-secret",
                    },
                )
            ],
            post_calls,
        )

    def test_unsupported_url_returns_error_object(self):
        parsed = json.loads(sleeve_spotify.resolve("https://example.com/not-spotify"))
        self.assertIsInstance(parsed, dict)
        self.assertFalse(parsed["ok"])
        self.assertEqual("unsupported spotify url", parsed["error"])

    def test_all_strategies_failed_returns_error_object_with_hint(self):
        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=RuntimeError("boom")):
            parsed = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/track/FAIL123")
            )

        self.assertIsInstance(parsed, dict)
        self.assertFalse(parsed["ok"])
        self.assertIn("embed:", parsed["error"])
        self.assertNotIn("anon-token", parsed["error"])
        self.assertIn("Settings > Spotify", parsed["error"])
        self.assertIn("Personal-tier", parsed["error"])
        self.assertNotIn("get_access_token", parsed["error"])

    def test_embed_reports_total_tracks_and_truncated_flag(self):
        def make_items(count):
            return [
                {
                    "title": f"Track {i}",
                    "artists": [{"name": "Artist"}],
                    "duration": 180000,
                }
                for i in range(count)
            ]

        # Embed capped at 100+ items without total -> v251 embed-100 degrade marks truncated=True
        html_over = _embed_html({"name": "Huge Mix", "trackList": make_items(135)})
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html_over):
            parsed = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/playlist/PLOVER135")
            )
        self.assertTrue(parsed["ok"])
        self.assertEqual(135, len(parsed["tracks"]))
        self.assertEqual(135, parsed["totalTracks"])
        self.assertTrue(parsed["truncated"])

        # Embed capped to 100 items with entity.total=180 -> truncated=True, totalTracks=180
        html_total = _embed_html(
            {"name": "Capped Mix", "total": 180, "trackList": make_items(100)}
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html_total):
            parsed_total = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/playlist/PLTOTAL180")
            )
        self.assertTrue(parsed_total["ok"])
        self.assertEqual(100, len(parsed_total["tracks"]))
        self.assertEqual(180, parsed_total["totalTracks"])
        self.assertTrue(parsed_total["truncated"])

        # Exactly 100 embed playlist rows -> embed-100 degrade marks truncated=True
        html_exact = _embed_html({"name": "Exact 100", "trackList": make_items(100)})
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html_exact):
            parsed_exact = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/playlist/PLEXACT100")
            )
        self.assertTrue(parsed_exact["ok"])
        self.assertEqual(100, len(parsed_exact["tracks"]))
        self.assertEqual(100, parsed_exact["totalTracks"])
        self.assertTrue(parsed_exact["truncated"])

        # Single track -> totalTracks=1, truncated=False
        html_single = _embed_html(
            {
                "type": "track",
                "title": "Solo",
                "artists": [{"name": "Artist"}],
                "duration": 200000,
            }
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html_single):
            parsed_single = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/track/TRKSOLO")
            )
        self.assertTrue(parsed_single["ok"])
        self.assertEqual(1, parsed_single["totalTracks"])
        self.assertFalse(parsed_single["truncated"])

    def test_v1_playlist_and_album_truncation_metadata(self):
        playlist_items = [
            {
                "track": {
                    "name": f"Song {i}",
                    "artists": [{"name": "Band"}],
                    "album": {"name": "LP"},
                    "duration_ms": 200000,
                    "external_ids": {"isrc": f"ISRC{i:04d}"},
                }
            }
            for i in range(100)
        ]
        album_items_p1 = [
            {"name": f"A{i}", "artists": [{"name": "Band"}], "duration_ms": 150000}
            for i in range(50)
        ]
        album_items_p2 = [
            {"name": f"B{i}", "artists": [{"name": "Band"}], "duration_ms": 150000}
            for i in range(50)
        ]
        album_items_p3 = [
            {"name": f"C{i}", "artists": [{"name": "Band"}], "duration_ms": 150000}
            for i in range(20)
        ]
        playlist_items_p2 = [
            {
                "track": {
                    "name": f"Song {100 + i}",
                    "artists": [{"name": "Band"}],
                    "album": {"name": "LP"},
                    "duration_ms": 200000,
                    "external_ids": {"isrc": f"ISRC{100 + i:04d}"},
                }
            }
            for i in range(150)
        ]
        api_map = {
            "https://api.spotify.com/v1/playlists/PLBIG/items?limit=100": {
                "name": "Mega Playlist",
                "total": 250,
                "items": playlist_items,
                "next": "https://api.spotify.com/v1/playlists/PLBIG/items?offset=100",
            },
            "https://api.spotify.com/v1/playlists/PLBIG/items?offset=100": {
                "items": playlist_items_p2,
                "next": None,
            },
            "https://api.spotify.com/v1/playlists/PLSMALL/items?limit=100": {
                "name": "Small Playlist",
                "total": 12,
                "items": playlist_items[:12],
                "next": None,
            },
            "https://api.spotify.com/v1/albums/ALBBIG": {
                "name": "Box Set",
                "total_tracks": 120,
                "tracks": {
                    "total": 120,
                    "items": album_items_p1,
                    "next": "https://api.spotify.com/v1/albums/ALBBIG/tracks?offset=50",
                },
            },
            "https://api.spotify.com/v1/albums/ALBBIG/tracks?offset=50": {
                "total": 120,
                "items": album_items_p2,
                "next": "https://api.spotify.com/v1/albums/ALBBIG/tracks?offset=100",
            },
            "https://api.spotify.com/v1/albums/ALBBIG/tracks?offset=100": {
                "total": 120,
                "items": album_items_p3,
                "next": None,
            },
        }

        def fake_get_v1(req_url, headers=None):
            self.assertNotIn("get_access_token", req_url)
            if "/embed/" in req_url:
                raise RuntimeError("blocked")
            return json.dumps(api_map[req_url])

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get_v1), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=RuntimeError("offline")), \
             mock.patch.object(
                 sleeve_spotify,
                 "_http_post_form",
                 return_value=json.dumps({"access_token": "cc-v1-tok"}),
             ):
            pl_big = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/playlist/PLBIG",
                    client_id="cid",
                    client_secret="csec",
                )
            )
            pl_small = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/playlist/PLSMALL",
                    client_id="cid",
                    client_secret="csec",
                )
            )
            alb_big = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/album/ALBBIG",
                    client_id="cid",
                    client_secret="csec",
                )
            )

        self.assertEqual(250, len(pl_big["tracks"]))
        self.assertEqual(250, pl_big["totalTracks"])
        self.assertFalse(pl_big["truncated"])

        self.assertEqual(12, len(pl_small["tracks"]))
        self.assertEqual(12, pl_small["totalTracks"])
        self.assertFalse(pl_small["truncated"])

        self.assertEqual(120, len(alb_big["tracks"]))
        self.assertEqual(120, alb_big["totalTracks"])
        self.assertFalse(alb_big["truncated"])

    def test_playlist_uris_and_30_day_cache(self):
        calls = []

        def fake_get(url, headers=None):
            calls.append((url, headers))
            return json.dumps(
                {
                    "contents": {
                        "items": [
                            {"uri": "spotify:track:AAA"},
                            {"uri": "spotify:track:BBB"},
                            {"uri": "spotify:track:CCC"},
                        ]
                    }
                }
            )

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get):
            self.assertEqual(
                ["AAA", "BBB", "CCC"], sleeve_spotify._playlist_uris("PL123", "session-tok")
            )
        self.assertEqual(
            [
                (
                    "https://spclient.wg.spotify.com/playlist/v2/playlist/PL123?format=json",
                    {"Authorization": "Bearer session-tok"},
                )
            ],
            calls,
        )

        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "PL123.json")
            with mock.patch.object(sleeve_spotify, "_uri_cache_path", return_value=path), \
                 mock.patch.object(sleeve_spotify.time, "time", return_value=1_000_000.0):
                sleeve_spotify._write_cached_uris("PL123", ["AAA", "BBB"])
                self.assertEqual(["AAA", "BBB"], sleeve_spotify._cached_playlist_uris("PL123"))
            with mock.patch.object(sleeve_spotify, "_uri_cache_path", return_value=path), \
                 mock.patch.object(
                     sleeve_spotify.time, "time", return_value=1_000_000.0 + 30 * 24 * 3600 + 1
                 ):
                self.assertEqual([], sleeve_spotify._cached_playlist_uris("PL123"))

    def test_embed_pagination_fetches_missing_rows_with_four_workers(self):
        total = 150
        first = 100
        uris = [f"spotify:track:T{i:03d}" for i in range(total)]
        track_list = [
            {"title": f"Initial {i}", "artists": [{"name": "A"}], "duration": 120000, "uri": uris[i]}
            for i in range(first)
        ]
        html = _embed_html(
            {"name": "Long Mix", "total": total, "trackList": track_list}, token="session-tok"
        )
        requested = []

        def fake_get(url, headers=None):
            if url == "https://open.spotify.com/embed/playlist/PLLONG":
                return html
            if url == "https://spclient.wg.spotify.com/playlist/v2/playlist/PLLONG?format=json":
                self.assertEqual("Bearer session-tok", (headers or {}).get("Authorization"))
                return json.dumps({"contents": {"items": [{"uri": u} for u in uris]}})
            if url.startswith("https://open.spotify.com/embed/track/"):
                requested.append(url)
                tid = url.rsplit("/", 1)[-1]
                return _embed_html(
                    {
                        "type": "track",
                        "title": "Extra " + tid,
                        "artists": [{"name": "B"}],
                        "duration": 180000,
                    }
                )
            raise AssertionError("unexpected url: " + url)

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_uri_cache_path", return_value=os.path.join(tempfile.gettempdir(), "sleeve-test-missing", "PLLONG.json")):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLLONG", mode="v250"))

        self.assertEqual(4, sleeve_spotify._URI_WORKERS)
        self.assertTrue(parsed["ok"])
        self.assertEqual(150, len(parsed["tracks"]))
        self.assertEqual(150, parsed["totalTracks"])
        self.assertFalse(parsed["truncated"])
        self.assertEqual(50, len(requested))
        self.assertEqual("Initial 0", parsed["tracks"][0]["title"])
        self.assertEqual("Extra T100", parsed["tracks"][100]["title"])
        self.assertEqual("Extra T149", parsed["tracks"][149]["title"])


    def test_client_credentials_v1_accepts_legacy_tracks_and_falls_back_to_embed(self):
        legacy_page = {
            "name": "Legacy Mix",
            "tracks": {
                "total": 2,
                "items": [
                    {
                        "name": "Legacy Song",
                        "artists": [{"name": "Legacy Artist"}],
                        "duration_ms": 180000,
                    }
                ],
                "next": None,
            },
        }
        requests = []

        def fake_get(req_url, headers=None):
            requests.append(req_url)
            self.assertNotIn("get_access_token", req_url)
            if "/embed/playlist/PLLEGACY" in req_url:
                return _embed_html({}, token="anon-tok")
            if "/embed/playlist/PLFORBIDDEN" in req_url:
                return _embed_html(
                    {
                        "name": "Embed Fallback",
                        "trackList": [
                            {"title": "Fallback Song", "artists": [{"name": "A"}], "duration": 120000}
                        ],
                    },
                    token="anon-tok",
                )
            if req_url == "https://api.spotify.com/v1/playlists/PLLEGACY/items?limit=100":
                return json.dumps(legacy_page)
            if req_url == "https://api.spotify.com/v1/playlists/PLFORBIDDEN/items?limit=100":
                raise urllib.error.HTTPError(req_url, 403, "Forbidden", {}, None)
            if req_url == "https://api.spotify.com/v1/playlists/PLMISSING/items?limit=100":
                raise urllib.error.HTTPError(req_url, 404, "Not Found", {}, None)
            raise AssertionError("unexpected url: " + req_url)

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=RuntimeError("offline")), \
             mock.patch.object(
                 sleeve_spotify,
                 "_http_post_form",
                 return_value=json.dumps({"access_token": "cc-v1-tok"}),
             ):
            legacy = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/playlist/PLLEGACY",
                    client_id="cid",
                    client_secret="csec",
                )
            )
            forbidden = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/playlist/PLFORBIDDEN",
                    client_id="cid",
                    client_secret="csec",
                )
            )
            missing = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/playlist/PLMISSING",
                    client_id="cid",
                    client_secret="csec",
                )
            )

        self.assertTrue(legacy["ok"])
        self.assertEqual("client-credentials", legacy["source"])
        self.assertEqual("Legacy Mix", legacy["title"])
        self.assertEqual("Legacy Song", legacy["tracks"][0]["title"])
        self.assertEqual(2, legacy["totalTracks"])
        self.assertTrue(legacy["truncated"])
        self.assertTrue(forbidden["ok"])
        self.assertEqual("embed", forbidden["source"])
        self.assertEqual("Embed Fallback", forbidden["title"])
        self.assertEqual("Fallback Song", forbidden["tracks"][0]["title"])
        self.assertFalse(missing["ok"])
        self.assertNotIn("get_access_token", " ".join(requests))

    def test_retry_after_drives_429_sleep_without_a_fixed_delay(self):
        sleeps = []

        def fake_get(req_url, headers=None):
            if "/embed/" in req_url:
                return _embed_html({}, token="dead-tok")
            raise urllib.error.HTTPError(
                req_url, 429, "Too Many Requests", {"Retry-After": "4"}, None
            )

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(
                 sleeve_spotify,
                 "_http_post_form",
                 return_value=json.dumps({"access_token": "cc-v1-tok"}),
             ), \
             mock.patch.object(sleeve_spotify.time, "sleep", side_effect=sleeps.append):
            parsed = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/track/RL123",
                    client_id="cid",
                    client_secret="csec",
                )
            )

        self.assertFalse(parsed["ok"])
        self.assertIn("retry after 4s", parsed["error"])
        self.assertEqual([4], sleeps)

        sleeps.clear()

        def no_header(url, headers=None):
            raise urllib.error.HTTPError(url, 429, "Too Many Requests", {}, None)

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=no_header), \
             mock.patch.object(
                 sleeve_spotify,
                 "_http_post_form",
                 return_value=json.dumps({"access_token": "cc-v1-tok"}),
             ), \
             mock.patch.object(sleeve_spotify.time, "sleep", side_effect=sleeps.append) as sleeper:
            sleeve_spotify.resolve(
                "https://open.spotify.com/track/RL456",
                client_id="cid",
                client_secret="csec",
            )
        self.assertFalse(sleeper.called)

        self.assertEqual(7, sleeve_spotify._retry_after_seconds({"Retry-After": "7"}))
        self.assertEqual(0, sleeve_spotify._retry_after_seconds({"Retry-After": "soon"}))
        self.assertEqual(
            2,
            sleeve_spotify._retry_after_seconds(
                {"Retry-After": "Wed, 21 Oct 2015 07:28:05 GMT"},
                now=datetime.datetime(2015, 10, 21, 7, 28, 3, tzinfo=datetime.timezone.utc).timestamp(),
            ),
        )

    def test_resolve_reports_embed_source(self):
        html = _embed_html(
            {
                "name": "Source Mix",
                "trackList": [{"title": "One", "artists": [{"name": "A"}], "duration": 120000}],
            }
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLSRC"))
        self.assertEqual("embed", parsed["source"])

    def test_no_user_credentials_means_zero_api_spotify_com_requests(self):
        # The anonymous api.spotify.com/v1 fallback is gone (71412s ban
        # path). Without user-supplied credentials not a single request may
        # reach api.spotify.com, whatever the strategies do internally.
        urls = []

        def fake_get(req_url, headers=None):
            urls.append(req_url)
            if "/embed/playlist/" in req_url:
                return _embed_html(
                    {
                        "name": "Credential Free Mix",
                        "trackList": [
                            {"title": "One", "artists": [{"name": "A"}], "duration": 120000},
                            {"title": "Two", "artists": [{"name": "B"}], "duration": 130000},
                        ],
                    },
                    token="session-tok",
                )
            if "/embed/track/" in req_url:
                return _embed_html(
                    {
                        "type": "track",
                        "title": "Lone Song",
                        "artists": [{"name": "A"}],
                        "duration": 140000,
                    }
                )
            raise AssertionError("unexpected url: " + req_url)

        def forbidden_post_json(url, payload, headers=None, timeout=15):
            urls.append(url)
            raise AssertionError("unexpected POST: " + url)

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=forbidden_post_json):
            playlist = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/playlist/PLFREE")
            )
            track = json.loads(sleeve_spotify.resolve("https://open.spotify.com/track/TRKFREE"))

        self.assertTrue(playlist["ok"])
        self.assertTrue(track["ok"])
        self.assertEqual(
            [],
            [u for u in urls if u.startswith("https://api.spotify.com/")],
        )

    def test_http_get_retries_502_503_504_and_timeout_once_with_jitter_never_long_429(self):
        sig = inspect.signature(sleeve_spotify._http_get)
        self.assertEqual(["url", "headers"], list(sig.parameters))

        for code in (502, 503, 504):
            calls = []
            sleeps = []

            class FakeResp:
                def __enter__(self):
                    return self

                def __exit__(self, *a):
                    return False

                def read(self):
                    return b"ok-body"

            def fake_urlopen(req, timeout=None):
                calls.append(req.full_url)
                if len(calls) == 1:
                    raise urllib.error.HTTPError(req.full_url, code, "Err", {}, None)
                return FakeResp()

            with mock.patch.object(sleeve_spotify.urllib.request, "urlopen", side_effect=fake_urlopen), \
                 mock.patch.object(sleeve_spotify.random, "uniform", return_value=0.65), \
                 mock.patch.object(sleeve_spotify.time, "sleep", side_effect=sleeps.append):
                body = sleeve_spotify._http_get("https://open.spotify.com/embed/track/T1")
            self.assertEqual("ok-body", body)
            self.assertEqual(2, len(calls))
            self.assertEqual([0.65], sleeps)

        # Transient timeout retries once with jitter.
        timeout_calls = []
        timeout_sleeps = []

        class FakeRespTimeout:
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def read(self):
                return b"recovered"

        def fake_timeout_urlopen(req, timeout=None):
            timeout_calls.append(req.full_url)
            if len(timeout_calls) == 1:
                raise TimeoutError("timed out")
            return FakeRespTimeout()

        with mock.patch.object(sleeve_spotify.urllib.request, "urlopen", side_effect=fake_timeout_urlopen), \
             mock.patch.object(sleeve_spotify.random, "uniform", return_value=0.5), \
             mock.patch.object(sleeve_spotify.time, "sleep", side_effect=timeout_sleeps.append):
            self.assertEqual("recovered", sleeve_spotify._http_get("https://open.spotify.com/embed/track/T2"))
        self.assertEqual(2, len(timeout_calls))
        self.assertEqual([0.5], timeout_sleeps)

        # HTTP 429 with Retry-After > 5s is never retried.
        rl_calls = []
        rl_sleeps = []

        def fake_429(req, timeout=None):
            rl_calls.append(req.full_url)
            raise urllib.error.HTTPError(
                req.full_url, 429, "Too Many Requests", {"Retry-After": "71412"}, None
            )

        with mock.patch.object(sleeve_spotify.urllib.request, "urlopen", side_effect=fake_429), \
             mock.patch.object(sleeve_spotify.time, "sleep", side_effect=rl_sleeps.append):
            with self.assertRaises(urllib.error.HTTPError):
                sleeve_spotify._http_get("https://open.spotify.com/embed/track/T3")
        self.assertEqual(1, len(rl_calls))
        self.assertEqual([], rl_sleeps)

    def test_embed_page_memoized_per_resolve_for_failure_and_success(self):
        embed_calls = []
        sleeps = []

        def fake_get_429(url, headers=None):
            embed_calls.append(url)
            raise urllib.error.HTTPError(url, 429, "Too Many Requests", {"Retry-After": "71412"}, None)

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get_429), \
             mock.patch.object(sleeve_spotify.time, "sleep", side_effect=sleeps.append):
            first = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PL429"))
            second = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PL429"))

        # Each resolve() makes exactly 1 embed HTTP request (memoized on failure across strategies, not across resolves).
        self.assertEqual(2, len(embed_calls))
        self.assertFalse(first["ok"])
        self.assertFalse(second["ok"])
        self.assertNotIn("71412s", first["error"])
        self.assertIn("Wi-Fi", first["error"])
        self.assertIn("Settings > Spotify", first["error"])
        self.assertEqual([], sleeps)

        # Success memoization: empty trackList + token reuses the single embed
        # fetch across the client-credentials leg.
        ok_calls = []

        def fake_get_ok(url, headers=None):
            ok_calls.append(url)
            if "/embed/" in url:
                return _embed_html({"name": "Memo Mix"}, token="ephemeral-tok")
            return json.dumps(
                {
                    "name": "Memo Mix",
                    "total": 1,
                    "items": [
                        {"track": {"name": "Song", "artists": [{"name": "A"}], "duration_ms": 180000}}
                    ],
                }
            )

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get_ok), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=RuntimeError("offline")), \
             mock.patch.object(
                 sleeve_spotify,
                 "_http_post_form",
                 return_value=json.dumps({"access_token": "cc-v1-tok"}),
             ):
            res = json.loads(
                sleeve_spotify.resolve(
                    "https://open.spotify.com/playlist/PLOK",
                    client_id="cid",
                    client_secret="csec",
                )
            )
        self.assertTrue(res["ok"])
        self.assertEqual(1, sum(1 for u in ok_calls if "/embed/" in u))

    def test_embed_http_200_pageprops_404_is_clean_not_found(self):
        payload = {"props": {"pageProps": {"status": 404, "state": {}}}}
        html = (
            '<html><body><script id="__NEXT_DATA__" type="application/json">'
            + json.dumps(payload)
            + "</script></body></html>"
        )
        calls = []

        def fake_get(url, headers=None):
            calls.append(url)
            return html

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLGONE"))
        self.assertFalse(parsed["ok"])
        self.assertEqual("not_found", parsed.get("errorCode"))
        self.assertIn("not_found", parsed["error"])
        self.assertEqual(1, len(calls))


class SpotifyCoverTest(unittest.TestCase):
    def _resolve_embed(self, entity, url):
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=_embed_html(entity)):
            return json.loads(sleeve_spotify.resolve(url))

    def test_best_image_picks_the_largest_in_either_shape(self):
        v1 = [
            {"url": "small", "width": 64, "height": 64},
            {"url": "big", "width": 640, "height": 640},
            {"url": "mid", "width": 300, "height": 300},
        ]
        embed = [{"url": "a", "maxWidth": 300}, {"url": "b", "maxWidth": 640}]
        self.assertEqual("big", sleeve_spotify._best_image(v1))
        self.assertEqual("b", sleeve_spotify._best_image(None, embed))
        self.assertEqual("", sleeve_spotify._best_image(None, []))

    def test_embed_track_carries_cover_and_id(self):
        parsed = self._resolve_embed(
            {
                "type": "track",
                "title": "Nights",
                "artists": [{"name": "Frank Ocean"}],
                "duration": 1,
                "coverArt": {"sources": [{"url": "c64", "width": 64}, {"url": "c640", "width": 640}]},
            },
            "https://open.spotify.com/track/7eqoqGkKwgOaWNNHx90uEZ",
        )
        track = parsed["tracks"][0]
        self.assertEqual("c640", track["cover"])
        self.assertEqual("7eqoqGkKwgOaWNNHx90uEZ", track["trackId"])

    def test_embed_album_gives_every_song_the_album_art_and_its_number(self):
        parsed = self._resolve_embed(
            {
                "name": "Blonde",
                "coverArt": {"sources": [{"url": "art", "width": 640}]},
                "trackList": [
                    {"title": "Nikes", "subtitle": "Frank Ocean", "uri": "spotify:track:aaa"},
                    {"title": "Ivy", "subtitle": "Frank Ocean", "uri": "spotify:track:bbb"},
                ],
            },
            "https://open.spotify.com/album/3mH6qwIy9crq0I9YQbOuDf",
        )
        self.assertEqual(["art", "art"], [t["cover"] for t in parsed["tracks"]])
        self.assertEqual([1, 2], [t["trackNumber"] for t in parsed["tracks"]])
        self.assertEqual(["aaa", "bbb"], [t["trackId"] for t in parsed["tracks"]])

    def test_embed_playlist_never_lends_its_own_cover_to_songs(self):
        parsed = self._resolve_embed(
            {
                "name": "Mix",
                "coverArt": {"sources": [{"url": "playlist-art", "width": 640}]},
                "trackList": [{"title": "Song", "subtitle": "A", "uri": "spotify:track:ccc"}],
            },
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
        )
        self.assertEqual("", parsed["tracks"][0]["cover"])
        self.assertEqual("ccc", parsed["tracks"][0]["trackId"])

    def test_cover_for_track_reads_the_track_embed_and_fails_quietly(self):
        html = _embed_html({"type": "track", "coverArt": {"sources": [{"url": "u", "width": 640}]}})
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html):
            self.assertEqual("u", sleeve_spotify.cover_for_track("abc123"))
        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=OSError("down")):
            self.assertEqual("", sleeve_spotify.cover_for_track("abc123"))
        self.assertEqual("", sleeve_spotify.cover_for_track("../x"))



class MusicSongsParseTest(unittest.TestCase):
    def row(self, video_id, title, details):
        return {
            "musicResponsiveListItemRenderer": {
                "playlistItemData": {"videoId": video_id},
                "flexColumns": [
                    {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": title}]}}},
                    {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": t} for t in details]}}},
                ],
            }
        }

    def test_rows_become_candidates_with_artist_album_and_length(self):
        payload = {"contents": {"x": [
            self.row("IN72OkyDohY", "Mera Bichraa Yaar", ["Strings", " \u2022 ", "Dhaani", " \u2022 ", "4:52"]),
            self.row("bad", "No id", ["A", " \u2022 ", "1:00"]),
            self.row("6SdBZ4-kQfc", "Long one", ["Strings", " \u2022 ", "1:02:03"]),
        ]}}
        rows = sleeve_spotify.parse_music_songs(payload, 5)
        self.assertEqual([r["id"] for r in rows], ["IN72OkyDohY", "6SdBZ4-kQfc"])
        self.assertEqual(rows[0]["uploader"], "Strings")
        self.assertEqual(rows[0]["album"], "Dhaani")
        self.assertEqual(rows[0]["duration"], 292)
        self.assertEqual(rows[0]["url"], "https://www.youtube.com/watch?v=IN72OkyDohY")
        self.assertEqual(rows[1]["duration"], 3723)

    def test_a_view_count_is_not_an_album_and_the_limit_holds(self):
        payload = [self.row("WxnxkVu_OKs", "Clip", ["Uploader", " \u2022 ", "8.8M views", " \u2022 ", "1:27"])] * 3
        rows = sleeve_spotify.parse_music_songs(payload, 2)
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[0]["album"], "")

    def test_a_failed_search_is_an_empty_list(self):
        original = sleeve_spotify.urllib.request.urlopen
        def boom(*args, **kwargs):
            raise OSError("offline")
        sleeve_spotify.urllib.request.urlopen = boom
        try:
            self.assertEqual(sleeve_spotify.music_songs("anything"), "[]")
        finally:
            sleeve_spotify.urllib.request.urlopen = original


class MusicSearchGateTest(unittest.TestCase):
    def setUp(self):
        sleeve_spotify._rate_state["burst"] = sleeve_spotify._RATE_BURST
        sleeve_spotify._rate_state["last"] = 0.0
        sleeve_spotify._music_visitor_data = ""

    def tearDown(self):
        sleeve_spotify._rate_state["burst"] = sleeve_spotify._RATE_BURST
        sleeve_spotify._rate_state["last"] = 0.0
        sleeve_spotify._music_visitor_data = ""

    def test_music_songs_sends_visitor_id_and_client_headers(self):
        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({}).encode()

        def fake_urlopen(req, timeout=None):
            captured["url"] = req.full_url
            captured["headers"] = dict(req.header_items())
            captured["body"] = req.data.decode()
            return FakeResponse()

        with mock.patch.object(sleeve_spotify, "_bootstrap_visitor_data", return_value="VIS-123"), \
             mock.patch.object(sleeve_spotify.urllib.request, "urlopen", side_effect=fake_urlopen):
            self.assertEqual("[]", sleeve_spotify.music_songs("artist song"))

        headers = {k.lower(): v for k, v in captured["headers"].items()}
        self.assertEqual("VIS-123", headers["x-goog-visitor-id"])
        self.assertEqual("67", headers["x-youtube-client-name"])
        self.assertEqual(sleeve_spotify._MUSIC_CLIENT["clientVersion"], headers["x-youtube-client-version"])
        self.assertIn("visitorData", captured["body"])
        self.assertIn("VIS-123", captured["body"])

    def test_music_songs_returns_rate_limited_with_retry_after_on_429(self):
        def fake_urlopen(req, timeout=None):
            raise urllib.error.HTTPError(req.full_url, 429, "Too Many Requests", {"Retry-After": "9"}, None)

        with mock.patch.object(sleeve_spotify, "_bootstrap_visitor_data", return_value="VIS-1"), \
             mock.patch.object(sleeve_spotify.urllib.request, "urlopen", side_effect=fake_urlopen):
            parsed = json.loads(sleeve_spotify.music_songs("artist song"))

        self.assertEqual("rate_limited", parsed["error"])
        self.assertEqual(9, parsed["retryAfter"])

    def test_music_songs_refreshes_visitor_once_on_403(self):
        bootstraps = []

        def fake_bootstrap():
            bootstraps.append(len(bootstraps))
            return "VIS-%d" % (len(bootstraps))

        def fake_urlopen(req, timeout=None):
            raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {"Retry-After": "5"}, None)

        with mock.patch.object(sleeve_spotify, "_bootstrap_visitor_data", side_effect=fake_bootstrap), \
             mock.patch.object(sleeve_spotify.urllib.request, "urlopen", side_effect=fake_urlopen):
            parsed = json.loads(sleeve_spotify.music_songs("artist song"))

        self.assertEqual("rate_limited", parsed["error"])
        self.assertEqual(5, parsed["retryAfter"])
        self.assertEqual(2, len(bootstraps))

    def test_music_songs_rate_gate_bursts_three_then_sleeps(self):
        waits = [
            sleeve_spotify._rate_gate_wait(now=10.0),
            sleeve_spotify._rate_gate_wait(now=10.0),
            sleeve_spotify._rate_gate_wait(now=10.0),
        ]
        self.assertEqual([0.0, 0.0, 0.0], waits)
        fourth = sleeve_spotify._rate_gate_wait(now=10.0)
        self.assertGreaterEqual(fourth, 0.8)
        self.assertLessEqual(fourth, 1.6)

        sleeps = []

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({}).encode()

        sleeve_spotify._music_visitor_data = "VIS-1"
        with mock.patch.object(sleeve_spotify, "_rate_gate_wait", return_value=1.3), \
             mock.patch.object(sleeve_spotify.time, "sleep", side_effect=sleeps.append), \
             mock.patch.object(sleeve_spotify.urllib.request, "urlopen", return_value=FakeResponse()):
            sleeve_spotify.music_songs("artist song")
        self.assertEqual([1.3], sleeps)

    def test_music_songs_empty_reply_stays_an_empty_list(self):
        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({"contents": {}}).encode()

        with mock.patch.object(sleeve_spotify, "_bootstrap_visitor_data", return_value="VIS-1"), \
             mock.patch.object(sleeve_spotify.urllib.request, "urlopen", return_value=FakeResponse()):
            self.assertEqual("[]", sleeve_spotify.music_songs("artist song"))


def _pathfinder_body(offset, limit, total, pl_name="Pathfinder Mix"):
    """One fetchPlaylist GraphQL page: rows [offset, offset + limit) of a total."""
    items = []
    for i in range(offset, min(offset + limit, total)):
        items.append(
            {
                "itemV2": {
                    "__typename": "TrackResponseWrapper",
                    "data": {
                        "uri": "spotify:track:TR%d" % i,
                        "name": "Path Song %d" % i,
                        "trackNumber": i + 1,
                        "trackDuration": {"totalMilliseconds": 180000 + i},
                        "artists": {"items": [{"profile": {"name": "Path Artist"}}]},
                        "albumOfTrack": {
                            "name": "Path Album",
                            "coverArt": {
                                "sources": [
                                    {"url": "https://cover.example/%d.jpg" % i, "width": 640, "height": 640}
                                ]
                            },
                        },
                    },
                }
            }
        )
    return {
        "data": {"playlistV2": {"name": pl_name, "content": {"totalCount": total, "items": items}}},
    }


class PathfinderPagerTest(unittest.TestCase):
    def setUp(self):
        sleeve_spotify._pathfinder_heal_state["hash"] = ""
        sleeve_spotify._pathfinder_heal_state["failed_at"] = 0.0

    def tearDown(self):
        sleeve_spotify._pathfinder_heal_state["hash"] = ""
        sleeve_spotify._pathfinder_heal_state["failed_at"] = 0.0

    def test_pathfinder_paginates_every_page_and_skips_non_track_rows(self):
        offsets = []

        def fake_post(url, payload, headers=None, timeout=15):
            self.assertIn("api-partner.spotify.com/pathfinder/v1/query", url)
            self.assertEqual("fetchPlaylist", payload["operationName"])
            self.assertEqual("Bearer tok-1", (headers or {}).get("Authorization"))
            offset = payload["variables"]["offset"]
            offsets.append(offset)
            page = _pathfinder_body(offset, 200, 205)
            if offset == 0:
                # An episode and a local-file row are not tracks: they are
                # dropped, but the offset still advances past them.
                page["data"]["playlistV2"]["content"]["items"][0] = {
                    "itemV2": {"__typename": "EpisodeResponseWrapper"}
                }
                page["data"]["playlistV2"]["content"]["items"][1] = {
                    "itemV2": {"__typename": "TrackResponseWrapper", "data": {"uri": "spotify:local:x"}}
                }
            return json.dumps(page)

        html = _embed_html({}, token="tok-1")
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post), \
             mock.patch.object(sleeve_spotify.time, "sleep"):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLPATH"))

        self.assertTrue(parsed["ok"])
        self.assertEqual("pathfinder", parsed["source"])
        self.assertEqual("Pathfinder Mix", parsed["title"])
        self.assertEqual(203, len(parsed["tracks"]))
        self.assertEqual(203, parsed["totalTracks"])
        self.assertFalse(parsed["truncated"])
        self.assertEqual([0, 200], offsets)
        self.assertEqual("Path Song 2", parsed["tracks"][0]["title"])
        self.assertEqual("Path Song 204", parsed["tracks"][-1]["title"])
        self.assertEqual("https://cover.example/204.jpg", parsed["tracks"][-1]["cover"])

    def test_pqnf_on_every_hash_falls_back_to_the_embed_degrade(self):
        post_calls = []
        heal_calls = []

        def fake_post(url, payload, headers=None, timeout=15):
            post_calls.append(payload["extensions"]["persistedQuery"]["sha256Hash"])
            return json.dumps({"errors": [{"message": "PersistedQueryNotFound"}]})

        def fake_heal():
            heal_calls.append(1)
            return ""

        html = _embed_html(
            {"name": "Embed Still Works", "trackList": [{"title": "E", "artists": [{"name": "A"}], "duration": 1000}]},
            token="tok-1",
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post), \
             mock.patch.object(sleeve_spotify, "_heal_pathfinder_hash", side_effect=fake_heal), \
             mock.patch.object(sleeve_spotify.time, "sleep"):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLPQNF"))

        self.assertTrue(parsed["ok"])
        self.assertEqual("embed", parsed["source"])
        self.assertEqual("Embed Still Works", parsed["title"])
        self.assertEqual(1, len(parsed["tracks"]))
        self.assertEqual(len(sleeve_spotify._PATHFINDER_HASHES), len(post_calls))
        self.assertEqual([1], heal_calls)

    def test_a_healed_hash_rescues_the_ring(self):
        healed = "f" * 64
        home_html = (
            '<html><body><script src="https://open.spotify.com/web-player/web-player.js"></script></body></html>'
        )
        bundle_js = '{"queries":{"fetchPlaylist","sha256Hash":"%s"}};' % healed

        def fake_get(url, headers=None):
            if url == "https://open.spotify.com/":
                return home_html
            if url == "https://open.spotify.com/web-player/web-player.js":
                return bundle_js
            if "/embed/playlist/PLHEAL" in url:
                return _embed_html({}, token="tok-1")
            raise AssertionError("unexpected url: " + url)

        post_calls = []

        def fake_post(url, payload, headers=None, timeout=15):
            h = payload["extensions"]["persistedQuery"]["sha256Hash"]
            post_calls.append(h)
            if h == healed:
                return json.dumps(_pathfinder_body(0, 200, 1))
            return json.dumps({"errors": [{"extensions": {"code": "PERSISTED_QUERY_NOT_FOUND"}}]})

        with mock.patch.object(sleeve_spotify, "_http_get", side_effect=fake_get), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post), \
             mock.patch.object(sleeve_spotify.time, "sleep"):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLHEAL"))

        self.assertTrue(parsed["ok"])
        self.assertEqual("pathfinder", parsed["source"])
        self.assertEqual(1, len(parsed["tracks"]))
        self.assertEqual(healed, sleeve_spotify._pathfinder_heal_state["hash"])
        self.assertEqual(len(sleeve_spotify._PATHFINDER_HASHES) + 1, len(post_calls))

    def test_a_fatal_graphql_error_stops_the_ring_and_falls_back(self):
        post_calls = []

        def fake_post(url, payload, headers=None, timeout=15):
            post_calls.append(1)
            return json.dumps({"errors": [{"message": "schema changed badly"}]})

        html = _embed_html(
            {"name": "Embed After Fatal", "trackList": [{"title": "E", "artists": [{"name": "A"}], "duration": 1000}]},
            token="tok-1",
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post), \
             mock.patch.object(sleeve_spotify.time, "sleep"):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLFATAL"))

        self.assertTrue(parsed["ok"])
        self.assertEqual("embed", parsed["source"])
        # The ring stops on the first fatal error: one POST, no retries.
        self.assertEqual(1, len(post_calls))

    def test_a_missing_playlist_is_reported_as_not_found(self):
        def fake_post(url, payload, headers=None, timeout=15):
            return json.dumps(
                {"data": {"playlistV2": {"__typename": "NotFound"}}}
            )

        html = _embed_html({}, token="tok-1")
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post), \
             mock.patch.object(sleeve_spotify.time, "sleep"):
            parsed = json.loads(sleeve_spotify.resolve("https://open.spotify.com/playlist/PLGONE"))

        self.assertFalse(parsed["ok"])
        self.assertEqual("not_found", parsed["errorCode"])

    def test_embed_only_mode_never_posts_to_pathfinder(self):
        def fake_post(url, payload, headers=None, timeout=15):
            raise AssertionError("embed_only must not call the pathfinder endpoint")

        html = _embed_html(
            {"name": "Embed Only", "trackList": [{"title": "E", "artists": [{"name": "A"}], "duration": 1000}]},
            token="tok-1",
        )
        with mock.patch.object(sleeve_spotify, "_http_get", return_value=html), \
             mock.patch.object(sleeve_spotify, "_http_post_json", side_effect=fake_post):
            parsed = json.loads(
                sleeve_spotify.resolve("https://open.spotify.com/playlist/PLEMBED", mode="embed_only")
            )

        self.assertTrue(parsed["ok"])
        self.assertEqual("embed", parsed["source"])
        self.assertEqual(1, len(parsed["tracks"]))

    def test_track_rows_that_are_not_songs_are_dropped(self):
        self.assertIsNone(sleeve_spotify._pathfinder_track_from_row(None))
        self.assertIsNone(sleeve_spotify._pathfinder_track_from_row({"itemV2": {"__typename": "EpisodeResponseWrapper"}}))
        self.assertIsNone(
            sleeve_spotify._pathfinder_track_from_row(
                {"itemV2": {"__typename": "TrackResponseWrapper", "data": {"uri": "spotify:episode:xyz"}}}
            )
        )
        row = {
            "itemV2": {
                "__typename": "TrackResponseWrapper",
                "data": {
                    "uri": "spotify:track:TR1",
                    "name": "Song",
                    "trackNumber": 4,
                    "duration": {"totalMilliseconds": 9000},
                    "artists": {"items": [{"name": "Flat Artist"}]},
                    "albumOfTrack": {"name": "Album"},
                },
            }
        }
        dto = sleeve_spotify._pathfinder_track_from_row(row)
        self.assertEqual("Song", dto["title"])
        self.assertEqual("Flat Artist", dto["artist"])
        self.assertEqual("Album", dto["album"])
        self.assertEqual(9000, dto["durationMs"])
        self.assertEqual(4, dto["trackNumber"])
        self.assertEqual("TR1", dto["trackId"])

if __name__ == "__main__":
    unittest.main()
