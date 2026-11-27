"""The release gate's speed stage: the pure parts (no phone).

release-smoke.py drives the phone; this module turns what the probe reports
into verdicts. Per (engine, speed) row the probe renders the speed sentence
pair through the public TextToSpeech API with setSpeechRate(speed), to a file
(nothing is played), and timestamps every audio chunk as the engine hands it
over. Replaying those arrivals against a real-time audio clock gives what a
listener would have heard: when the first sound came, and where playback would
have run dry waiting for the next chunk. The app logs where each piece (a
sentence or clause) starts in the audio (pieces.py), which splits those gaps
in two: a WAIT is a gap right before a piece starts (playback paused between
sentences), a STALL is one inside a piece (a stutter). Without that line (a
build from before #54) every gap counts as a stall.

A row fails when the app would mislead the user or a release got slower:
  - no audio, an error, or the speed not applied (length doesn't scale);
  - the app chose chunk mode (or renders whole pieces) and it still stalled
    inside a piece: chunk mode exists so that can't happen (#54);
  - it waits or stalls 300 ms or more at a speed where the app shows no speed
    warning (the warning lies: SpeedPerfWarning with the reference phone's
    probe prediction; with SpeedGuess off, #145, a fresh install never warns);
  - it regressed past a tolerance against speed-baseline.json, the previous
    release's numbers on the same phone (first sound, render RTF, longest
    stall, longest wait).
A row that waits or stalls where the app DOES warn is reported (WARNED), not
failed: some engines can't keep up at 2x on a Pixel 6a, and the app says so.
Each metric is judged on its best take, except a stall inside a piece in
chunk mode: any one take with one fails the row.
"""
from __future__ import annotations

import json
import re
import sys
import wave
from dataclasses import dataclass, field
from html import escape
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import hidden_languages  # noqa: E402

SPEEDS = [1.0, 1.25, 1.5, 2.0]

# One voice per engine (VITS: one per released pack, picked from what the
# phone advertises). Changing one makes its baseline rows missing: refresh
# them on purpose (README, "Baseline").
def default_voice_keys(src: str) -> dict[str, str]:
    """Language -> default voice key: PocketLanguages.kt's DEFAULT_VOICE_KEYS, the app's one table (#259)."""
    table = re.search(r"DEFAULT_VOICE_KEYS: Map<String, String> = mapOf\((.*?)\n    \)", src, re.S)
    if table is None:
        raise SystemExit("PocketLanguages.kt has no DEFAULT_VOICE_KEYS table")
    return dict(re.findall(r'"(\w+)" to "(\w+)"', table.group(1)))


def _pocket_declarations(repo: Path) -> list[tuple[str, str, str, bool]]:
    """(language, engine, default voice key, shortOpeningsApart) per Pocket language engine in
    PocketLanguages.kt; the default is its DEFAULT_VOICE_KEYS entry (#259)."""
    src = (repo / "app/src/main/java/app/marmalade/tts/data/PocketLanguages.kt").read_text()
    defaults = default_voice_keys(src)
    found = list(re.finditer(r'PocketLanguage\(\s*"(\w+)",\s*"([\w.-]+)"', src))
    out = []
    for i, m in enumerate(found):
        body = src[m.end():found[i + 1].start() if i + 1 < len(found) else len(src)]
        apart = re.search(r"shortOpeningsApart = true", body) is not None
        out.append((m.group(1), m.group(2), defaults[m.group(1)], apart))
    return out


def pocket_languages(repo: Path) -> dict[str, str]:
    """Pocket's language engines (#68, #172) → their language, from PocketLanguages.kt."""
    return {engine: code for code, engine, _, _ in _pocket_declarations(repo)}


def pocket_default_voices(repo: Path) -> dict[str, str]:
    """Pocket's language engines → their default voice id (#259: each its own language's voice)."""
    return {engine: f"{engine}:{key}" for _, engine, key, _ in _pocket_declarations(repo)}


def pocket_short_openings(repo: Path) -> set[str]:
    """Pocket's language engines that keep a 1-2 word opening sentence as its own piece (#195)."""
    return {engine for _, engine, _, apart in _pocket_declarations(repo) if apart}


