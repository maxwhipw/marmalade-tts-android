#!/usr/bin/env python3
"""Checks before the staged engine archives go up to the public engines repo (#185).

Run it on the staged release, read every line, and only then ask Max for the
upload. It never uploads: it prints the `gh` commands for whoever has his yes.

  1. data-curator's scripts/check-donor-withdrawals.py: every Kyutai donor
     voice in the library is still published (donors can withdraw).
  2. Every voice the bundles carry (library.json) is still `ready` at
     data-curator's --ref; a withdrawn or blocked one needs a resync that
     retires it before anything ships. A voice pinned to another recording
     (config.json's recording_overrides, #187) is named, with its note.
  3. Each staged Pocket archive: its sha256 matches SHA256SUMS, the release's
     sizes.json equals bundles.json, the catalog (PocketBundleReleases.kt)
     names it with that sha256 and size, and its own bundle.json lists the
     voices and recording sha256s bundles.json says, none of them a forbidden
     VCTK clip.
  4. Each --pack archive matches its VoicePackCatalog entry (sha256, size).
  5. With --remote: every catalog download is on the GitHub releases
     (read-only `gh release view`), except the staged ones still to upload.
     After the upload, rerun with --uploaded: then nothing may be missing.

usage: pre_upload_check.py [--release ~/coding/scratch/c187/release]
                           [--pack ~/coding/scratch/chaowen-173/pack/zh-chaowen-medium.tar.gz]
                           [--curator ~/coding/data-curator] [--ref main] [--remote | --uploaded]
Exit 1 if any check fails.
"""
import argparse, hashlib, json, re, subprocess, sys, tarfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
from build_bundles import FORBIDDEN  # noqa: E402

REPO = "maxwhipw/marmalade-tts-android-engines"
INSTALL = ROOT / "app/src/main/java/app/marmalade/tts/install"
SCRATCH = Path.home() / "coding/scratch"


class Report:
    def __init__(self):
        self.failed = 0

    def ok(self, msg):
        print(f"  ok    {msg}")

    def fail(self, msg):
        self.failed += 1
        print(f"  FAIL  {msg}")

    def note(self, msg):
        print(f"  note  {msg}")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def pocket_catalog(text):
    """PocketBundleReleases.kt -> (tag, {root: (file, sha256, size)})."""
    tag = re.search(r'const val TAG: String = "([^"]+)"', text).group(1)
    rows = re.findall(r'"([\w-]+)" to PocketBundleRelease\("([^"]+)", "([0-9a-f]{64})", (\d+)L, \d+L\)', text)
    return tag, {root: (file, sha, int(size)) for root, file, sha, size in rows}


def pack_catalog(text):
    """VoicePackCatalog.kt -> (tag, {packId: (sha256, size, released)})."""
    tag = re.search(r'PACK_RELEASE_BASE_URL: String =\s*"[^"]*/releases/download/([^"/]+)"', text).group(1)
    packs = {}
    for block in re.split(r"\n    val \w+: VoicePack = ", text)[1:]:
        pid = re.search(r'packId = "([^"]+)"', block)
        sha = re.search(r'sha256 = "([0-9a-f]{64})"', block)
        size = re.search(r"sizeBytes = ([\d_]+)L", block)
        if pid and sha and size:
            packs[pid.group(1)] = (sha.group(1), int(size.group(1).replace("_", "")), "released = true" in block)
    return tag, packs


def engine_urls(text):
    """EngineCatalog.kt's fixed download URLs on the engines repo -> [(tag, file)]."""
    return re.findall(rf'https://github\.com/{REPO}/releases/download/(v\d+)/([\w.-]+)"', text)


def bundle_json(archive, root):
    """The archive's own <root>/bundle.json, read from the stream (it sorts near the front)."""
    with tarfile.open(archive, "r|gz") as t:
        for m in t:
            if m.name == f"{root}/bundle.json":
                return json.load(t.extractfile(m))
    return None


def check_withdrawals(r, curator):
    script = curator / "scripts/check-donor-withdrawals.py"
    p = subprocess.run([sys.executable, str(script)], capture_output=True, text=True, timeout=120)
    out = (p.stdout + p.stderr).strip().splitlines()
    (r.ok if p.returncode == 0 else r.fail)(f"check-donor-withdrawals.py: {out[-1] if out else p.returncode}")
    for line in out[:-1]:
        r.note(line)


