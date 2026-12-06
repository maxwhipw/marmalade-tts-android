"""Which voice actually spoke a gate request, from the app's own log (#50, #343).

Apps see the user's aliases, not voices (#343): the gate asks for an alias by
name, and only the app knows which voice and engine are behind it. The TTS
service logs one line per request (MarmaladeTtsService, Info, so R8 keeps it):

    onSynthesizeText: voice=<voice> engine=<engine> speed=<x> effectBlocks=<n> chars=<n> lang=<language>-<country> asked=<name or ->

`asked` is last, as an alias's name may hold spaces. A row counts only when
the request carried the alias it asked for, at the rate it asked for, with no
effect: the rc's aliases are made at 1.0x with no effect (README).
"""
from __future__ import annotations

import re
from dataclasses import dataclass

TAG = "MarmaladeTtsService"
LINE_RE = re.compile(r"onSynthesizeText: voice=(\S+) engine=(\S+) speed=([\d.]+) effectBlocks=(\d+)"
                     r"(?: chars=\d+)?(?: lang=\S+)? asked=(.*?)\s*$", re.M)


@dataclass
class Resolved:
    asked: str
    voice: str
    engine: str
    speed: float
    effects: int


def parse(log: str) -> list[Resolved]:
    return [Resolved(m.group(5), m.group(1), m.group(2), float(m.group(3)), int(m.group(4)))
            for m in LINE_RE.finditer(log)]


def mismatch(alias: str, rate: float, seen: list[Resolved], voice: str | None = None) -> str | None:
    """Why the request(s) in [seen] weren't [alias]'s at [rate] (spoken by [voice], when given), or None."""
    if not seen:
        return (f"the app logged no request line ({TAG} onSynthesizeText at Info): "
                "a build from before #343, or the request never reached the service")
    for r in seen:
        if r.asked != alias:
            return f"the request named {r.asked}, not the alias {alias}"
        if voice is not None and r.voice != voice:
            return f"spoken by {r.voice}, not {voice}: the alias's voice can't speak, and another stood in"
        if abs(r.speed - rate) > 0.01:
            return f"spoken at {r.speed:g}x, not {rate:g}x: the alias's own speed applied (make it 1.0x)"
        if r.effects:
            return f"the alias's effect applied ({r.effects} effect blocks): make it dry"
    return None
