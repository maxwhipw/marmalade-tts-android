package app.marmalade.tts.service

import android.content.ComponentCallbacks2
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Policy tests for [EngineResidency]. Uses the internal constructor with
 * fake release thunks + a manual clock, so nothing here touches ORT, the
 * filesystem, or DataStore — the eviction rules are pure logic and worth
 * pinning at that level.
 */
class EngineResidencyTest {

    private val kokoro = "kokoro-direct"
    private val kitten = "kitten-direct"
    private val pocket = "pocket"

    /** Records which engines got released, in order. */
    private class Releases {
        val names = mutableListOf<String>()

        /** Times the watermark generator was released (#163). */
        var watermark = 0
    }

    private var now = 1_000L
    private var mode = KeepaliveMode.Smart
    private var lowMemory = false

    /**
     * [sweepScope] is the test's `backgroundScope`, so the fire-and-forget
     * sweeps that [EngineResidency.select] / [EngineResidency.beginSynth]
     * kick off queue on the test dispatcher and never race the explicit
     * [EngineResidency.sweepNow] calls each test makes.
     */
    private fun residency(released: Releases, sweepScope: CoroutineScope) = EngineResidency(
        releasers = linkedMapOf<String, () -> Unit>(
            kokoro to { released.names += kokoro },
            kitten to { released.names += kitten },
            pocket to { released.names += pocket },
        ),
        keepaliveMode = { mode },
        clock = { now },
        idleTimeoutMs = SMART_TIMEOUT_MS,
        lowMemory = { lowMemory },
        scope = sweepScope,
        releaseWhenAllIdle = { released.watermark++ },
    )

    @Test
    fun `untouched engines are released`() = runTest {
        val released = Releases()
        residency(released, backgroundScope).sweepNow()
        assertEquals(listOf(kokoro, kitten, pocket), released.names)
        assertEquals(1, released.watermark)
    }

    // -- the watermark generator (#163) goes once no engine is kept ------------

