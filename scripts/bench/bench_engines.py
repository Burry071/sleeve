#!/usr/bin/env python3
"""Replay Sleeve's download settings and time them against public media.

Desktop stand-in for the Android engines. It does not change the app.
Ghost is the Python module the app embeds. yt-dlp is the vendored 2026.12.06
zipapp. N_m3u8DL-RE is the linux-x64 build from the same v0.6.0-beta release
as the Android libnm3u8dlre.so. curl is the single-connection baseline.
aria2c -x16 -s16 -j16 is the IDM-class reference (the same split yt-dlp adds
when the app's aria2c switch is on, plus resume, which that switch turns off).

Phone defaults this script replays (not the low-RAM path):

  Ghost        8 range workers, 64 KiB reads, 30s socket timeout, no pool.
               429/503 or a 12s stretch under 32 KiB/s steps 8, 4, 2, 1.
               Resume survives a hard kill when the server sent an ETag.
               A user cancel deletes the parts. See sleeve_engine.py and
               GhostHttpTransferEngine.subworkersForRam.
  yt-dlp       --concurrent-fragments 8 (CONCURRENT preference default).
               Retries 10, fragment retries 10, no socket timeout, no
               http chunk size. -N does not split a progressive file.
               The aria2c switch passes only --downloader and drops -N.
  N_m3u8DL-RE  --thread-count 8, --download-retry-count 3,
               --http-request-timeout 30, --concurrent-download=true,
               --binary-merge=true, --auto-select, ffmpeg -M format=mp4.
               The tool's own default thread count is 4 and its timeout
               is 100s. The app overrides both.

Usage:
  python3 scripts/bench/bench_engines.py
  python3 scripts/bench/bench_engines.py --only progressive
  python3 scripts/bench/bench_engines.py --out scripts/bench/last-run.json
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import threading
import time
import urllib.parse
import urllib.request
from pathlib import Path

SCRIPT = Path(__file__).resolve()
REPO = SCRIPT.parents[2]
ENGINE_DIR = REPO / "app" / "src" / "main" / "python"
YTDLP = REPO / "app" / "src" / "main" / "res" / "raw" / "ytdlp"
CACHE = SCRIPT.parent / ".cache"

# RedditResolver.BROWSER_UA. Ghost and N_m3u8DL-RE send this when the user
# has not set a custom agent.
BROWSER_UA = (
    "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)

# Phone path, not the 4-thread low-RAM path (total RAM <= 4 GiB).
APP_GHOST_WORKERS = 8
APP_YTDLP_FRAGMENTS = 8
APP_NRE_THREADS = 8

PROGRESSIVE_URL = "https://proof.ovh.net/files/100Mb.dat"
PROGRESSIVE_BYTES = 104_857_600
# Second progressive host. OVH answers 429 once several range requests are in
# flight, which is a real limit, and it hides Ghost's speed when the server
# allows the connections. Cachefly answers 206 on Range.
CACHEFLY_URL = "https://cachefly.cachefly.net/100mb.test"
CACHEFLY_BYTES = 104_857_600

# Big Buck Bunny, public Mux HLS. The media playlist is trimmed to the first
# segments so the run stays a speed test and every engine fetches the same
# bytes. 1080p is the top rung of this master.
HLS_MEDIA = (
    "https://test-streams.mux.dev/x36xhzz/url_8/"
    "193039199_mp4_h264_aac_fhd_7.m3u8"
)
HLS_SEGMENTS = 8

# Akamai Big Buck Bunny DASH. --auto-select on this file picks the 4K video
# plus the 64 kbps audio. custom-range keeps the first 48 seconds (12 x 4s).
DASH_MPD = "https://dash.akamaized.net/akamai/bbb_30fps/bbb_30fps.mpd"
DASH_RANGE = "0-11"
DASH_SECONDS = 48
DASH_VIDEO_REP = "bbb_30fps_3840x2160_12000k"
DASH_AUDIO_REP = "bbb_a64k"
DASH_BASE = "https://dash.akamaized.net/akamai/bbb_30fps/"

# "Me at the zoo", public, 19 seconds. The app's client ladder is tried in
# order. This VM has no YouTube cookies and the app ships no JS runtime.
YOUTUBE_URL = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
YOUTUBE_LADDER = (None, "tv,web_embedded", "visionos")

NRE_URL = (
    "https://github.com/nilaoda/N_m3u8DL-RE/releases/download/"
    "v0.6.0-beta/N_m3u8DL-RE_v0.6.0-beta_linux-x64_20260629.tar.gz"
)
NRE_SHA256 = "2ebcd450594a08c0de0bcd502a80c5d3f89a702a0fa6604199527bb8d6eee4db"

MB = 1_000_000
MIB = 1024 * 1024


def payload_bytes(root: Path) -> int:
    """Bytes of downloaded payload. Skips control files and markers."""
    if not root.exists():
        return 0
    total = 0
    for dirpath, _dirs, files in os.walk(root):
        for name in files:
            if name.endswith(
                (
                    ".aria2",
                    ".done",
                    ".json",
                    ".log",
                    ".m3u8",
                    ".txt",
                )
            ):
                continue
            path = Path(dirpath) / name
            try:
                total += path.stat().st_size
            except OSError:
                pass
    return total


def mb_per_s(nbytes: int, seconds: float) -> float | None:
    if nbytes <= 0 or seconds <= 0:
        return None
    return round((nbytes / seconds) / MB, 2)


def _kill(proc: subprocess.Popen) -> None:
    if proc.poll() is not None:
        return
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError, OSError):
        try:
            proc.kill()
        except OSError:
            pass


def run_logged(cmd: list[str], cwd: Path, timeout: float, stop_bytes: int | None = None) -> dict:
    """Run cmd. Optionally SIGKILL the process group once payload reaches stop_bytes."""
    cwd.mkdir(parents=True, exist_ok=True)
    lines: list[str] = []
    lines_lock = threading.Lock()
    start = time.monotonic()
    ttfb = None
    proc = subprocess.Popen(
        cmd,
        cwd=str(cwd),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
        start_new_session=True,
    )

    def pump() -> None:
        assert proc.stdout is not None
        try:
            for line in proc.stdout:
                with lines_lock:
                    lines.append(line.rstrip("\n")[:400])
                    if len(lines) > 600:
                        del lines[:300]
        except (OSError, ValueError):
            pass

    thread = threading.Thread(target=pump, daemon=True)
    thread.start()
    stop_reason = ""
    try:
        while proc.poll() is None:
            got = payload_bytes(cwd)
            if ttfb is None and got > 0:
                ttfb = time.monotonic() - start
            if stop_bytes and got >= stop_bytes:
                stop_reason = "interrupt"
                _kill(proc)
                break
            if time.monotonic() - start > timeout:
                stop_reason = "timeout"
                _kill(proc)
                break
            time.sleep(0.03)
    finally:
        if proc.poll() is None:
            _kill(proc)
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            _kill(proc)
            proc.wait(timeout=5)
        thread.join(timeout=2)
    elapsed = time.monotonic() - start
    with lines_lock:
        log_tail = "\n".join(lines[-30:])
    return {
        "returncode": proc.returncode if proc.returncode is not None else -9,
        "seconds": round(elapsed, 3),
        "ttfb_s": None if ttfb is None else round(ttfb, 3),
        "bytes": payload_bytes(cwd),
        "stop_reason": stop_reason,
        "log_tail": log_tail,
    }


def tool_ok(name: str) -> bool:
    return shutil.which(name) is not None


def version_line(cmd: list[str]) -> str:
    try:
        out = subprocess.run(
            cmd,
            check=False,
            capture_output=True,
            text=True,
            timeout=20,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return f"{cmd[0]}: {exc}"
    text = (out.stdout or out.stderr or "").strip().splitlines()
    return text[0] if text else f"{cmd[0]} exit {out.returncode}"


def ensure_nre() -> Path | None:
    dest = CACHE / "N_m3u8DL-RE"
    if dest.is_file() and os.access(dest, os.X_OK):
        return dest
    CACHE.mkdir(parents=True, exist_ok=True)
    blob = CACHE / "nre.tgz"
    try:
        urllib.request.urlretrieve(NRE_URL, blob)
    except OSError as exc:
        print(f"N_m3u8DL-RE download failed: {exc}", flush=True)
        return None
    digest = hashlib.sha256(blob.read_bytes()).hexdigest()
    if digest != NRE_SHA256:
        print(f"N_m3u8DL-RE sha256 mismatch: {digest}", flush=True)
        return None
    with tarfile.open(blob, "r:gz") as tar:
        tar.extractall(CACHE, filter="data")
    if not dest.is_file():
        found = list(CACHE.rglob("N_m3u8DL-RE"))
        if not found:
            print("N_m3u8DL-RE binary missing after extract", flush=True)
            return None
        found[0].replace(dest)
    dest.chmod(0o755)
    return dest


def trim_media_playlist(text: str, media_url: str, segment_count: int) -> tuple[str, list[str]]:
    """Keep headers and the first segment_count media URIs. URIs are absolute."""
    header: list[str] = []
    pairs: list[tuple[list[str], str]] = []
    pending: list[str] = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("#"):
            if pairs or line.startswith("#EXTINF") or line.startswith("#EXT-X-BYTERANGE"):
                pending.append(line)
            elif not pairs:
                header.append(line)
            continue
        pairs.append((pending, urllib.parse.urljoin(media_url, line)))
        pending = []
        if len(pairs) >= segment_count:
            break
    out = list(header)
    urls: list[str] = []
    for tags, url in pairs:
        out.extend(tags)
        out.append(url)
        urls.append(url)
    if not any(line.startswith("#EXT-X-ENDLIST") for line in out):
        out.append("#EXT-X-ENDLIST")
    return "\n".join(out) + "\n", urls


def fetch_text(url: str, timeout: float = 30) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": BROWSER_UA})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", "replace")


def dash_urls(segment_count: int) -> list[str]:
    """Init plus the first segment_count media pieces, video then audio.

    Same window as N_m3u8DL-RE --custom-range 0-(n-1) on this MPD: 4 second
    segments, startNumber 1. Audio uses the same index count.
    """
    urls = []
    for rep, ext in ((DASH_VIDEO_REP, "m4v"), (DASH_AUDIO_REP, "m4a")):
        urls.append(f"{DASH_BASE}{rep}/{rep}_0.{ext}")
        for number in range(1, segment_count + 1):
            urls.append(f"{DASH_BASE}{rep}/{rep}_{number}.{ext}")
    return urls


def write_url_list(path: Path, urls: list[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(f"{url}\n" for url in urls), encoding="utf-8")


def write_aria_input(path: Path, urls: list[str]) -> None:
    """aria2 input file with unique names. Segment basenames collide."""
    lines = []
    for index, url in enumerate(urls):
        lines.append(url)
        lines.append(f"  out={index:04d}.bin")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def ytdlp_cmd(output: Path, url: str, fragments: int | None, aria: bool, extra: list[str]) -> list[str]:
    # --enable-file-urls is bench-only. The app passes https manifest URLs.
    # yt-dlp 2026.12.06 refuses file:// unless this flag is set, and a trimmed
    # public playlist is how every engine is given the same segments.
    file_flag = ["--enable-file-urls"] if url.startswith("file:") else []
    cmd = [
        sys.executable,
        str(YTDLP),
        "--no-update",
        *file_flag,
        "--no-playlist",
        "--newline",
        "--no-mtime",
        "-o",
        str(output),
    ]
    if aria:
        # App: enableAria2c() adds --downloader libaria2c.so and does not pass -N.
        # On desktop the same yt-dlp wrapper drives the aria2c binary on PATH.
        cmd.extend(["--downloader", "aria2c"])
    elif fragments and fragments > 1:
        cmd.extend(["--concurrent-fragments", str(fragments)])
    cmd.extend(extra)
    cmd.append(url)
    return cmd


def nre_cmd(
    binary: Path,
    source: str,
    save_dir: Path,
    tmp_dir: Path,
    threads: int,
    extra: list[str],
) -> list[str]:
    ffmpeg = shutil.which("ffmpeg") or "ffmpeg"
    cmd = [
        str(binary),
        source,
        f"--save-dir={save_dir}",
        "--save-name=media",
        f"--tmp-dir={tmp_dir}",
        f"--thread-count={threads}",
        "--download-retry-count=3",
        "--http-request-timeout=30",
        "--concurrent-download=true",
        "--binary-merge=true",
        "--del-after-done=true",
        "--no-log=true",
        "--no-ansi-color=true",
        "--disable-update-check=true",
        "--use-system-proxy=false",
        "--auto-select",
        f"--ffmpeg-binary-path={ffmpeg}",
        "-M",
        "format=mp4",
        "--header",
        f"User-Agent: {BROWSER_UA}",
    ]
    cmd.extend(extra)
    return cmd


def ghost_cmd(url: str, out_dir: Path, name: str, workers: int) -> list[str]:
    return [
        sys.executable,
        str(SCRIPT),
        "ghost",
        "--url",
        url,
        "--out-dir",
        str(out_dir),
        "--name",
        name,
        "--workers",
        str(workers),
    ]


def fetch_cmd(url_list: Path, out_dir: Path) -> list[str]:
    return [
        sys.executable,
        str(SCRIPT),
        "fetch-list",
        "--list",
        str(url_list),
        "--out-dir",
        str(out_dir),
    ]


def aria_file_cmd(url: str, out_dir: Path, name: str) -> list[str]:
    return [
        "aria2c",
        "--no-conf",
        "-x16",
        "-s16",
        "-j16",
        "--min-split-size=1M",
        "--file-allocation=none",
        "--allow-overwrite=true",
        "--auto-file-renaming=false",
        "--summary-interval=0",
        "--console-log-level=warn",
        "-c",
        f"--user-agent={BROWSER_UA}",
        f"--dir={out_dir}",
        f"--out={name}",
        url,
    ]


def aria_list_cmd(input_file: Path, out_dir: Path) -> list[str]:
    return [
        "aria2c",
        "--no-conf",
        "-x16",
        "-s16",
        "-j16",
        "--min-split-size=1M",
        "--file-allocation=none",
        "--allow-overwrite=true",
        "--auto-file-renaming=false",
        "--summary-interval=0",
        "--console-log-level=warn",
        "-c",
        f"--user-agent={BROWSER_UA}",
        f"--dir={out_dir}",
        "-i",
        str(input_file),
    ]


def curl_file_cmd(url: str, dest: Path) -> list[str]:
    return [
        "curl",
        "-L",
        "--fail",
        "--retry",
        "2",
        "--retry-delay",
        "1",
        "-A",
        BROWSER_UA,
        "-C",
        "-",
        "-o",
        str(dest),
        "-w",
        "curl_ttfb=%{time_starttransfer}\n",
        url,
    ]


def judge(run: dict, expect: int | None, min_bytes: int) -> tuple[bool, str]:
    if run["stop_reason"] == "timeout":
        return False, "timed out"
    if run["returncode"] != 0:
        return False, f"exit {run['returncode']}"
    if run["bytes"] < min_bytes:
        return False, f"only {run['bytes']} bytes"
    if expect is not None and run["bytes"] != expect:
        # A muxed container can land a few KB off a raw segment sum. Progressive
        # files are exact. Callers pass expect only for the progressive file.
        return False, f"size {run['bytes']} != {expect}"
    return True, ""


def cmd_ghost(args: argparse.Namespace) -> int:
    sys.path.insert(0, str(ENGINE_DIR))
    import sleeve_engine

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    task = sleeve_engine.Task(
        args.url,
        {
            "outputDir": str(out_dir),
            "fileName": args.name,
            "subworkerCount": args.workers,
            "headers": {"User-Agent": BROWSER_UA},
        },
    )
    task.step.run()
    snap = task.step.snapshot()
    print(json.dumps(snap), flush=True)
    return 0 if snap.get("state") == sleeve_engine.COMPLETED else 1


def cmd_fetch_list(args: argparse.Namespace) -> int:
    urls = [
        line.strip()
        for line in Path(args.list).read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.startswith("#")
    ]
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    for index, url in enumerate(urls):
        dest = out / f"{index:04d}.bin"
        marker = out / f"{index:04d}.done"
        if marker.exists() and dest.exists() and dest.stat().st_size > 0:
            continue
        cmd = [
            "curl",
            "-L",
            "--fail",
            "--retry",
            "2",
            "--retry-delay",
            "1",
            "-A",
            BROWSER_UA,
            "-o",
            str(dest),
            url,
        ]
        if dest.exists() and dest.stat().st_size > 0:
            cmd[1:1] = ["-C", "-"]
        print(f"fetch {index + 1}/{len(urls)}", flush=True)
        result = subprocess.run(cmd, check=False)
        if result.returncode != 0 and dest.exists() and dest.stat().st_size > 0:
            # Server ignored Range. Drop the partial piece and take it whole.
            dest.unlink()
            retry = [item for item in cmd if item not in ("-C", "-")]
            result = subprocess.run(retry, check=False)
        if result.returncode != 0:
            print(f"fetch failed at {index}: exit {result.returncode}", flush=True)
            return result.returncode or 1
        marker.write_text("ok\n", encoding="utf-8")
    return 0


def prepare_inputs(work: Path) -> dict:
    inputs = work / "inputs"
    inputs.mkdir(parents=True, exist_ok=True)
    hls_text = fetch_text(HLS_MEDIA)
    playlist, hls_urls = trim_media_playlist(hls_text, HLS_MEDIA, HLS_SEGMENTS)
    hls_path = inputs / "hls.m3u8"
    hls_path.write_text(playlist, encoding="utf-8")
    hls_list = inputs / "hls-urls.txt"
    write_url_list(hls_list, hls_urls)
    hls_aria = inputs / "hls-aria.txt"
    write_aria_input(hls_aria, hls_urls)

    # 12 segments: custom-range 0-11.
    dash_list_urls = dash_urls(12)
    dash_list = inputs / "dash-urls.txt"
    write_url_list(dash_list, dash_list_urls)
    dash_aria = inputs / "dash-aria.txt"
    write_aria_input(dash_aria, dash_list_urls)
    mpd_text = fetch_text(DASH_MPD)
    mpd_text, duration_hits = re.subn(
        r'mediaPresentationDuration="PT[^"]+"',
        f'mediaPresentationDuration="PT{DASH_SECONDS}.0S"',
        mpd_text,
        count=1,
    )
    if duration_hits != 1 or "<BaseURL>./</BaseURL>" not in mpd_text:
        raise RuntimeError("Akamai MPD did not match the expected duration and BaseURL")
    mpd_text = mpd_text.replace(
        "<BaseURL>./</BaseURL>",
        "<BaseURL>https://dash.akamaized.net/akamai/bbb_30fps/</BaseURL>",
        1,
    )
    dash_mpd = inputs / "dash-window.mpd"
    dash_mpd.write_text(mpd_text, encoding="utf-8")
    return {
        "hls_playlist": hls_path,
        "hls_uri": hls_path.resolve().as_uri(),
        "hls_list": hls_list,
        "hls_aria": hls_aria,
        "hls_count": len(hls_urls),
        "dash_list": dash_list,
        "dash_aria": dash_aria,
        "dash_count": len(dash_list_urls),
        "dash_mpd": dash_mpd,
        "dash_uri": dash_mpd.resolve().as_uri(),
    }


def case_dir(work: Path, media: str, engine: str, phase: str) -> Path:
    safe = engine.replace(" ", "-")
    return work / "cases" / media / safe / phase


def run_case(case: dict, work: Path) -> dict:
    full_dir = case_dir(work, case["media"], case["engine"], "full")
    if full_dir.exists():
        shutil.rmtree(full_dir)
    print(f"== {case['media']} / {case['engine']} ({case['role']})", flush=True)
    full = run_logged(case["cmd_full"](full_dir), full_dir, case["timeout"])
    ok, why = judge(full, case.get("expect"), case["min_bytes"])
    row = {
        "media": case["media"],
        "engine": case["engine"],
        "role": case["role"],
        "what": case["what"],
        "ok": ok,
        "bytes": full["bytes"],
        "seconds": full["seconds"],
        "mb_s": mb_per_s(full["bytes"], full["seconds"]) if ok else mb_per_s(full["bytes"], full["seconds"]),
        "ttfb_s": full["ttfb_s"],
        "returncode": full["returncode"],
        "error": "" if ok else why,
        "log_tail": full["log_tail"],
        "resume": {"attempted": False, "ok": False, "note": "not requested"},
    }
    status = "ok" if ok else f"FAIL {why}"
    print(
        f"   {status}  {row['mb_s']} MB/s  {full['bytes']} B  "
        f"{full['seconds']}s  ttfb {full['ttfb_s']}",
        flush=True,
    )
    if not case.get("resume") or not ok:
        if case.get("resume") and not ok:
            row["resume"] = {"attempted": False, "ok": False, "note": "skipped because the full run failed"}
        return row

    stop = max(8 * MIB, int(full["bytes"] * 0.45))
    if stop >= full["bytes"]:
        row["resume"] = {
            "attempted": False,
            "ok": False,
            "note": "full run was too small to leave a partial",
        }
        return row
    part_dir = case_dir(work, case["media"], case["engine"], "resume")
    if part_dir.exists():
        shutil.rmtree(part_dir)
    first = run_logged(case["cmd_resume"](part_dir), part_dir, case["timeout"], stop_bytes=stop)
    partial = first["bytes"]
    if first["stop_reason"] != "interrupt" or partial < 1 * MIB:
        row["resume"] = {
            "attempted": True,
            "ok": False,
            "partial_bytes": partial,
            "note": first["stop_reason"] or "finished before the interrupt point",
            "log_tail": first["log_tail"],
        }
        print(f"   resume not interrupted ({row['resume']['note']})", flush=True)
        return row
    second = run_logged(case["cmd_resume"](part_dir), part_dir, case["timeout"])
    second_ok, second_why = judge(second, case.get("expect"), case["min_bytes"])
    ratio = None
    if full["seconds"] > 0:
        ratio = round(second["seconds"] / full["seconds"], 2)
    # Half the bytes should not take as long as the full file. 0.80 leaves
    # room for a slow second connection and for Ghost's final concat.
    # A tool that prints an explicit resume line counts even when the second
    # connection is slower than the first, which a pure time ratio misreads.
    faster = ratio is not None and ratio <= 0.80
    resumed_line = any(
        marker in (second.get("log_tail") or "")
        for marker in (
            "Resuming transfer from byte position",
            "Resuming download",
        )
    )
    resume_ok = second_ok and partial >= 8 * MIB and (faster or resumed_line)
    note = (
        f"second pass {second['seconds']}s vs full {full['seconds']}s "
        f"(ratio {ratio}), partial {partial} bytes"
    )
    if resumed_line and not faster:
        note += (
            ". log shows the transfer continued from the partial. "
            "the second connection was slower, so the clock did not fall"
        )
    elif second_ok and not faster:
        note += ". finished, but not faster than a fresh download, so resume did not stick"
    elif not second_ok:
        note += f". second pass failed: {second_why}"
    row["resume"] = {
        "attempted": True,
        "ok": resume_ok,
        "partial_bytes": partial,
        "bytes": second["bytes"],
        "seconds": second["seconds"],
        "ratio_of_full": ratio,
        "note": note,
        "log_tail": second["log_tail"],
    }
    print(f"   resume {'ok' if resume_ok else 'FAIL'}: {note}", flush=True)
    return row


def build_cases(work: Path, inputs: dict, nre: Path | None, only: str | None) -> list[dict]:
    cases: list[dict] = []

    def add(case: dict) -> None:
        if only and case["media"] != only and case["engine"] != only:
            return
        cases.append(case)

    prog_timeout = 120
    add(
        {
            "media": "progressive",
            "engine": "curl",
            "role": "baseline",
            "what": "single connection, resume with -C -",
            "timeout": prog_timeout,
            "expect": PROGRESSIVE_BYTES,
            "min_bytes": PROGRESSIVE_BYTES,
            "resume": True,
            "cmd_full": lambda d: curl_file_cmd(PROGRESSIVE_URL, d / "file.bin"),
            "cmd_resume": lambda d: curl_file_cmd(PROGRESSIVE_URL, d / "file.bin"),
        }
    )
    add(
        {
            "media": "progressive",
            "engine": "aria2c-x16-s16",
            "role": "reference",
            "what": "aria2c -x16 -s16 -j16 --min-split-size=1M -c",
            "timeout": prog_timeout,
            "expect": PROGRESSIVE_BYTES,
            "min_bytes": PROGRESSIVE_BYTES,
            "resume": True,
            "cmd_full": lambda d: aria_file_cmd(PROGRESSIVE_URL, d, "file.bin"),
            "cmd_resume": lambda d: aria_file_cmd(PROGRESSIVE_URL, d, "file.bin"),
        }
    )
    for workers, role, resume in (
        (4, "probe", False),
        (APP_GHOST_WORKERS, "app", True),
        (16, "probe", False),
    ):
        add(
            {
                "media": "progressive",
                "engine": f"ghost-{workers}",
                "role": role,
                "what": (
                    "app default, 8 workers"
                    if workers == APP_GHOST_WORKERS
                    else f"probe, {workers} workers (engine allows 1..16)"
                ),
                "timeout": prog_timeout,
                "expect": PROGRESSIVE_BYTES,
                "min_bytes": PROGRESSIVE_BYTES,
                "resume": resume,
                "cmd_full": lambda d, w=workers: ghost_cmd(PROGRESSIVE_URL, d, "file.bin", w),
                "cmd_resume": lambda d, w=workers: ghost_cmd(PROGRESSIVE_URL, d, "file.bin", w),
            }
        )
    add(
        {
            "media": "progressive",
            "engine": "ytdlp-N8",
            "role": "app",
            "what": "yt-dlp --concurrent-fragments 8. -N does not split a plain file",
            "timeout": prog_timeout,
            "expect": PROGRESSIVE_BYTES,
            "min_bytes": PROGRESSIVE_BYTES,
            "resume": True,
            "cmd_full": lambda d: ytdlp_cmd(d / "file.bin", PROGRESSIVE_URL, 8, False, []),
            "cmd_resume": lambda d: ytdlp_cmd(d / "file.bin", PROGRESSIVE_URL, 8, False, []),
        }
    )
    add(
        {
            "media": "progressive",
            "engine": "ytdlp-aria2c",
            "role": "app-toggle",
            "what": "app aria2c switch: --downloader aria2c, no extra args, no -N",
            "timeout": prog_timeout,
            "expect": PROGRESSIVE_BYTES,
            "min_bytes": PROGRESSIVE_BYTES,
            "resume": True,
            "cmd_full": lambda d: ytdlp_cmd(d / "file.bin", PROGRESSIVE_URL, None, True, []),
            "cmd_resume": lambda d: ytdlp_cmd(d / "file.bin", PROGRESSIVE_URL, None, True, []),
        }
    )

    hls_src = str(inputs["hls_playlist"])
    hls_uri = inputs["hls_uri"]
    dash_uri = inputs["dash_uri"]
    hls_timeout = 180
    add(
        {
            "media": "hls",
            "engine": "curl",
            "role": "baseline",
            "what": f"sequential curl of {inputs['hls_count']} MPEG-TS segments",
            "timeout": hls_timeout,
            "expect": None,
            "min_bytes": 5 * MIB,
            "resume": True,
            "cmd_full": lambda d: fetch_cmd(inputs["hls_list"], d),
            "cmd_resume": lambda d: fetch_cmd(inputs["hls_list"], d),
        }
    )
    add(
        {
            "media": "hls",
            "engine": "aria2c-x16-s16",
            "role": "reference",
            "what": "same segments, aria2c -x16 -s16 -j16 -c",
            "timeout": hls_timeout,
            "expect": None,
            "min_bytes": 5 * MIB,
            "resume": True,
            "cmd_full": lambda d: aria_list_cmd(inputs["hls_aria"], d),
            "cmd_resume": lambda d: aria_list_cmd(inputs["hls_aria"], d),
        }
    )
    if nre is not None:
        for threads, role, resume in (
            (APP_NRE_THREADS, "app", True),
            (16, "probe", False),
            (32, "probe", False),
        ):
            add(
                {
                    "media": "hls",
                    "engine": f"nm3u8-{threads}",
                    "role": role,
                    "what": f"app flags, --thread-count {threads}, ffmpeg mux to mp4",
                    "timeout": hls_timeout,
                    "expect": None,
                    "min_bytes": 5 * MIB,
                    "resume": resume,
                    "cmd_full": lambda d, t=threads: nre_cmd(nre, hls_src, d / "save", d / "tmp", t, []),
                    "cmd_resume": lambda d, t=threads: nre_cmd(
                        nre, hls_src, d / "save", d / "tmp", t, []
                    ),
                }
            )
    for fragments, role, resume, label in (
        (1, "probe", False, "yt-dlp default fragment concurrency, and what the aria2c switch leaves HLS on"),
        (APP_YTDLP_FRAGMENTS, "app", True, "app default --concurrent-fragments 8"),
        (16, "probe", False, "probe -N 16"),
    ):
        add(
            {
                "media": "hls",
                "engine": f"ytdlp-N{fragments}",
                "role": role,
                "what": label,
                "timeout": hls_timeout,
                "expect": None,
                "min_bytes": 5 * MIB,
                "resume": resume,
                "cmd_full": lambda d, n=fragments: ytdlp_cmd(
                    d / "media.%(ext)s", hls_uri, n, False, []
                ),
                "cmd_resume": lambda d, n=fragments: ytdlp_cmd(
                    d / "media.%(ext)s", hls_uri, n, False, []
                ),
            }
        )
    add(
        {
            "media": "hls",
            "engine": "ytdlp-aria2c",
            "role": "app-toggle",
            "what": "aria2c switch on an HLS playlist. aria2c does not own m3u8, and -N is not passed",
            "timeout": hls_timeout,
            "expect": None,
            "min_bytes": 5 * MIB,
            "resume": False,
            "cmd_full": lambda d: ytdlp_cmd(d / "media.%(ext)s", hls_uri, None, True, []),
            "cmd_resume": lambda d: ytdlp_cmd(d / "media.%(ext)s", hls_uri, None, True, []),
        }
    )

    dash_timeout = 240
    add(
        {
            "media": "dash",
            "engine": "curl",
            "role": "baseline",
            "what": "sequential curl of 4K init+12 segments and the matching audio",
            "timeout": dash_timeout,
            "expect": None,
            "min_bytes": 5 * MIB,
            "resume": True,
            "cmd_full": lambda d: fetch_cmd(inputs["dash_list"], d),
            "cmd_resume": lambda d: fetch_cmd(inputs["dash_list"], d),
        }
    )
    add(
        {
            "media": "dash",
            "engine": "aria2c-x16-s16",
            "role": "reference",
            "what": "same DASH pieces, aria2c -x16 -s16 -j16 -c",
            "timeout": dash_timeout,
            "expect": None,
            "min_bytes": 5 * MIB,
            "resume": True,
            "cmd_full": lambda d: aria_list_cmd(inputs["dash_aria"], d),
            "cmd_resume": lambda d: aria_list_cmd(inputs["dash_aria"], d),
        }
    )
    if nre is not None:
        for threads, role, resume in (
            (APP_NRE_THREADS, "app", True),
            (16, "probe", False),
            (32, "probe", False),
        ):
            add(
                {
                    "media": "dash",
                    "engine": f"nm3u8-{threads}",
                    "role": role,
                    "what": (
                        "app flags plus --custom-range "
                        f"{DASH_RANGE} so auto-select's 4K ladder stops at {DASH_SECONDS}s"
                    ),
                    "timeout": dash_timeout,
                    "expect": None,
                    "min_bytes": 5 * MIB,
                    "resume": resume,
                    "cmd_full": lambda d, t=threads: nre_cmd(
                        nre,
                        DASH_MPD,
                        d / "save",
                        d / "tmp",
                        t,
                        ["--custom-range", DASH_RANGE],
                    ),
                    "cmd_resume": lambda d, t=threads: nre_cmd(
                        nre,
                        DASH_MPD,
                        d / "save",
                        d / "tmp",
                        t,
                        ["--custom-range", DASH_RANGE],
                    ),
                }
            )
    for fragments, role, resume in (
        (1, "probe", False),
        (APP_YTDLP_FRAGMENTS, "app", True),
        (16, "probe", False),
    ):
        add(
            {
                "media": "dash",
                "engine": f"ytdlp-N{fragments}",
                "role": role,
                "what": (
                    f"yt-dlp native DASH, -N {fragments}, "
                    f"manifest trimmed to {DASH_SECONDS}s. No --download-sections "
                    "(that flag switches the app's default path onto ffmpeg)"
                ),
                "timeout": dash_timeout,
                "expect": None,
                "min_bytes": 5 * MIB,
                "resume": resume,
                "cmd_full": lambda d, n=fragments: ytdlp_cmd(
                    d / "media.%(ext)s", dash_uri, n, False, []
                ),
                "cmd_resume": lambda d, n=fragments: ytdlp_cmd(
                    d / "media.%(ext)s", dash_uri, n, False, []
                ),
            }
        )
    add(
        {
            "media": "dash",
            "engine": "ytdlp-aria2c",
            "role": "app-toggle",
            "what": "aria2c switch on the trimmed DASH manifest. aria2c does not own dash, and -N is not passed",
            "timeout": dash_timeout,
            "expect": None,
            "min_bytes": 5 * MIB,
            "resume": False,
            "cmd_full": lambda d: ytdlp_cmd(d / "media.%(ext)s", dash_uri, None, True, []),
            "cmd_resume": lambda d: ytdlp_cmd(d / "media.%(ext)s", dash_uri, None, True, []),
        }
    )

    # Same 100 MiB shape as the OVH file, on a host that answers Range with 206.
    for engine, role, resume, what, cmd in (
        (
            "curl",
            "baseline",
            True,
            "single connection",
            lambda d: curl_file_cmd(CACHEFLY_URL, d / "file.bin"),
        ),
        (
            "aria2c-x16-s16",
            "reference",
            False,
            "aria2c -x16 -s16 -j16 --min-split-size=1M -c",
            lambda d: aria_file_cmd(CACHEFLY_URL, d, "file.bin"),
        ),
        (
            "ghost-8",
            "app",
            True,
            "app default, 8 workers",
            lambda d: ghost_cmd(CACHEFLY_URL, d, "file.bin", 8),
        ),
        (
            "ghost-16",
            "probe",
            False,
            "probe, 16 workers, the engine cap",
            lambda d: ghost_cmd(CACHEFLY_URL, d, "file.bin", 16),
        ),
        (
            "ytdlp-N8",
            "app",
            False,
            "yt-dlp --concurrent-fragments 8 on a plain file",
            lambda d: ytdlp_cmd(d / "file.bin", CACHEFLY_URL, 8, False, []),
        ),
    ):
        add(
            {
                "media": "cachefly",
                "engine": engine,
                "role": role,
                "what": what,
                "timeout": prog_timeout,
                "expect": CACHEFLY_BYTES,
                "min_bytes": CACHEFLY_BYTES,
                "resume": resume,
                "cmd_full": cmd,
                "cmd_resume": cmd,
            }
        )
    return cases


def run_youtube(work: Path) -> dict:
    """One short public video through the app's player_client ladder."""
    print("== youtube / ytdlp ladder", flush=True)
    attempts = []
    winner = None
    for clients in YOUTUBE_LADDER:
        label = clients or "default"
        dest = case_dir(work, "youtube", f"ytdlp-{label}", "full")
        if dest.exists():
            shutil.rmtree(dest)
        extra = ["-f", "b[height<=360]/bv*[height<=360]+ba/b[height<=360]/b"]
        if clients:
            extra = ["--extractor-args", f"youtube:player_client={clients}"] + extra
        cmd = ytdlp_cmd(dest / "media.%(ext)s", YOUTUBE_URL, APP_YTDLP_FRAGMENTS, False, extra)
        run = run_logged(cmd, dest, 50)
        ok, why = judge(run, None, 50 * 1024)
        attempts.append(
            {
                "client": label,
                "ok": ok,
                "bytes": run["bytes"],
                "seconds": run["seconds"],
                "mb_s": mb_per_s(run["bytes"], run["seconds"]) if ok else None,
                "ttfb_s": run["ttfb_s"],
                "error": "" if ok else why,
                "log_tail": run["log_tail"],
            }
        )
        print(f"   client {label}: {'ok' if ok else why}", flush=True)
        if ok:
            winner = attempts[-1]
            break
    ok = winner is not None
    return {
        "media": "youtube",
        "engine": "ytdlp-N8",
        "role": "app",
        "what": "short public video, app client ladder, -N 8, height <= 360",
        "url": YOUTUBE_URL,
        "ok": ok,
        "bytes": None if winner is None else winner["bytes"],
        "seconds": None if winner is None else winner["seconds"],
        "mb_s": None if winner is None else winner["mb_s"],
        "ttfb_s": None if winner is None else winner["ttfb_s"],
        "returncode": 0 if ok else 1,
        "error": "" if ok else "every client on the app ladder was refused",
        "attempts": attempts,
        "resume": {
            "attempted": False,
            "ok": False,
            "note": "not measured. the video never started" if not ok else "skipped",
        },
        "log_tail": attempts[-1]["log_tail"] if attempts else "",
    }


