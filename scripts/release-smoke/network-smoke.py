#!/usr/bin/env python3
"""Release network smoke test (#127): the rc build sends nothing during offline use.

On a fresh x86_64 emulator (the AOSP image scripts/emulator/emulator.sh provisions; adb root, no Google
Play services), booted and wiped by this script in an AVD of its own:

  1. Installs the rc build and the release gate's probe. The APK carries no voice (#112, #235), so
     setup's engine step downloads English Pocket (the static English recommendation; this emulator
     reports no CPU frequencies, so there is no speed verdict), before the judged window: that download
     is network use the app is meant to make. (Kitten, the small download this used, left in #235.)
     It waits until the app's UID holds no TCP connection that could still send (the download's pooled
     github.com hop lingers up to 5 min, #380), then looks up a marker name and starts counting the app UID's packets (an iptables owner match)
     and marking its connections (CONNMARK, sampled from conntrack every second).
  2. Offline use: the rest of the setup guide (a voice preview plays through MarmaladeSynthService),
     a sentence typed and spoken from the Speak tab (both plays must show in logcat), every tab, then
     the alias setup made (Alba: apps see aliases, not voices, #343) speaks a sentence through the
     public TextToSpeech API (the probe), as another app would. No cloud voice, no download, no
     shared link.
  3. Looks up a second marker name. Pass: the app's UID sent 0 packets and opened no connection, and every
     DNS query the emulator's packet capture holds between the two markers is Android's own
     (network.SYSTEM_NAMES). DNS leaves from Android's resolver, not from the app's UID, so it is judged
     from the capture.
  4. Positive control: one UDP packet sent as the app's UID (su) after the window must show on the counter
     and as a marked connection, or the counters proved nothing. It goes over IPv4: the ip6tables rules are
     the same, but no control proves them.

Run it on the emulator host (KVM), from a checkout:

  scripts/release-smoke/build-probe.sh
  scripts/release-smoke/network-smoke.py --apk app/build/outputs/apk/fdroid/release/app-fdroid-release.apk

  --apk    the rc build with the emulator's ABI: ./gradlew :app:assembleFdroidRelease -PsmokeRelease
           (package app.marmalade.tts.rc; -PsmokeRelease adds x86_64)
  --work   where the AVD, packet capture, logcat and report go (default build/network-smoke); the AVD's
           disk images are deleted at the end
  --during an adb shell command run inside the judged window, {uid} standing for the app's UID; to see
           the gate fail, e.g. --during 'su {uid},{uid},3003 ping -c 1 -W 2 example.org'

Exit status 0 on PASS, 1 on FAIL, 2 when there is no verdict (setup error, UI changed). The report is
<work>/report.txt. Judging logic: network.py (tests: test_network.py).
"""
from __future__ import annotations

import argparse
import base64
import os
import re
import shlex
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from xml.etree import ElementTree

import network

HERE = Path(__file__).resolve().parent
SDK = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
ADB = str(SDK / "platform-tools/adb")
PROBE_PKG = "app.marmalade.tts.smokeprobe"
PROBE = f"{PROBE_PKG}/.SmokeProbe"
PROBE_APK = HERE / "build" / "probe.apk"
POCKET = "pocket-tts-en-v2026_04"
# How many of the listed aliases the probe speaks at most (setup makes one).
PROBE_VOICES = 3
# How long the window waits for the download's connections to close (wait_for_closed_sockets): the
# HttpURLConnection pool's 5 min keep-alive, plus margin.
SOCKETS_CLOSED_TIMEOUT_S = 330
IMAGE = "system-images/android-35/default/x86_64"
# The AVD: emulator.sh's phone (Pixel 6 size, 4 GB, 4 cores) on the same system image.
AVD_CONFIG = f"""avd.ini.encoding=UTF-8
PlayStore.enabled=false
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.ramSize=4096
vm.heapSize=512
disk.dataPartition.size=8G
image.sysdir.1={IMAGE}/
tag.id=default
hw.lcd.width=1080
hw.lcd.height=2400
hw.lcd.density=420
hw.keyboard=yes
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader_indirect
hw.audioInput=no
hw.audioOutput=no
hw.camera.back=none
hw.camera.front=none
fastboot.forceColdBoot=yes
"""


class NoVerdict(Exception):
    pass


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


