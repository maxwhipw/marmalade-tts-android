#!/usr/bin/env python3
"""What a full resync from data-curator would do to the app's Pocket voices, without doing it (#185).

Arithmetic only: no clip is read, nothing is built or written. Since #203 the
voices ride in the APK as shared latents (build_latents.py) and the engine
downloads carry none, so a resync changes the APK's latents asset and no
download. It reports the voice count and the asset's size change if the
latents were rebuilt with

  (a) every voice sync_library.py could ship if config.json's `add` listed it:
      `ready`, not excluded in config.json, a licence config.json knows, an
      entry in consent.json (plus the `held` voices, #256);
  (b) only the curated voices among those: data-curator's library/curated.json
      ({"voices": {key: ...}}) when the ref has one, or --curated FILE (that
      shape, a JSON list of keys, or one key per line).

A voice costs its latent: frames x 32 float32, frames = ceil(seconds x 24000 /
1920), seconds capped at 30. A voice already built keeps its built size
(latents.json); `--check` compares the formula against those. config.json's
`kept` voices stay; `withheld` ones never get a latent. The APK compresses the
asset to about 0.93 of its size (zlib, measured on #203's build).

Voices the last sync shipped that a scenario drops are listed: each needs an
entry in config.json's `held` or `retired` before sync_library.py will run.
For the exact set a sync with config.json's `add` would ship, and why any
listed voice can't, run `sync_library.py --dry-run` (#256).

usage: resync_dry_run.py [--library ~/coding/data-curator/library] [--ref main]
                         [--curated FILE] [--json] [--check]
"""
import argparse, json, math, subprocess, sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from sync_library import consent_entry, pinned  # noqa: E402

RATE, SAMPLES_PER_FRAME, DIM = 24000, 1920, 32
MAX_SECONDS = 30
APK_ZIP = 0.93


def frames(seconds):
    return math.ceil(min(seconds, MAX_SECONDS) * RATE / SAMPLES_PER_FRAME)


def latent_bytes(seconds):
    return frames(seconds) * DIM * 4


class Library:
    """data-curator's library/ as committed at a ref (the working tree may be mid-edit)."""

    def __init__(self, path, ref):
        self.repo = subprocess.run(["git", "-C", str(path), "rev-parse", "--show-toplevel"],
                                   capture_output=True, text=True, check=True).stdout.strip()
        self.prefix = Path(path).resolve().relative_to(Path(self.repo).resolve()).as_posix()
        self.ref = ref
        self.commit = self.git("rev-parse", "--short", f"{ref}^{{commit}}").strip()

    def git(self, *args):
        return subprocess.run(["git", "-C", self.repo, *args], capture_output=True, text=True, check=True).stdout

    def names(self, sub):
        out = self.git("ls-tree", "--name-only", self.ref, f"{self.prefix}/{sub}/")
        return [Path(p).name for p in out.split()]

    def read(self, rel):
        r = subprocess.run(["git", "-C", self.repo, "show", f"{self.ref}:{self.prefix}/{rel}"],
                           capture_output=True, text=True)
        return json.loads(r.stdout) if r.returncode == 0 else None


def shippable(manifests, config, consent):
    """What sync_library.py could ship (with config.json's recording pins in place), and why each other
    ready voice couldn't. A voice config.json holds (#256) counts as shipped while its status is the held one."""
    ship, skipped = [], []
    overrides = config.get("recording_overrides", {})
    held = config.get("held", {})
    for m in manifests:
        key = m["key"]
        is_held = key in held and held[key]["status"] == m["status"]
        if m["status"] != "ready" and not is_held:
            continue
        m = pinned(m, overrides)
        if key in config["exclude"]:
            skipped.append((key, "excluded in config.json"))
        elif m["licence"] not in config["licences"]:
            skipped.append((key, f"licence {m['licence']!r} not in config.json"))
        elif not is_held and consent_entry(m, consent) is None:
            skipped.append((key, "no consent.json entry"))
        elif not m["sha256"] or m["duration_s"] is None:
            skipped.append((key, "no clip"))
        else:
            ship.append(m)
    return ship, skipped


def curated_keys(text):
    """curated.json's shape, a JSON list of keys, or one key per line (# comments)."""
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        return [ln.split("#")[0].strip() for ln in text.splitlines() if ln.split("#")[0].strip()]
    if isinstance(data, dict):
        return sorted(data["voices"])
    return list(data)


