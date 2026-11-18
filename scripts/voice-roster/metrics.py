"""Text and speaker metrics for the voice roster (#225). Pure numpy/stdlib, tested in test_metrics.py."""
import re
import unicodedata

import numpy as np

# -- text --------------------------------------------------------------------------------------------

_APOS = re.compile(r"['’ʼ`]")
_AMPM = re.compile(r"\b([ap])\.\s?m\.?", re.IGNORECASE)            # "7 p.m." -> "7 pm"
_DIGIT_EDGE = re.compile(r"(?<=\d)(?=[^\W\d_])|(?<=[^\W\d_])(?=\d)")  # "7pm" -> "7 pm", "18h30" -> "18 h 30"


def norm_words(text, lang):
    """Lowercased words, punctuation and symbols gone (a hyphen or colon splits: "dix-huit", "18:30"),
    "p.m." written "pm", and digits split from letters ("7pm", "18h30"), as Whisper writes them several ways."""
    s = unicodedata.normalize("NFKC", text).casefold()
    s = _APOS.sub("", _AMPM.sub(r"\1m", s))
    s = _DIGIT_EDGE.sub(" ", s)
    if lang == "hi":
        s = s.replace("़", "").replace("ँ", "ं")   # nukta, chandrabindu -> anusvara
    s = "".join(" " if unicodedata.category(c)[0] in "PSZ" else c for c in s)
    return s.split()


def edit_distance(a, b):
    prev = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        cur = [i]
        for j, y in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (x != y)))
        prev = cur
    return prev[-1]


def wer(ref, hyp, lang):
    r, h = norm_words(ref, lang), norm_words(hyp, lang)
    return edit_distance(r, h) / max(1, len(r))


def cer(ref, hyp, lang):
    r, h = "".join(norm_words(ref, lang)), "".join(norm_words(hyp, lang))
    return edit_distance(r, h) / max(1, len(r))


# Kana-CER: canon() copied from data-curator research/nemotron-transcribe-2026-11/score_ja.py
# (itself from pocket-ja-consented tools/s3_triage.py @ 8013d88), so readings compare the same way:
# hiragana -> katakana, separators gone, ヴ rows folded, ー and long vowels written one way.
_SUBST = {"ヂ": "ジ", "ヅ": "ズ", "ヲ": "オ", "ヰ": "イ", "ヱ": "エ"}
_V_ROW = {"ヴァ": "バ", "ヴィ": "ビ", "ヴェ": "ベ", "ヴォ": "ボ", "ヴュ": "ビュ", "ヴ": "ブ"}
_VOWEL = {}
for _chars, _v in (("アカサタナハマヤラワガザダバパァャヮ", "ア"), ("イキシチニヒミリギジヂビピィ", "イ"),
                   ("ウクスツヌフムユルグズヅブプゥュヴ", "ウ"), ("エケセテネヘメレゲゼデベペェ", "エ"),
                   ("オコソトノホモヨロヲゴゾドボポォョ", "オ")):
    for _c in _chars:
        _VOWEL[_c] = _v


def _sep(ch):
    return unicodedata.category(ch)[0] in "PSZ" or ch.isspace()


def canon(kana):
    s = "".join(chr(ord(c) + 0x60) if "ぁ" <= c <= "ゖ" else c
                for c in unicodedata.normalize("NFKC", kana) if not _sep(c))
    for a, b in _V_ROW.items():
        s = s.replace(a, b)
    out, prev = [], "ア"
    for ch in s:
        ch = _SUBST.get(ch, ch)
        if ch == "ー":
            if prev not in _VOWEL:
                continue
            ch = _VOWEL[prev]
        elif ch == "イ" and _VOWEL.get(prev) == "エ":
            ch = "エ"
        elif ch == "ウ" and _VOWEL.get(prev) == "オ":
            ch = "オ"
        out.append(ch)
        prev = ch
    return "".join(out)


def kana_cer(ref, hyp):
    r, h = canon(ref), canon(hyp)
    return edit_distance(r, h) / max(1, len(r))


METRIC = {"ja": "kana-cer", "hi": "wer"}                  # every other language: wer


def refs_for(sentence, lang):
    """What a transcript may match: Japanese only its kana readings; else the model text, the source, extras."""
    if lang == "ja":
        return list(sentence["refs"])
    return list(dict.fromkeys([sentence["model"], sentence["source"]] + sentence.get("refs", [])))


def text_error(sentence, hyp, lang):
    """(error, metric, best ref index, cer) for one transcript: the best-matching reference counts."""
    refs = refs_for(sentence, lang)
    if lang == "ja":
        errs = [kana_cer(r, hyp) for r in refs]
        i = int(np.argmin(errs))
        return errs[i], "kana-cer", i, errs[i]
    errs = [wer(r, hyp, lang) for r in refs]
    i = int(np.argmin(errs))
    return errs[i], "wer", i, min(cer(r, hyp, lang) for r in refs)


# -- speaker similarity ------------------------------------------------------------------------------

def identity(sims_own, sims_impostors):
    """One pair's identity numbers from per-sentence cosines.

    sims_own: [S] cosine of each render to the voice's own clip.
    sims_impostors: [S, K] cosine of each render to K other voices' clips (same gender).
    Averaged over sentences first; rank 1 = the own clip is nearer than every impostor.
    """
    own = float(np.mean(sims_own))
    if sims_impostors is None or np.size(sims_impostors) == 0:
        return {"sim": own, "imp_max": None, "imp_mean": None, "margin": None, "rank": None, "of": 0}
    imp = np.asarray(sims_impostors, dtype=np.float64).mean(axis=0)
    return {"sim": own, "imp_max": float(imp.max()), "imp_mean": float(imp.mean()),
            "margin": own - float(imp.max()), "rank": int(1 + np.sum(imp > own)), "of": int(imp.size + 1)}


def length_flags(seconds, median_seconds, lo=0.67, hi=1.5):
    """A take far longer or shorter than the same sentence's median over all voices on that engine."""
    if not median_seconds:
        return []
    r = seconds / median_seconds
    return ["long"] if r > hi else ["short"] if r < lo else []
