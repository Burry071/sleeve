"""Writes the host table the in-app browser uses to show a download chip.

Usage: python3 scripts/gen_ytdlp_sites.py path/to/yt-dlp > app/src/main/assets/ytdlp_sites.txt

Reads every extractor's _VALID_URL from the given yt-dlp zipapp and keeps the
literal domains in it. Hosts only, one per line, sorted; no URLs or paths.
"""
import os
import re
import sys

_DOMAIN = re.compile(r"(?<![a-z0-9-])((?:[a-z0-9][a-z0-9-]*\.)+[a-z]{2,12})(?![a-z0-9-])")
_ALTERNATION = re.compile(r"((?:[a-z0-9-]+\.)+)\(\?:([a-z.|]+)\)")
_ANY_TLD = re.compile(r"((?:[a-z0-9-]+\.)+)\[a-z\]\{\d(?:,\d)?\}")
_NOT_TLD = {
    "html", "htm", "php", "aspx", "asp", "jsp", "json", "xml", "mp4", "mp3", "m3u8",
    "mpd", "js", "css", "png", "jpg", "jpeg", "gif", "swf", "flv", "webm", "cgi", "shtml",
}


def _load_tlds():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "iana_tlds.txt")
    with open(path, encoding="ascii") as fh:
        return {line.strip().lower() for line in fh if line.strip() and not line.startswith("#")}


# Real top-level domains only (IANA list, refreshed with the script): drops
# regex fragments such as "mp3.zing" that look like hosts but are not.
_TLDS = _load_tlds()


def _expand(text):
    """example.(?:com|net) adds both hosts; example.[a-z]{2,3} adds example.com."""
    extra = []
    for match in _ALTERNATION.finditer(text):
        extra += [match.group(1) + tld for tld in match.group(2).split("|") if tld]
    for match in _ANY_TLD.finditer(text):
        extra.append(match.group(1) + "com")
    return text + " " + " ".join(extra)


def hosts_from_pattern(pattern):
    text = _expand(pattern.lower().replace("\\.", ".").replace("\\-", "-"))
    found = set()
    for match in _DOMAIN.finditer(text):
        host = match.group(1).strip(".")
        tld = host.rsplit(".", 1)[-1]
        if tld in _NOT_TLD or tld not in _TLDS:
            continue
        if host.startswith("www."):
            host = host[4:]
        if host.count(".") >= 1:
            found.add(host)
    return found


def collect(classes):
    hosts = set()
    for ie in classes:
        if ie.ie_key() == "Generic":
            continue
        valid = getattr(ie, "_VALID_URL", None)
        if not valid:
            continue
        for pattern in [valid] if isinstance(valid, str) else list(valid):
            hosts |= hosts_from_pattern(pattern)
    return hosts


def main(argv):
    sys.path.insert(0, argv[1])
    from yt_dlp.extractor import gen_extractor_classes

    for host in sorted(collect(gen_extractor_classes())):
        print(host)


if __name__ == "__main__":
    main(sys.argv)