POCKET_LANGUAGES = pocket_languages(Path(__file__).resolve().parents[2])
HIDDEN_LANGUAGES = hidden_languages.codes(Path(__file__).resolve().parents[2])
# The Pocket language engines the app offers: not a hidden language's (#264, HiddenLanguages.kt: Hindi).
OFFERED_POCKET_LANGUAGES = {e: code for e, code in POCKET_LANGUAGES.items() if code not in HIDDEN_LANGUAGES}
POCKET_SHORT_OPENINGS = pocket_short_openings(Path(__file__).resolve().parents[2])

# The language each engine's text is in (sentences.tsv `speed:<lang>`; smoke
# Whisper): English, unless the engine speaks one other language only.
ENGINE_LANGUAGE = dict(POCKET_LANGUAGES)


def vits_pack_languages(repo: Path) -> dict[str, str]:
    """VITS pack id → the language its voice speaks (ISO 639-1), from VoicePackCatalog.kt."""
    src = (repo / "app/src/main/java/app/marmalade/tts/install/VoicePackCatalog.kt").read_text()
    return {pack: lang.split("-")[0] for pack, lang in
            re.findall(r'id = "([\w.-]+)",\s*engine = \w+,\s*languageCode = "([\w-]+)"', src)}


VITS_PACK_LANGUAGES = vits_pack_languages(Path(__file__).resolve().parents[2])


def text_language(engine: str, voice: str | None = None) -> str:
    """The language [voice] reads: its engine's, or for a VITS voice its pack's (Chaowen: Mandarin)."""
    if voice and voice.startswith("vits-marmalade-v1:"):
        return VITS_PACK_LANGUAGES.get(voice.split(":", 1)[1].split("#")[0], "en")
    return ENGINE_LANGUAGE.get(engine, "en")


SPEED_VOICES = {
    # Not Mary: the app's default voice is spoken by the primary alias (routing.py).
    "pocket-tts-en-v2026_04": "pocket-tts-en-v2026_04:alba",
    **{e: v for e, v in pocket_default_voices(Path(__file__).resolve().parents[2]).items() if e in OFFERED_POCKET_LANGUAGES},
}

# A gap in the replayed audio shorter than this is jitter the audio buffer
# absorbs; it isn't counted at all (neither as a wait nor as a stall).
STALL_MIN_MS = 50
# A row keeps up while its longest gap (wait or stall) is under this. Shorter
# gaps land at a chunk seam and read as a slightly long pause (on a cool 6a, Jenny stalls
# 90-250 ms after "Good morning." from 1.0x to 2.0x, 2026-10-10: listen in the
# lab's "as heard" column). Longer ones are an audible hang.
KEEPUP_MAX_STALL_MS = 300
# The audio at speed S must last (1.0x length / S) within this fraction:
# otherwise the speed never reached the engine. Pocket samples its prosody, so
# its lengths vary run to run by up to ~15%.
SPEED_LENGTH_TOLERANCE = 0.25

# Regression tolerances against the baseline row (same phone, same voice).
# A row regresses when a value exceeds baseline x factor + slack. Back-to-back
# runs on a cooled 6a (2026-10-10) differ by up to ~10% in render RTF, ~30% in
# first sound and ~25% in a stall; these sit above that, so only a real
# slowdown trips them. A warm phone renders up to a third slower, hence the
# cool-down before each engine (release-smoke.py --cool-skin-c).
FIRST_SOUND_FACTOR, FIRST_SOUND_SLACK_MS = 1.5, 200
# Every take starts cold: after a render the gate waits until its audio would
# have finished playing, plus this margin. The app's playback horizon
# (engine/PlaybackHorizon.kt) counts emitted audio as still playing until real
# time catches up, and its chunking reads that: a take rendered right behind
# the last one saw 4-6 s "still ahead" and kept whole sentences, hiding the
# stall a listener meets after a pause (#51).
COLD_MARGIN_MS = 1000
RENDER_RTF_FACTOR, RENDER_RTF_SLACK = 1.25, 0.05
STALL_FACTOR, STALL_SLACK_MS = 1.25, 250


Gap = tuple[float, float]  # (audio position ms, ms the clock waited)