class Device:
    def __init__(self, serial: str):
        self.serial = serial

    def adb(self, *args: str, check: bool = True, timeout: float = 300) -> str:
        r = subprocess.run([ADB, "-s", self.serial, *args], capture_output=True, text=True, timeout=timeout)
        if check and r.returncode != 0:
            raise NoVerdict(f"adb {' '.join(args)} failed: {r.stdout}{r.stderr}")
        return r.stdout

    def sh(self, cmd: str, check: bool = True) -> str:
        return self.adb("shell", cmd, check=check)

    def nodes(self) -> list[tuple[str, str, list[int]]]:
        self.sh("uiautomator dump /sdcard/smoke-ui.xml >/dev/null", check=False)
        try:
            tree = ElementTree.fromstring(self.sh("cat /sdcard/smoke-ui.xml", check=False))
        except ElementTree.ParseError:  # a dump during an animation can fail; the caller tries again
            return []
        return [(n.get("text", ""), n.get("content-desc", ""), list(map(int, re.findall(r"\d+", n.get("bounds", "")))))
                for n in tree.iter("node") if n.get("bounds")]

    def tap(self, pattern: str, tries: int = 15) -> None:
        """Tap the first visible node whose text or content description matches [pattern] in full."""
        b = self.wait_for(pattern, tries)
        self.sh(f"input tap {(b[0] + b[2]) // 2} {(b[1] + b[3]) // 2}")
        time.sleep(1.5)

    def wait_for(self, pattern: str, tries: int = 15) -> list[int]:
        """The bounds of the first visible node whose text or content description matches [pattern] in full."""
        rx = re.compile(pattern)
        nodes = []
        for _ in range(tries):
            nodes = self.nodes()
            for text, desc, b in nodes:
                if b[2] > b[0] and b[3] > b[1] and (rx.fullmatch(text) or rx.fullmatch(desc)):
                    return b
            time.sleep(1)
        shown = " | ".join(t or d for t, d, _ in nodes if t or d)[:600]
        raise NoVerdict(f"UI: nothing matches {pattern!r} (the screen changed? see the walk in network-smoke.py); "
                        f"on screen: {shown}")


def boot(work: Path, port: int) -> tuple[Device, subprocess.Popen]:
    if not (SDK / IMAGE / "system.img").is_file():
        raise NoVerdict(f"no {IMAGE} in {SDK}: run scripts/emulator/emulator.sh provision first")
    avd_home = work / "avd"
    shutil.rmtree(avd_home, ignore_errors=True)
    (avd_home / "net.avd").mkdir(parents=True)
    (avd_home / "net.avd" / "config.ini").write_text(AVD_CONFIG)
    (avd_home / "net.ini").write_text(f"avd.ini.encoding=UTF-8\npath={avd_home / 'net.avd'}\ntarget=android-35\n")
    env = dict(os.environ, ANDROID_AVD_HOME=str(avd_home), ANDROID_SDK_ROOT=str(SDK))
    cmd = [str(SDK / "emulator/emulator"), "-avd", "net", "-port", str(port), "-no-window", "-no-audio",
           "-no-boot-anim", "-no-snapshot", "-wipe-data", "-gpu", "swiftshader_indirect",
           "-tcpdump", str(work / "emu.pcap")]
    log(f"booting emulator-{port}")
    proc = subprocess.Popen(cmd, env=env, stdout=open(work / "emulator.log", "w"), stderr=subprocess.STDOUT,
                            stdin=subprocess.DEVNULL, start_new_session=True)
    dev = Device(f"emulator-{port}")
    try:
        deadline = time.time() + 600
        while dev.sh("getprop sys.boot_completed", check=False).strip() != "1":
            if proc.poll() is not None:
                raise NoVerdict(f"the emulator exited (see {work / 'emulator.log'})")
            if time.time() > deadline:
                raise NoVerdict("the emulator did not boot in 10 minutes")
            time.sleep(3)
        dev.adb("root")
        time.sleep(3)
        dev.adb("wait-for-device")
        dev.sh("settings put global window_animation_scale 0; settings put global transition_animation_scale 0; "
               "settings put global animator_duration_scale 0; svc power stayon true; input keyevent KEYCODE_WAKEUP; "
               "wm dismiss-keyguard")
    except BaseException:
        stop(dev, proc)
        raise
    return dev, proc


def stop(dev: Device, proc: subprocess.Popen) -> None:
    """Shut the emulator down; it runs in a session of its own, so nothing else would."""
    dev.adb("emu", "kill", check=False, timeout=30)
    try:
        proc.wait(60)
    except subprocess.TimeoutExpired:
        os.killpg(proc.pid, 9)
        proc.wait()


def wait_for_network(dev: Device) -> None:
    """A validated default network, or the run would judge an app that couldn't have sent anything."""
    for _ in range(60):
        if "IS_VALIDATED" in dev.sh("dumpsys connectivity", check=False).split("Active default network", 1)[-1][:2000]:
            return
        time.sleep(2)
    raise NoVerdict("the emulator has no validated network (check the host's network and DNS)")


def look_up(dev: Device, name: str) -> None:
    """A DNS lookup through Android's resolver, which the capture records (the name doesn't resolve)."""
    dev.sh(f"ping -c 1 -W 2 {name} >/dev/null 2>&1", check=False)