def check_library(r, curator, ref, overrides):
    def git(*args):
        return subprocess.run(["git", "-C", str(curator), *args], capture_output=True, text=True)
    shipped = json.loads((HERE / "library.json").read_text())
    commit = git("rev-parse", "--short", ref).stdout.strip()
    src = shipped["source_commit"]
    if git("merge-base", "--is-ancestor", src, ref).returncode != 0:
        r.note(f"library.json was synced from {src}, which isn't in data-curator's {ref} history")
    bad = []
    for v in shipped["voices"]:
        p = git("show", f"{ref}:library/voices/{v['key']}.json")
        if p.returncode != 0:
            bad.append(f"{v['key']} (no manifest)")
            continue
        m = json.loads(p.stdout)
        if m["status"] != "ready":
            bad.append(f"{v['key']} ({m['status']}: {m.get('status_note', '')})")
        elif v["key"] in overrides:
            r.note(f"{v['key']}: ships its pinned recording {v['sha256'][:12]}, not data-curator's "
                   f"{m['sha256'][:12]} (recording_overrides: {overrides[v['key']]['note']})")
        elif m["sha256"] != v["sha256"]:
            r.note(f"{v['key']}: data-curator has a new recording (a resync would rebuild it)")
    if bad:
        r.fail(f"shipped voices no longer ready at data-curator {commit}: {', '.join(bad)}")
    else:
        r.ok(f"all {len(shipped['voices'])} shipped library voices still ready at data-curator {commit} ({ref})")


def check_pocket(r, release, catalog, bundles):
    tag, rows = catalog
    sums = {}
    for line in (release / "SHA256SUMS").read_text().splitlines():
        sha, name = line.split(maxsplit=1)
        sums[name.lstrip("*")] = sha
    for archive in sorted(release.glob("*.tar.gz")):
        if archive.name not in sums:
            r.fail(f"{archive.name} isn't in SHA256SUMS")
    for name, sha in sorted(sums.items()):
        path = release / name
        if not path.exists():
            r.fail(f"SHA256SUMS lists {name}, which isn't staged")
            continue
        got = sha256(path)
        (r.ok if got == sha else r.fail)(f"{name}: sha256 {'matches' if got == sha else f'{got} differs from'} SHA256SUMS")
    staged_sizes = json.loads((release / "sizes.json").read_text())
    (r.ok if staged_sizes == bundles else r.fail)("the release's sizes.json equals scripts/voice-library/bundles.json")
    for root, (file, sha, size) in sorted(rows.items()):
        path = release / file
        if not path.exists():
            r.fail(f"catalog {tag}/{file} isn't staged")
            continue
        if sums.get(file) != sha or path.stat().st_size != size:
            r.fail(f"catalog {tag}/{file}: sha256/size differ from the staged archive")
            continue
        spec = bundle_json(path, root)
        built = bundles.get(root, {}).get("voices", {})
        if spec is None:
            r.fail(f"{file}: no {root}/bundle.json inside")
            continue
        voices = spec.get("voice_sha256", {})
        forbidden = [k for k, s in voices.items() if s in FORBIDDEN]
        if forbidden:
            r.fail(f"{file}: forbidden VCTK recordings: {', '.join(forbidden)}")
        elif voices != {k: v["sha256"] for k, v in built.items()} or spec["predefined_voices"] != list(voices):
            r.fail(f"{file}: bundle.json voices differ from bundles.json")
        else:
            r.ok(f"catalog {tag}/{file}: sha256, size and {len(voices)} voices match; no VCTK clip")
    for file in sorted(set(sums) - {f for f, _, _ in rows.values()}):
        r.note(f"{file} is staged but not in the catalog")


def check_packs(r, packs, catalog):
    tag, entries = catalog
    for path in packs:
        pid = path.name.removesuffix(".tar.gz")
        if pid not in entries:
            r.fail(f"{path.name}: no VoicePackCatalog entry with packId {pid}")
            continue
        sha, size, released = entries[pid]
        good = path.stat().st_size == size and sha256(path) == sha
        (r.ok if good else r.fail)(f"pack {tag}/{path.name}: sha256 and size {'match' if good else 'DIFFER from'} the catalog"
                                   + ("" if released else " (an unreleased pack)"))


