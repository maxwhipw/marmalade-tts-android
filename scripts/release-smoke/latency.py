#!/usr/bin/env python3
"""Time to first audio and render speed (× real time) on the test phone, as a
user of system TTS gets them: the numbers behind a store speed claim (#373).

Drives an installed build through the public TextToSpeech API with the
release gate's probe (`probe/`, `build-probe.sh`), one alias per language
(apps see aliases, #343), at 1.0× (`setSpeechRate`, so the phone's own system
rate doesn't apply) with the app's default settings. Per run and language:

  cold short / cold paragraph   the app's process is force-stopped first, so
                                the request pays process start and model load
                                (keep-alive lapsed, or Android killed the app);
  warm short / warm paragraph   right after another request, the engine
                                loaded (keep-alive holds it 10 min after each
                                speak) and the previous speech played out;
  long (render)                 a long text rendered to a file, nothing
                                played: audio seconds ÷ wall seconds.

The four first-audio rows play through `speak()` (`-e play 1`): first audio is
the first chunk the engine hands Android after `speak()`, which the framework
writes to the AudioTrack at once (the speaker starts a few ms later). The long
row uses `synthesizeToFile`, so playback can't pace the engine; each long take
waits until its audio would have finished playing (the playback horizon the
engine's chunking reads is empty again), as the speed stage does.

Each language is one locked block (the shared phone lock, held only while the
block runs), screen off, started once the skin is at or below --cool-skin-c.
Writes runs.json and table.md to build/latency/<time>/.

  scripts/release-smoke/latency.py --package app.marmalade.tts.rc373 \\
      --voices en=Alba,de=Thorsten,ja=Mahiro --runs 5
"""
import argparse
import base64
import importlib.util
import json
import re
import statistics
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
_spec = importlib.util.spec_from_file_location("release_smoke", HERE / "release-smoke.py")
rs = importlib.util.module_from_spec(_spec)
sys.modules["release_smoke"] = rs  # dataclasses look their module up there
_spec.loader.exec_module(rs)
import speed  # noqa: E402

SHORT = rs.load_sentences()  # the smoke stage's one-sentence line per language
PARAGRAPH = {  # ~25 s of speech each
    "en": "Good morning. The sun is out today, and a light breeze is moving over the hills. After lunch we "
          "plan to walk down to the river and watch the boats go by. The path is a little steep in places, "
          "so we will take it slowly and stop at the old bridge for a rest. If the weather holds, we might "
          "stay until the evening and see the lights come on along the far bank.",
    "de": "Guten Morgen. Heute scheint die Sonne, und über den Hügeln weht ein leichter Wind. Nach dem "
          "Mittagessen wollen wir zum Fluss hinuntergehen und den Booten zuschauen. Der Weg ist an manchen "
          "Stellen etwas steil, also gehen wir langsam und machen an der alten Brücke eine Pause. Wenn das "
          "Wetter hält, bleiben wir vielleicht bis zum Abend.",
    "ja": "おはようございます。今日は晴れていて、丘の上をそよ風が吹いています。お昼ごはんのあと、川まで歩いて"
          "船が通り過ぎるのを見に行くつもりです。道は少し急なところがあるので、ゆっくり歩いて、古い橋で"
          "ひと休みします。天気がよければ、夕方まで川辺にいるかもしれません。",
}
LONG_REPEAT = 3  # long text = the paragraph three times (~75 s of speech)
ROWS = ["cold short", "warm short", "warm paragraph", "cold paragraph", "long (render)"]
SETTLE_S = 1.0  # after a played request, before the next


def first_ms(res: dict) -> int | None:
    chunks = speed.parse_chunks(res.get("chunks", ""))
    return chunks[0][0] if chunks else None


def run_one(phone, pkg: str, voice: str, text: str, play: bool, out: str) -> dict:
    extras = {"engine": pkg, "mode": "speak", "voice": voice, "rate": "1.0", "out": out, "timeout": "300",
              "text64": base64.b64encode(text.encode()).decode()}
    if play:
        extras["play"] = "1"
    skin, status = phone.skin()
    # No crash watch: its adb polling would load the phone while it renders. The probe's timeout ends a hung row.
    res = rs.probe(phone, **extras)
    rec = {"status": res.get("status"), "error": res.get("error"), "skin_c": skin, "throttle": status,
           "init_ms": int(res.get("initMs", -1)), "first_ms": first_ms(res),
           "synth_ms": int(res.get("synthMs", -1)), "duration_ms": int(res.get("durationMs", -1)),
           "chars": len(text), "play": play}
    if not play and rec["status"] == "ok" and rec["synth_ms"] > 0:
        rec["x_realtime"] = round(rec["duration_ms"] / rec["synth_ms"], 3)
        rec["cold_after"] = rs.cold_after(res)
    return rec


