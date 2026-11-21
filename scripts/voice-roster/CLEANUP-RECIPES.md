# Reference-clip cleanup recipes

Gentle fixes for flaws Max hears in a voice's reference clip. They were first made for #249 (2026-11-20)
and are kept here so they can be reused on other voices. The code is `clean_clips.py`. Each recipe below
is in its `RECIPES` table and runs on any clip:

```bash
# heavy-work box only (clear the run with the heavy-work box's gatekeeper), in the venv from README.md
DEEP_FILTER=<deep-filter binary> taskset -c 0-7,16-23 nice -n 19 choom -n 500 -- \
  venv/bin/python clean_clips.py --recipe close-mic IN.wav OUT.wav
```

It writes mono 16-bit at the clip's own rate and prints measurements before and after: noise floor, band
shares, hum peaks, pop frames, LUFS, and the residual (how much changed, relative to the input).
Deterministic: the same input gives the same bytes.

The rules:
- Max's ears decide. Keep it gentle: a cleanup that makes a voice sound processed is worse than the flaw.
- A cleaned clip only becomes a voice's reference when Max picks it. data-curator then records it as the
  ref, with its new sha256, this recipe's name and the modified-recording credit (e.g. CC BY-SA "modified").
- Levels are plain gain only: every recipe ends in a peak scale. No step normalises loudness by compressing
  or limiting.
- Tools are used in-house only, and nothing from them ships:
  - deep-filter 0.5.6: DeepFilterNet, MIT/Apache-2.0
  - nara-wpe 0.0.11: MIT
  - ffmpeg's `adeclick` and `deesser` filters
  - numpy, scipy, soundfile and pyloudnorm, at the versions pinned in README.md

## close-mic: a voice too close to the mic

**Status:** first used on sof_05679 (SLR83). **Max, 2026-11-20: it worked.** She went to 5, clone great,
and her cleaned clip became her reference.

Use it for boomy low end (proximity effect), plosive thumps, loud breaths and mouth clicks. The voice
should sound a step further from the mic without turning thin. The steps run in this order, at the clip's
own rate:

1. **High-pass** at 80 Hz: a 2nd-order Butterworth (`scipy.signal.butter(2, 80, "highpass")`, sos).
2. **Low shelf** at 200 Hz, −5 dB: the RBJ cookbook shelf with slope S = 1 (`lowshelf()`). This tames
   the proximity boom.
3. **De-plosive:** isolates the band under 200 Hz (2nd-order Butterworth low-pass) and follows its
   envelope (1 ms attack, 60 ms release).
   - Threshold: the band's median level (over the louder half of its frames) + 6 dB.
   - Above it, the band is turned down 4:1, at most 12 dB.
   - The rest of the spectrum is untouched (`deplosive()`).
4. **De-breath:** a 2:1 downward expander below the clip's speech median − 25 dB, with an envelope of
   5 ms attack and 80 ms release, at most 10 dB (`debreath()`). It lowers breaths and room noise between
   words.
5. **De-click:** ffmpeg `adeclick=t=2` (ffmpeg's default threshold). This removes mouth clicks.
6. **Level:** a plain scale so the peak sits at −6 dBFS, 3 dB under the library's −3 dBFS spec, as
   part of "further from the mic".

What it changed on sof_05679: the 100–250 Hz share fell from 0.18 to 0.13.

## hum: steady background hum or noise

**Status:** first used on arctic_eey (CMU ARCTIC; 60 Hz US mains hum plus harmonics at 180 and 300 Hz).
Max, 2026-11-20: cleaned voice 3, clone good enough. He still wants a more fluent clip of her (many
pauses), which data-curator is cutting.

1. Resample to 48 kHz (`scipy.signal.resample_poly`).
2. **DeepFilterNet3:** `deep-filter -D -a 30` (the built-in model, delay compensated). The attenuation
   limit mixes the input back in, so at most 30 dB of noise comes off. 18 dB was tried and left 180 and
   300 Hz about 10 dB higher.
3. Resample back to the clip's rate, pad to its length (deep-filter returns a few ms short), then scale
   the peak to −3 dBFS.

What it changed on arctic_eey: the noise floor dropped from −59 to −74 dB, and the hum peaks at
60/180/300 Hz fell by 15/23/25 dB. Residual −23 dB. Listen for watery or swirly artefacts on the voice.

## plosives: p/b pops in a recording that's already high-passed

**Status:** first used on arctic_lnh (CMU ARCTIC). Max, 2026-11-20: cleaned voice 3, clone great.

In CMU ARCTIC the pops sit at 100–300 Hz, on top of a female voice's own fundamental, because the dataset
has almost nothing under 100 Hz. A level threshold can't tell the two apart, so #234's level-based
de-plosive (the "pop"/"pop2" variants) left the pops unchanged. This recipe looks at onsets instead
(`pop_duck()`):

1. Isolate 60–300 Hz with a 2nd-order Butterworth band-pass.
2. Follow the band with a fast envelope (0.5 ms attack, 30 ms release) and a slow one (50 ms / 50 ms).
3. Where the fast envelope jumps more than 8 dB above the slow one, turn the band down by the excess at
   3:1, at most 8 dB. A sustained vowel never trips it. Everything outside the band is untouched.
4. Scale the peak to −3 dBFS.

What it changed on arctic_lnh: the loudest low-band onset bursts fell by about 4 dB. Residual −19 dB.
Listen to "proposed", "people", "buy".

## dereverb: room echo

**Status:** first used on wef_06136 (SLR83). Max, 2026-11-20: cleaned voice 3.5, clone great "bordering
on good enough".

1. **Single-channel WPE** (Nakatani/Yoshioka; `nara_wpe.wpe`):
   - STFT size 2048, shift 512.
   - Prediction delay 3, 20 taps, which reach about 32–245 ms back at 48 kHz: the room tail, not the voice.
   - 3 iterations, statistics_mode "full".
2. Scale the peak to −3 dBFS.

WPE is gentle by nature. The residual was −20 dB and levels off around there: 10, 20 and 40 taps gave
−21, −20 and −19 dB. The 100 and 150 Hz mains hum in that clip was left untouched (out of scope).

## de-ess: harsh s/sh/t

**Status:** tried on arctic_ljm. **Max, 2026-11-20: rejected.** He prefers her raw clip (voice 3.5,
clone great). Keep it only as a recipe to try elsewhere, and listen first.

1. ffmpeg `deesser=i=0.4:m=0.5:f=0.5`. This took about 1.5 dB off 2–5 kHz. i = 0.3 changed nothing;
   i = 0.5 and 0.6 took 4–6 dB off and dulled the voice.
2. Scale the peak to −3 dBFS.

The clip had no flat-topped (clipped) samples, so ffmpeg's `adeclip` had nothing to repair. Harshness
that sounds like clipping may come from processing done before the dataset's level or rate changes, and
no declipper can recover that.
