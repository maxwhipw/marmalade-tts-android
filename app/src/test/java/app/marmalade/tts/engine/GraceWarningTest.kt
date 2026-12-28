package app.marmalade.tts.engine

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #266: the grace period's spoken warning in front of a kept Kitten or Kokoro voice's speech. */
class GraceWarningTest {

    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")
    private val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
    private val mary = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID

    /** An engine that speaks each text as one chunk per word, 1 sample per character, and records what it was asked. */
    private class WordEngine : TtsEngine {
        val asked = mutableListOf<Pair<String, String?>>()
        override val engineName = KittenDirectVoiceCatalog.ENGINE
        override val sampleRate = 1_000
        override fun isInstalled() = true
        override fun isLoaded() = true
        override fun ensureModelLoaded() = Unit
        override fun release() = Unit
        override suspend fun synthesize(text: String, voiceId: String, speed: Float, phonemizationLanguage: String?, sentencePauseMs: Int): SynthAudio {
            asked += text to phonemizationLanguage
            return SynthAudio(ShortArray(text.length) { 1 }, sampleRate)
        }
        override fun synthesizeStream(
            text: String, voiceId: String, speed: Float, phonemizationLanguage: String?, playbackRate: Float, sentencePauseMs: Int,
        ): Flow<SynthAudio> = flow {
            asked += text to phonemizationLanguage
            for (word in text.split(' ')) emit(SynthAudio(ShortArray(word.length) { 1 }, sampleRate))
        }
    }

    private var now = 1_000_000L
    private var clock = 0L
    private var calling = false
    private val files: File = Files.createTempDirectory("grace-warning").toFile().also { it.deleteOnExit() }

    private fun TestScope.warning(caller: Set<String> = emptySet(), textLanguage: (String) -> String = { "fr" }) = GraceWarning(
        filesDir = files,
        textFor = { GraceWarning.WarningText("please switch now", if (it == siwis) GraceWarning.ENGLISH_PHONEMIZATION else null) },
        inCall = { calling },
        screenReaders = { caller },
        textLanguage = textLanguage,
        nowMs = { now },
        // Each emission moves the render clock a second on (toListTicking).
        elapsedMs = { clock },
        scope = backgroundScope,
    )

    /** Speak [text] with a render paced a second per chunk, then let the "heard" check run. */
    private suspend fun TestScope.speak(engine: TtsEngine, voiceId: String, text: String = "hello there"): List<SynthAudio> =
        engine.synthesizeStream(text, voiceId, 1f, null, 1f, 0).toListTicking().also { settle() }

