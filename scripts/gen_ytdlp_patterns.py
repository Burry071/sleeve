"""Writes the URL pattern table the in-app browser uses to decide which pages yt-dlp can download.

Usage: python3 scripts/gen_ytdlp_patterns.py path/to/yt-dlp > app/src/main/assets/ytdlp_patterns.txt

One line per extractor pattern: IE key, a tab, then the _VALID_URL regex converted to
java.util.regex syntax (the app matches it from the start of the URL, like re.match).

Left out: the generic extractor, catch-alls that match any URL, and extractors that cover
listings rather than one video (search, feeds, a user's or channel's front page, consent and
other redirect helpers, and the extractor that only refuses DRM sites). A page only counts when a pattern here matches it.
"""
import re
import sys

_LISTING = re.compile(
    r"(Search|SearchURL|Feed|Feeds|Recommended|Subscriptions?|History|WatchLater|Favorites?|"
    r"Notifications|Trending|Home|Account|Login|User|Users|Channel|Channels|Tab|Profile|"
    r"Consent|Redirect|Truncated|Mistakes|Unsupported|KnownDRM)(?:URL|ID)?$"
)
_PROBES = ("https://zz-no-such-site.example/a/b", "http://zz-no-such-site.example/")


def strip_verbose(pattern):
    """Removes the whitespace and comments that (?x) ignores, and the flag itself."""
    out, in_class, i = [], False, 0
    while i < len(pattern):
        c = pattern[i]
        if c == "\\" and i + 1 < len(pattern):
            out.append(pattern[i : i + 2])
            i += 2
            continue
        if in_class:
            if c == "]":
                in_class = False
            out.append(c)
        elif c == "[":
            in_class = True
            out.append(c)
        elif c == "#":
            while i < len(pattern) and pattern[i] != "\n":
                i += 1
            continue
        elif not c.isspace():
            out.append(c)
        i += 1
    return "".join(out)


def to_java(pattern):
    """Python regex to java.util.regex, or None when it has no equivalent."""
    if pattern.startswith("(?x)") or pattern.startswith("(?xi)") or pattern.startswith("(?ix)"):
        flags = pattern[2 : pattern.index(")")].replace("x", "")
        pattern = ("(?%s)" % flags if flags else "") + strip_verbose(pattern[pattern.index(")") + 1 :])
    if "(?P=" in pattern:
        return None
    pattern = re.sub(r"\{,(\d+)\}", r"{0,\1}", pattern)
    out, in_class, i = [], False, 0
    # One entry per open group: [is a conditional, has a top-level alternative].
    groups = []
    while i < len(pattern):
        c = pattern[i]
        if c == "\\" and i + 1 < len(pattern):
            nxt = pattern[i + 1]
            out.append("\\z" if nxt == "Z" else pattern[i : i + 2])
            i += 2
            continue
        if in_class:
            if c == "]":
                in_class = False
                out.append(c)
            elif c == "[":
                out.append("\\[")
            elif c == "&" and pattern[i + 1 : i + 2] == "&":
                out.append("\\&")
            else:
                out.append(c)
        elif c == "[":
            in_class = True
            out.append(c)
            if pattern[i + 1 : i + 2] == "^":
                out.append("^")
                i += 1
            if pattern[i + 1 : i + 2] == "]":
                out.append("\\]")
                i += 1
        elif pattern.startswith("(?P<", i):
            i = pattern.index(">", i) + 1
            out.append("(")
            groups.append([False, False])
            continue
        elif pattern.startswith("(?(", i):
            # (?(ref)yes|no) has no java form. Widen it to (?:yes|no), or (?:yes)? with no else.
            i = pattern.index(")", i) + 1
            out.append("(?:")
            groups.append([True, False])
            continue
        elif c == "(":
            groups.append([False, False])
            out.append(c)
        elif c == "|" and groups:
            groups[-1][1] = True
            out.append(c)
        elif c == ")" and groups:
            conditional, has_alt = groups.pop()
            out.append(")?" if conditional and not has_alt else ")")
        else:
            out.append(c)
        i += 1
    return "".join(out).replace("(?u)", "")


def patterns_of(ie):
    valid = getattr(ie, "_VALID_URL", None)
    if isinstance(valid, str):
        return [valid]
    if isinstance(valid, (list, tuple)):
        return [v for v in valid if isinstance(v, str)]
    return []


def collect(classes):
    rows = set()
    for ie in classes:
        key = ie.ie_key()
        if key == "Generic" or _LISTING.search(key):
            continue
        for pattern in patterns_of(ie):
            try:
                compiled = re.compile(pattern, re.VERBOSE if pattern.startswith("(?x") else 0)
            except re.error:
                continue
            # A pattern that accepts a made-up address would call every page downloadable.
            if any(compiled.match(probe) for probe in _PROBES):
                continue
            java = to_java(pattern)
            if java and "\n" not in java and "\t" not in java:
                rows.add("%s\t%s" % (key, java))
    return sorted(rows)


def main(argv):
    sys.path.insert(0, argv[1])
    from yt_dlp.extractor import gen_extractor_classes

    for row in collect(gen_extractor_classes()):
        print(row)


if __name__ == "__main__":
    main(sys.argv)
