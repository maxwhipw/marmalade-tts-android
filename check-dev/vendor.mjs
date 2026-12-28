// Copies the pinned ONNX Runtime Web build into check/vendor/. Run after changing
// its version in package.json: pnpm install && pnpm run vendor
import { copyFileSync, readFileSync, writeFileSync } from "node:fs";

const from = new URL("node_modules/onnxruntime-web/dist/", import.meta.url);
const to = new URL("../check/vendor/", import.meta.url);
for (const name of ["ort-wasm-simd-threaded.mjs", "ort-wasm-simd-threaded.wasm"]) {
  copyFileSync(new URL(name, from), new URL(name, to));
}
// The source map isn't served, so drop the line that points at it.
const name = "ort.wasm.min.mjs";
writeFileSync(new URL(name, to), readFileSync(new URL(name, from), "utf8").replace(/\n?\/\/# sourceMappingURL=.*\s*$/, "\n"));
