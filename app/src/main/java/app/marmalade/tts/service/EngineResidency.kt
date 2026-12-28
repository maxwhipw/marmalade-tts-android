package app.marmalade.tts.service

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.playback.ResidencyPort
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Decides which engines are allowed to stay loaded, and releases the rest.
 *
 * A phone cannot hold every engine's ORT session + weights resident at once
 * (Kokoro alone is ~150 MB mapped), and nothing in the app used to release
 * an engine once loaded — so a user who tried three engines paid for all
 * three for the life of the process, and the speculative warm-all paths
 * made that the *default* rather than the exception.
 *
 * An engine stays resident iff any of:
 *  - it is the Speak screen's currently selected engine ([select]) — the
 *    user is one tap away from using it, so a cold load there is felt;
 *  - a synthesis activated it within [idleTimeoutMs] ([beginSynth] /
 *    [endSynth]) — covers system-TTS and share-sheet routes, which have no
 *    in-app selection at all;
 *  - keepalive is [KeepaliveMode.Persistent] — the user has explicitly
 *    bought "everything warm forever" and the RAM cost is spelled out on
 *    the toggle — unless memory is low (see below).
 *
 * **Low memory (#128, CORRECT-12).** When the phone runs low, a sweep ignores
 * Persistent and counts an engine as idle after [PRESSURE_IDLE_MS] instead of
 * [idleTimeoutMs]; the selected engine and any engine mid-synthesis are still
 * kept. Otherwise Android kills the whole process, mid-read included. Only a
 * serious signal counts (Max, 2026-11-03: a trigger that fires in ordinary use
 * would leave Smart keep-loaded never keeping anything):
 *  - Android 13 and lower: [onTrimMemory] RUNNING_CRITICAL or COMPLETE, never
 *    the routine UI_HIDDEN, BACKGROUND, RUNNING_LOW or MODERATE.
 *  - Android 14+: those levels are never sent (API 34: no RUNNING_* level, no
 *    COMPLETE, no onLowMemory; a process held by a foreground service never
 *    gets BACKGROUND either), so [lowMemory] stands in:
 *    [ActivityManager.MemoryInfo.lowMemory], checked on every sweep. A
 *    synthesis starting sweeps, so a read checks it every chunk.
 *
 * **A cap, and our own heap (#181).** Outside Persistent, at most
 * [maxResident] engines stay resident: the least recently used one beyond the
 * cap goes, however recently it spoke. Each Pocket engine holds ~290 MB of
 * native memory, and a reader or TalkBack moving through several languages
 * used to keep every one of them for the whole idle window (#176: Kitten and
 * nine Pocket engines, 2.9 GB native, then a Java-heap OOM killed the
 * process). And when our own Java heap is nearly full ([heapLow], which the
 * system's low-memory signal never reports), a sweep releases every engine
 * but the selected one and any mid-synthesis, Persistent included. (Kitten,
 * small and TalkBack's engine, stood outside the cap and the heap sweep until
 * #235 removed it; no engine is that cheap now, so none is exempt.) The sweep a synthesis starts runs while that engine loads, so a
 * new engine's arrival is what makes room for it.
 *
 * **No reload loop.** Persistent's warm-all ([EngineWarmup]) would load
 * straight back whatever a sweep under pressure (low memory or [heapLow])
 * just released, and the next sweep would release it again. So an engine
 * released under pressure is left out of warm-ups ([mayWarm]) until a
 * synthesis or the Speak screen asks for it again.
 *
 * Everything else gets [app.marmalade.tts.engine.TtsEngine.release]d on the
 * next [sweep]. The cloud engine is deliberately absent: it holds no model,
 * so there is nothing to evict.
 *
 * Thread model: [markSynth] / [endSynth] / [select] are called from
 * arbitrary dispatchers (system-TTS binder threads, the Narrator's loop, the
 * Speak ViewModel) and only touch in-memory state under a lock. The one
 * exception is [awaitRelease] (and [beginSynth], which calls it): it waits
 * while its engine is mid-eviction (see [evicting]), so the Narrator calls it
 * from its render job, never its loop. The eviction itself runs off those threads,
 * serialized — `release()` uses `runBlocking` internally, so it must never
 * run on Dispatchers.Main.
 */
@Singleton
class EngineResidency internal constructor(
    /** Engine name → its release thunk. Iteration order is only cosmetic (logs). */
    private val releasers: Map<String, () -> Unit>,
    /** Current keepalive mode; suspending because the real source is DataStore. */
    private val keepaliveMode: suspend () -> KeepaliveMode,
    /** Monotonic clock, injectable so tests can jump forward without sleeping. */
    private val clock: () -> Long,
    private val idleTimeoutMs: Long = SMART_TIMEOUT_MS,
    /** Is the phone low on memory right now? [ActivityManager.MemoryInfo.lowMemory] in the app. */
    private val lowMemory: () -> Boolean = { false },
    /**
     * Where fire-and-forget sweeps run. Application-lifetime by default —
     * never cancelled, because a sweep must survive whichever caller
     * triggered it going away. IO, never Main: `release()` blocks.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /**
     * Released by a sweep that keeps no engine resident: the watermark
     * generator (#163), which only on-device syntheses use.
     */
    private val releaseWhenAllIdle: () -> Unit = {},
    /** Engines that may stay resident outside Persistent. */
    private val maxResident: Int = MAX_RESIDENT,
    /** Is our own Java heap nearly full? [javaHeapLow] in the app. */
    private val heapLow: () -> Boolean = { false },
    /** Engine name → is it loaded now ([app.marmalade.tts.engine.TtsEngine.isLoaded]); only decides what a sweep logs. */
    private val isLoaded: (String) -> Boolean = { true },
) : ResidencyPort {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        settings: SettingsRepository,
        engines: EngineRegistry,
        watermark: Watermark,
    ) : this(
        releasers = engines.onDevice.associateTo(LinkedHashMap()) { it.engineName to it::release },
        keepaliveMode = { settings.keepaliveMode.first() },
        clock = SystemClock::elapsedRealtime,
        lowMemory = { systemLowOnMemory(context) },
        releaseWhenAllIdle = watermark::release,
        heapLow = ::javaHeapLow,
        isLoaded = { name -> engines.find(name)?.isLoaded() ?: true },
    )

    /** Serializes sweeps so two triggers can't both decide to release the same engine. */
    private val sweepLock = Mutex()

    private val stateLock = Any()

    /** Engine name → last time a synthesis touched it, on the [clock] timebase. */
    private val lastActivated = HashMap<String, Long>()

    /** Engine name → when a synthesis last touched it, as a sequence number (the cap's LRU order; never ties). */
    private val lastUse = HashMap<String, Long>()
    private var useSeq = 0L

    /** Engine name → number of syntheses currently running on it. */
    private val inFlight = HashMap<String, Int>()

    /** The Speak screen's selected engine, or null before any selection. */
    private var selected: String? = null

    /**
     * Engines a sweep has decided to release and is releasing now, or an
     * update is swapping ([swapIfIdle]); a sweep skips the latter. Set in
     * the same locked section as the idle decision, so a synthesis can't
     * slip in between "idle" and `release()` (#119 CORRECT-13): PocketEngine
     * aborts a running synthesis on release. [awaitRelease] waits until the
     * engine leaves this set; the synthesis then reloads it.
     */
    private val evicting = HashSet<String>()

    /** Released under pressure and not asked for since: warm-ups skip these ([mayWarm]). */
    private val releasedUnderPressure = HashSet<String>()

    /**
     * A synthesis is starting on [engineName]: [markSynth], then
     * [awaitRelease]. For callers that may block (system-TTS binder threads);
     * the Narrator calls the two apart, so its loop never waits (#306 M8).
     */
    fun beginSynth(engineName: String) {
        markSynth(engineName)
        awaitRelease(engineName)
    }

    /**
     * Marks the engine active and sweeps — a new synthesis is exactly the
     * moment the *other* engines became least likely to be needed. Never
     * blocks: an engine a sweep is releasing right now still finishes that
     * release, and from here on every sweep keeps it.
     */
    override fun markSynth(engine: String) {
        synchronized(stateLock) {
            releasedUnderPressure -= engine
            inFlight[engine] = (inFlight[engine] ?: 0) + 1
            lastActivated[engine] = clock()
            lastUse[engine] = ++useSeq
        }
        sweep()
    }

    /**
     * Waits while [engine] is mid-release ([evicting]): as long as that
     * release takes, closing the engine's sessions after any load, warmup or
     * benchmark holding its locks. The synthesis then reloads it.
     */
    override fun awaitRelease(engine: String) {
        synchronized(stateLock) {
            while (engine in evicting) (stateLock as Object).wait()
        }
    }

    /**
     * A synthesis on [engineName] finished (or failed, or was cancelled —
     * callers must call this from a `finally`). Re-stamps so the idle window
     * measures from the END of the utterance, not its start.
     */
    override fun endSynth(engineName: String) {
        synchronized(stateLock) {
            val n = (inFlight[engineName] ?: 0) - 1
            if (n <= 0) inFlight.remove(engineName) else inFlight[engineName] = n
            lastActivated[engineName] = clock()
            lastUse[engineName] = ++useSeq
        }
    }

    /** Is a synthesis (system TTS, or a reader or Speak session) holding [engine], or is it being released? */
    fun inUse(engine: String): Boolean = synchronized(stateLock) { (inFlight[engine] ?: 0) > 0 || engine in evicting }

    /**
     * Runs [swap] (an automatic update's folder swap and release of [engine])
     * only if nothing is using the engine, and returns whether it ran (Fa M10,
     * R3 review M1): an update the user never started must never cut speech
     * off, and a reader holds its engine for the whole article, so this never
     * waits. As in a sweep, the engine is marked [evicting] in the same locked
     * section that found it idle, so a synthesis starting meanwhile waits in
     * [awaitRelease] and then loads the new files.
     */
    fun swapIfIdle(engine: String, swap: () -> Unit): Boolean {
        synchronized(stateLock) {
            if ((inFlight[engine] ?: 0) > 0 || engine in evicting) return false
            evicting += engine
        }
        try {
            swap()
        } finally {
            synchronized(stateLock) {
                evicting -= engine
                (stateLock as Object).notifyAll()
            }
        }
        return true
    }

    /**
     * The Speak screen selected a voice backed by [engineName]. Loading is
     * the caller's job (`Synthesizer.preload`); this only records which
     * engine is now protected — and evicts whoever just lost that status.
     */
    fun select(engineName: String) {
        synchronized(stateLock) {
            selected = engineName
            releasedUnderPressure -= engineName
        }
        sweep()
    }

    /**
     * May a speculative warm-up (Persistent's warm-all) load [engineName]?
     * Not while it stands released under pressure: a reload there would only
     * be released again by the next sweep.
     */
    fun mayWarm(engineName: String): Boolean = synchronized(stateLock) { engineName !in releasedUnderPressure }

    /** Fire-and-forget eviction pass. Safe to call from any thread. */
    fun sweep() {
        scope.launch { sweepNow() }
    }

    /** The Application's `onTrimMemory`: a low-memory [level] sweeps as under pressure. */
    fun onTrimMemory(level: Int) {
        if (!isMemoryPressure(level)) return
        Log.i(TAG, "onTrimMemory($level): low on memory")
        scope.launch { sweepNow(underPressure = true) }
    }

    /**
     * The eviction pass proper. Suspending + internal so tests can await it;
     * production callers go through [sweep].
     */
    internal suspend fun sweepNow(underPressure: Boolean = false) = sweepLock.withLock {
        val pressure = underPressure || lowMemory()
        val heapFull = heapLow()
        val keepAll = !pressure && !heapFull && keepaliveMode() == KeepaliveMode.Persistent
        val idleLimitMs = if (pressure) minOf(PRESSURE_IDLE_MS, idleTimeoutMs) else idleTimeoutMs
        val now = clock()
        var kept = 0
        for ((name, release) in releasers) {
            val why = synchronized(stateLock) {
                // An update is swapping its files ([swapIfIdle]) and releases it
                // itself; unmarking it here would let a synthesis load mid-swap
                // (#442). Its times stay: the next sweep judges it afresh.
                if (name in evicting) {
                    kept++
                    return@synchronized null
                }
                // Re-checked here, inside the serialized section, and not at
                // the top of the sweep: PocketEngine.release() CANCELS an
                // in-flight synthesis, so a stale "idle" reading would cut a
                // live utterance off mid-word.
                val last = lastActivated[name]
                val idle = if (last == null) Long.MAX_VALUE else now - last
                val busy = (inFlight[name] ?: 0) > 0 || name == selected
                val warm = busy || keepAll || idle <= idleLimitMs
                val overCap = warm && !busy &&
                    (heapFull || (!keepAll && newerResidents(name, now, idleLimitMs) >= maxResident))
                if (warm && !overCap) {
                    // "Kept" means it may be loaded: used, selected or warm by choice.
                    if (last != null || name == selected || keepAll) kept++
                    return@synchronized null
                }
                evicting += name
                // Not resident any more, so it no longer counts toward the cap
                // (an engine dropped under pressure would otherwise count again
                // once the 10-minute window is back).
                lastActivated -= name
                lastUse -= name
                if (pressure || heapFull) releasedUnderPressure += name
                when {
                    overCap && heapFull -> "Java heap nearly full"
                    overCap -> "least recently used of more than $maxResident"
                    idle == Long.MAX_VALUE -> NOT_IN_USE
                    else -> "idle ${idle / 1000}s"
                }
            } ?: continue
            // An engine no synthesis touched and nothing loaded goes through release() on every
            // sweep (a no-op), and every synthesis start sweeps: logging those buried the real
            // evictions under one line per catalog engine, installed or not (#353, B6 U4).
            if (why != NOT_IN_USE || isLoaded(name)) {
                Log.i(TAG, "evicting $name: $why, selected=$selected${if (pressure) ", low memory" else ""}${if (heapFull) ", ${heapSummary()}" else ""}")
            }
            try {
                // Idempotent on an unloaded engine (two uncontended mutexes,
                // then a no-op), so an engine this process never touched
                // costs nothing.
                runCatching { release() }
                    .onFailure { Log.w(TAG, "release($name) failed: ${it.message}") }
            } finally {
                synchronized(stateLock) {
                    evicting -= name
                    (stateLock as Object).notifyAll()
                }
            }
        }
        if (kept == 0) releaseWhenAllIdle()
    }

    /**
     * Engines other than [name] that count toward the cap
     * ahead of it: mid-synthesis or selected, or used more recently and
     * still inside the idle window. Called under [stateLock].
     */
    private fun newerResidents(name: String, now: Long, idleLimitMs: Long): Int {
        val mine = lastUse[name] ?: -1L
        return releasers.keys.count { other ->
            if (other == name) return@count false
            if ((inFlight[other] ?: 0) > 0 || other == selected) return@count true
            val last = lastActivated[other] ?: return@count false
            now - last <= idleLimitMs && (lastUse[other] ?: -1L) > mine
        }
    }

    companion object {
        private const val TAG = "EngineResidency"
        private const val NOT_IN_USE = "not in use"

        /** Under memory pressure, an engine no synthesis touched for this long is released. */
        const val PRESSURE_IDLE_MS = 60_000L

        /**
         * Engines that stay resident outside Persistent (#181): two languages
         * and the Speak screen's selection, at ~290 MB native each for Pocket.
         */
        const val MAX_RESIDENT = 3


        /** Above this share of the Java heap cap, a sweep releases everything it may (#181). */
        const val HEAP_LOW_FRACTION = 0.75

        private fun javaHeapLow(): Boolean = Runtime.getRuntime().run {
            totalMemory() - freeMemory() > maxMemory() * HEAP_LOW_FRACTION
        }

        private fun heapSummary(): String = Runtime.getRuntime().run {
            "Java heap ${(totalMemory() - freeMemory()) shr 20}/${maxMemory() shr 20} MB"
        }

        /**
         * The serious levels only: RUNNING_CRITICAL (the process is still in
         * use and the system is about to kill background work) and COMPLETE
         * (this process is next). Both reach Android 13 and lower only.
         */
        @Suppress("DEPRECATION")
        internal fun isMemoryPressure(level: Int): Boolean =
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE

        /** Android 14+ only: below it, [onTrimMemory]'s critical levels are the signal. */
        private fun systemLowOnMemory(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
            val am = context.getSystemService(ActivityManager::class.java) ?: return false
            return ActivityManager.MemoryInfo().also(am::getMemoryInfo).lowMemory
        }
    }
}