@dataclass
class Take:
    """One render of a row: what the probe saw, and how the app said it sent it."""
    first_sound_ms: int
    synth_ms: int
    duration_ms: int
    stalls: list[Gap]  # inside a piece (every gap when piece_starts is None)
    waits: list[Gap] = field(default_factory=list)  # right before a piece starts
    piece_starts: list[int] | None = None  # samples; None = the app logged no pieces line
    mode: str | None = None  # RenderMode line: chunk | stream; None = no line (VITS, pre-#54)
    path: str | None = None  # sliced | whole
    rtf: float | None = None  # the RTF the app's decision used, at 1.0x
    source: str | None = None  # where that RTF came from
    wav: str | None = None

    @property
    def longest_stall_ms(self) -> float:
        return max((s for _, s in self.stalls), default=0.0)

    @property
    def longest_wait_ms(self) -> float:
        return max((s for _, s in self.waits), default=0.0)

    @property
    def longest_gap_ms(self) -> float:
        return max(self.longest_stall_ms, self.longest_wait_ms)

    @property
    def gaps(self) -> list[Gap]:
        """Both kinds, in audio order: where the listener heard silence."""
        return sorted(self.waits + self.stalls)

    @property
    def pieces_known(self) -> bool:
        return self.piece_starts is not None

    @property
    def chunked(self) -> bool:
        """Sent in whole pieces (chunk mode, or an engine that renders them whole)."""
        return self.mode == "chunk" or self.path == "whole"

    @property
    def mode_label(self) -> str:
        return "whole" if self.path == "whole" else (self.mode or "-")

    @property
    def render_rtf(self) -> float:
        """Render time / audio length at this speed: under 1 = faster than playback."""
        return self.synth_ms / self.duration_ms if self.duration_ms else 99.0


@dataclass
class SpeedRow:
    engine: str
    voice: str
    speed: float
    bundle: str = "?"
    result: str = "FAIL"  # PASS | WARNED | FAIL
    reasons: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)
    takes: list[Take] = field(default_factory=list)
    warns: bool | None = None  # would the app show the speed warning here?
    predicted_rtf: float | None = None  # the warning model's RTF at 1.0x
    exceptions: list[str] = field(default_factory=list)
    whisper: str | None = None
    whisper_match: float | None = None
    skin_c: float | None = None  # phone skin temperature when the engine's rows started
    mem_available_mb: int | None = None

    @property
    def key(self) -> str:
        return f"{self.voice}@{self.speed:g}"

    # Best of the takes, per metric: a stall that shows in every take is real;
    # one that shows in one is a hiccup (another app, a GC) the gate shouldn't
    # fail a release on. The lab still plays the first take, whatever it was.
    def best(self, metric: str) -> float | None:
        vals = [getattr(t, metric) for t in self.takes]
        return min(vals) if vals else None

    @property
    def mode_label(self) -> str:
        """The takes' modes ("chunk", "stream", "whole"), "stream/chunk" when the app
        decided differently between takes, "-" when it logged none."""
        labels = [m for m in dict.fromkeys(t.mode_label for t in self.takes) if m != "-"]
        return "/".join(labels) or "-"


def parse_chunks(spec: str) -> list[tuple[int, int]]:
    """The probe's "ms:bytes;ms:bytes" chunk list."""
    return [(int(a), int(b)) for a, b in (c.split(":") for c in spec.split(";") if c)]


def replay(chunks: list[tuple[int, int]], sample_rate: int,
           piece_starts: list[int] | None = None) -> tuple[int, list[Gap], list[Gap]]:
    """Play the chunks in real time from the first one's arrival (16-bit mono).

    Returns the first sound (ms after the request), then every gap of at least
    STALL_MIN_MS as (position in the audio, ms the clock waited), split into
    waits and stalls. A gap is a chunk arriving after everything before it had
    already played out. It is a wait when that chunk starts a piece (its byte
    offset is 2 x one of [piece_starts], the app's sample offsets), else a
    stall. Without [piece_starts] every gap is a stall."""
    if not chunks:
        return -1, [], []
    starts = None if piece_starts is None else {2 * s for s in piece_starts}
    first = chunks[0][0]
    clock = float(first)  # wall time at which the queued audio runs out
    played = 0.0  # audio ms queued so far
    offset = 0  # bytes queued so far: where this chunk starts in the stream
    waits, stalls = [], []
    for at, nbytes in chunks:
        if at > clock:
            if at - clock >= STALL_MIN_MS:
                (waits if starts is not None and offset in starts else stalls).append((played, at - clock))
            clock = float(at)
        ms = nbytes / 2 / sample_rate * 1000
        clock += ms
        played += ms
        offset += nbytes
    return first, waits, stalls


