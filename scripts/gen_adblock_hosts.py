"""Builds the ad block table bundled with each release.

Usage: python3 scripts/gen_adblock_hosts.py easylist.txt easyprivacy.txt > app/src/main/assets/adblock_hosts.bin

Keeps the rules the app can apply exactly: ||host^ blocks with no options,
@@||host^ exceptions, and ||host^$third-party blocks, which the app only
applies to requests from another site. Any other option (ping, script, popup,
domain=...) limits a rule to some requests, so that rule is skipped rather than
widened to the whole host. Output is gzipped text, one host per line,
third-party-only hosts prefixed with |, exceptions with @@, sorted so builds are
reproducible.
"""
import gzip
import io
import sys

THIRD_PARTY = {"third-party", "3p"}
NEUTRAL = {"important"}


def _kind(options, exception):
    """'all', 'third' or None (skip) for a rule's option list."""
    opts = {o.strip().lower() for o in options.split(",") if o.strip()} if options else set()
    if exception:
        # Widening an exception only lets more through, which never breaks a page.
        return None if any(o.startswith("domain=") or o == "badfilter" for o in opts) else "all"
    opts -= NEUTRAL
    if not opts:
        return "all"
    if opts <= THIRD_PARTY:
        return "third"
    return None


def parse(lines):
    """Returns (blocked, allowed): the rules that apply to every request."""
    blocked, _, allowed = parse_rules(lines)
    return blocked, allowed


def parse_rules(lines):
    """Returns (blocked, third_party, allowed) host sets."""
    blocked, third_party, allowed = set(), set(), set()
    for raw in lines:
        line = raw.strip()
        if not line or line.startswith(("!", "[")) or "##" in line or "#@#" in line or "#?#" in line:
            continue
        exception = line.startswith("@@")
        body = line[2:] if exception else line
        if not body.startswith("||"):
            continue
        rule, _, options = body.partition("$")
        kind = _kind(options, exception)
        if kind is None:
            continue
        host = rule[2:]
        for suffix in ("^|", "^"):
            if host.endswith(suffix):
                host = host[: -len(suffix)]
                break
        if not host or any(c in host for c in "/*^:|"):
            continue
        host = host.lower()
        if exception:
            allowed.add(host)
        elif kind == "third":
            third_party.add(host)
        else:
            blocked.add(host)
    return blocked, third_party - blocked, allowed


def render(blocked, third_party, allowed):
    out = io.StringIO()
    for host in sorted(blocked):
        out.write(host + "\n")
    for host in sorted(third_party):
        out.write("|" + host + "\n")
    for host in sorted(allowed):
        out.write("@@" + host + "\n")
    return gzip.compress(out.getvalue().encode("utf-8"), compresslevel=9, mtime=0)


def main(paths):
    lines = []
    for path in paths:
        with open(path, encoding="utf-8", errors="replace") as fh:
            lines += fh.read().splitlines()
    blocked, third_party, allowed = parse_rules(lines)
    sys.stdout.buffer.write(render(blocked, third_party, allowed))
    print(f"{len(blocked)} blocked, {len(third_party)} third-party only, {len(allowed)} allowed", file=sys.stderr)


if __name__ == "__main__":
    main(sys.argv[1:])