    @Test
    fun `watermark generator stays while an engine is kept`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.beginSynth(pocket)
        r.endSynth(pocket)
        r.sweepNow()
        assertEquals(0, released.watermark)
        now += SMART_TIMEOUT_MS + 1
        r.sweepNow()
        assertEquals(1, released.watermark)
    }

    @Test
    fun `watermark generator stays under persistent keepalive`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        residency(released, backgroundScope).sweepNow()
        assertEquals(0, released.watermark)
    }

    @Test
    fun `selected engine is never evicted`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.select(kokoro)
        r.sweepNow()
        assertEquals(listOf(kitten, pocket), released.names)
    }

    @Test
    fun `recently activated engine is kept`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.beginSynth(pocket)
        r.endSynth(pocket)
        now += SMART_TIMEOUT_MS / 2
        r.sweepNow()
        assertEquals(listOf(kokoro, kitten), released.names)
    }

    @Test
    fun `engine is evicted once the idle window expires`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.beginSynth(pocket)
        r.endSynth(pocket)
        now += SMART_TIMEOUT_MS + 1
        r.sweepNow()
        assertEquals(listOf(kokoro, kitten, pocket), released.names)
    }

    @Test
    fun `in-flight synthesis blocks eviction even past the window`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.beginSynth(pocket)
        now += SMART_TIMEOUT_MS + 1
        r.sweepNow()
        assertEquals(listOf(kokoro, kitten), released.names)

        // Utterance finishes → the window starts counting from the end.
        r.endSynth(pocket)
        now += SMART_TIMEOUT_MS + 1
        released.names.clear()
        r.sweepNow()
        assertEquals(listOf(kokoro, kitten, pocket), released.names)
    }

    @Test
    fun `persistent keepalive never evicts while memory is fine`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = residency(released, backgroundScope)
        now += SMART_TIMEOUT_MS * 10
        r.sweepNow()
        assertEquals(emptyList<String>(), released.names)
    }

    // -- low memory (#128, CORRECT-12) -----------------------------------------

    @Test
    fun `low memory releases idle engines even under Always, never the selected or a running one`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = residency(released, backgroundScope)
        r.select(kokoro)
        r.beginSynth(pocket) // still speaking
        r.beginSynth(kitten)
        r.endSynth(kitten)
        now += EngineResidency.PRESSURE_IDLE_MS + 1
        testScheduler.runCurrent()
        assertEquals("Always holds everything", emptyList<String>(), released.names)

        r.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        testScheduler.runCurrent()

        assertEquals(listOf(kitten), released.names)
    }

    @Test
    fun `under pressure an engine used within the last minute stays`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = residency(released, backgroundScope)
        r.beginSynth(pocket)
        r.endSynth(pocket)
        now += EngineResidency.PRESSURE_IDLE_MS / 2
        r.sweepNow(underPressure = true)
        assertEquals(listOf(kokoro, kitten), released.names)

        now += EngineResidency.PRESSURE_IDLE_MS
        released.names.clear()
        r.sweepNow(underPressure = true)
        assertEquals(listOf(kokoro, kitten, pocket), released.names)
    }

    /** Android 14+ sends no low-memory trim levels to a foreground process; the system's low-memory flag stands in. */
    @Test
    fun `a synthesis starting while the phone is low on memory sweeps under pressure`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = residency(released, backgroundScope)
        lowMemory = true

        r.beginSynth(pocket)
        testScheduler.runCurrent()

        assertEquals(listOf(kokoro, kitten), released.names)
    }

    @Suppress("DEPRECATION")
    private val routineLevels = listOf(
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
        ComponentCallbacks2.TRIM_MEMORY_MODERATE,
    )

    @Test
    fun `routine trim levels are not memory pressure`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = residency(released, backgroundScope)

        routineLevels.forEach(r::onTrimMemory)
        testScheduler.runCurrent()

        assertEquals(emptyList<String>(), released.names)
    }

    /**
     * Max (#128): a trigger that fires in ordinary use would leave Smart
     * keep-loaded never keeping anything. Speak, switch apps for minutes (the
     * routine trims that brings), speak again: the engine was never released.
     */
    @Test
    fun `Smart keeps the engine through ordinary use`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Smart
        val r = residency(released, backgroundScope)
        r.beginSynth(kokoro)
        r.endSynth(kokoro)
        testScheduler.runCurrent()

        for (minute in 1..4) {
            now += 60_000
            routineLevels.forEach(r::onTrimMemory)
            testScheduler.runCurrent()
            r.sweepNow()
        }
        r.beginSynth(kokoro)
        r.endSynth(kokoro)
        testScheduler.runCurrent()

        assertFalse("the engine in use was released: ${released.names}", kokoro in released.names)
    }

    @Suppress("DEPRECATION")
    @Test
    fun `only the critical trim levels count as pressure`() {
        val pressure = listOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        for (level in pressure) assertTrue("$level", EngineResidency.isMemoryPressure(level))
        for (level in routineLevels) assertFalse("$level", EngineResidency.isMemoryPressure(level))
    }

    @Test
    fun `changing selection releases the engine that lost it`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.select(kokoro)
        r.sweepNow()
        released.names.clear()

        r.select(kitten)
        r.sweepNow()
        assertEquals(listOf(kokoro, pocket), released.names)
    }

    @Test
    fun `selection protects an engine whose idle window already expired`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.beginSynth(kitten)
        r.endSynth(kitten)
        now += SMART_TIMEOUT_MS + 1
        r.select(kitten)
        r.sweepNow()
        assertEquals(listOf(kokoro, pocket), released.names)
    }

    /**
     * #119 CORRECT-13: the sweep decided Pocket was idle under the lock, then
     * released it after letting go. A synthesis starting in that gap ran
     * while the release was still going, and PocketEngine.release() aborts
     * a running synthesis. beginSynth must wait until the release is over,
     * so the synthesis starts on a released engine and reloads it.
     */
    @Test
    fun `a synthesis starting during an eviction waits for the release to finish`() {
        val releaseEntered = CountDownLatch(1)
        val releaseMayFinish = CountDownLatch(1)
        val r = EngineResidency(
            releasers = linkedMapOf<String, () -> Unit>(
                pocket to {
                    releaseEntered.countDown()
                    releaseMayFinish.await()
                },
            ),
            keepaliveMode = { KeepaliveMode.Smart },
            clock = { now },
            idleTimeoutMs = SMART_TIMEOUT_MS,
            // Not part of this test: beginSynth's own fire-and-forget sweep.
            scope = CoroutineScope(kotlinx.coroutines.Job().apply { cancel() }),
        )
        val sweeper = thread { runBlocking { r.sweepNow() } }
        assertTrue("release never started", releaseEntered.await(5, TimeUnit.SECONDS))

        val synthStarted = CountDownLatch(1)
        val synth = thread {
            r.beginSynth(pocket)
            synthStarted.countDown()
        }
        assertFalse(
            "beginSynth returned while Pocket was still being released",
            synthStarted.await(300, TimeUnit.MILLISECONDS),
        )

        releaseMayFinish.countDown()
        assertTrue("beginSynth never returned", synthStarted.await(5, TimeUnit.SECONDS))
        sweeper.join(5_000)
        synth.join(5_000)
    }

    @Test
    fun `an engine in use when the sweep reaches it is not released`() {
        // The other side of the same race: a synthesis that begins before the
        // sweep's decision keeps the engine, even past the idle window.
        val released = Releases()
        val r = residency(released, CoroutineScope(kotlinx.coroutines.Job().apply { cancel() }))
        now += SMART_TIMEOUT_MS + 1
        r.beginSynth(pocket)
        runBlocking { r.sweepNow() }
        assertEquals(listOf(kokoro, kitten), released.names)
    }

    // -- the cap and our own heap (#181) ---------------------------------------

    private var heapLow = false

    /** Four Pocket languages beside Kitten, which [EngineResidency] keeps out of the cap. */
    private val languages = listOf("pocket-es", "pocket-fr", "pocket-de", "pocket-it")

    private fun capped(released: Releases, sweepScope: CoroutineScope, cap: Int = 2) = EngineResidency(
        releasers = (listOf(kitten) + languages).associateWithTo(LinkedHashMap()) { name -> { released.names += name } },
        keepaliveMode = { mode },
        clock = { now },
        idleTimeoutMs = SMART_TIMEOUT_MS,
        scope = sweepScope,
        alwaysWarm = kitten,
        maxResident = cap,
        heapLow = { heapLow },
    )

    private fun EngineResidency.speak(engine: String) {
        beginSynth(engine)
        endSynth(engine)
        now += 1_000
    }

    @Test
    fun `beyond the cap the least recently used engine goes, Kitten never counts`() = runTest {
        val released = Releases()
        val r = capped(released, backgroundScope)
        r.speak(kitten)
        r.speak("pocket-es")
        r.speak("pocket-fr")
        r.sweepNow()
        assertEquals("never-used engines only", listOf("pocket-de", "pocket-it"), released.names)

        released.names.clear()
        r.speak("pocket-de")
        r.sweepNow()
        // es is the oldest language; Kitten, older still, stays.
        assertEquals(listOf("pocket-es", "pocket-it"), released.names)
    }

    @Test
    fun `an engine evicted by the cap comes back as the newest when it speaks again`() = runTest {
        val released = Releases()
        val r = capped(released, backgroundScope)
        r.speak("pocket-es")
        r.speak("pocket-fr")
        r.speak("pocket-de") // es over the cap
        r.sweepNow()
        r.speak("pocket-es") // fr is now the oldest
        released.names.clear()
        r.sweepNow()
        assertEquals(listOf(kitten, "pocket-fr", "pocket-it"), released.names)
    }

    @Test
    fun `selected and running engines count toward the cap and are never evicted`() = runTest {
        val released = Releases()
        val r = capped(released, backgroundScope)
        r.select("pocket-it")
        r.beginSynth("pocket-es") // still speaking, the oldest
        r.speak("pocket-fr")
        r.speak("pocket-de")
        r.sweepNow()
        // es (running) and it (selected) fill the cap of 2: fr and de go.
        assertEquals(listOf(kitten, "pocket-fr", "pocket-de"), released.names)
    }

    @Test
    fun `persistent keepalive is not capped`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = capped(released, backgroundScope)
        languages.forEach { r.speak(it) }
        r.sweepNow()
        assertEquals(emptyList<String>(), released.names)
    }

    @Test
    fun `a nearly full Java heap releases all but Kitten, the selected and a running engine, Persistent too`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = capped(released, backgroundScope, cap = 3)
        r.speak(kitten)
        r.select("pocket-es")
        r.speak("pocket-fr")
        r.beginSynth("pocket-de")
        heapLow = true
        r.sweepNow()
        assertEquals(listOf("pocket-fr", "pocket-it"), released.names)
    }

    @Test
    fun `the default cap keeps three languages`() = runTest {
        val released = Releases()
        val r = capped(released, backgroundScope, cap = EngineResidency.MAX_RESIDENT)
        languages.forEach { r.speak(it) }
        r.sweepNow()
        assertEquals(listOf(kitten, languages.first()), released.names)
    }

    @Test
    fun `an engine dropped under pressure no longer counts toward the cap`() = runTest {
        val released = Releases()
        val r = capped(released, backgroundScope)
        r.speak("pocket-es")
        now += EngineResidency.PRESSURE_IDLE_MS
        r.sweepNow(underPressure = true) // es goes; Kitten and the rest were never used
        r.speak("pocket-fr")
        r.speak("pocket-de")
        released.names.clear()
        r.sweepNow()
        // es, unloaded, mustn't push fr out of a cap of 2.
        assertEquals(listOf(kitten, "pocket-es", "pocket-it"), released.names)
    }

    // -- no reload loop under Persistent (#181 follow-up) ----------------------

    @Test
    fun `while the heap stays nearly full, Persistent's warm-all doesn't reload what the guard released`() = runTest {
        mode = KeepaliveMode.Persistent
        heapLow = true
        val loaded = mutableSetOf<String>()
        val loads = mutableMapOf<String, Int>()
        val releases = mutableMapOf<String, Int>()
        val names = listOf(kitten) + languages
        val r = EngineResidency(
            releasers = names.associateWithTo(LinkedHashMap()) { name ->
                {
                    if (loaded.remove(name)) releases.merge(name, 1, Int::plus)
                }
            },
            keepaliveMode = { mode },
            clock = { now },
            scope = backgroundScope,
            alwaysWarm = kitten,
            maxResident = EngineResidency.MAX_RESIDENT,
            heapLow = { heapLow },
        )
        // EngineWarmup.warmInstalledAsync, minus the coroutine.
        fun warmAll() = names.filter(r::mayWarm).forEach { if (loaded.add(it)) loads.merge(it, 1, Int::plus) }

        r.speak(kitten)
        r.select("pocket-es")
        repeat(5) {
            warmAll()
            r.speak(kitten) // each synthesis sweeps, and each finished one warms all again
            r.sweepNow()
        }

        assertEquals(setOf(kitten, "pocket-es"), loaded)
        for (name in listOf("pocket-fr", "pocket-de", "pocket-it")) {
            assertEquals("$name loaded once", 1, loads[name])
            assertEquals("$name released once", 1, releases[name])
        }

        // Asked for again, it loads again.
        r.beginSynth("pocket-fr")
        assertTrue(r.mayWarm("pocket-fr"))
        assertFalse(r.mayWarm("pocket-de"))
    }

    @Test
    fun `an engine released under low memory is left out of warm-ups until selected`() = runTest {
        val released = Releases()
        mode = KeepaliveMode.Persistent
        val r = residency(released, backgroundScope)
        lowMemory = true
        r.sweepNow()
        assertFalse(r.mayWarm(kokoro))
        r.select(kokoro)
        assertTrue(r.mayWarm(kokoro))
    }

    @Test
    fun `an engine released for being idle may still be warmed`() = runTest {
        val released = Releases()
        val r = residency(released, backgroundScope)
        r.sweepNow()
        assertEquals(listOf(kokoro, kitten, pocket), released.names)
        assertTrue(r.mayWarm(pocket))
    }
}
