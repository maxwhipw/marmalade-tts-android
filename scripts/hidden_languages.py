"""The languages the app hides for now (#264): HiddenLanguages.kt's CODES, the app's one switch per
language. release-smoke and the voice-samples and voice-roster tools leave their engines, packs and
voices out, so bringing a language back is still one line in the Kotlin file."""
from __future__ import annotations

import re
from pathlib import Path

SOURCE = "app/src/main/java/app/marmalade/tts/data/HiddenLanguages.kt"


def parse(src: str) -> set[str]:
    """The quoted codes in CODES (setOf(...) on one line or several, comments skipped; setOf() or emptySet() is none)."""
    table = re.search(r"val CODES: Set<String> = (?:setOf\(([^\n]*?)\)|setOf\((.*?)\n\s*\)|emptySet\(\))", src, re.S)
    if table is None:
        raise SystemExit(f"{SOURCE} has no CODES table")
    body = "\n".join(line.split("//", 1)[0] for line in (table.group(1) or table.group(2) or "").splitlines())
    return set(re.findall(r'"([a-z]{2,3})"', body))


def codes(repo: Path) -> set[str]:
    """[parse] of the checkout at [repo]."""
    return parse((repo / SOURCE).read_text())


POCKET_ENGINE = re.compile(r"^pocket-tts-([a-z]{2,3})(?:-|$)")
VITS_ENGINE = "vits-marmalade-v1"


def pack_languages(repo: Path) -> dict[str, str]:
    """VITS pack id -> the language it speaks (ISO 639-1), from VoicePackCatalog.kt."""
    src = (repo / "app/src/main/java/app/marmalade/tts/install/VoicePackCatalog.kt").read_text()
    return {pack: lang.split("-")[0] for pack, lang in
            re.findall(r'id = "([\w.-]+)",\s*engine = \w+,\s*languageCode = "([\w-]+)"', src)}


def hides_voice(voice_id: str, hidden: set[str], packs: dict[str, str]) -> bool:
    """Whether [voice_id] (`engine:key`) is a [hidden] language's: a Pocket language engine's voice, or a
    VITS voice whose pack ([packs], [pack_languages]) speaks it. The app's HiddenLanguages.hidesVoice."""
    engine, _, key = voice_id.partition(":")
    if engine == VITS_ENGINE:
        return packs.get(key.split("#")[0]) in hidden
    m = POCKET_ENGINE.match(engine)
    return m is not None and m.group(1) in hidden