def ratio(part: float | None, whole: float | None) -> float | None:
    if part is None or not whole:
        return None
    return round(part / whole, 2)


def print_table(rows: list[dict]) -> None:
    by_key = {(row["media"], row["engine"]): row for row in rows}
    print("\nmedia        engine            role        ok   MB/s   vs curl  vs aria   ttfb   resume", flush=True)
    for row in rows:
        curl = by_key.get((row["media"], "curl"))
        aria = by_key.get((row["media"], "aria2c-x16-s16"))
        curl_s = curl["mb_s"] if curl and curl["ok"] else None
        aria_s = aria["mb_s"] if aria and aria["ok"] else None
        resume = row.get("resume") or {}
        if not resume.get("attempted"):
            resume_cell = "-"
        elif resume.get("ok"):
            resume_cell = "yes"
        else:
            resume_cell = "no"
        print(
            f"{row['media']:<12} {row['engine']:<17} {row['role']:<11} "
            f"{'yes' if row['ok'] else 'no':<4} "
            f"{str(row['mb_s'] if row['ok'] else '-'):>6}  "
            f"{str(ratio(row['mb_s'] if row['ok'] else None, curl_s)):>7}  "
            f"{str(ratio(row['mb_s'] if row['ok'] else None, aria_s)):>7}  "
            f"{str(row.get('ttfb_s')):>6}  {resume_cell}",
            flush=True,
        )


