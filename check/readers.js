// The workers that run the detector. A search reads the same audio from hundreds
// of starts, so a few workers share it. (Threads inside one worker would need
// response headers GitHub Pages can't send.)

/**
 * Half the cores, four at most: each worker holds its own copy of the model. Phones
 * get two: a third and fourth made nothing faster on a Pixel 6a.
 */
const PHONE = matchMedia("(hover: none)").matches;
const WORKERS = Math.min(PHONE ? 2 : 4, Math.max(1, Math.floor((navigator.hardwareConcurrency || 2) / 2)));

/**
 * @typedef {{message: object, signal: AbortSignal | undefined, done: (result: any) => void, fail: (error: Error) => void}} Job
 */

export class Readers {
  /**
   * @param {{model: ArrayBuffer, wasm: ArrayBuffer}} files
   * @param {number} [workers]
   */
  constructor(files, workers = WORKERS) {
    this.files = files;
    /** @type {Job[]} */
    this.queue = [];
    // Started through a blob so that the worker runs under this page's own
    // Content-Security-Policy; a worker loaded by URL would have none.
    const code = `import ${JSON.stringify(new URL("worker.js", import.meta.url).href)};`;
    this.url = URL.createObjectURL(new Blob([code], { type: "text/javascript" }));
    this.pool = Array.from({ length: workers }, () => this.start());
  }

  start() {
    const worker = new Worker(this.url, { type: "module" });
    const entry = { worker, loaded: false, job: /** @type {Job | undefined} */ (undefined) };
    worker.onmessage = ({ data }) => {
      const job = entry.job;
      entry.job = undefined;
      if (data.error) this.failed(entry, job, new Error(data.error));
      else {
        entry.loaded = true;
        job?.done(data.result);
      }
      this.next();
    };
    worker.onerror = (e) => {
      const job = entry.job;
      entry.job = undefined;
      this.failed(entry, job, new Error(e.message || "the worker didn't start"));
      this.next();
    };
    return entry;
  }

  /**
   * A worker that never got going (too little memory, most likely) leaves the pool,
   * and the others take its work. The last one stays, so its error is reported.
   * @param {Readers["pool"][number]} entry @param {Job | undefined} job @param {Error} error
   */
  failed(entry, job, error) {
    if (entry.loaded || this.pool.length === 1) return job?.fail(error);
    entry.worker.terminate();
    this.pool = this.pool.filter((e) => e !== entry);
    if (job) this.queue.unshift(job);
  }

  /** @param {object} message @param {AbortSignal} [signal] @returns {Promise<any>} */
  run(message, signal) {
    return new Promise((done, fail) => {
      this.queue.push({ message, signal, done, fail });
      this.next();
    });
  }

  next() {
    // Workers that already hold the model first: the rest load it only when needed.
    const free = this.pool.filter((e) => !e.job).sort((a, b) => Number(b.loaded) - Number(a.loaded));
    while (free.length && this.queue.length) {
      const job = /** @type {Job} */ (this.queue.shift());
      if (job.signal?.aborted) {
        job.fail(job.signal.reason);
        continue;
      }
      const entry = /** @type {Readers["pool"][number]} */ (free.shift());
      entry.job = job;
      entry.worker.postMessage(entry.loaded ? job.message : { ...job.message, files: this.files });
    }
  }

  /**
   * checker.js's `Read`, one start per job.
   * @param {Float32Array} x @param {number[]} offsets @param {number} length
   * @param {AbortSignal} [signal] @param {(samples: number) => void} [each] told after every start
   * @returns {Promise<import("./checker.js").Reading[]>}
   */
  read(x, offsets, length, signal, each) {
    return Promise.all(offsets.map(async (o) => {
      const reading = await this.run({ audio: x.slice(o, o + length) }, signal);
      each?.(length);
      return reading;
    }));
  }

  stop() {
    for (const { worker } of this.pool) worker.terminate();
    URL.revokeObjectURL(this.url);
  }
}