def cold_wait_ms(first_sound_ms: float, duration_ms: float, waits: list[Gap], stalls: list[Gap],
                 synth_ms: float) -> float:
    """How long after a render finished to wait before the next one starts
    cold: the rest of its real-time playback (which began at first sound and
    was held up by every wait and stall), plus COLD_MARGIN_MS."""
    playback_ends = first_sound_ms + duration_ms + sum(s for _, s in waits + stalls)
    return max(0.0, playback_ends - synth_ms) + COLD_MARGIN_MS


def as_heard_name(wav: str) -> str:
    return wav[:-len(".wav")] + "-as-heard.wav"


def write_as_heard(src: Path, gaps: list[Gap], dest: Path) -> None:
    """[src] with silence inserted at each gap (in audio order; waits and
    stalls alike): what the 6a would have played."""
    with wave.open(str(src), "rb") as w:
        params, frames = w.getparams(), w.readframes(w.getnframes())
    rate, width = params.framerate, params.sampwidth * params.nchannels
    out, pos = bytearray(), 0
    for at_ms, stall_ms in gaps:
        cut = min(len(frames), int(at_ms * rate / 1000) * width)
        out += frames[pos:cut] + b"\0" * (int(stall_ms * rate / 1000) * width)
        pos = cut
    out += frames[pos:]
    with wave.open(str(dest), "wb") as w:
        w.setparams(params)
        w.writeframes(bytes(out))


@dataclass
class WarningModel:
    """SpeedPerfWarning.shouldWarn on a fresh install of the reference phone:
    no measured RTF yet, so the probe prediction (EngineRecommender: the
    reference probe RTF x the engine's cost) decides. With SpeedGuess off
    (#145) only a measured RTF warns, so a fresh install never does."""
    anchor_probe_rtf: float
    costs: dict[str, float]  # engine name → REFERENCE_COST
    threshold: float
    guesses: bool = True  # perf/SpeedGuess.ENABLED

    def predicted_rtf(self, engine: str) -> float | None:
        cost = self.costs.get(engine)
        return None if cost is None else self.anchor_probe_rtf * cost

    def warns(self, engine: str, speed: float, static_threshold: float = 1.35) -> bool:
        if not self.guesses:
            return False
        rtf = self.predicted_rtf(engine)
        return speed > static_threshold if rtf is None else rtf * speed > self.threshold


def read_warning_model(repo: Path) -> WarningModel:
    """The warning's constants, read from the Kotlin so the gate can't drift from the app."""
    src = repo / "app/src/main/java/app/marmalade/tts"
    rec = (src / "perf/EngineRecommender.kt").read_text()
    warn = (src / "perf/SpeedPerfWarning.kt").read_text()
    engines = {}
    for f in (src / "data").glob("*VoiceCatalog.kt"):
        m = re.search(r'const val ENGINE = "([\w.-]+)"', f.read_text())
        if m:
            engines[f.stem] = m.group(1)
    engines["VitsVoiceCatalog"] = re.search(
        r'VITS_MARMALADE_ENGINE[^=]*=\s*"([\w.-]+)"',
        (src / "install/VoicePackCatalog.kt").read_text()).group(1)
    alias = {m.group(1): engines[m.group(2)]
             for m in re.finditer(r"private const val (\w+) = (\w+)\.ENGINE", rec)}
    block = re.search(r"REFERENCE_COST[^=]*= mapOf\((.*?)\)", rec, re.S).group(1)
    costs = {alias[k]: float(v) for k, v in re.findall(r"(\w+) to ([\d.]+)", block)}
    language_cost = float(re.search(r"POCKET_LANGUAGE_REFERENCE_COST = ([\d.]+)", rec).group(1))
    costs.update({engine: language_cost for engine in POCKET_LANGUAGES})
    anchor = float(re.search(r"ANCHOR_PROBE_RTF: Double = ([\d.]+)", rec).group(1))
    threshold = float(re.search(r"EFFECTIVE_RTF_THRESHOLD: Double = ([\d.]+)", warn).group(1))
    guesses = re.search(r"const val ENABLED: Boolean = (true|false)",
                        (src / "perf/SpeedGuess.kt").read_text()).group(1) == "true"
    return WarningModel(anchor, costs, threshold, guesses)


