#!/usr/bin/env python3
"""Put the demo state from demo.json on a device and capture each store screen.

  python3 capture.py --serial emulator-5592 --ssh "$BUILD_HOST" --adb '~/Android/Sdk/platform-tools/adb' \
      --apk <apk on the adb host> --bundles <dir on the adb host> --out out/raw [--only speak reader]

run.sh calls this; use it directly to redo single captures. --apk and --bundles
are paths on the machine adb runs on (the emulator host with --ssh). The run:

  prepare   app locale, light system theme, gesture navigation, a clean demo-mode
            status bar (the framer crops the bar off anyway)
  phase 1   install -r, clear the app's data, sideload the English bundle, mark
            setup done (the debug build's DevStateService), make the demo aliases
            and their app routes through the UI; capture every screen but engines
  phase 2   sideload the other bundles, pick "languages you speak"; capture engines
  restore   the device's theme, navigation and status bar as they were; with
            --uninstall, the app too

Captures land in <out>/<capture>.png (1080x2400), named as shots.json's
"capture" fields. Each capture function starts from a fresh launch of the app,
so --only can redo one. Phase 1 seeding runs unless --no-seed; phase 2's is
idempotent and runs whenever engines is captured.
"""
from __future__ import annotations

import argparse
import json
import os
import shlex
import signal
import sys
import time

from device import Device

HERE = os.path.dirname(os.path.abspath(__file__))
TABS = ("Speak", "Aliases", "Effects", "Engines", "Settings")
DEV_STATE = "app.marmalade.tts.devbench.DevStateService"
MAIN = "app.marmalade.tts.MainActivity"
SHARE = "app.marmalade.tts.ui.intent.ShareIntentActivity"
SHARED_PACKAGE = "app.marmalade.tts.debug"   # every branch's debug build installs as this


