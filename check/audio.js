// A file's audio as mono 16 kHz samples, through the browser's own decoder.
// The decoder also does the conversion to 16 kHz. check.py uses julius for that;
// check-dev/README.md has the comparison (the verdicts are the same).

import { RATE } from "./checker.js";

/** Longer audio is checked up to here: a browser unpacks a whole file into memory at once. */
export const MAX_SECONDS = 300;
/** The longest file unpacked whole, when its start can't be cut off and read alone. */
const MAX_WHOLE = 1800;
/** Assumed when a file doesn't give its length: nothing usual has fewer bytes a second. */
const FEWEST_BYTES = 2000;

export class Unreadable extends Error {}
export class TooLong extends Error {}

/** The file's length in seconds, or null if the browser can't tell. @param {File} file @returns {Promise<number | null>} */
function duration(file) {
  const url = URL.createObjectURL(file);
  const audio = new Audio();
  audio.preload = "metadata";
  return new Promise((/** @type {(s: number | null) => void} */ done) => {
    audio.onloadedmetadata = () => done(Number.isFinite(audio.duration) ? audio.duration : null);
    audio.onerror = () => done(null);
    setTimeout(() => done(null), 5000);
    audio.src = url;
  }).finally(() => URL.revokeObjectURL(url));
}

/** MP4 files can keep their index at the end, so their start alone can't be read. @param {File} file */
async function isMp4(file) {
  return (await file.slice(4, 8).text()) === "ftyp";
}

/**
 * @param {File} file
 * @returns {Promise<{x: Float32Array, partial: boolean}>} mono samples at RATE, and whether they stop before the file does
 */
export async function open(file) {
  if (!file.size) throw new Unreadable("empty"); // WebKit's decoder never answers for one
  const seconds = (await duration(file)) ?? file.size / FEWEST_BYTES;
  let part = /** @type {Blob} */ (file);
  if (seconds > MAX_SECONDS) {
    if (!(await isMp4(file))) {
      // Half as much again, since the bytes may not be spread evenly.
      part = file.slice(0, Math.max(1 << 20, Math.ceil((file.size / seconds) * MAX_SECONDS * 1.5)));
    } else if (seconds > MAX_WHOLE) throw new TooLong();
  }
  let audio;
  try {
    audio = await new OfflineAudioContext(1, 1, RATE).decodeAudioData(await part.arrayBuffer());
  } catch (e) {
    throw new Unreadable(String(e));
  }
  if (!audio.length) throw new Unreadable("no audio");
  const x = new Float32Array(Math.min(audio.length, MAX_SECONDS * RATE));
  for (let c = 0; c < audio.numberOfChannels; c++) {
    const channel = audio.getChannelData(c);
    for (let i = 0; i < x.length; i++) x[i] += channel[i] / audio.numberOfChannels;
  }
  return { x, partial: audio.length > x.length || part.size < file.size };
}