def released_vits_packs(repo: Path) -> list[str]:
    """Ids of the VITS packs ordinary users can install (VoicePack.released), minus a hidden
    language's (#264, HiddenLanguages.kt: Chaowen)."""
    src = (repo / "app/src/main/java/app/marmalade/tts/install/VoicePackCatalog.kt").read_text()
    hidden, languages = hidden_languages.codes(repo), vits_pack_languages(repo)
    return [m.group(1) for m in re.finditer(r'VoicePack\(\s*id = "([\w.-]+)",(?:(?!VoicePack\().)*?released = true',
                                            src, re.S) if languages.get(m.group(1)) not in hidden]


def judge(row: SpeedRow, model: WarningModel, length_at_1x_ms: float | None, baseline: dict | None) -> None:
    """Fill row.result/reasons/notes from its takes (see the module doc)."""
    row.predicted_rtf = model.predicted_rtf(row.engine)
    row.warns = model.warns(row.engine, row.speed)
    if row.exceptions:
        row.reasons.append(f"app logged: {row.exceptions[0][:120]}")
    if not row.takes:
        if not row.reasons:
            row.reasons.append("no audio")
        row.result = "FAIL"
        return
    duration = row.best("duration_ms")
    if length_at_1x_ms and row.speed != 1.0:
        want = length_at_1x_ms / row.speed
        if abs(duration - want) > SPEED_LENGTH_TOLERANCE * want:
            row.reasons.append(f"speed not applied? {duration / 1000:.2f} s, expected ~{want / 1000:.2f} s")
    stall = row.best("longest_stall_ms")  # inside a piece
    wait = row.best("longest_wait_ms")  # between pieces
    known = all(t.pieces_known for t in row.takes)
    if not known:
        row.notes.append("piece boundaries unknown (no pieces line: a build from before #54?), "
                         "so every gap counts as a stall")
    # Chunk mode holds a piece back until it can't run dry, so a stall inside
    # one is a bug whatever the warning says: each such take is judged on its
    # own (the best take could hide a stuttering one).
    chunked = [t for t in row.takes if t.chunked]
    stutters = [t for t in chunked if t.longest_stall_ms >= STALL_MIN_MS]
    if known and stutters:
        worst = max(stutters, key=lambda t: t.longest_stall_ms)
        how = "in chunk mode" if worst.mode == "chunk" else "with whole pieces"
        row.reasons.append(f"stutters {worst.longest_stall_ms:.0f} ms inside a sentence or clause {how} "
                           f"({len(stutters)} of {len(row.takes)} takes)")
    keeps_up = max(stall, wait) < KEEPUP_MAX_STALL_MS
    # In chunk mode a wait before a sentence is the design (#54: "a longer
    # wait before a sentence is acceptable; a stutter is not"), not the render
    # failing to keep up, so only a stall makes the missing warning a lie there.
    lies = stall if (chunked and known) else max(stall, wait)
    if lies >= KEEPUP_MAX_STALL_MS and not row.warns:
        row.reasons.append(f"{_gaps_text(stall, wait)} at a speed the app doesn't warn about")
    if baseline is None:
        row.reasons.append("no baseline row: check the numbers, then --write-baseline (README)")
    else:
        checks = [("first sound", row.best("first_sound_ms"), baseline["first_sound_ms"],
                   FIRST_SOUND_FACTOR, FIRST_SOUND_SLACK_MS, "{:.0f} ms"),
                  ("render RTF", row.best("render_rtf"), baseline["render_rtf"],
                   RENDER_RTF_FACTOR, RENDER_RTF_SLACK, "{:.2f}")]
        if "longest_wait_ms" in baseline:
            checks += [("longest stall (inside a piece)", stall, baseline["longest_stall_ms"],
                        STALL_FACTOR, STALL_SLACK_MS, "{:.0f} ms"),
                       ("longest wait (between pieces)", wait, baseline["longest_wait_ms"],
                        STALL_FACTOR, STALL_SLACK_MS, "{:.0f} ms")]
        else:  # a row measured before #54: its longest_stall_ms is the longest gap of either kind
            checks.append(("longest stall", row.best("longest_gap_ms"), baseline["longest_stall_ms"],
                           STALL_FACTOR, STALL_SLACK_MS, "{:.0f} ms"))
        for name, now, base, factor, slack, fmt in checks:
            if now > base * factor + slack:
                row.reasons.append(f"{name} regressed: {fmt.format(now)} vs baseline {fmt.format(base)}")
    if row.reasons:
        row.result = "FAIL"
    elif not keeps_up and row.warns:
        row.result = "WARNED"
        mode = f" ({row.mode_label} mode)" if row.mode_label != "-" else ""
        row.notes.append(f"{_gaps_text(stall, wait)}{mode}; the app warns at this speed")
    elif not keeps_up:  # chunk mode's waits, where the app doesn't warn
        row.result = "PASS"
        row.notes.append(f"{_gaps_text(stall, wait)} (chunk mode); the app doesn't warn at this speed")
    else:
        row.result = "PASS"
        if row.warns:
            row.notes.append("keeps up, but the app warns at this speed")