def check_remote(r, wanted, staged):
    """wanted: {tag: {file, ...}}; staged: the file names still to upload (None: none may be missing).
    Read-only gh calls."""
    missing = []
    for tag, files in sorted(wanted.items()):
        p = subprocess.run(["gh", "release", "view", tag, "--repo", REPO, "--json", "assets", "--jq", ".assets[].name"],
                           capture_output=True, text=True, timeout=60)
        have = set(p.stdout.split()) if p.returncode == 0 else set()
        if p.returncode != 0:
            r.note(f"{tag}: no such release on GitHub yet")
        gone = sorted(files - have)
        missing += [f"{tag}/{f}" for f in gone]
        if not gone:
            r.ok(f"{tag}: all {len(files)} catalog downloads are on GitHub")
    for m in missing:
        if staged is not None and m.split("/", 1)[1] in staged:
            r.note(f"not on GitHub yet (staged, to upload): {m}")
        else:
            r.fail(f"not on GitHub: {m}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--release", type=Path, default=SCRATCH / "c187/release")
    ap.add_argument("--pack", type=Path, action="append", default=None)
    ap.add_argument("--curator", type=Path, default=Path.home() / "coding/data-curator")
    ap.add_argument("--ref", default="main")
    ap.add_argument("--remote", action="store_true", help="also check the catalog downloads on GitHub (read-only)")
    ap.add_argument("--uploaded", action="store_true", help="--remote after the upload: nothing may be missing")
    a = ap.parse_args()
    packs = a.pack if a.pack is not None else [SCRATCH / "chaowen-173/pack/zh-chaowen-medium.tar.gz"]

    pocket = pocket_catalog((INSTALL / "PocketBundleReleases.kt").read_text())
    pack_cat = pack_catalog((INSTALL / "VoicePackCatalog.kt").read_text())
    bundles = json.loads((HERE / "bundles.json").read_text())
    r = Report()

    print("1. Donor withdrawals")
    check_withdrawals(r, a.curator)
    print("2. Shipped voices still ready in the library")
    check_library(r, a.curator, a.ref, json.loads((HERE / "config.json").read_text())["recording_overrides"])
    print(f"3. Staged Pocket archives ({a.release})")
    check_pocket(r, a.release, pocket, bundles)
    print("4. Voice packs")
    check_packs(r, packs, pack_cat)
    if a.remote or a.uploaded:
        print("5. On GitHub now")
        wanted = {}
        for file, _, _ in pocket[1].values():
            wanted.setdefault(pocket[0], set()).add(file)
        for pid, (_, _, released) in pack_cat[1].items():
            if released:
                wanted.setdefault(pack_cat[0], set()).add(f"{pid}.tar.gz")
        for tag, file in engine_urls((INSTALL / "EngineCatalog.kt").read_text()):
            wanted.setdefault(tag, set()).add(file)
        staged = None if a.uploaded else {f for f, _, _ in pocket[1].values()} | {p.name for p in packs}
        check_remote(r, wanted, staged)

    tag = pocket[0]
    files = " \\\n    ".join(str(a.release / f) for f, _, _ in sorted(pocket[1].values()))
    print(f"""
Upload commands (NOT run; each upload needs Max's explicit yes, and GitHub is public):

  # Pocket bundles: a new release. Write the notes first (factual, like v31's:
  # files, sizes, sha256s, what changed, licences), then:
  gh release create {tag} --repo {REPO} \\
    --title "{tag}: <title>" --notes-file <notes.md> \\
    {files}""")
    for path in packs:
        print(f"""
  # Voice pack into the existing {pack_cat[0]} release:
  gh release upload {pack_cat[0]} --repo {REPO} {path}""")
    print(f"""
  # Afterwards: confirm, then rerun this script with --uploaded (nothing may be missing):
  gh release view {tag} --repo {REPO} --json assets --jq '.assets[] | [.name, .size] | @tsv'
  gh release view {pack_cat[0]} --repo {REPO} --json assets --jq '.assets[] | [.name, .size] | @tsv'
""")
    print(f"{'FAILED: ' + str(r.failed) + ' check(s)' if r.failed else 'All checks passed.'}")
    sys.exit(1 if r.failed else 0)


if __name__ == "__main__":
    main()