def settings_blob() -> dict:
    return {
        "ghost_workers_app": APP_GHOST_WORKERS,
        "ghost_workers_low_ram": 4,
        "ghost_chunk_bytes": 65536,
        "ghost_connect_timeout_s": 30,
        "ghost_step_down": [8, 4, 2, 1],
        "ghost_throttle_bps": 32 * 1024,
        "ghost_throttle_grace_s": 12,
        "ytdlp_concurrent_fragments_app": APP_YTDLP_FRAGMENTS,
        "ytdlp_retries": 10,
        "ytdlp_fragment_retries": 10,
        "ytdlp_http_chunk_size": None,
        "ytdlp_aria2_when_enabled": "-x16 -j16 -s16 --min-split-size=1M --always-resume=false",
        "nm3u8_threads_app": APP_NRE_THREADS,
        "nm3u8_threads_low_ram": 4,
        "nm3u8_tool_default_threads": 4,
        "nm3u8_retry": 3,
        "nm3u8_timeout_s": 30,
        "nm3u8_tool_default_timeout_s": 100,
        "aria2c_preference_disables": ["ghost", "nm3u8"],
        "progressive_url": PROGRESSIVE_URL,
        "cachefly_url": CACHEFLY_URL,
        "hls_media": HLS_MEDIA,
        "hls_segments": HLS_SEGMENTS,
        "dash_mpd": DASH_MPD,
        "dash_range": DASH_RANGE,
        "youtube_url": YOUTUBE_URL,
        "mb_s": "decimal megabytes per second, bytes / 1e6 / seconds, wall clock",
    }


