"""adb driving for capture.py: run adb (locally or on the emulator's host over ssh),
read the screen through uiautomator, tap by text, type, take screenshots.

Every adb call has a timeout, so a wedged device can't hang a run (the shared
test phone's rules). Nothing here starts, restarts or kills the adb server.
"""
from __future__ import annotations

import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET
from dataclasses import dataclass

_BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


@dataclass(frozen=True)
class Node:
    text: str
    desc: str
    rid: str
    cls: str
    clickable: bool
    checked: bool
    bounds: tuple[int, int, int, int]

    @property
    def label(self) -> str:
        return self.text or self.desc

    @property
    def center(self) -> tuple[int, int]:
        l, t, r, b = self.bounds
        return (l + r) // 2, (t + b) // 2


def parse_dump(xml_text: str) -> list[Node]:
    """uiautomator's XML -> nodes (anything before the XML declaration is noise)."""
    start = xml_text.find("<?xml")
    if start < 0:
        start = xml_text.find("<hierarchy")
    end = xml_text.rfind("</hierarchy>")
    if start < 0 or end < 0:
        return []
    root = ET.fromstring(xml_text[start:end + len("</hierarchy>")])
    nodes = []
    for n in root.iter("node"):
        m = _BOUNDS.match(n.get("bounds", ""))
        if not m:
            continue
        nodes.append(Node(
            text=n.get("text", ""), desc=n.get("content-desc", ""), rid=n.get("resource-id", ""),
            cls=n.get("class", ""), clickable=n.get("clickable") == "true",
            checked=n.get("checked") == "true", bounds=tuple(int(g) for g in m.groups())))
    return nodes


def input_text_arg(text: str) -> str:
    """`adb shell input text` escaping: spaces become %s, shell metacharacters are
    backslashed (the device shell parses the argument once more)."""
    out = []
    for ch in text:
        if ch == " ":
            out.append("%s")
        elif ch in "\\'\"`$&|;<>()*?!#~[]{}%":
            out.append("\\" + ch)
        elif ch.isascii() and ch.isprintable():
            out.append(ch)
        else:
            raise ValueError(f"adb input text can't type {ch!r}; keep demo text ASCII")
    return "".join(out)


class Device:
    def __init__(self, serial: str, ssh: str | None = None, adb: str = "adb", timeout: int = 60):
        self.serial, self.ssh, self.adb, self.timeout = serial, ssh, adb, timeout

    # ------------------------------------------------------------ plumbing
    def _cmd(self, args: list[str]) -> list[str]:
        if self.ssh:   # the adb path stays unquoted, so the remote shell expands $HOME or ~ in it
            return ["ssh", self.ssh, " ".join([self.adb, *(shlex.quote(c) for c in ["-s", self.serial, *args])])]
        return [self.adb, "-s", self.serial, *args]

    def run(self, *args: str, timeout: int | None = None, check: bool = True, binary: bool = False):
        p = subprocess.run(self._cmd(list(args)), capture_output=True, timeout=timeout or self.timeout)
        if check and p.returncode != 0:
            raise RuntimeError(f"adb {' '.join(args)} failed: {p.stderr.decode(errors='replace').strip()}")
        return p.stdout if binary else p.stdout.decode(errors="replace")

    def shell(self, command: str, **kw) -> str:
        return self.run("shell", command, **kw)

    # ------------------------------------------------------------ state
    def prop(self, name: str) -> str:
        return self.shell(f"getprop {name}").strip()

    def top_activity(self) -> str:
        out = self.shell("dumpsys activity activities | grep -m1 topResumedActivity", check=False)
        return out.strip()

    def dump(self) -> list[Node]:
        for _ in range(3):   # uiautomator fails now and then while the UI animates
            out = self.shell("uiautomator dump /sdcard/c-ui.xml >/dev/null 2>&1; cat /sdcard/c-ui.xml", check=False)
            nodes = parse_dump(out)
            if nodes:
                return nodes
            time.sleep(1)
        return []

    def labels(self) -> list[str]:
        return [n.label for n in self.dump() if n.label]

    def find(self, label: str | None = None, *, contains: str | None = None, rid: str | None = None,
             nodes: list[Node] | None = None) -> Node | None:
        for n in nodes if nodes is not None else self.dump():
            if label is not None and n.label == label:
                return n
            if contains is not None and contains.lower() in n.label.lower():
                return n
            if rid is not None and n.rid.endswith(rid):
                return n
        return None

    def wait_for(self, label: str | None = None, *, contains: str | None = None, timeout: float = 30) -> Node:
        end = time.time() + timeout
        while True:
            n = self.find(label, contains=contains)
            if n:
                return n
            if time.time() > end:
                raise TimeoutError(f"not on screen after {timeout:.0f}s: {label or contains!r}; "
                                   f"saw {self.labels()[:25]}")
            time.sleep(1)

    # ------------------------------------------------------------ input
    def tap(self, x: int, y: int) -> None:
        self.shell(f"input tap {x} {y}")

    def tap_node(self, node: Node, settle: float = 1.0) -> None:
        self.tap(*node.center)
        time.sleep(settle)

    def tap_label(self, label: str | None = None, *, contains: str | None = None, timeout: float = 30,
                  settle: float = 1.0) -> Node:
        n = self.wait_for(label, contains=contains, timeout=timeout)
        self.tap_node(n, settle)
        return n

    def type_text(self, text: str) -> None:
        """Types into the focused field, in short pieces (long `input text` drops keys)."""
        words, piece = text.split(" "), ""
        for w in words:
            if piece and len(piece) + len(w) > 40:
                self.shell(f"input text {input_text_arg(piece + ' ')}")
                piece = ""
            piece = f"{piece} {w}" if piece else w
        if piece:
            self.shell(f"input text {input_text_arg(piece)}")

    def key(self, *codes: str) -> None:
        self.shell("input keyevent " + " ".join(codes))

    def swipe(self, x1: int, y1: int, x2: int, y2: int, ms: int = 400) -> None:
        self.shell(f"input swipe {x1} {y1} {x2} {y2} {ms}")

    def scroll_to(self, label: str | None = None, *, contains: str | None = None, max_swipes: int = 8,
                  up: bool = False) -> Node:
        """Swipes the list until a label shows with its centre on screen."""
        for _ in range(max_swipes + 1):
            n = self.find(label, contains=contains)
            if n and 250 < n.center[1] < 2290:   # 2400 tall, minus the gesture strip
                return n
            if up:
                self.swipe(540, 700, 540, 1700)
            else:
                self.swipe(540, 1700, 540, 900)
            time.sleep(1.0)
        raise TimeoutError(f"couldn't scroll to {label or contains!r}; saw {self.labels()[:25]}")

    def screencap(self, path: str) -> None:
        png = self.run("exec-out", "screencap", "-p", binary=True)
        if not png.startswith(b"\x89PNG"):
            raise RuntimeError("screencap returned no PNG")
        with open(path, "wb") as f:
            f.write(png)
