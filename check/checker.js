// Does this audio carry Marmalade's watermark? A port of tools/watermark/check.py
// (the `main` branch) as of #460: same thresholds, same steps, same names.
// Change them there first, then here; check-dev/test/ compares the two.
//
// The mark sits on a 20 ms grid, and its message can only be read within about a
// quarter of a millisecond of it. So the audio is read in 4 s stretches, and each
// one's start is searched for. A start is chosen by how sure the detector is of
// the message (`certainty`), never by how well the message matches Marmalade's:
// with hundreds of starts to try, that would find our message by luck.

export const MARMALADE = 0x4d54; // "MT"
export const RATE = 16000;
const GRID = 320; // the mark's grid: 20 ms at RATE
const RUN = 5; // samples: how long the message stays readable around its right start
const STEP = 2; // the search's steps, in samples (0.125 ms)
const FINALS = 4; // the search's best starts, compared with the first on the whole stretch
const PROBES = [64, 160, 224]; // starts that show whether a stretch holds any mark
const WINDOW = 75 * GRID; // 1.5 s: the part of a stretch the search reads
const STRETCH = 4 * RATE;
const GIVE_UP = 3; // after this many unreadable stretches in a row, search only
const RETRY = 8; // every so many stretches

// Every threshold, as measured for check.py: tools/watermark/README.md on `main`,
// "Thresholds, measured" (#211 and #460).
export const PRESENT = 0.25; // share of the audio marked; unmarked speech reached 0.084
export const MIN_BITS = 14; // of 16; a random message matches that many 0.2% of the time
const MAYBE = 0.1;
const ON_GRID = 0.8; // certainty a stretch's first guess at a start needs
export const READABLE = 0.6; // certainty below which a message can't be read
const HINT_SECONDS = 1.0;

/**
 * One reading of the detector.
 * @typedef {{frames: Uint8Array, logits: Float64Array}} Reading frames: 1 where marked; logits: the message's 16
 * @typedef {Reading & {start: number}} Placed
 * @typedef {(x: Float32Array, offsets: number[], length: number) => Promise<Reading[]>} Read
 *   runs the detector on x[o .. o + length] for each offset o
 * @typedef {{share: number, seconds: number, markedSeconds: number, message: number, bits: number, certainty: number}} Result
 */

/** @param {number} start @param {number} stop @param {number} step */
const range = (start, stop, step = 1) => {
  const r = [];
  for (let i = start; i < stop; i += step) r.push(i);
  return r;
};

/** @param {Uint8Array} frames */
const count = (frames) => {
  let n = 0;
  for (const f of frames) n += f;
  return n;
};

/** @param {Uint8Array} frames */
const share = (frames) => count(frames) / frames.length;

/** @param {ArrayLike<number>[]} rows */
const mean = (rows) => Float64Array.from({ length: 16 }, (_, b) => rows.reduce((s, r) => s + r[b], 0) / rows.length);

/**
 * How sure the detector is of the message: the mean logit of its 4 least sure
 * bits. At the right start all 16 are about equally sure.
 * @param {Float64Array} logits
 */
const certainty = (logits) => {
  const least = logits.map(Math.abs).sort();
  return (least[0] + least[1] + least[2] + least[3]) / 4;
};

export class Checker {
  /** @param {Read} read */
  constructor(read) {
    this.detect = read;
    /** @type {(samples: number) => void} tell it how much audio the detector has got through, for `progress` */
    this.done = () => {};
  }

  /**
   * Turns `done` calls into progress from `from` to `to` over the next `samples`.
   * @param {(share: number) => void} tell @param {number} from @param {number} to @param {number} samples
   */
  expect(tell, from, to, samples) {
    let got = 0;
    tell(from);
    this.done = (n) => tell(Math.min(to, from + ((to - from) * (got += n)) / samples));
  }

  /** @param {Float32Array} x @param {number[]} offsets */
  read(x, offsets) {
    return this.detect(x, offsets, x.length - Math.max(...offsets));
  }

  /**
   * One stretch read from `start`: its marks, and the message averaged over a run
   * of starts. Around the right start they agree; around a wrong one the message
   * changes from start to start and averages out.
   * @param {Float32Array} x @param {number} start @param {number} [step]
   * @returns {Promise<Placed>}
   */
  async readAt(x, start, step = STEP) {
    const reads = await this.read(x, range(start, start + RUN, step));
    return { frames: reads[0].frames, logits: mean(reads.map((r) => r.logits)), start };
  }

