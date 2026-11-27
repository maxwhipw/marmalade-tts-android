package app.marmalade.tts.engine

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.runTest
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

    private fun warning(caller: Set<String> = emptySet()) = GraceWarning(
        filesDir = files,
        textFor = { GraceWarning.WarningText("please switch now", if (it == siwis) GraceWarning.ENGLISH_PHONEMIZATION else null) },
        inCall = { calling },
        screenReaders = { caller },
        nowMs = { now },
        // Each emission moves the play clock a second on.
        elapsedMs = { clock },
    )

    private suspend fun speak(engine: TtsEngine, voiceId: String, text: String = "hello there"): List<SynthAudio> =
        engine.synthesizeStream(text, voiceId, 1f, null, 1f, 0).toListTicking()

    private suspend fun Flow<SynthAudio>.toListTicking(): List<SynthAudio> {
        val out = mutableListOf<SynthAudio>()
        collect { out += it; clock += 1_000 }
        return out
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
    fun `the batched path prepends it too`() = runTest {
        ScreenReaderGrace.write(files, setOf(bella))
        val inner = WordEngine()
        val audio = warning().wrap(inner).synthesize("hi", bella, 1f, null, 0)
        assertEquals("please switch now".length + GraceWarning.GAP_MS + 2, audio.pcm.size)
    }

    @Test
    fun `due when never heard, after the interval, or when the clock went back`() {
        assertTrue(GraceWarning.isDue(5_000, Long.MIN_VALUE))
        assertFalse(GraceWarning.isDue(5_000 + ScreenReaderGrace.WARNING_INTERVAL_MS - 1, 5_000))
        assertTrue(GraceWarning.isDue(5_000 + ScreenReaderGrace.WARNING_INTERVAL_MS, 5_000))
        assertTrue(GraceWarning.isDue(4_000, 5_000))
    }
}