def _gaps_text(stall: float, wait: float) -> str:
    """The audible gaps of [KEEPUP_MAX_STALL_MS] or more, by kind."""
    parts = []
    if stall >= KEEPUP_MAX_STALL_MS:
        parts.append(f"stalls {stall:.0f} ms inside a piece")
    if wait >= KEEPUP_MAX_STALL_MS:
        parts.append(f"waits {wait:.0f} ms between pieces")
    return " and ".join(parts)


def baseline_entry(row: SpeedRow, build: str, date: str) -> dict:
    """longest_stall_ms is inside a piece and longest_wait_ms between pieces.
    A row whose piece boundaries were unknown keeps the old form (only
    longest_stall_ms, the longest gap of either kind), which judge() reads as such."""
    entry = {"first_sound_ms": round(row.best("first_sound_ms")),
             "render_rtf": round(row.best("render_rtf"), 3)}
    if all(t.pieces_known for t in row.takes):
        entry["longest_stall_ms"] = round(row.best("longest_stall_ms"))
        entry["longest_wait_ms"] = round(row.best("longest_wait_ms"))
    else:
        entry["longest_stall_ms"] = round(row.best("longest_gap_ms"))
    return {**entry, "build": build, "measured": date}


def load_baseline(path: Path) -> dict:
    return json.loads(path.read_text()) if path.exists() else {"rows": {}}


def rows_from_results(rows: list[dict]) -> list[SpeedRow]:
    """A finished run's speed rows from its results.json (`speed.rows`), so the
    rows can be written as the baseline after they were judged (--baseline-from)."""
    def take(t: dict) -> Take:
        return Take(**{**t, "stalls": [tuple(g) for g in t["stalls"]],
                       "waits": [tuple(g) for g in t.get("waits", [])]})
    return [SpeedRow(**{**r, "takes": [take(t) for t in r.get("takes", [])]}) for r in rows]


def merge_baseline(path: Path, rows: list[SpeedRow], build: str, date: str, phone: str) -> int:
    """Write the measured rows (only those) into the baseline file. Returns how many."""
    data = load_baseline(path)
    data["phone"] = phone
    data["about"] = ("Speed-stage numbers of the previous release on the reference phone, per voice@speed: "
                     "best of the takes. Refresh on purpose only (scripts/release-smoke/README.md, Baseline).")
    fresh = {r.key: baseline_entry(r, build, date) for r in rows if r.takes and not r.exceptions}
    data["rows"] = dict(sorted({**data.get("rows", {}), **fresh}.items()))
    path.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n")
    return len(fresh)


def word_match(reference: str, heard: str) -> float:
    """Share of the reference's words Whisper heard, in order (0..1)."""
    import difflib
    norm = lambda s: re.findall(r"\w+", s.lower())
    ref, hyp = norm(reference), norm(heard)
    if not ref:
        return 0.0
    sm = difflib.SequenceMatcher(a=ref, b=hyp, autojunk=False)
    return sum(b.size for b in sm.get_matching_blocks()) / len(ref)


