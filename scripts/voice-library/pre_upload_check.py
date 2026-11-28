#!/usr/bin/env python3
"""Checks before the staged engine archives go up to the public engines repo (#185).

Run it on the staged release, read every line, and only then ask Max for the
upload. It never uploads: it prints the `gh` commands for whoever has his yes.

  1. data-curator's scripts/check-donor-withdrawals.py: every Kyutai donor
     voice in the library is still published (donors can withdraw).
  2. Every voice the bundles carry (library.json) is still `ready` at
     data-curator's --ref; a withdrawn or blocked one needs a resync that
     retires it before anything ships. A voice pinned to another recording
     (config.json's recording_overrides, #187) is named, with its note, and so
     is a voice config.json's `held` keeps in code until Max rules (#256; out of
     the build since #274: withheld, so no latent ships), as long as
     data-curator's status is still the one its entry records.
  3. The APK's shared voice latents (#203, build_latents.py): latents.bin
     matches latents.json (size, sha256), no withheld voice
     (config.json's `withheld`) and no forbidden VCTK recording is among them,
     and each one's recording is the one library.json or config.json's `kept`
     names.
  4. No shipped voice is share-alike or copyleft (Max's ruling, 2026-11-21),
     non-commercial (the project ships commercial-use material only) or
     no-derivatives (#254; licences.py), by the licence table
     (LICENSES/pocket-voices.md) and the in-app licence screen's data
     (VoiceLibraryData.kt).
  5. Each staged Pocket archive: its sha256 matches SHA256SUMS, the release's
     sizes.json equals bundles.json, the catalog (PocketBundleReleases.kt)
     names it with that sha256 and size, and inside it: no voices, embeddings
     or encoder (a v35 download carries none), bundle.json names the speaker
     projection, and that projection is the one the APK's latents were checked
     against (latents.json), so every voice comes out as built.
  6. Each --pack archive matches its VoicePackCatalog entry (sha256, size).
  7. With --remote: every catalog download is on the GitHub releases
     (read-only `gh release view`), except the staged ones still to upload.
     After the upload, rerun with --uploaded: then nothing may be missing.

usage: pre_upload_check.py [--release ~/coding/scratch/c203/release]
                           [--pack ~/coding/scratch/chaowen-173/pack/zh-chaowen-medium.tar.gz]
                           [--curator ~/coding/data-curator] [--ref main] [--remote | --uploaded]
Exit 1 if any check fails.
"""
import argparse, hashlib, io, json, re, subprocess, sys, tarfile
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
from build_bundles import FORBIDDEN  # noqa: E402
from licences import shipped_restricted  # noqa: E402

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


PROJECTION = "speaker_proj.npy"
VOICE_FILES = re.compile(r"/(voices|voice_cache)/|/mimi_encoder[^/]*\.onnx$")


def scan_archive(archive, root):
    """(bundle.json, the projection's float32 sha256, voice or encoder files found) from one pass over the stream."""
    spec, proj, strays = None, None, []
    with tarfile.open(archive, "r|gz") as t:
        for m in t:
            if m.name == f"{root}/bundle.json":
                spec = json.load(t.extractfile(m))
            elif m.name == f"{root}/{PROJECTION}":
                w = np.load(io.BytesIO(t.extractfile(m).read()))
                proj = hashlib.sha256(w.astype("<f4").tobytes()).hexdigest()
            elif m.isfile() and VOICE_FILES.search(m.name):
                strays.append(m.name)
    return spec, proj, strays


def check_latents(r, latents, config, library):
    """The APK's latents.bin against latents.json, the withheld list and the shipped recordings."""
    path = ROOT / "app/src/main/assets" / latents["asset"]
    data = path.read_bytes()
    good = len(data) == latents["size"] and hashlib.sha256(data).hexdigest() == latents["sha256"]
    (r.ok if good else r.fail)(f"{latents['asset']}: {len(data):,} bytes, sha256 "
                               f"{'matches' if good else 'DIFFERS from'} latents.json")
    voices = latents["voices"]
    withheld = sorted(set(voices) & set(config.get("withheld", {})))
    if withheld:
        r.fail(f"withheld voices have latents in the APK: {', '.join(withheld)}")
    forbidden = sorted(k for k, v in voices.items() if v["recording_sha256"] in FORBIDDEN)
    if forbidden:
        r.fail(f"latents from forbidden VCTK recordings: {', '.join(forbidden)}")
    named = {v["key"]: v["sha256"] for v in library["voices"]}
    named.update({k: v["sha256"] for k, v in config["kept"].items() if k not in named})
    wrong = sorted(k for k, v in voices.items() if named.get(k) != v["recording_sha256"])
    if wrong:
        r.fail(f"latents whose recording isn't the one library.json/kept names: {', '.join(wrong)}")
    if not (withheld or forbidden or wrong):
        r.ok(f"{len(voices)} voice latents: none withheld, no VCTK clip, every recording as named")


