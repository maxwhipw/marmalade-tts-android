// Serves the site the way GitHub Pages does (no COOP/COEP headers), for the tests.
import { createReadStream, statSync } from "node:fs";
import { createServer } from "node:http";
import { extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";

const TYPES = {
  ".html": "text/html; charset=utf-8", ".js": "text/javascript", ".mjs": "text/javascript", ".css": "text/css",
  ".wasm": "application/wasm", ".woff2": "font/woff2", ".svg": "image/svg+xml", ".png": "image/png", ".txt": "text/plain",
};
export const SITE = fileURLToPath(new URL("..", import.meta.url));

/** @param {string[]} [roots] tried in order @param {number} [port] @returns {Promise<{url: string, close: () => void}>} */
export function serve(roots = [SITE], port = 0) {
  const server = createServer((req, res) => {
    const path = normalize(decodeURIComponent(new URL(req.url ?? "/", "http://x").pathname));
    for (const root of roots) {
      const file = join(root, path.endsWith("/") ? path + "index.html" : path);
      if (!statSync(file, { throwIfNoEntry: false })?.isFile()) continue;
      const type = TYPES[/** @type {keyof typeof TYPES} */ (extname(file))] ?? "application/octet-stream";
      res.writeHead(200, { "Content-Type": type, "Cache-Control": process.env.NOCACHE ? "no-store" : "max-age=600" });
      return createReadStream(file).pipe(res);
    }
    res.writeHead(404).end();
  });
  return new Promise((ready) => server.listen(port, "127.0.0.1", () => {
    const { port: p } = /** @type {import("node:net").AddressInfo} */ (server.address());
    ready({ url: `http://127.0.0.1:${p}`, close: () => { server.close(); server.closeAllConnections(); } });
  }));
}