def cmd_run(args: argparse.Namespace) -> int:
    if not YTDLP.is_file():
        print(f"missing vendored yt-dlp: {YTDLP}", flush=True)
        return 1
    if not tool_ok("curl"):
        print("curl is required for the baseline", flush=True)
        return 1
    work = Path(args.work)
    if work.exists() and args.fresh:
        shutil.rmtree(work)
    work.mkdir(parents=True, exist_ok=True)
    nre = ensure_nre()
    print("preparing playlists", flush=True)
    inputs = prepare_inputs(work)
    print(
        f"hls segments {inputs['hls_count']}, dash pieces {inputs['dash_count']}",
        flush=True,
    )
    versions = {
        "python": sys.version.split()[0],
        "ytdlp": version_line([sys.executable, str(YTDLP), "--version"]),
        "curl": version_line(["curl", "--version"]),
        "aria2c": version_line(["aria2c", "--version"]) if tool_ok("aria2c") else "missing",
        "ffmpeg": version_line(["ffmpeg", "-version"]) if tool_ok("ffmpeg") else "missing",
        "nm3u8": version_line([str(nre), "--version"]) if nre else "missing",
    }
    rows: list[dict] = []
    out_path = Path(args.out)

    def dump() -> None:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "generated": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "host": " ".join(os.uname()),
            "versions": versions,
            "settings": settings_blob(),
            "inputs": {key: str(value) for key, value in inputs.items()},
            "cases": rows,
        }
        out_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")

    if not tool_ok("aria2c"):
        print("aria2c is not on PATH. reference rows will be missing.", flush=True)
    cases = build_cases(work, inputs, nre, args.only)
    if args.only == "youtube":
        cases = []
    for index, case in enumerate(cases):
        if case["engine"].startswith("aria2") and not tool_ok("aria2c"):
            rows.append(
                {
                    "media": case["media"],
                    "engine": case["engine"],
                    "role": case["role"],
                    "what": case["what"],
                    "ok": False,
                    "bytes": 0,
                    "seconds": 0,
                    "mb_s": None,
                    "ttfb_s": None,
                    "error": "aria2c missing",
                    "resume": {"attempted": False, "ok": False, "note": "tool missing"},
                }
            )
            continue
        rows.append(run_case(case, work))
        dump()
        if index + 1 < len(cases):
            time.sleep(1.5)
    if args.only in (None, "youtube"):
        rows.append(run_youtube(work))
        dump()
    print_table(rows)
    print(f"\nwrote {out_path}", flush=True)
    return 0