class Capture:
    def __init__(self, d: Device, demo: dict, out: str, bundles: str):
        self.d, self.demo, self.out, self.bundles = d, demo, out, bundles
        self.pkg = demo["package"]
        self.saved: dict[str, str] = {}

    # ------------------------------------------------------------ device state
    def prepare(self) -> None:
        """Saves each setting before changing it, so restore() puts back exactly what was there."""
        d = self.d
        self.saved["night"] = d.shell("cmd uimode night").strip().split(":")[-1].strip()
        self.saved["nav"] = d.shell("settings get secure navigation_mode").strip()
        self.saved["ime"] = d.shell("settings get secure show_ime_with_hard_keyboard").strip()
        self.saved["demo"] = d.shell("settings get global sysui_demo_allowed").strip()
        d.shell("settings put secure show_ime_with_hard_keyboard 0")   # no soft keyboard over the shots
        d.shell("cmd overlay enable com.android.internal.systemui.navbar.gestural", check=False)
        self.night(False)
        d.shell("settings put global sysui_demo_allowed 1")
        for extra in ("-e command enter", "-e command clock -e hhmm 0900",
                      "-e command battery -e level 100 -e plugged false",
                      "-e command network -e wifi show -e level 4 -e fully true",
                      "-e command network -e mobile hide", "-e command notifications -e visible false"):
            d.shell(f"am broadcast -a com.android.systemui.demo {extra}", check=False)

    def restore(self, uninstall: bool) -> None:
        """Each step on its own, so one failure (or a stuck call) can't skip the rest."""
        d, saved = self.d, self.saved

        def setting(ns: str, key: str, value: str | None) -> str:
            if value is None:
                return ""
            return f"settings delete {ns} {key}" if value in ("", "null") else f"settings put {ns} {key} {value}"

        overlay = {"0": "threebutton", "1": "twobutton"}.get(saved.get("nav", "2"))
        steps = [
            "am broadcast -a com.android.systemui.demo -e command exit",
            setting("global", "sysui_demo_allowed", saved.get("demo")),
            f"cmd uimode night {saved['night']}" if saved.get("night") in ("yes", "no", "auto") else "",
            f"cmd overlay enable com.android.internal.systemui.navbar.{overlay}" if overlay else "",
            setting("secure", "show_ime_with_hard_keyboard", saved.get("ime")),
            f"cmd locale set-app-locales {self.pkg} --locales ''" if not uninstall else "",
        ]
        for step in filter(None, steps):
            try:
                d.shell(step, check=False, timeout=30)
            except Exception as e:      # noqa: BLE001 - keep restoring whatever else we can
                print(f"restore: {step!r} failed: {e}", file=sys.stderr)
        if uninstall:
            try:
                d.run("uninstall", self.pkg, check=False, timeout=60)
            except Exception as e:      # noqa: BLE001
                print(f"restore: uninstall {self.pkg} failed: {e}", file=sys.stderr)

    def night(self, on: bool) -> None:
        self.d.shell(f"cmd uimode night {'yes' if on else 'no'}")
        time.sleep(2)

    # ------------------------------------------------------------ app state
    def install(self, apk: str) -> None:
        print(self.d.run("install", "-r", apk, timeout=300).strip().splitlines()[-1])

    def reset(self) -> None:
        d = self.d
        d.shell(f"am force-stop {self.pkg}")
        d.shell(f"pm clear {self.pkg}")
        d.shell(f"cmd locale set-app-locales {self.pkg} --locales {self.demo['locale']}")
        d.shell(f"run-as {self.pkg} mkdir -p files/engines")

    def sideload(self, phase: int) -> None:
        """Extracts this phase's bundles into the app's engine directories (debug builds are
        debuggable, so run-as can write there; an engine without install metadata counts as
        installed from the current catalog)."""
        d = self.d
        d.shell(f"am force-stop {self.pkg}")
        for b in self.demo["bundles"]:
            if b["phase"] != phase:
                continue
            d.run("push", f"{self.bundles}/{b['file']}", "/data/local/tmp/c-bundle.tar.gz", timeout=300)
            d.shell("chmod 644 /data/local/tmp/c-bundle.tar.gz")
            root, eng = b["root"], b["engine_dir"]
            move = f" && mv {root} {eng}" if root != eng else ""
            script = f"cd files/engines && rm -rf {root} {eng} && tar xzf /data/local/tmp/c-bundle.tar.gz{move}"
            d.shell(f"run-as {self.pkg} sh -c {shlex.quote(script)}", timeout=300)
            print(f"sideloaded {b['file']} -> files/engines/{eng}")
        d.shell("rm -f /data/local/tmp/c-bundle.tar.gz")

    def onboarded(self) -> None:
        self.d.shell(f"am start-foreground-service -n {self.pkg}/{DEV_STATE} --ez onboarded true")
        time.sleep(3)

    def launch(self, tab: str | None = "Speak") -> None:
        d = self.d
        d.shell(f"am force-stop {self.pkg}")
        d.shell(f"am start -n {self.pkg}/{MAIN}")
        d.wait_for("Speak", timeout=60)
        time.sleep(2)
        if tab:
            d.tap_label(tab, settle=2)

    def make_aliases(self) -> None:
        d = self.d
        for a in self.demo["aliases"]:
            self.launch("Aliases")
            d.tap_label("Create alias", settle=2)
            d.tap_label("Name")
            d.type_text(a["name"])
            d.key("KEYCODE_ESCAPE")
            time.sleep(1)
            d.tap_label("Voice: Choose a voice", settle=2)
            d.tap_label(a["engine"], settle=2)
            d.tap_node(d.scroll_to(a["voice"]), 2)
            d.tap_label("Effect: No effect", settle=2)
            d.tap_node(self._list_row(a["effect"]), 2)
            d.tap_label("Save", settle=3)
            if a.get("apps"):
                self._route(a["name"], a["apps"])
            print(f"alias {a['name']}: {a['voice']}, {a['effect']}, apps {a.get('apps', [])}")

    def _list_row(self, label: str):
        """A row of a picker dialog, dragged fully into view first (a row clipped at the
        dialog's edge doesn't take the tap)."""
        d = self.d
        n = d.scroll_to(label)
        if n.bounds[3] - n.bounds[1] < 100:
            d.swipe(540, 1800, 540, 1200, 600)
            time.sleep(1)
            n = d.wait_for(label)
        return n

    def _routed(self, apps: list[str]) -> bool:
        """Whether an alias card on the Aliases tab says it routes exactly these apps."""
        want = f"Routed apps: {', '.join(apps)}"
        try:
            return bool(self.d.scroll_to(want, max_swipes=4))
        except TimeoutError:
            return False

    def _route(self, name: str, apps: list[str]) -> None:
        """Ticks the apps in the alias's routing sheet and saves, checking the card after.
        A try that loses the sheet (a slow emulator) starts again from a fresh Aliases tab;
        it never re-ticks after a save, since a second tap would untick."""
        d = self.d
        for attempt in range(3):
            try:
                self._open_routing(name)
                for app in apps:
                    d.tap_node(d.scroll_to(app), 1)
                d.tap_node(d.scroll_to("Save routing"), 2)
            except TimeoutError as e:
                print(f"routing {name}: try {attempt + 1} lost the sheet ({str(e)[:80]})")
            self.launch("Aliases")
            if self._routed(apps):
                return
        raise TimeoutError(f"couldn't route {apps} to {name}")

    def _open_routing(self, name: str) -> None:
        """Taps the alias card's routing strip until its app sheet is up (a tap while the
        editor sheet is still closing is lost)."""
        for _ in range(3):
            if not self.d.find(contains="Apps that use"):
                self.d.tap_node(self.d.scroll_to(f"Route apps to {name}"), 2)
            try:
                # The sheet opens half-expanded: its title shows, "Save routing" is below the fold.
                self.d.wait_for(contains="Apps that use", timeout=30)
                self.d.wait_for("Search apps", timeout=120)   # the app list loads slowly on a niced emulator
                return
            except TimeoutError:
                continue
        raise TimeoutError(f"the routing sheet for {name} didn't open")

    def set_languages(self) -> None:
        d = self.d
        self.launch("Engines")
        title = d.wait_for("LANGUAGES YOU SPEAK")
        summary = next((n.label for n in d.dump() if n.bounds[1] >= title.bounds[3] - 5
                        and n.bounds[1] < title.bounds[3] + 80 and n.label), "")
        missing = [l for l in self.demo["languages_you_speak"] if l not in summary.split(", ")]
        if not missing:
            return                      # already picked (a rerun): tapping again would untick them
        d.tap_label("Change", settle=2)
        for lang in missing:
            d.tap_node(d.scroll_to(lang), 0.7)
        d.tap_label("Done", settle=2)

    # ------------------------------------------------------------ captures
    def shot(self, name: str) -> None:
        time.sleep(1.5)
        path = os.path.join(self.out, name + ".png")
        self.d.screencap(path)
        print(f"captured {name}")

    def cap_speak(self) -> None:
        d = self.d
        self.launch("Speak")
        d.tap_label("Text to speak", settle=1)
        d.type_text(self.demo["speak_text"])
        d.key("KEYCODE_ESCAPE")
        time.sleep(1)
        d.tap_node(self._speak_button(), 0.5)
        d.wait_for("Stop", timeout=60)
        time.sleep(2)
        self.shot("speak")
        d.tap_label("Stop", settle=1)

    def _speak_button(self):
        """The Speak tab and the Speak button share a label; the button is the one above the tab bar."""
        nodes = [n for n in self.d.dump() if n.label == "Speak"]
        return min(nodes, key=lambda n: n.bounds[1])

    def cap_aliases(self) -> None:
        self.launch("Aliases")
        self.shot("aliases")

    def cap_voices(self) -> None:
        d = self.d
        self.launch("Speak")
        d.tap_label("Change voice", settle=2)
        d.tap_label("Pick a voice directly", settle=2)
        d.tap_label(self.demo["voices_engine"], settle=3)
        self.shot("voices")

    def cap_effect_editor(self) -> None:
        d = self.d
        self.launch("Effects")
        d.tap_label("Create effect", settle=2)
        d.tap_label("Name")
        d.type_text(self.demo["effect_name"])
        d.key("KEYCODE_ESCAPE")
        time.sleep(1)
        for block in self.demo["effect_blocks"]:
            d.tap_node(d.scroll_to("Add block"), 2)
            d.tap_node(self._list_row(block), 2)
        d.key("KEYCODE_ESCAPE")      # no keyboard over the chain
        d.scroll_to(self.demo["effect_name"], up=True)
        time.sleep(1)
        pitch = [n for n in d.dump() if n.label == "Pitch"]
        if len(pitch) >= 2:   # the block title, then its slider
            d.tap(self.demo["effect_pitch_tap_x"], pitch[1].center[1])
        d.tap_label(self.demo["effect_name"], settle=1)   # focus the name, as a person editing it would
        d.key("KEYCODE_MOVE_END", "KEYCODE_SPACE", "KEYCODE_DEL")   # typing clears the tap's selection handle
        self.shot("effect-editor")
        d.key("KEYCODE_BACK")

    def cap_cloud(self) -> None:
        """The disclosure before any cloud voice. Never accepted, so no key and nothing sent."""
        d = self.d
        self.launch("Engines")
        d.tap_label("Cloud", settle=2)
        d.wait_for("I understand and agree")
        self.shot("cloud")

    def cap_reader(self) -> None:
        d = self.d
        d.shell(f"am force-stop {self.pkg}")
        d.shell(f"am start -n {self.pkg}/{SHARE} -a android.intent.action.SEND -t text/plain "
                f"--es android.intent.extra.TEXT {shlex.quote(self.demo['reader_url'])}")
        nxt = d.wait_for("Next paragraph", timeout=90)    # the article is fetched and laid out
        time.sleep(3)
        play = d.find("Play")
        if play:
            d.tap_node(play, 2)
        for _ in range(self.demo["reader_skip_paragraphs"]):
            d.tap_node(nxt, 1.2)
        time.sleep(4)
        self.shot("reader")
        d.shell(f"am force-stop {self.pkg}")

    def cap_engines(self) -> None:
        self.launch("Engines")
        self.d.scroll_to("LANGUAGES YOU SPEAK", up=True)
        self.shot("engines")


