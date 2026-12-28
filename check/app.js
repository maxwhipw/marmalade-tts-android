// The page: pick a file, watch the check, read the answer.

import { MAX_SECONDS, open, TooLong, Unreadable } from "./audio.js";
import { Checker, verdict } from "./checker.js";
import { Readers } from "./readers.js";

const MINUTES = MAX_SECONDS / 60;

/** The look and icon that go with each answer: check.css. @type {Record<string, [heading: string, text: string, look: "found" | "mark" | "none" | "error"]>} */
const ANSWERS = {
  marmalade: ["Made with Marmalade TTS", "This audio carries Marmalade’s watermark.", "found"],
  other: ["A watermark, but not ours", "This audio carries the same kind of watermark, with someone else’s message in it.", "mark"],
  unreadable: ["A watermark we can’t read", "This audio carries the same kind of watermark as ours, but its message isn’t clear enough to say whose it is.", "mark"],
  none: ["No watermark found", "This doesn’t tell you who or what made it. It could still be from Marmalade: a version before 2.0.0, a cloud voice, or audio that was edited or damaged.", "none"],
  part: ["No clear watermark", "A small part of this audio may be from Marmalade TTS. Cut that part out and check it on its own.", "mark"],
  unreadableFile: ["This file can’t be read", "Your browser can’t open it as audio. Try another format, such as MP3 or WAV.", "error"],
  tooLong: ["This file is too long", `Cut out a part of up to ${MINUTES} minutes and check that.`, "error"],
  offline: ["The detector didn’t download", "Check your connection and try again.", "error"],
  failed: ["The check didn’t finish", "Your browser may be out of date or short of memory. Try again, or try another browser.", "error"],
};

class Offline extends Error {}

const $ = /** @param {string} id */ (id) => /** @type {HTMLElement} */ (document.getElementById(id));
const bar = /** @type {HTMLProgressElement} */ ($("bar"));
const input = /** @type {HTMLInputElement} */ ($("file"));

/** @type {Promise<Readers> | undefined} */
let readers;
/** @type {AbortController | undefined} */
let current;

/** @param {string} text @param {number} [done] 0 to 1; left out when there's no telling */
function phase(text, done) {
  if ($("phase").textContent !== text) $("phase").textContent = text; // read out once, not at every step
  if (done === undefined) bar.removeAttribute("value");
  else bar.value = done;
}

/**
 * Before a check the explanation comes first; from then on the checker does, so that
 * the answer is on the screen.
 * @param {"pick" | "work" | "result"} what
 */
function show(what) {
  if (what === "pick") $("about").after($("checker"));
  else if ($("checker").nextElementSibling !== $("about")) $("about").before($("checker"));
  $("work").hidden = what !== "work";
  $("pick").hidden = what === "work";
  $("result").hidden = what !== "result";
  $("choose").textContent = what === "result" ? "Check another file" : "Choose an audio file";
}

/** The detector and the program that runs it, fetched once. */
async function load() {
  const names = ["model/detector.onnx", "vendor/ort-wasm-simd-threaded.wasm"];
  const SIZE = 30_430_810; // both, unpacked: only for the progress bar
  let got = 0;
  try {
    const [model, wasm] = await Promise.all(names.map(async (name) => {
      const response = await fetch(new URL(name, import.meta.url));
      if (!response.ok || !response.body) throw new Error(String(response.status));
      const counted = response.body.pipeThrough(new TransformStream({
        transform(chunk, out) {
          got += chunk.length;
          phase("Downloading the detector…", Math.min(1, got / SIZE));
          out.enqueue(chunk);
        },
      }));
      return new Response(counted).arrayBuffer();
    }));
    return new Readers({ model, wasm });
  } catch (e) {
    readers = undefined; // so the next check tries again
    throw new Offline(String(e));
  }
}

/** @param {File} file */
async function check(file) {
  current?.abort();
  const { signal } = (current = new AbortController());
  show("work");
  $("cancel").focus({ preventScroll: true });
  scrollTo(0, 0);
  let answer, partial = false, numbers = "";
  /** @type {Readers | undefined} */
  let pool;
  try {
    phase("Reading the file…");
    const audio = await open(file);
    partial = audio.partial;
    if (signal.aborted) return;
    readers ??= load();
    pool = await readers;
    if (signal.aborted) return;
    const checker = new Checker((x, offsets, length) => /** @type {Readers} */ (pool).read(x, offsets, length, signal, (n) => checker.done(n)));
    const r = await checker.check(audio.x, (done, searching) => {
      if (!signal.aborted) phase(searching ? "There’s a watermark. Finding where it starts can take a minute…" : "Checking…", done);
    });
    if (signal.aborted) return;
    answer = verdict(r);
    numbers = `${Math.round(r.share * 100)}% of the audio is marked.`;
    if (answer !== "none") numbers += ` ${r.bits} of the message’s 16 bits match Marmalade’s.`;
  } catch (e) {
    if (signal.aborted) return;
    console.error(e);
    if (pool) {
      pool.stop(); // start afresh next time
      readers = undefined;
    }
    answer = e instanceof Unreadable ? "unreadableFile" : e instanceof TooLong ? "tooLong" : e instanceof Offline ? "offline" : "failed";
  }
  const [heading, text, look] = ANSWERS[answer];
  $("name").textContent = file.name;
  $("heading").textContent = heading;
  $("text").textContent = text;
  $("partial").textContent = `Only the first ${MINUTES} minutes were checked.`;
  $("partial").hidden = !partial || !numbers;
  $("numbers").textContent = numbers;
  $("details").hidden = !numbers;
  /** @type {HTMLDetailsElement} */ ($("details")).open = false;
  $("proof").hidden = answer !== "marmalade";
  $("result").dataset.answer = answer;
  $("result").dataset.look = look;
  show("result");
  $("heading").focus({ preventScroll: true }); // which also reads the answer out
  scrollTo(0, 0);
}

$("choose").addEventListener("click", () => input.click());
input.addEventListener("change", () => {
  const file = input.files?.[0];
  input.value = ""; // so the same file can be picked again
  if (file) void check(file);
});
$("cancel").addEventListener("click", () => {
  current?.abort();
  show("pick");
  $("choose").focus();
});

// Anywhere on the page will do: a file that misses the panel would open in the tab.
addEventListener("dragover", (e) => {
  e.preventDefault();
  $("panel").classList.add("over");
});
addEventListener("dragleave", (e) => {
  if (!e.relatedTarget) $("panel").classList.remove("over");
});
addEventListener("drop", (e) => {
  e.preventDefault();
  $("panel").classList.remove("over");
  const file = e.dataTransfer?.files[0];
  if (file) void check(file);
});