def self_check() -> int:
    text = "\n".join(
        [
            "#EXTM3U",
            "#EXT-X-VERSION:3",
            "#EXT-X-TARGETDURATION:10",
            "#EXTINF:10.0,",
            "dir_a/seg.ts",
            "#EXTINF:10.0,",
            "dir_b/seg.ts",
            "#EXTINF:10.0,",
            "dir_c/seg.ts",
            "#EXT-X-ENDLIST",
        ]
    )
    body, urls = trim_media_playlist(
        text,
        "https://cdn.example/master/index.m3u8",
        2,
    )
    assert urls == [
        "https://cdn.example/master/dir_a/seg.ts",
        "https://cdn.example/master/dir_b/seg.ts",
    ], urls
    assert "dir_c" not in body
    assert body.strip().endswith("#EXT-X-ENDLIST")
    assert "#EXT-X-TARGETDURATION:10" in body
    dash = dash_urls(2)
    assert dash[0].endswith("_0.m4v")
    assert dash[1].endswith("_1.m4v")
    assert dash[2].endswith("_2.m4v")
    assert any(item.endswith("_0.m4a") for item in dash)
    assert len(dash) == 6
    print("self-check ok")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Benchmark Sleeve download engines")
    sub = parser.add_subparsers(dest="cmd")

    run = sub.add_parser("run", help="time the engines (default)")
    run.add_argument("--work", default="/tmp/sleeve-bench-work")
    run.add_argument("--out", default=str(SCRIPT.parent / "last-run.json"))
    run.add_argument("--only", default=None, help="media name or engine name")
    run.add_argument("--fresh", action="store_true")
    run.set_defaults(func=cmd_run)

    ghost = sub.add_parser("ghost")
    ghost.add_argument("--url", required=True)
    ghost.add_argument("--out-dir", required=True)
    ghost.add_argument("--name", required=True)
    ghost.add_argument("--workers", type=int, default=APP_GHOST_WORKERS)
    ghost.set_defaults(func=cmd_ghost)

    fetch = sub.add_parser("fetch-list")
    fetch.add_argument("--list", required=True)
    fetch.add_argument("--out-dir", required=True)
    fetch.set_defaults(func=cmd_fetch_list)

    check = sub.add_parser("self-check")
    check.set_defaults(func=lambda _args: self_check())
    return parser


def main(argv: list[str]) -> int:
    parser = build_parser()
    if not argv or argv[0] not in {"run", "ghost", "fetch-list", "self-check", "-h", "--help"}:
        argv = ["run", *argv]
    args = parser.parse_args(argv)
    result = args.func(args)
    return int(result or 0)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