PHASE1 = {"speak": "cap_speak", "aliases": "cap_aliases", "voices": "cap_voices",
          "effect-editor": "cap_effect_editor", "cloud": "cap_cloud", "reader": "cap_reader"}
PHASE2 = {"engines": "cap_engines"}


def themes(spec_path: str) -> dict[str, str]:
    """shots.json's theme per capture: the system night mode each capture runs in."""
    with open(spec_path, encoding="utf-8") as f:
        return {s["capture"]: s["theme"] for s in json.load(f)["shots"]}


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--serial", required=True)
    ap.add_argument("--ssh", help="run adb on this host (the emulator's)")
    ap.add_argument("--adb", default="adb", help="adb binary on the adb host")
    ap.add_argument("--apk", help="APK to install -r (on the adb host); omit to keep the installed build")
    ap.add_argument("--package", help="the APK's application id (default: demo.json's)")
    ap.add_argument("--bundles", required=True, help="dir of the bundle archives (on the adb host)")
    ap.add_argument("--out", default=os.path.join(HERE, "out", "raw"))
    ap.add_argument("--demo", default=os.path.join(HERE, "demo.json"))
    ap.add_argument("--spec", default=os.path.join(HERE, "shots.json"))
    ap.add_argument("--only", nargs="+", help="capture names (shots.json 'capture')")
    ap.add_argument("--no-seed", action="store_true",
                    help="reuse the app and aliases already on the device (phase 1); phase 2 always runs")
    ap.add_argument("--uninstall", action="store_true", help="uninstall the app at the end (throwaway package)")
    a = ap.parse_args(argv)

    with open(a.demo, encoding="utf-8") as f:
        demo = json.load(f)
    if a.package:
        demo["package"] = a.package
    if a.uninstall and demo["package"] == SHARED_PACKAGE:
        ap.error(f"--uninstall would remove {SHARED_PACKAGE}, which other sessions' builds share; "
                 "build with a throwaway applicationIdSuffix and pass --package")
    theme = themes(a.spec)
    wanted = set(a.only or (*PHASE1, *PHASE2))
    unknown = wanted - set(PHASE1) - set(PHASE2)
    if unknown:
        ap.error(f"unknown captures {sorted(unknown)}; known: {sorted({*PHASE1, *PHASE2})}")
    os.makedirs(a.out, exist_ok=True)
    # timeout(1) sends SIGTERM: turn it into an exception so the finally below restores the device.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    d = Device(a.serial, ssh=a.ssh, adb=a.adb)
    c = Capture(d, demo, a.out, a.bundles)

    def run(name: str, fn: str) -> None:
        c.night(theme.get(name) == "dark")
        getattr(c, fn)()

    try:
        c.prepare()
        if a.apk:
            c.install(a.apk)
        if not a.no_seed:
            c.reset()
            c.sideload(1)
            c.onboarded()
            c.launch(None)
            c.make_aliases()
        for name, fn in PHASE1.items():
            if name in wanted:
                run(name, fn)
        if wanted & set(PHASE2):
            c.night(False)
            c.sideload(2)          # both idempotent, so they run with --no-seed too
            c.set_languages()
            for name, fn in PHASE2.items():
                if name in wanted:
                    run(name, fn)
    finally:
        c.restore(a.uninstall)
    return 0


if __name__ == "__main__":
    sys.exit(main())