def check_licences(r, root=ROOT):
    """#254: no voice the app ships is under a share-alike, non-commercial or no-derivatives licence (licences.py)."""
    bad = shipped_restricted(root)
    for key, where in bad.items():
        r.fail(f"{key} ships under a licence that can't ship ({where}): share-alike, non-commercial or "
               "no-derivatives (licences.py); retire or remove it and resync")
    if not bad:
        r.ok("no shipped voice is share-alike, non-commercial or no-derivatives (pocket-voices.md, VoiceLibraryData.kt)")


def check_withdrawals(r, curator):
    script = curator / "scripts/check-donor-withdrawals.py"
    p = subprocess.run([sys.executable, str(script)], capture_output=True, text=True, timeout=120)
    out = (p.stdout + p.stderr).strip().splitlines()
    (r.ok if p.returncode == 0 else r.fail)(f"check-donor-withdrawals.py: {out[-1] if out else p.returncode}")
    for line in out[:-1]:
        r.note(line)


def check_library(r, curator, ref, overrides, held):
    def git(*args):
        return subprocess.run(["git", "-C", str(curator), *args], capture_output=True, text=True)
    shipped = json.loads((HERE / "library.json").read_text())
    commit = git("rev-parse", "--short", ref).stdout.strip()
    src = shipped["source_commit"]
    if git("merge-base", "--is-ancestor", src, ref).returncode != 0:
        r.note(f"library.json was synced from {src}, which isn't in data-curator's {ref} history")
    bad, kept_back = [], 0
    for v in shipped["voices"]:
        p = git("show", f"{ref}:library/voices/{v['key']}.json")
        if p.returncode != 0:
            bad.append(f"{v['key']} (no manifest)")
            continue
        m = json.loads(p.stdout)
        h = held.get(v["key"])
        if m["status"] != "ready" and h is not None and h["status"] == m["status"]:
            kept_back += 1
            r.note(f"{v['key']}: held ({m['status']}), out of the build until Max rules (config.json held): {h['reason']}")
        elif m["status"] != "ready":
            bad.append(f"{v['key']} ({m['status']}: {m.get('status_note', '')})")
        elif v["key"] in overrides:
            r.note(f"{v['key']}: ships its pinned recording {v['sha256'][:12]}, not data-curator's "
                   f"{m['sha256'][:12]} (recording_overrides: {overrides[v['key']]['note']})")
        elif m["sha256"] != v["sha256"]:
            r.note(f"{v['key']}: data-curator has a new recording (a resync would rebuild it)")
    if bad:
        r.fail(f"shipped voices no longer ready at data-curator {commit}: {', '.join(bad)}")
    else:
        r.ok(f"all {len(shipped['voices'])} shipped library voices still ready at data-curator {commit} ({ref})"
             + (f", but the {kept_back} held ones" if kept_back else ""))


def check_pocket(r, release, catalog, bundles, latents):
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
        spec, proj, strays = scan_archive(path, root)
        if spec is None:
            r.fail(f"{file}: no {root}/bundle.json inside")
            continue
        checked = latents["checked_against"].get(root, {}).get("projection_sha256")
        if strays or spec.get("predefined_voices") or spec.get("voice_sha256") or "mimi_encoder" in spec.get("onnx_files", {}):
            r.fail(f"{file}: carries voices or an encoder ({', '.join(strays[:3]) or 'bundle.json lists them'})")
        elif spec.get("speaker_projection") != PROJECTION or proj is None:
            r.fail(f"{file}: no {PROJECTION} (or bundle.json doesn't name it)")
        elif proj != bundles.get(root, {}).get("speaker_projection_sha256"):
            r.fail(f"{file}: its {PROJECTION} isn't the one bundles.json recorded")
        elif proj != checked:
            r.fail(f"{file}: the APK's latents were checked against another {PROJECTION} (latents.json); rebuild them")
        else:
            r.ok(f"catalog {tag}/{file}: sha256 and size match; no voices or encoder; its projection is the one the latents were checked against")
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
    ap.add_argument("--release", type=Path, default=SCRATCH / "c203/release")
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
    latents = json.loads((HERE / "latents.json").read_text())
    config = json.loads((HERE / "config.json").read_text())
    r = Report()

    print("1. Donor withdrawals")
    check_withdrawals(r, a.curator)
    print("2. Shipped voices still ready in the library")
    check_library(r, a.curator, a.ref, config["recording_overrides"], config.get("held", {}))
    print("3. The APK's voice latents")
    check_latents(r, latents, config, json.loads((HERE / "library.json").read_text()))
    print("4. Shipped voices' licences")
    check_licences(r)
    print(f"5. Staged Pocket archives ({a.release})")
    check_pocket(r, a.release, pocket, bundles, latents)
    print("6. Voice packs")
    check_packs(r, packs, pack_cat)
    if a.remote or a.uploaded:
        print("7. On GitHub now")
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