    /** Run the "heard" checks due by now and within the longest wait ([ScreenReaderGrace.HEARD_AFTER_MS]). */
    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(ScreenReaderGrace.HEARD_AFTER_MS + 1)
        testScheduler.runCurrent()
    }

    private suspend fun Flow<SynthAudio>.toListTicking(): List<SynthAudio> {
        val out = mutableListOf<SynthAudio>()
        collect { out += it; clock += 1_000 }
        return out
    }

    /** #302G: a Kitten voice reading German text (auto-detect, or standing in) reads its English warning as English. */
    @Test
    fun `the English warning on Kitten keeps the request's reading only when it is English`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        val inner = WordEngine()
        val engine = warning().wrap(inner)
        engine.synthesizeStream("guten tag", bella, 1f, "de", 1f, 0).toListTicking().also { settle() }
        assertEquals(listOf("please switch now" to null, "guten tag" to "de"), inner.asked)
        inner.asked.clear()
        now += ScreenReaderGrace.WARNING_INTERVAL_MS
        // An en-gb alias reads it en-gb, as before.
        engine.synthesize("hello", bella, 1f, "en-gb", 0)
        assertEquals(listOf("please switch now" to "en-gb", "hello" to "en-gb"), inner.asked)
    }

    @Test
    fun `a kept voice hears the warning first, then not again for ten minutes`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        val inner = WordEngine()
        val engine = warning().wrap(inner)
        val first = speak(engine, bella)
        assertEquals(listOf("please switch now" to null, "hello there" to null), inner.asked)
        // warning (3 words) + gap + text (2 words); the gap is silence the model never rendered.
        assertEquals(6, first.size)
        assertEquals(GraceWarning.GAP_MS, first[3].addedSilence)
        assertFalse(first[3].resumePoint)
        inner.asked.clear()
        now += ScreenReaderGrace.WARNING_INTERVAL_MS - 1
        speak(engine, bella)
        assertEquals(listOf("hello there" to null), inner.asked)
        inner.asked.clear()
        now += 1
        speak(engine, bella)
        assertEquals("please switch now", inner.asked.first().first)
    }

    @Test
    fun `cut off before it has played long enough, it comes again with the next speech`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        val inner = WordEngine()
        val engine = warning().wrap(inner)
        // A swipe after two chunks: the first audio started the clock, one second passed.
        engine.synthesizeStream("hello there", bella, 1f, null, 1f, 0).take(2).toListTicking()
        inner.asked.clear()
        speak(engine, bella)
        assertEquals("please switch now", inner.asked.first().first)
        // That one played on: heard, the next speech has none.
        inner.asked.clear()
        speak(engine, bella)
        assertEquals(listOf("hello there" to null), inner.asked)
    }

    @Test
    fun `stopped before it has played long enough, it comes again, though the render had finished`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        // 10 Hz: the warning plays 1.7 s, rendered at once (an engine runs ahead of playback).
        val inner = object : TtsEngine by WordEngine() {
            override val sampleRate = 10
            override fun synthesizeStream(
                text: String, voiceId: String, speed: Float, phonemizationLanguage: String?, playbackRate: Float, sentencePauseMs: Int,
            ): Flow<SynthAudio> = flow { emit(SynthAudio(ShortArray(text.length) { 1 }, sampleRate)) }
        }
        val engine = warning().wrap(inner)
        val request = Job()
        withContext(SpeechRequest(null, request)) { engine.synthesizeStream("hi", bella, 1f, null, 1f, 0).toList() }
        // The screen reader stops the request a second in; the check, at 1.7 s, sees it stopped.
        testScheduler.advanceTimeBy(1_000)
        request.cancel()
        settle()
        assertTrue(GraceWarning.isDue(now, lastHeard()))
        // Not stopped this time: heard once it has played, not before.
        val next = Job()
        withContext(SpeechRequest(null, next)) { engine.synthesizeStream("hi", bella, 1f, null, 1f, 0).toList() }
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(GraceWarning.isDue(now, lastHeard()))
        settle()
        assertFalse(GraceWarning.isDue(now, lastHeard()))
    }

    /**
     * Review L6: a render no faster than playback (a budget phone) is stopped
     * after the warning has played long enough but before it has all
     * rendered: it counts as heard, so it doesn't restart on the next swipe.
     */
    @Test
    fun `a slow render stopped after it has played long enough still counts as heard`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        val engine = warning().wrap(WordEngine())
        val request = Job()
        withContext(SpeechRequest(null, request)) {
            // Two of the warning's three chunks, each played as it is rendered.
            engine.synthesizeStream("hello there", bella, 1f, null, 1f, 0).take(2).collect {
                testScheduler.advanceTimeBy(ScreenReaderGrace.HEARD_AFTER_MS / 2 + 1)
                testScheduler.runCurrent()
                clock += 1_000
            }
        }
        // The screen reader's swipe, after more than HEARD_AFTER_MS of warning.
        request.cancel()
        settle()
        assertFalse(GraceWarning.isDue(now, lastHeard()))
    }

    private fun lastHeard(): Long =File(files, GraceWarning.HEARD_FILE).takeIf { it.isFile }?.readText()?.toLong() ?: Long.MIN_VALUE

    @Test
    fun `heard is remembered across a process restart`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        speak(warning().wrap(WordEngine()), bella)
        val inner = WordEngine()
        speak(warning().wrap(inner), bella)
        assertEquals(listOf("hello there" to null), inner.asked)
    }

    @Test
    fun `never on another voice, an undecided install, or during a call`() = runTest {
        val inner = WordEngine()
        val engine = warning().wrap(inner)
        // Not decided yet (no state file): no warning even on Kitten.
        File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
        speak(engine, bella)
        ScreenReaderGrace.write(files, setOf(bella))
        speak(engine, mary)
        calling = true
        speak(engine, bella)
        assertTrue(inner.asked.none { it.first == "please switch now" })
        calling = false
        speak(engine, bella)
        assertEquals("please switch now", inner.asked[inner.asked.size - 2].first)
    }

    @Test
    fun `an English warning on a voice of another language is read as English`() = runTest {
        ScreenReaderGrace.write(files, setOf(siwis))
        val inner = WordEngine()
        speak(warning().wrap(inner), siwis, "bonjour")
        assertEquals(listOf("please switch now" to GraceWarning.ENGLISH_PHONEMIZATION, "bonjour" to null), inner.asked)
    }

    @Test
    fun `Siwis reads the text's language with Kokoro's phonemizer for it, unless one was set (#267)`() = runTest {
        ScreenReaderGrace.write(files, setOf(siwis, bella))
        val inner = WordEngine()
        val english = warning(textLanguage = { "en" }).apply { markHeard() }.wrap(inner)
        speak(english, siwis, "hello there")
        english.synthesizeStream("ciao", siwis, 1f, "it", 1f, 0).toListTicking()
        english.synthesize("hi", siwis, 1f, null, 0)
        speak(english, bella, "hello")
        val dutch = warning(textLanguage = { "nl" }).wrap(inner)
        speak(dutch, siwis, "hallo daar")
        assertEquals(
            listOf("hello there" to "en-us", "ciao" to "it", "hi" to "en-us", "hello" to null, "hallo daar" to null),
            inner.asked,
        )
    }

    @Test
    fun `a whole-text render prepends it too`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        val inner = WordEngine()
        val audio = warning().wrap(inner).synthesize("hi", bella, 1f, null, 0)
        assertEquals("please switch now".length + GraceWarning.GAP_MS + 2, audio.pcm.size)
        settle()
        assertFalse(GraceWarning.isDue(now, lastHeard()))
    }

    @Test
    fun `due when never heard, after the interval, or when the clock went back`() {
        assertTrue(GraceWarning.isDue(5_000, Long.MIN_VALUE))
        assertFalse(GraceWarning.isDue(5_000 + ScreenReaderGrace.WARNING_INTERVAL_MS - 1, 5_000))
        assertTrue(GraceWarning.isDue(5_000 + ScreenReaderGrace.WARNING_INTERVAL_MS, 5_000))
        assertTrue(GraceWarning.isDue(4_000, 5_000))
    }
}