def block(phone, pkg: str, lang: str, voice: str, runs: int, cool_c: float, cool_timeout: float,
          lock_path: Path, out: Path) -> dict:
    lock = rs.hold_phone_lock(lock_path)
    print(f"[{lang}] holding {lock_path} (fd {lock.fileno()}) from {time.strftime('%H:%M:%S')}", flush=True)
    log = (out / f"logcat-{lang}.txt").open("w")
    since = phone.now()
    # close_fds (subprocess's default) keeps the lock fd out of logcat; killed in finally.
    cat = subprocess.Popen(["timeout", "3600", "adb", "-s", phone.serial, "logcat", "-T", since,
                            "-v", "epoch"], stdout=log, stderr=subprocess.STDOUT)
    recs: list[dict] = []
    try:
        if "mWakefulness=Awake" in phone.sh("dumpsys power"):
            phone.sh("input keyevent KEYCODE_SLEEP")
        skin, status, cooled = rs.wait_cool(phone, cool_c, cool_timeout)
        batt = phone.sh("dumpsys battery")
        meta = {"start_skin_c": skin, "cooled": cooled,
                "battery_level": int(re.search(r"level: (\d+)", batt).group(1)),
                "battery_temp_c": int(re.search(r"temperature: (\d+)", batt).group(1)) / 10,
                "mem_available_mb": phone.mem_available_mb()}
        print(f"[{lang}] start: {meta}", flush=True)
        short, para = SHORT[lang], PARAGRAPH[lang]
        long_text = " ".join([para] * LONG_REPEAT)
        for i in range(runs):
            for row, text, play in (("cold short", short, True), ("warm short", short, True),
                                    ("warm paragraph", para, True), ("cold paragraph", para, True),
                                    ("long (render)", long_text, False)):
                if row.startswith("cold"):
                    phone.sh(f"am force-stop {pkg}")
                    time.sleep(1)
                rec = run_one(phone, pkg, voice, text, play, f"lat-{lang}-{i}")
                rec.update(lang=lang, voice=voice, row=row, run=i)
                recs.append(rec)
                print(f"[{lang}] run {i} {row:15s} {rec['status']} first {rec['first_ms']} ms"
                      + (f", {rec['x_realtime']}x" if "x_realtime" in rec else "")
                      + f", audio {rec['duration_ms']} ms, skin {rec['skin_c']:.1f}", flush=True)
                if "cold_after" in rec:
                    time.sleep(max(0.0, rec.pop("cold_after") - time.monotonic()))
                else:
                    time.sleep(SETTLE_S)
        meta["end_skin_c"] = phone.skin()[0]
    finally:
        cat.terminate()
        cat.wait(timeout=10)
        log.close()
        phone.sh(f"am force-stop {rs.PROBE_PKG}", check=False)
        lock.close()  # releases the lock: the next block, or another session, takes it
        print(f"[{lang}] released the lock at {time.strftime('%H:%M:%S')}", flush=True)
    text = (out / f"logcat-{lang}.txt").read_text(errors="replace")
    meta["voices_spoken"] = sorted(set(re.findall(r"onSynthesizeText: voice=(\S+)", text)))
    meta["threads"] = sorted(set(re.findall(r"intra-op threads \d+ \(\w+\)", text)))
    return {"meta": meta, "runs": recs}


def summary(results: dict) -> str:
    lines = ["| language | row | runs ok | first audio median | first audio worst | × real time median | "
             "× real time worst | skin °C |", "|---|---|---|---|---|---|---|---|"]
    for lang, res in results.items():
        for row in ROWS:
            rs_ = [r for r in res["runs"] if r["row"] == row]
            ok = [r for r in rs_ if r["status"] == "ok" and r["first_ms"] is not None]
            firsts = [r["first_ms"] for r in ok]
            xs = [r["x_realtime"] for r in ok if "x_realtime" in r]
            skins = [r["skin_c"] for r in rs_]
            lines.append(f"| {lang} | {row} | {len(ok)}/{len(rs_)} | "
                         + (f"{statistics.median(firsts):.0f} ms | {max(firsts)} ms | " if firsts else "- | - | ")
                         + (f"{statistics.median(xs):.2f}× | {min(xs):.2f}× | " if xs else "- | - | ")
                         + (f"{min(skins):.1f}–{max(skins):.1f} |" if skins else "- |"))
    return "\n".join(lines) + "\n"


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--package", required=True, help="the installed app, e.g. app.marmalade.tts.rc")
    p.add_argument("--voices", required=True, help="lang=alias,… (aliases the app lists to other apps)")
    p.add_argument("--runs", type=int, default=5)
    p.add_argument("--serial")
    p.add_argument("--model", default="Pixel 6a")
    p.add_argument("--cool-skin-c", type=float, default=35.5)
    p.add_argument("--cool-timeout", type=float, default=900)
    p.add_argument("--lock", type=Path, default=Path.home() / ".cache/pixel8a-bench.lock")
    p.add_argument("--out", type=Path, default=rs.REPO / "build/latency" / time.strftime("%Y%m%d-%H%M%S"))
    a = p.parse_args()
    voices = dict(kv.split("=", 1) for kv in a.voices.split(","))
    phone = rs.Phone(rs.find_serial(a.model, a.serial))
    a.out.mkdir(parents=True, exist_ok=True)
    info = phone.package_info(a.package)
    if not info["installed"]:
        rs.die(f"{a.package} isn't installed")
    results = {}
    for lang, voice in voices.items():
        results[lang] = block(phone, a.package, lang, voice, a.runs, a.cool_skin_c, a.cool_timeout, a.lock, a.out)
        (a.out / "runs.json").write_text(json.dumps({"package": a.package, "app": info, "results": results},
                                                    indent=1, ensure_ascii=False))
    table = summary(results)
    (a.out / "table.md").write_text(table)
    print(table)
    print(f"→ {a.out}")
    failed = [r for res in results.values() for r in res["runs"] if r["status"] != "ok"]
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
