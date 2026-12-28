# The watermark checker page (`/check/`)

Is this audio from Marmalade TTS? The page answers in the browser: it runs Meta's
AudioSeal detector on ONNX Runtime Web, and the file never leaves the device. It
gives the same answers as `tools/watermark/check.py` on `main`; that script's README
section "Checking a file" explains the method and where the thresholds come from.

There is no build step: `check/` is served as it is.

- `check/index.html`, `check.css`, `theme.js`, `app.js`: the page.
- `check/audio.js`: the file to mono 16 kHz samples, with the browser's decoder.
  Audio over 5 minutes is checked up to there.
- `check/checker.js`: the port of `check.py`, with every threshold at its top. When
  `check.py` changes, change this too and remake `test/golden.json`.
- `check/readers.js`, `worker.js`: up to four workers (two on phones), one detector each.
- `check/model/detector.onnx`: made by `export_detector.py` (how to run it is at its top).
- `check/vendor/`: ONNX Runtime Web, copied by `vendor.mjs` from the version pinned in
  `package.json`.
- `check/licenses.txt`: everything the page includes. Keep it current.

GitHub Pages can't send the headers threads need (COOP and COEP), so each worker
runs one thread. The page's Content-Security-Policy allows no other site; the
workers start from a blob so that it covers them too.

## Tests

```bash
cd check-dev
pnpm install --frozen-lockfile
pnpm run types
PLAYWRIGHT_SKIP_BROWSER_GC=1 pnpm exec playwright install chromium firefox   # once; keeps other projects' browsers
pnpm test
```

`checker.test.js` compares the port with what `check.py` did, reading for reading,
on a made-up detector (`make_golden.py`). `page.test.js` uses the real page in
Chromium and Firefox, with a made-up marked sound (`make_marked.py`). `BROWSERS=webkit`
runs it in WebKit, once that is installed.

## Compared with check.py

On 2026-12-27 the page itself, in headless Chromium and Firefox, and `check.py`
checked the same 1,004 files: #460's evaluation audio (`check_eval.py`, same seeds;
fewer files for some codecs), plus other formats and the app's longer recordings.

| audio | files | check.py | page, in each browser |
|---|---|---|---|
| the app's recordings: as they are, MP3, Opus, phone call | 251 | Marmalade 251 | the same |
| start cut off: as they are, MP3, Opus | 100 | Marmalade 100 | the same |
| a jump; one-minute files; the app's longer recordings | 64 | Marmalade 64 | the same |
| other formats: FLAC, Vorbis, WebM, M4A, 44.1 kHz stereo WAV and MP3 | 60 | Marmalade 60 | the same |
| unmarked speech: as it is, MP3, Opus, phone call, other formats, long | 404 | none 404 | the same |
| silence, noise, the app with its mark switched off | 5 | none 5 | the same |
| a marked clip inside unmarked speech | 10 | none, with the hint, 10 | the same |
| another AudioSeal message | 110 | not Marmalade's 106, can't be read 4 | 105 and 5 (Chromium), 104 and 6 (Firefox) |

They differ on 3 files, all with another message, between "not Marmalade's" and
"can't be read". The browser decodes those files slightly differently from
libsndfile, and the detector's certainty lands on the other side of 0.6. Given the
browser's samples, `check.py` says what the page says.

Playwright's WebKit 27.2 on Linux, which isn't Safari, gave `check.py`'s verdicts on
all 19 WAV, MP3 and Opus files tried. It has no AAC, so it couldn't open the 7 M4A files.
M4A needs a browser that includes AAC. Plain Chromium builds may not, and there the
page says it can't read the file.

Time to an answer, with the page's files served locally:

| | first check, 10 s of audio | another 10 s | 10 s with its start cut off |
|---|---|---|---|
| desktop (Ryzen AI Max, 4 workers), Chromium and Firefox | 1.0–1.1 s | 0.6 s | 6 s |
| Pixel 6a, Chromium 146 | 8.5 s | 5.4 s | not run; a 1.5 s file took 42 s |

The first check downloads about 20 MB: the model (16.2 MB) and ONNX Runtime
(14.2 MB, 3.7 MB compressed).