  /**
   * The start one stretch reads best at, or null if nothing in it looks marked.
   * @param {Float32Array} x @param {Placed} first @param {(share: number) => void} tell
   * @returns {Promise<Placed | null>}
   */
  async search(x, first, tell) {
    // Every start is read on a short window, the best few on it all. The window
    // is the loudest part that `first` saw as marked.
    const w = Math.min(WINDOW + GRID, x.length);
    const at = loudest(x, first, w);
    const window = x.subarray(at, at + w);
    const probes = await this.read(window, [0, ...PROBES].map((o) => (first.start + o) % GRID));
    if (Math.max(...[first, ...probes].map((r) => share(r.frames))) < PRESENT) return null;

    const starts = range(0, GRID, STEP);
    this.expect(tell, 0, 1, starts.length * w + (FINALS + 1) * RUN * x.length);
    const logits = (await this.read(window, starts)).map((r) => (share(r.frames) >= MAYBE ? r.logits : new Float64Array(16)));
    const k = range(0, RUN, STEP).map((j) => j / STEP);
    const sure = starts.map((_, i) => certainty(mean(k.map((j) => logits[(i + j) % starts.length]))));
    const finals = [first.start];
    for (const i of range(0, starts.length).sort((a, b) => sure[b] - sure[a] || b - a)) {
      const far = finals.every((f) => {
        const d = (((starts[i] - f) % GRID) + GRID) % GRID;
        return d > RUN && d < GRID - RUN;
      });
      if (finals.length <= FINALS && far) finals.push(starts[i]);
    }
    const placed = await Promise.all(finals.map((o) => this.readAt(x, o, 1)));
    return placed.reduce((best, r) => (certainty(r.logits) > certainty(best.logits) ? r : best));
  }

  /**
   * @param {Float32Array} x mono samples at RATE
   * @param {(done: number, searching: boolean) => void} [progress] told how far it is, 0 to 1:
   *   through the audio, or through a search for where the mark starts
   * @returns {Promise<Result>}
   */
  async check(x, progress = () => {}) {
    const n = x.length;
    if (!n) throw new Error("no audio");
    // Stretches of STRETCH samples, each read at its own start: a jump in playback
    // or a cut shifts the grid. A short tail joins the stretch before it.
    const cuts = range(0, n, STRETCH);
    if (cuts.length > 1 && n - cuts[cuts.length - 1] < STRETCH / 2) cuts.pop();
    // STRETCH is a whole number of grid steps, so a start carries over.
    let marked = 0, grid = 0, enough = ON_GRID, failed = 0;
    const logits = new Float64Array(16);
    for (let i = 0; i < cuts.length; i++) {
      const end = cuts[i + 1] ?? n;
      const part = x.subarray(cuts[i], end);
      this.expect((s) => progress(s, false), cuts[i] / n, end / n, range(0, RUN, STEP).length * part.length);
      const short = part.length <= 2 * GRID; // too short to search
      let read = short ? { ...(await this.read(part, [0]))[0], start: 0 } : await this.readAt(part, grid);
      let clear = share(read.frames) >= PRESENT && certainty(read.logits) >= enough;
      if (!clear && !short && (failed < GIVE_UP || i % RETRY === 0)) {
        const found = await this.search(part, read, (s) => progress(s, true));
        read = found ?? read;
        clear = share(read.frames) >= MAYBE && certainty(read.logits) >= READABLE;
        if (found) failed++;
      }
      if (clear) {
        // only a start that worked is carried on, and needs less to be kept
        grid = read.start;
        enough = READABLE;
        failed = 0;
      }
      const m = count(read.frames);
      marked += m;
      read.logits.forEach((z, b) => (logits[b] += z * m)); // an unmarked stretch has no message
    }
    logits.forEach((z, b) => (logits[b] = z / Math.max(marked, 1)));
    const message = logits.reduce((v, z) => v * 2 + (z > 0 ? 1 : 0), 0);
    let wrong = 0;
    for (let d = message ^ MARMALADE; d; d >>= 1) wrong += d & 1;
    return {
      share: marked / n, seconds: n / RATE, markedSeconds: marked / RATE,
      message, bits: 16 - wrong, certainty: certainty(logits),
    };
  }
}

/**
 * Where the loudest `w` samples start, in grid steps, counting what `first` saw
 * as marked (almost) only.
 * @param {Float32Array} x @param {Placed} first @param {number} w
 */
function loudest(x, first, w) {
  const sums = new Float64Array(x.length + 1);
  for (let i = 0; i < x.length; i++) {
    sums[i + 1] = sums[i] + x[i] * x[i] * (0.001 + (first.frames[i - first.start] ?? 0));
  }
  let best = 0;
  for (let at = 0; at + w <= x.length; at += GRID) {
    if (sums[at + w] - sums[at] > sums[best + w] - sums[best]) best = at;
  }
  return best;
}

/**
 * check.py's verdict: "marmalade", "other" (a message that isn't Marmalade's),
 * "unreadable" (a mark, but no message to go by), "part" (too little of it
 * marked to say, but what is marked reads as Marmalade's) or "none".
 * @param {Result} r
 */
export function verdict(r) {
  if (r.share < PRESENT) return r.bits >= MIN_BITS && r.markedSeconds >= HINT_SECONDS ? "part" : "none";
  if (r.bits >= MIN_BITS) return "marmalade";
  return r.certainty < READABLE ? "unreadable" : "other";
}