def scenario(voices, latents, config, shipped_before, featured):
    """The APK's voices and latents asset before and after a rebuild with `voices` (library manifests)."""
    by_key = {m["key"]: m for m in voices}
    before = latents["voices"]
    withheld = set(config.get("withheld", {}))
    after = (set(by_key) | set(config["kept"])) - withheld

    def built(key):
        return before[key]["frames"] * DIM * 4

    def cost(key):
        m = by_key.get(key)
        if key in before and (m is None or before[key]["recording_sha256"] == m["sha256"]):
            return built(key)
        return latent_bytes(m["duration_s"])

    added, removed = sorted(after - set(before)), sorted(set(before) - after)
    delta = sum(cost(k) for k in added) - sum(built(k) for k in removed)
    delta += sum(cost(k) - built(k) for k in after & set(before))
    keys = set(by_key) | set(config["kept"])
    return {
        "library_voices": len(voices),
        "voices_before": len(before), "voices_after": len(after),
        "added": len(added), "removed": removed,
        "asset_before": latents["size"], "asset_after": latents["size"] + delta,
        "apk_delta": round(delta * APK_ZIP),
        "needs_retiring": sorted(shipped_before - keys),
        "featured_missing": sorted(k for k in featured.values() if k not in keys),
    }


def mb(n):
    return f"{n / 1e6:,.1f} MB"


def delta(n):
    return f"{'+' if n >= 0 else '-'}{abs(n) / 1e6:,.1f} MB"


def print_scenario(title, s):
    print(f"\n{title}: {s['library_voices']} library voices")
    print(f"  voices in the APK: {s['voices_before']} -> {s['voices_after']} (+{s['added']}, -{len(s['removed'])})")
    print(f"  latents asset: {mb(s['asset_before'])} -> {mb(s['asset_after'])}; the APK grows {delta(s['apk_delta'])}"
          f" (no engine download changes)")
    if s["needs_retiring"]:
        print(f"  dropped, need config.json `held` or `retired` first ({len(s['needs_retiring'])}): {', '.join(s['needs_retiring'])}")
    if s["featured_missing"]:
        print(f"  featured voices not in the set (the sync stops): {', '.join(s['featured_missing'])}")


def check_formula(manifests, latents):
    """The frames formula against every built latent whose clip is still the manifest's."""
    by_sha = {m["sha256"]: m for m in manifests if m["sha256"] and m["duration_s"] is not None}
    diffs = []
    for key, v in latents["voices"].items():
        m = by_sha.get(v["recording_sha256"])
        if m:
            diffs.append((frames(m["duration_s"]) - v["frames"], key))
    off = [d for d in diffs if d[0]]
    print(f"frames formula vs {len(diffs)} built latents: {len(diffs) - len(off)} exact, "
          f"{len(off)} off by a frame or more (manifest durations are rounded to 0.01 s)")
    for n, where in sorted(off, key=lambda d: -abs(d[0]))[:10]:
        print(f"  {where}: {n:+d} frames")
    return max((abs(d[0]) for d in diffs), default=0) <= 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--library", type=Path, default=Path.home() / "coding/data-curator/library")
    ap.add_argument("--ref", default="main")
    ap.add_argument("--curated", type=Path)
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--check", action="store_true", help="also check the size formula; exit 1 if it is off by more than a frame")
    a = ap.parse_args()

    lib = Library(a.library, a.ref)
    manifests = [lib.read(f"voices/{n}") for n in lib.names("voices") if n.endswith(".json")]
    consent = lib.read("consent.json")
    if consent is None:
        sys.exit(f"no library/consent.json at {a.ref}")
    config = json.loads((HERE / "config.json").read_text())
    latents = json.loads((HERE / "latents.json").read_text())
    shipped_before = {v["key"] for v in json.loads((HERE / "library.json").read_text())["voices"]}
    ship, skipped = shippable(manifests, config, consent)

    report = {"source": f"data-curator {lib.commit} ({a.ref})",
              "ready": sum(m["status"] == "ready" for m in manifests),
              "skipped": skipped,
              "all": scenario(ship, latents, config, shipped_before, config["featured"])}

    curated, where = lib.read("curated.json"), f"library/curated.json at {a.ref}"
    if curated is not None:
        keys = sorted(curated["voices"])
    elif a.curated:
        keys, where = curated_keys(a.curated.read_text()), str(a.curated)
    else:
        keys = None
    if keys is not None:
        by_key = {m["key"]: m for m in ship}
        report["curated_from"] = where
        report["curated_unknown"] = [k for k in keys if k not in by_key and k not in config["kept"]]
        report["curated"] = scenario([by_key[k] for k in keys if k in by_key], latents, config,
                                     shipped_before, config["featured"])

    if a.json:
        print(json.dumps(report, indent=2))
    else:
        print(f"{report['source']}: {report['ready']} ready, {len(ship)} would ship, today's APK carries "
              f"{len(shipped_before)} library voices")
        for key, why in skipped:
            print(f"  not shipped: {key}: {why}")
        print_scenario("(a) every shippable voice", report["all"])
        if keys is None:
            print("\n(b) curated: no library/curated.json yet; pass --curated FILE to try a list")
        else:
            print_scenario(f"(b) curated, from {where}", report["curated"])
            if report["curated_unknown"]:
                print(f"  in the list but not shippable: {', '.join(report['curated_unknown'])}")
    if a.check and not check_formula(manifests, latents):
        sys.exit(1)


if __name__ == "__main__":
    main()