def table(rows: list[SpeedRow]) -> list[list[str]]:
    def ms(metric: str) -> str:
        if not r.takes:
            return "-"
        v = r.best(metric)
        return f"{v:.0f} ms" if v else "none"

    out = []
    for r in rows:
        out.append([r.engine, r.voice.split(":", 1)[-1], f"{r.speed:g}x", r.bundle, r.result, r.mode_label,
                    f"{r.best('first_sound_ms'):.0f} ms" if r.takes else "-",
                    f"{r.best('render_rtf'):.2f}" if r.takes else "-",
                    ms("longest_wait_ms"), ms("longest_stall_ms"),
                    "-" if r.warns is None else ("yes" if r.warns else "no"),
                    "; ".join(r.reasons + r.notes)[:160]])
    return out


TABLE_COLS = ["engine", "voice", "speed", "bundle", "result", "mode", "first sound", "render RTF",
              "longest wait (between pieces)", "longest stall (inside a piece)", "app warns", "why"]

ENGINE_NAMES = {"pocket-tts-en-v2026_04": "Pocket",
                "vits-marmalade-v1": "VITS",
                **{engine: f"Pocket ({code})" for engine, code in POCKET_LANGUAGES.items()}}


def write_lab(out: Path, rows: list[SpeedRow], meta: dict, texts: dict[str, str]) -> Path:
    """A mobile-first listening lab next to the clips (out/speed-lab.html).

    Meant to be copied into a served labs directory with its speed/ folder."""
    def verdict(r: SpeedRow) -> str:
        cls = {"PASS": "ok", "WARNED": "warn", "FAIL": "bad"}[r.result]
        return f'<span class="v {cls}">{r.result}</span>'

    sections = []
    for engine in dict.fromkeys(r.engine for r in rows):
        mine = [r for r in rows if r.engine == engine]
        voice = mine[0].voice.split(":", 1)[-1]
        pred = mine[0].predicted_rtf
        trs = []
        for r in mine:
            t = r.takes[0] if r.takes else None
            clip = f'<audio controls preload="none" src="{escape(t.wav)}"></audio>' if t and t.wav else "-"
            heard_wav = as_heard_name(t.wav) if t and t.wav and t.gaps else None
            heard = (f'<audio controls preload="none" src="{escape(heard_wav)}"></audio>'
                     if heard_wav else "same (no gap)")
            whisper = (f'{r.whisper_match:.0%} <small>“{escape(r.whisper or "")}”</small>'
                       if r.whisper_match is not None else "not run")
            cells = [f"{r.speed:g}×", verdict(r), _mode_cell(r), clip, heard,
                     f"{r.best('first_sound_ms'):.0f} ms" if t else "-",
                     _gaps_cell(r, "waits", "longest_wait_ms"), _gaps_cell(r, "stalls", "longest_stall_ms"),
                     "yes" if r.warns else "no", whisper, escape("; ".join(r.reasons + r.notes)) or "-"]
            trs.append("<tr>" + "".join(f"<td>{c}</td>" for c in cells) + "</tr>")
        lang = text_language(engine, mine[0].voice)
        sections.append(f"""
<h2>{escape(ENGINE_NAMES.get(engine, engine))} <small>({escape(voice)})</small></h2>
<p class="meta">{_warning_text(pred, meta['threshold'], meta.get('guesses', True))}. Measured from skin {mine[0].skin_c} °C with
{mine[0].mem_available_mb} MB free. Text: “{escape(texts[lang])}”</p>
<table>
<thead><tr><th>speed</th><th>gate</th><th>mode</th><th>clip (as rendered)</th><th>as heard on the 6a</th>
<th>first sound</th><th>waits (between pieces)</th><th>stalls (inside a piece)</th><th>app warns</th>
<th>Whisper</th><th>notes</th></tr></thead>
<tbody>{''.join(trs)}</tbody></table>""")

    gate_rows = "".join("<tr>" + "".join(f"<td>{escape(c)}</td>" for c in cells) + "</tr>" for cells in table(rows))
    html = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Marmalade TTS — Speed Check Lab ({escape(meta['build'])})</title>
