// The page itself, served as GitHub Pages serves it, in headless Chromium and Firefox.
// Needs the browsers: check-dev/README.md, "Tests".
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { after, before, describe, test } from "node:test";
import * as playwright from "playwright";
import { serve } from "../server.mjs";

/** make_marked.py's sound: 3 s at 16 kHz, 16-bit. */
const MARKED = readFileSync(new URL("marked.wav", import.meta.url));

/** A 16-bit mono WAV. @param {string} name @param {number} rate @param {number} seconds @param {(i: number) => number} at */
function wav(name, rate, seconds, at) {
  const n = Math.round(rate * seconds), b = Buffer.alloc(44 + n * 2);
  b.write("RIFF"); b.writeUInt32LE(36 + n * 2, 4); b.write("WAVEfmt ", 8);
  b.writeUInt32LE(16, 16); b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22);
  b.writeUInt32LE(rate, 24); b.writeUInt32LE(rate * 2, 28); b.writeUInt16LE(2, 32); b.writeUInt16LE(16, 34);
  b.write("data", 36); b.writeUInt32LE(n * 2, 40);
  for (let i = 0; i < n; i++) b.writeInt16LE(Math.round(at(i) * 32767), 44 + i * 2);
  return { name, mimeType: "audio/wav", buffer: b };
}
const tone = (/** @type {number} */ i) => 0.2 * Math.sin(i * 0.17) * Math.sin(i * 0.0009);

const names = /** @type {("chromium" | "firefox" | "webkit")[]} */ ((process.env.BROWSERS ?? "chromium,firefox").split(","));
for (const name of names) {
  describe(name, () => {
    /** @type {Awaited<ReturnType<typeof serve>>} */ let site;
    /** @type {import("playwright").Browser} */ let browser;
    /** @type {import("playwright").Page} */ let page;
    /** @type {string[]} */ const requests = [];

    before(async () => {
      site = await serve();
      browser = await playwright[name].launch();
      page = await browser.newPage({ viewport: { width: 412, height: 840 } });
      page.on("request", (r) => requests.push(r.url()));
      await page.goto(`${site.url}/check/`);
    });
    after(async () => {
      await browser?.close();
      site?.close();
    });

    /** @param {Parameters<import("playwright").Page["setInputFiles"]>[1]} file */
    async function answer(file) {
      await page.evaluate(() => /** @type {HTMLElement} */ (document.getElementById("result")).hidden = true);
      await page.setInputFiles("#file", file);
      await page.waitForSelector("#result:not([hidden])", { timeout: 60_000 });
      return page.getAttribute("#result", "data-answer");
    }

    /** The answer and the button under it are on the screen, with nothing to scroll sideways. */
    async function onScreen() {
      const box = await page.locator("#panel").boundingBox();
      assert.ok(box && box.y >= 0 && box.y + box.height <= 840, JSON.stringify(box));
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 412);
    }
    const explainedFirst = () => page.evaluate(() => document.getElementById("about")?.nextElementSibling?.id === "checker");

    test("the explanation comes first, with the button on a phone's first screen", async () => {
      assert.ok(await explainedFirst());
      await onScreen();
    });

    test("Marmalade's mark is found", async () => {
      assert.equal(await answer({ name: "marked.wav", mimeType: "audio/wav", buffer: MARKED }), "marmalade");
      assert.match((await page.textContent("#numbers")) ?? "", /16 of the message’s 16 bits/);
      assert.equal(await page.evaluate(() => document.activeElement?.id), "heading", "the answer has the focus");
      await onScreen();
      assert.equal(await explainedFirst(), false, "the answer comes before the explanation");
      await page.click("summary");
      assert.ok(await page.isVisible("#proof"));
    });

    test("and with its start cut off, which takes a search", async () => {
      const cut = wav("cut.wav", 16000, 2.9, (i) => MARKED.readInt16LE(44 + 2 * (i + 100)) / 32767);
      assert.equal(await answer(cut), "marmalade");
      assert.match((await page.textContent("#numbers")) ?? "", /16 of the message’s 16 bits/);
    });

    test("no mark in a plain tone", async () => {
      assert.equal(await answer(wav("tone.wav", 24000, 5, tone)), "none");
      await onScreen();
      await page.click("summary");
      assert.ok(!(await page.isVisible("#proof")), "only a mark that was found is evidence");
    });

    test("a file that isn't audio", async () => {
      assert.equal(await answer({ name: "a.mp3", mimeType: "audio/mpeg", buffer: Buffer.from("not audio") }), "unreadableFile");
      assert.equal(await answer({ name: "empty.wav", mimeType: "audio/wav", buffer: Buffer.alloc(0) }), "unreadableFile");
    });

    test("only the first 5 minutes of a long file are read", async () => {
      const { seconds, partial } = await page.evaluate(async () => {
        const { open } = await import(/** @type {any} */ ("./audio.js"));
        const n = 8000 * 400, b = new DataView(new ArrayBuffer(44 + n)); // 8-bit silence
        [0x52494646, 0, 0x57415645, 0x666d7420, 0, 0, 0, 0, 0, 0x64617461].forEach((v, i) => b.setUint32(i * 4, v));
        [[4, 36 + n], [16, 16], [20, 0x10001], [24, 8000], [28, 8000], [32, 0x80001], [40, n]].forEach(([at, v]) => b.setUint32(at, v, true));
        new Uint8Array(b.buffer, 44).fill(128);
        const { x, partial } = await open(new File([b], "long.wav", { type: "audio/wav" }));
        return { seconds: x.length / 16000, partial };
      });
      assert.deepEqual({ seconds, partial }, { seconds: 300, partial: true });
    });

    test("cancelling goes back to the start", async () => {
      await page.setInputFiles("#file", wav("tone.wav", 24000, 60, tone));
      await page.waitForFunction(() => document.getElementById("phase")?.textContent === "Checking…");
      await page.click("#cancel");
      assert.ok(await page.isVisible("#choose"));
      assert.ok(await explainedFirst());
      assert.ok(!(await page.isVisible("#result")));
      assert.equal(await answer(wav("tone.wav", 24000, 2, tone)), "none", "the next check still works");
    });

    test("nothing but the page's own files is asked for", () => {
      assert.ok(requests.length > 10);
      assert.deepEqual(requests.filter((u) => !u.startsWith(site.url) && !u.startsWith("blob:")), []);
    });

    test("the policy also holds inside the workers", async () => {
      const blocked = await page.evaluate(async () => {
        const code = `fetch("https://example.com/").then(() => postMessage("sent"), () => postMessage("blocked"));
          addEventListener("securitypolicyviolation", (e) => postMessage("policy " + e.effectiveDirective));`;
        const worker = new Worker(URL.createObjectURL(new Blob([code], { type: "text/javascript" })), { type: "module" });
        /** @type {string[]} */ const said = [];
        worker.onmessage = (e) => said.push(e.data);
        await new Promise((r) => setTimeout(r, 1500));
        return said;
      });
      assert.ok(blocked.includes("policy connect-src"), blocked.join());
    });
  });
}