class ConntrackSampler(threading.Thread):
    """Polls /proc/net/nf_conntrack every second and keeps the app UID's marked flows (a closed connection
    stays listed for seconds, a UDP one for 30 s, so the poll sees every one)."""

    def __init__(self, dev: Device):
        super().__init__(daemon=True)
        self.dev, self.flows, self.stop = dev, set(), threading.Event()

    def run(self) -> None:
        while not self.stop.is_set():
            self.flows |= network.marked_flows(self.dev.sh("cat /proc/net/nf_conntrack", check=False))
            time.sleep(1)


def wait_for_closed_sockets(dev: Device, uid: str) -> None:
    """Hold the window shut until the download's connections are gone (network.open_tcp_sockets). The
    github.com hop of a release download stays in HttpURLConnection's pool after the redirect; GitHub closes
    it after 30 s idle and the pool only lets go of it 5 min after its last use, so this can take that long."""
    deadline, left = time.time() + SOCKETS_CLOSED_TIMEOUT_S, []
    while time.time() < deadline:
        left = network.open_tcp_sockets(dev.sh("cat /proc/net/tcp /proc/net/tcp6", check=False), uid)
        if not left:
            return
        time.sleep(2)
    raise NoVerdict(f"the app's UID still holds TCP connections {SOCKETS_CLOSED_TIMEOUT_S} s after the "
                    f"download, so the offline window can't open clean: {', '.join(left)}")


def watch_uid(dev: Device, uid: str) -> None:
    for ipt in ("iptables", "ip6tables"):
        dev.sh(f"{ipt} -w -I OUTPUT 1 -m owner --uid-owner {uid} -m comment --comment {network.COUNTER_COMMENT}")
        m = network.CONNMARK
        dev.sh(f"{ipt} -w -t mangle -A OUTPUT -m owner --uid-owner {uid} -j CONNMARK --set-xmark {m:#x}/{m:#x}")


def uid_packets(dev: Device) -> int:
    return sum(network.counter_packets(dev.sh(f"{ipt} -w -L OUTPUT -v -x -n")) for ipt in ("iptables", "ip6tables"))


def probe(dev: Device, **extras: str) -> dict[str, str]:
    args = " ".join(f"-e {k} {shlex.quote(v)}" for k, v in extras.items())  # alias names hold spaces (#343)
    out = dev.sh(f"am instrument -w {args} {PROBE}", check=False)
    res = {}
    for line in out.splitlines():
        if line.startswith("INSTRUMENTATION_RESULT: ") and "=" in line:
            k, v = line[len("INSTRUMENTATION_RESULT: "):].split("=", 1)
            res[k] = v
    return res


def download_pocket(dev: Device, pkg: str) -> None:
    """Setup's engine step, before the judged window: the APK carries no voice (#112, #235), so the walk
    downloads English Pocket, the static English pick (no CPU frequencies here: no speed verdict), and
    stops on any other download."""
    log("cold launch; setup downloads English Pocket (before the judged window)")
    dev.sh(f"am start -W -n {pkg}/app.marmalade.tts.MainActivity")
    dev.tap("Get started")
    dev.wait_for("Pocket TTS", tries=40)  # the cards show once the phone check has finished
    dev.tap("Install selected")
    dev.wait_for("Setup complete", tries=360)  # every download finished (or failed: the check below)
    engines = dev.sh(f"ls /data/data/{pkg}/files/engines", check=False).split()
    if engines != [POCKET]:
        raise NoVerdict(f"setup should have downloaded {POCKET} alone, found {engines or 'nothing'}")
    dev.tap("Continue")


