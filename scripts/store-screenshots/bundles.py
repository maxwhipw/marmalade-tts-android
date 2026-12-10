#!/usr/bin/env python3
"""Make sure the engine bundles demo.json sideloads are in a local cache and are
exactly the archives the app's catalog names (file name and sha256 from
app/src/main/java/app/marmalade/tts/install/PocketBundleReleases.kt).

  python3 bundles.py <cache dir>      # check, downloading any that are missing

A missing archive is fetched from the catalog's own URL (the public engines
release). Before a release's bundles are uploaded, copy the staged archives
into the cache by hand; their sha256 must still match the catalog.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.normpath(os.path.join(HERE, "..", ".."))
RELEASES = os.path.join(REPO, "app/src/main/java/app/marmalade/tts/install/PocketBundleReleases.kt")
URL_BASE = "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download"

_ROW = re.compile(r'"(?P<root>[\w-]+)" to PocketBundleRelease\("(?P<file>[^"]+)", "(?P<sha>[0-9a-f]{64})"')
_TAG = re.compile(r'const val TAG: String = "([^"]+)"')


def catalog(text: str) -> tuple[str, dict[str, tuple[str, str]]]:
    """PocketBundleReleases.kt -> (release tag, {root: (file, sha256)})."""
    tag = _TAG.search(text)
    rows = {m["root"]: (m["file"], m["sha"]) for m in _ROW.finditer(text)}
    if not tag or not rows:
        raise ValueError("PocketBundleReleases.kt changed shape; update bundles.py")
    return tag.group(1), rows


def check(demo_bundles: list[dict], tag: str, rows: dict[str, tuple[str, str]]) -> list[str]:
    """Problems with demo.json's bundle list against the catalog (empty = fine)."""
    problems = []
    for b in demo_bundles:
        want = rows.get(b["root"])
        if want is None:
            problems.append(f"{b['root']}: not in the catalog")
        elif want[0] != b["file"]:
            problems.append(f"{b['root']}: demo.json says {b['file']}, the catalog ships {want[0]} (update demo.json)")
    return problems


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def main(argv: list[str]) -> int:
    if len(argv) != 1 or argv[0].startswith("-"):   # "--help" is not a cache dir (it once downloaded into ./--help)
        print(__doc__, file=sys.stderr)
        return 0 if argv and argv[0] in ("-h", "--help") else 2
    cache = argv[0]
    os.makedirs(cache, exist_ok=True)
    with open(os.path.join(HERE, "demo.json"), encoding="utf-8") as f:
        demo = json.load(f)
    with open(RELEASES, encoding="utf-8") as f:
        tag, rows = catalog(f.read())
    problems = check(demo["bundles"], tag, rows)
    if problems:
        print("\n".join(problems), file=sys.stderr)
        return 1
    for b in demo["bundles"]:
        path = os.path.join(cache, b["file"])
        if not os.path.exists(path):
            url = f"{URL_BASE}/{tag}/{b['file']}"
            print(f"downloading {url}")
            subprocess.run(["curl", "-fL", "--connect-timeout", "30", "--max-time", "1800",
                            "-A", "marmalade-store-shots", "-o", path + ".part", url], check=True)
            os.replace(path + ".part", path)
        got, want = sha256(path), rows[b["root"]][1]
        if got != want:
            os.replace(path, path + ".bad")   # out of the way, so the next run fetches it again
            print(f"{path}: sha256 {got} is not the catalog's {want} (moved to .bad)", file=sys.stderr)
            return 1
        print(f"ok {b['file']}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
