// One detector: Meta's AudioSeal detector on ONNX Runtime Web, one thread.
// readers.js runs a few of these; each gets the model with its first job.
import * as ort from "./vendor/ort.wasm.min.mjs";
import "./vendor/ort-wasm-simd-threaded.mjs"; // ONNX Runtime imports it later: have it by then

ort.env.wasm.numThreads = 1;
ort.env.wasm.wasmPaths = new URL("vendor/", import.meta.url).href;

/** @type {ort.InferenceSession} */
let session;

/** @param {Float32Array} audio */
async function read(audio) {
  const out = await session.run({ audio: new ort.Tensor("float32", audio, [1, 1, audio.length]) });
  const odds = /** @type {Float32Array} */ (out.marked.data);
  const frames = new Uint8Array(odds.length);
  for (let i = 0; i < odds.length; i++) frames[i] = odds[i] > 0 ? 1 : 0;
  return { frames, logits: Float64Array.from(/** @type {Float32Array} */ (out.message.data)) };
}

addEventListener("message", async ({ data }) => {
  try {
    if (data.files) {
      ort.env.wasm.wasmBinary = data.files.wasm;
      session = await ort.InferenceSession.create(new Uint8Array(data.files.model), { executionProviders: ["wasm"] });
    }
    postMessage({ result: await read(data.audio) });
  } catch (e) {
    postMessage({ error: String(e) });
  }
});
