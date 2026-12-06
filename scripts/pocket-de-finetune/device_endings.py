#!/usr/bin/env python3
"""#261: render German lines through the app on the test phone and measure how each clip ends.

Uses the release gate's probe (scripts/release-smoke/probe, app.marmalade.tts.smokeprobe, installed): the public
TextToSpeech API, synthesizeToFile, so each line goes through the app's whole path (text prep, chunking, PocketEngine
with PocketEosGate and the chunk fade, gain, EQ, limiter, watermark). Every line is rendered --reps times (Pocket
samples at random, so each rep is another take) at --rate (default 1.0: the shared phone's system rate is left
alone), pulled to OUT/<tag>/, then measured with endings.py (last 50 ms
against the clip; "ends loud" above -30 dB).

Hold the phone lock for the whole run (one scenario): flock ~/.cache/pixel8a-bench.lock python3 device_endings.py ...
Lines: device_endings_lines.tsv (one German line per row; # comments).

usage: device_endings.py --pkg app.marmalade.tts.c261 --voice Thorsten --out DIR --tag T
       (--voice: an alias on the phone, by name: apps see aliases, not voices, #343)
       [--reps 2] [--rate 1.0] [--serial S]   (numpy for the measure; --serial defaults to $ANDROID_SERIAL)
"""
import argparse
import base64
import json
import os
import shlex
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import endings  # noqa: E402

PROBE = "app.marmalade.tts.smokeprobe/.SmokeProbe"


def lines() -> list[str]:
    return [line.strip() for line in (HERE / "device_endings_lines.tsv").read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.startswith("#")]


def main():
    ap = argparse.ArgumentParser()
    for k in ("pkg", "voice", "out", "tag"):
        ap.add_argument("--" + k, required=True)
    ap.add_argument("--reps", type=int, default=2)
    ap.add_argument("--rate", default="1.0", help="setSpeechRate, as a client app would (else the phone's system rate)")
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"), help="the test phone's adb serial")
    a = ap.parse_args()
    if not a.serial:
        sys.exit("--serial (or ANDROID_SERIAL) is required: the test phone's adb serial")
    adb = ["timeout", "240", "adb", "-s", a.serial]
    model = subprocess.run(adb + ["shell", "getprop ro.product.model"], capture_output=True, text=True).stdout.strip()
    if model != "Pixel 6a":
        sys.exit(f"refusing to run on {model!r}: the Pixel 6a only")
    d = Path(a.out) / a.tag
    d.mkdir(parents=True, exist_ok=True)
    log = []
    for rep in range(a.reps):
        for n, text in enumerate(lines()):
            name = f"c261_{a.tag}_{n:02d}_r{rep}"
            t0 = time.time()
            out = subprocess.run(adb + ["shell", f"am instrument -w -e engine {a.pkg} -e mode speak -e voice {shlex.quote(a.voice)} "
                                 f"-e rate {a.rate} -e text64 {base64.b64encode(text.encode()).decode()} -e out {name} {PROBE}"],
                                 capture_output=True, text=True).stdout
            res = dict(line[len("INSTRUMENTATION_RESULT: "):].split("=", 1) for line in out.splitlines()
                       if line.startswith("INSTRUMENTATION_RESULT: ") and "=" in line)
            row = {"n": n, "rep": rep, "text": text, "status": res.get("status"), "voice": res.get("voice"),
                   "render_s": round(time.time() - t0, 1)}
            if res.get("status") == "ok" and res.get("file"):
                local = d / f"{n:02d}_r{rep}.wav"
                subprocess.run(adb + ["pull", res["file"], str(local)], capture_output=True, check=True)
                subprocess.run(adb + ["shell", f"rm -f {res['file']}"], capture_output=True)
                row.update(endings.clip_stats(local))
            else:
                row["error"] = res.get("error") or out[-300:]
            log.append(row)
            print(json.dumps(row, ensure_ascii=False), flush=True)
    (Path(a.out) / f"{a.tag}.jsonl").write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in log))
    ok = [r for r in log if "last50_db" in r]
    if ok:
        print("SUMMARY", a.tag, json.dumps(endings.summary(ok)))
    print(f"OK device_endings {a.tag}: {len(ok)} of {len(log)} rendered")


if __name__ == "__main__":
    main()