<link rel="stylesheet" href="/_assets/lab.css">
<script src="/_assets/lab-toc.js" defer></script>
<style>
 .v{{font-weight:700;padding:2px 8px;border-radius:6px}} .v.ok{{background:#1f4d2b}} .v.warn{{background:#5a4a12}}
 .v.bad{{background:#6b1d1d}} audio{{width:100%;min-width:220px;min-height:44px}} .meta{{opacity:.85}}
 small{{opacity:.8}}
</style></head><body>
<h1>Marmalade TTS — <span>Speed Check Lab</span></h1>
<p class="lede">Every engine at 1.0×, 1.25×, 1.5× and 2.0× on the Pixel 6a, through the system TTS path the release
gate drives. <b>{escape(meta['summary'])}</b></p>
<div class="note">
<p><b>How to listen.</b> “Clip” is the audio as the engine made it. “As heard on the 6a” is the same clip with
silence put in wherever playback would have waited for the engine. A wait falls between pieces (sentences or
clauses); a stall falls inside one, a stutter. Nothing was played aloud: the gate times each chunk as it
arrives and replays that against the clock.</p>
<p><b>Mode.</b> How the app chose to send each request (its <code>RenderMode</code> line): stream (slices as they
render), chunk (each piece held until it can't run dry) or whole (the engine renders every piece whole), with
the render RTF the choice used and where it came from. “-”: no line (VITS, or a build from before #54).</p>
<p><b>Gate rule.</b> PASS: keeps up (no wait or stall of {KEEPUP_MAX_STALL_MS} ms or more). WARNED: waits or
stalls that long, and the app shows its speed warning at that speed. FAIL: a stall inside a piece in chunk mode,
a long wait or stall where the app shows no warning, no audio, the speed didn't apply, or slower than the last
release's baseline.</p>
<p>Build {escape(meta['build'])} · {escape(meta['date'])} · {escape(meta['phone'])} ({escape(meta['screen'])}) ·
best of {meta['takes']} takes per row; clips are from the first take.</p>
</div>
{''.join(sections)}
<h2>Gate table</h2>
<table class="cards"><thead><tr>{''.join(f'<th>{c}</th>' for c in TABLE_COLS)}</tr></thead>
<tbody>{gate_rows}</tbody></table>
</body></html>
"""
    path = out / "speed-lab.html"
    path.write_text(html)
    return path


def _mode_cell(r: SpeedRow) -> str:
    """The first take's mode (its clip is the one the lab plays), and the others' if they differ."""
    if not r.takes or r.takes[0].mode_label == "-":
        return "-"
    t = r.takes[0]
    rtf = f"{t.rtf:.2f}" if t.rtf is not None else "-"
    cell = f"{escape(t.mode_label)} <small>RTF {rtf} ({escape(t.source or '?')})</small>"
    if r.mode_label != t.mode_label:
        cell += f" <small>takes: {escape(r.mode_label)}</small>"
    return cell


def _gaps_cell(r: SpeedRow, kind: str, metric: str) -> str:
    """The first take's gaps of one kind, and the best take's longest when it differs."""
    if not r.takes:
        return "-"
    t = r.takes[0]
    text = ", ".join(f"{s:.0f} ms at {a / 1000:.1f} s" for a, s in getattr(t, kind)) or "none"
    best = r.best(metric)
    if best != getattr(t, metric):
        text += f" (best take: {f'{best:.0f} ms' if best else 'none'})"
    return escape(text)


def _warning_text(pred: float | None, threshold: float, guesses: bool) -> str:
    if not guesses:
        return "Speed guesses are off (SpeedGuess, #145): a fresh install shows no warning before an engine is used"
    return (f"Warning model on the 6a: predicted RTF {f'{pred:.2f}' if pred else '-'} at 1.0×, so the app warns "
            f"from {_warn_from(pred, threshold)}")


def _warn_from(pred: float | None, threshold: float) -> str:
    if pred is None:
        return "1.35× (no prediction: the static rule)"
    first = next((s for s in SPEEDS if pred * s > threshold), None)
    return "never in 1.0–2.0×" if first is None else f"{first:g}×"