def offline_use(dev: Device, pkg: str) -> list[str]:
    """The UI walk and the probe's speaking run; returns a verdict per in-app play and per voice."""
    log("the rest of the setup guide")
    dev.tap("Preview Alba")      # the step's default voice since #269; plays through MarmaladeSynthService
    time.sleep(10)
    dev.tap("Use Alba")
    dev.tap("Skip .*later")      # background activity
    dev.tap("Continue")          # notifications
    dev.tap("Finish .*later")    # system TTS engine
    log("Speak tab: a typed sentence")
    dev.tap("Text to speak")
    dev.sh("input text 'Hello%sfrom%sthe%snetwork%ssmoke%stest.'")
    dev.sh("input keyevent BACK")
    dev.tap("Speak")
    time.sleep(8)
    for tab in ("Aliases", "Effects", "Engines", "Settings"):
        log(f"{tab} tab")
        dev.tap(tab)
        time.sleep(2)
    dev.sh("input keyevent HOME")
    # Each in-app play holds a TTS session to the app's own engine while it plays (TopAppHold, an Info line
    # R8 keeps): the preview and the Speak tab make two, or the walk didn't reach the Narrator.
    plays = network.in_app_plays(dev.sh("logcat -d -s TopAppHold:I", check=False))
    spoke = ["ok"] * min(plays, 2) + [f"in-app: {plays} of 2 plays started (no TopAppHold line)"] * (2 - min(plays, 2))
    log("the aliases apps see, through the public TTS API")
    # Apps see the user's aliases (#343): setup's "Use Alba" made one. ",net" marks a cloud alias.
    voices = [v.split(",")[0] for v in probe(dev, engine=pkg, mode="list").get("voices", "").split(";")
              if "," in v and not v.endswith(",net")][:PROBE_VOICES]
    text = base64.b64encode("The quick brown fox reads this sentence aloud, offline.".encode()).decode()
    if not voices:
        spoke.append("no alias listed")
    for i, voice in enumerate(voices):
        res = probe(dev, engine=pkg, mode="speak", voice=voice, text64=text, out=f"net{i}")
        ok = res.get("status") == "ok" and int(res.get("samples", "0")) > 0
        spoke.append("ok" if ok else f"{voice}: {res.get('error', 'no audio')}")
    return spoke


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--apk", required=True, type=Path)
    ap.add_argument("--work", type=Path, default=HERE.parent.parent / "build" / "network-smoke")
    ap.add_argument("--port", type=int, default=5590)
    ap.add_argument("--during", action="append", default=[])
    a = ap.parse_args()
    if not PROBE_APK.is_file():
        sys.exit(f"network-smoke: no {PROBE_APK}: run scripts/release-smoke/build-probe.sh")
    work = a.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    for stale in ("emu.pcap", "logcat.txt", "report.txt"):
        (work / stale).unlink(missing_ok=True)
    markers = network.marker_names(f"{int(time.time())}-{os.getpid()}")
    dev = proc = sampler = logcat = None
    report = [f"apk {a.apk.name}"]
    try:
        dev, proc = boot(work, a.port)
        dev.sh("svc wifi disable")  # the emulator's capture sees only its cellular interface
        time.sleep(5)
        wait_for_network(dev)
        dev.adb("install", "-g", str(a.apk))
        dev.adb("install", "-g", str(PROBE_APK))
        pkg = subprocess.run([str(sorted((SDK / "build-tools").glob("*/aapt2"))[-1]), "dump", "packagename", str(a.apk)],
                             capture_output=True, text=True, check=True).stdout.strip()
        # pm matches substrings: app.marmalade.tts would match the probe too.
        uid = re.search(rf"^package:{re.escape(pkg)} uid:(\d+)", dev.sh(f"pm list packages -U {pkg}"), re.M).group(1)
        report.append(f"package {pkg}, uid {uid}; markers {markers['start']}, {markers['end']}")
        download_pocket(dev, pkg)
        log("waiting for the download's connections to close")
        wait_for_closed_sockets(dev, uid)
        look_up(dev, markers["start"])
        watch_uid(dev, uid)
        sampler = ConntrackSampler(dev)
        sampler.start()
        logcat = subprocess.Popen([ADB, "-s", dev.serial, "logcat", "-v", "time"],
                                  stdout=open(work / "logcat.txt", "w"), stderr=subprocess.STDOUT)
        spoke = offline_use(dev, pkg)
        for cmd in a.during:
            log(f"--during: {cmd.format(uid=uid)}")
            dev.sh(cmd.format(uid=uid), check=False)
        time.sleep(10)  # anything the app starts on its way out
        packets, flows = uid_packets(dev), set(sampler.flows)
        look_up(dev, markers["end"])
        log("positive control: one UDP packet as the app's UID")
        dev.sh(f"echo smoke | timeout 3 su {uid},{uid},3003 toybox nc -u 10.0.2.2 9", check=False)
        time.sleep(3)
        control_packets, control_flows = uid_packets(dev), set(sampler.flows)
    except Exception as e:  # a setup or harness error: no verdict, never a FAIL or a PASS
        report.append(f"NO VERDICT: {e if isinstance(e, NoVerdict) else repr(e)}")
        (work / "report.txt").write_text("\n".join(report) + "\n")
        print("\n".join(report))
        sys.exit(2)
    finally:
        if sampler:
            sampler.stop.set()
        if logcat:
            logcat.terminate()
        if dev and proc:
            stop(dev, proc)
        shutil.rmtree(work / "avd", ignore_errors=True)

    # The capture is complete once the emulator has exited.
    run = network.Run(packets, flows, network.dns_queries((work / "emu.pcap").read_bytes()), markers, spoke,
                      control_packets, control_flows)
    ok, lines = network.judge(run)
    report += lines
    (work / "report.txt").write_text("\n".join(report) + "\n")
    print("\n".join(report))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
