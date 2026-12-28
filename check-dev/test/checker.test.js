// The port of check.py against check.py itself: golden.json (make_golden.py) is what
// the original did with a made-up detector, which is repeated here.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { Checker, verdict } from "../../check/checker.js";

const cases = JSON.parse(readFileSync(new URL("golden.json", import.meta.url), "utf8"));
const VERDICTS = {
  "Marmalade watermark found": ["marmalade"],
  "no watermark found": ["none", "part"],
  "an AudioSeal watermark, but its message can't be read": ["unreadable"],
  "an AudioSeal watermark, but not Marmalade's": ["other"],
};

/** @typedef {[first: number, grid: number | null, message: number, share: number]} Segment */

/** make_golden.py's `fake`. @param {number} start @param {number} n @param {Segment[]} segments */
function fake(start, n, segments) {
  const at = (/** @type {number} */ p) => /** @type {Segment} */ (segments.findLast((s) => s[0] <= p));
  const [, grid, message] = at(start + Math.floor(n / 2));
  const off = grid === null || grid < 0 ? 999 : Math.abs(((((start - grid + 160) % 320) + 320) % 320) - 160);
  const logits = Float64Array.from({ length: 16 }, (_, b) => {
    const noise = ((start * start * 31 + start * b * 17 + b * 104729) % 2003) / 2003;
    return off <= 2 ? ((message >> (15 - b)) & 1 ? 1.2 : -1.2) * (0.9 + 0.1 * noise) : 2.4 * noise - 1.2;
  });
  const frames = Uint8Array.from({ length: n }, (_, i) => Number(((start + i) * 7) % 100 < at(start + i)[3] * 100));
  return { frames, logits };
}

for (const c of cases) {
  test(`same as check.py: ${c.name}`, async () => {
    /** @type {number[]} */
    const starts = [];
    const checker = new Checker(async (x, offsets, length) => offsets.map((o) => {
      starts.push(x[o]);
      checker.done(length);
      return fake(x[o], length, c.segments);
    }));
    /** @type {number[]} */
    const told = [];
    const r = await checker.check(Float32Array.from({ length: c.samples }, (_, i) => i), (done) => told.push(done));

    assert.equal(starts.length, c.reads, "number of readings");
    assert.equal(starts.reduce((s, p, i) => s + p * ((i % 97) + 1), 0), c.starts, "where they start, in order");
    assert.equal(r.message, c.result.message);
    assert.equal(r.bits, c.result.bits);
    assert.equal(r.markedSeconds, c.result.marked_seconds);
    assert.ok(Math.abs(r.share - c.result.share) < 1e-9);
    assert.ok(Math.abs(r.certainty - c.result.certainty) < 1e-6);
    assert.ok(VERDICTS[/** @type {keyof typeof VERDICTS} */ (c.verdict)].includes(verdict(r)), `${verdict(r)} for "${c.verdict}"`);
    assert.ok(told.every((s) => s >= 0 && s <= 1), "progress stays within 0 to 1");
  });
}

test("the hint about a marked part needs a second of it and 14 bits", () => {
  const r = { share: 0.1, seconds: 20, markedSeconds: 2, message: 0x4d54, bits: 16, certainty: 1 };
  assert.equal(verdict(r), "part");
  assert.equal(verdict({ ...r, markedSeconds: 0.9 }), "none");
  assert.equal(verdict({ ...r, bits: 13 }), "none");
});

test("at least 0.25 marked and at least 14 of 16 bits", () => {
  const r = { share: 0.25, seconds: 4, markedSeconds: 1, message: 0, bits: 14, certainty: 0.1 };
  assert.equal(verdict(r), "marmalade");
  assert.equal(verdict({ ...r, bits: 13 }), "unreadable");
  assert.equal(verdict({ ...r, bits: 13, certainty: 0.6 }), "other");
});
