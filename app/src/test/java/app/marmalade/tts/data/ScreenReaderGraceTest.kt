package app.marmalade.tts.data

import app.marmalade.tts.service.MarmaladeTtsService
import app.marmalade.tts.service.TtsLocales
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import java.io.File
import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Test

/**
 * #266, #267: who keeps Kitten or Kokoro (as Siwis) through 2.0.0's
 * screen-reader grace period, and when it ends. #272: the Siwis tests pass
 * `siwisCleared = true` (or assume it, where a production entry point reads
 * [ScreenReaderGrace.SIWIS_CLEARED] itself), so flipping that switch to
 * false is a one-line change; the held-Siwis tests at the end pass false.
 */
class ScreenReaderGraceTest {

    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")
    private val leo = KittenDirectVoiceCatalog.voiceId("Leo")
    private val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
    private val dora = KokoroDirectVoiceCatalog.voiceId("pf_dora")
    private val sara = KokoroDirectVoiceCatalog.voiceId("if_sara")
    private val thorsten = KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID
    private val mary = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID

    private val talkBack = true
    private val allOnDisk: (String) -> Boolean = { true }
    private val noPocket: (String) -> Boolean = { false }

    private fun dir(): File = Files.createTempDirectory("grace").toFile().also { it.deleteOnExit() }

    private fun File.withEngines(vararg engines: String) = apply { engines.forEach { File(this, "engines/$it").mkdirs() } }

    @Test
    fun `a screen-reader user on Kitten with no Pocket keeps the Kitten voices they use`() {
        assertEquals(setOf(bella), ScreenReaderGrace.decide(setOf(bella, mary), talkBack, allOnDisk, noPocket))
    }

    @Test
    fun `no screen reader keeps nothing`() {
        assertEquals(emptySet<String>(), ScreenReaderGrace.decide(setOf(bella), false, allOnDisk, noPocket))
    }

    @Test
    fun `Pocket for the voice's language moves that voice at the update, other languages stay`() {
        val englishPocket = { engine: String -> engine == PocketVoiceCatalog.ENGINE }
        // Kitten is English: English Pocket moves it; Kokoro's French voice has no French Pocket.
        assertEquals(setOf(siwis), ScreenReaderGrace.decide(setOf(bella, siwis), talkBack, allOnDisk, englishPocket, siwisCleared = true))
        val frenchPocket = { engine: String -> engine == PocketLanguages.FRENCH.engine }
        assertEquals(setOf(bella, dora), ScreenReaderGrace.decide(setOf(bella, siwis, dora), talkBack, allOnDisk, frenchPocket, siwisCleared = true))
        val germanPocket = { engine: String -> engine == PocketLanguages.GERMAN.engine }
        assertEquals(emptySet<String>(), ScreenReaderGrace.decide(setOf(thorsten), talkBack, allOnDisk, germanPocket))
    }

    @Test
    fun `a voice whose engine is gone from disk is not kept`() {
        val onlyKokoro = { engine: String -> engine == KokoroDirectVoiceCatalog.ENGINE }
        assertEquals(setOf(siwis), ScreenReaderGrace.decide(setOf(bella, siwis), talkBack, onlyKokoro, noPocket, siwisCleared = true))
    }

    @Test
    fun `the voice languages and their Pocket engines`() {
        assertEquals("en", ScreenReaderGrace.languageOf(bella))
        assertEquals("fr", ScreenReaderGrace.languageOf(siwis))
        assertEquals("pt", ScreenReaderGrace.languageOf(dora))
        assertEquals("de", ScreenReaderGrace.languageOf(thorsten))
        assertNull(ScreenReaderGrace.languageOf(mary))
        assertEquals(PocketVoiceCatalog.ENGINE, ScreenReaderGrace.pocketEngineFor("en"))
        assertEquals(PocketLanguages.PORTUGUESE.engine, ScreenReaderGrace.pocketEngineFor("pt"))
        assertNull(ScreenReaderGrace.pocketEngineFor("zh"))
        // Pocket Hindi is hidden in 2.0.0 (#264): it doesn't count as having Pocket.
        assertNull(ScreenReaderGrace.pocketEngineFor("hi"))
    }

    @Test
    fun `the first start decides and stores, later starts drop voices nothing names`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertNull(ScreenReaderGrace.read(files))
        assertEquals(setOf(bella, leo), ScreenReaderGrace.updateAtStart(files, setOf(bella, leo, mary), { talkBack }).kept)
        assertEquals(setOf(bella, leo), ScreenReaderGrace.read(files))
        // The user switched one alias to Pocket: Leo goes.
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella, mary), { talkBack }).kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(mary), { talkBack }).kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
    }

    /** #342 (Max 2026-12-05): "keep the old engines until a replacement engine is installed, then delete". */
    @Test
    fun `a replacement Pocket for the kept voice's language ends it, for requests at once and at the next start`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella), { talkBack }).kept)
        assertTrue(ScreenReaderGrace.isKept(files, bella))
        // Another language's Pocket isn't Kitten's replacement.
        speakingPocket(files, PocketLanguages.ITALIAN.engine)
        assertTrue(ScreenReaderGrace.isKept(files, bella))
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella), { talkBack }).kept)
        // English Pocket is: Bella's requests speak her retirement now, the next start drops her.
        speakingPocket(files, PocketVoiceCatalog.ENGINE)
        assertFalse(ScreenReaderGrace.isKept(files, bella))
        assertTrue(isRetiredOnDisk(bella, files))
        assertEquals(RetiredKitten.retirements.getValue(bella).target, liveVoiceId(bella, files))
        val start = ScreenReaderGrace.updateAtStart(files, setOf(bella), { talkBack })
        assertEquals(ScreenReaderGrace.Start(emptySet(), emptyMap()), start)
        assertEquals(RetiredEngineFiles.ENGINES, RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(start.kept)))
    }

    /** #342: decided on every start while the engines are on disk, not once. */
    @Test
    fun `a screen reader turned on later keeps what is on disk, one turned off later ends nothing`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        var screenReader = false
        var asked = 0
        val on = { asked++; screenReader }
        // No screen reader: nothing kept (start-up deletes the files then).
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(bella), on).kept)
        // Still on disk (a start cut short before the deletion), with TalkBack on now: kept.
        screenReader = true
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella), on).kept)
        // TalkBack off again: Bella stays until her replacement is installed.
        screenReader = false
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella), on).kept)
        assertEquals(3, asked)
        // With no engine on disk the phone isn't asked at all.
        val gone = dir()
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(gone, setOf(bella), { error("asked") }).kept)
    }

    @Test
    fun `an unset default is 1_3's Bella while Kitten is on disk, else 2_0's own`() {
        val files = dir()
        assertNull(ScreenReaderGrace.defaultVoiceAtUpdate(null, files))
        assertEquals(mary, ScreenReaderGrace.defaultVoiceAtUpdate(mary, files))
        files.withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertEquals(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID, ScreenReaderGrace.defaultVoiceAtUpdate(null, files))
        assertEquals(leo, ScreenReaderGrace.defaultVoiceAtUpdate(leo, files))
    }

    @Test
    fun `system TTS's voice for each phone language counts, until a voice it prefers is installed`() {
        val siwisRow = KokoroDirectVoiceCatalog.voices.single { it.id == siwis }
        val bellaRow = KittenDirectVoiceCatalog.voices.single { it.id == bella }
        // English is the aliases' and the default's (systemVoices leaves it out).
        val locales = listOf(Locale.FRANCE, Locale.US, Locale.UK)
        assertEquals(setOf(siwis), ScreenReaderGrace.systemVoices(locales, listOf(siwisRow, bellaRow), siwisLanguages = emptySet()))
        val pocketFrench = PocketLanguages.FRENCH.voices.first()
        assertEquals(setOf(pocketFrench.id), ScreenReaderGrace.systemVoices(locales, listOf(siwisRow, bellaRow, pocketFrench), siwisLanguages = emptySet()))
        // A language Siwis can't read (#267: she reads Kokoro's languages) has no voice.
        assertEquals(emptySet<String>(), ScreenReaderGrace.systemVoices(listOf(Locale.KOREA), listOf(siwisRow, bellaRow), siwisLanguages = setOf("it")))
        // Siwis reading Italian counts once she is kept for an Italian voice (#267), never at the decision.
        assertEquals(emptySet<String>(), ScreenReaderGrace.systemVoices(listOf(Locale.ITALY), listOf(siwisRow, bellaRow), siwisLanguages = emptySet()))
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        assertEquals(setOf(siwis), ScreenReaderGrace.systemVoices(listOf(Locale.ITALY), listOf(siwisRow, bellaRow), siwisLanguages = setOf("it")))
    }

    @Test
    fun `at start-up, a kept-looking voice on disk is advertisable, a retired or missing one isn't`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        val rows = KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices.single { it.id == siwis }
        // Undecided: Kitten's engine is on disk, so all its voices; Kokoro's isn't.
        assertEquals(KittenDirectVoiceCatalog.voices.map { it.id }, ScreenReaderGrace.advertisableAtStart(rows, files).map { it.id })
        ScreenReaderGrace.write(files, setOf(bella))
        assertEquals(listOf(bella), ScreenReaderGrace.advertisableAtStart(rows, files).map { it.id })
    }

    /** A 1.3.x English Pocket download (before v35): no speaker projection, a voice encoder (#241). */
    private fun oldPocket(files: File): File =
        File(files, "engines/${PocketVoiceCatalog.ENGINE}").apply { mkdirs(); File(this, "mimi_encoder.onnx").writeText("x") }

    @Test
    fun `Bella counts as named while none of the user's voices can speak and Kitten is on disk`() {
        val kathleen = PocketVoiceCatalog.voiceId("kathleen")
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also(::oldPocket)
        assertEquals(setOf(mary, kathleen, bella), ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary, kathleen), files))
        // One voice that speaks (here a Kitten alias, kept-looking before the decision) and nothing is added.
        assertEquals(setOf(mary, leo), ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary, leo), files))
        // No Kitten on disk: no Bella to keep.
        val noKitten = dir().also(::oldPocket)
        assertEquals(setOf(mary), ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary), noKitten))
        // A Pocket that speaks: nothing new.
        val updated = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also { speakingPocket(it, PocketVoiceCatalog.ENGINE) }
        assertEquals(setOf(mary), ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary), updated))
    }

    @Test
    fun `a screen-reader user whose own voices can't speak keeps Bella until one does (302G)`() {
        // A 1.3.4 setup with a Pocket voice: Pocket's Alba (the stored default and the primary), an old download.
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also(::oldPocket)
        val start = { ScreenReaderGrace.updateAtStart(files, ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary), files), { talkBack }) }
        assertEquals(setOf(bella), start().kept)
        assertEquals(setOf(bella), start().kept)
        // Pocket updated: Alba speaks, nothing names Bella, the period is over.
        speakingPocket(files, PocketVoiceCatalog.ENGINE).also { File(it, "mimi_encoder.onnx").delete() }
        assertEquals(emptySet<String>(), start().kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
    }

    @Test
    fun `no screen reader, or a Pocket that speaks, keeps nothing new (302G)`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also(::oldPocket)
        val sighted = false
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary), files), { sighted }).kept)
        val updated = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also { speakingPocket(it, PocketVoiceCatalog.ENGINE) }
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(updated, ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(mary), updated), { talkBack }).kept)
    }

    /** A v35-style Pocket download of [engine]: the speaker projection, no encoder. */
    private fun speakingPocket(files: File, engine: String): File =
        File(files, "engines/$engine").apply { mkdirs(); File(this, PocketVoiceLatents.PROJECTION).writeText("x") }

    @Test
    fun `only a Pocket 2_0 can speak with counts as having Pocket`() {
        val files = dir()
        val pocket = File(files, "engines/${PocketVoiceCatalog.ENGINE}").apply { mkdirs() }
        // A 1.3.x download (before v35): no speaker projection, a voice encoder.
        File(pocket, "mimi_encoder.onnx").writeText("x")
        assertFalse(ScreenReaderGrace.pocketSpeaks(files, PocketVoiceCatalog.ENGINE))
        File(pocket, PocketVoiceLatents.PROJECTION).writeText("x")
        assertFalse(ScreenReaderGrace.pocketSpeaks(files, PocketVoiceCatalog.ENGINE))
        File(pocket, "mimi_encoder.onnx").delete()
        assertTrue(ScreenReaderGrace.pocketSpeaks(files, PocketVoiceCatalog.ENGINE))
        // So a Kitten user with only an old Pocket keeps Kitten at the update.
        val old = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, PocketVoiceCatalog.ENGINE)
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(old, setOf(bella), { talkBack }).kept)
        val updated = dir().withEngines(KittenDirectVoiceCatalog.ENGINE).also { speakingPocket(it, PocketVoiceCatalog.ENGINE) }
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(updated, setOf(bella), { talkBack }).kept)
    }

    /**
     * R4 Fa L3: a grace file that is there but can't be read used to read as
     * "decided, nothing kept", and start-up then deleted the engines. Now it
     * is undecided for a request, and the start-up step stops instead of
     * deciding again (which, with TalkBack off at this start, would end it).
     */
    @Test
    fun `an unreadable grace file keeps the voices speaking and stops the start-up step`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(bella))
        val state = File(files, ScreenReaderGrace.STATE_FILE)
        org.junit.Assume.assumeTrue("needs a file this user can't read", state.setReadable(false) && !state.canRead())
        try {
            assertNull(ScreenReaderGrace.read(files))
            assertTrue(ScreenReaderGrace.isKept(files, bella))
            val noScreenReader = false
            org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                ScreenReaderGrace.updateAtStart(files, setOf(bella), { noScreenReader })
            }
        } finally {
            state.setReadable(true)
        }
        assertEquals(setOf(bella), ScreenReaderGrace.read(files))
    }

    /** R4 C L1: the upgrade intro can open before start-up has decided; its note waits for the decision. */
    @Test
    fun `waiting for the decision returns once start-up has stored it`() = kotlinx.coroutines.test.runTest {
        val files = dir()
        val decision = async { ScreenReaderGrace.awaitDecision(files) }
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(decision.isCompleted)
        ScreenReaderGrace.write(files, setOf(bella))
        advanceTimeBy(300)
        runCurrent()
        assertEquals(setOf(bella), decision.await())
    }

    @Test
    fun `a fresh install decides no grace and never asks again`() {
        val files = dir()
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(mary), { talkBack }).kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
    }

    @Test
    fun `before the decision a voice whose engine is on disk counts as kept, after it only a kept one`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        assertTrue(ScreenReaderGrace.isKept(files, bella))
        assertFalse(ScreenReaderGrace.isKept(files, siwis))
        assertFalse(ScreenReaderGrace.isKept(files, mary))
        ScreenReaderGrace.write(files, setOf(leo))
        assertFalse(ScreenReaderGrace.isKept(files, bella))
        assertTrue(ScreenReaderGrace.isKept(files, leo))
    }

    @Test
    fun `a kept voice is not retired for its user, so it is spoken and advertised, and its engine's files stay`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(bella))
        assertEquals(bella, liveVoiceId(bella, files))
        assertFalse(isRetiredOnDisk(bella, files))
        // Kitten's other voices still retire.
        assertTrue(isRetiredOnDisk(leo, files))
        assertEquals(RetiredKitten.retirements.getValue(leo).target, liveVoiceId(leo, files))
        assertEquals(setOf(KittenDirectVoiceCatalog.ENGINE), ScreenReaderGrace.protectedEngines(setOf(bella)))
        assertFalse(KittenDirectVoiceCatalog.ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(setOf(bella))))
        assertTrue(RetiredKitten.MINI_ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(setOf(bella))))
        val row = VoiceMeta(id = bella, engine = KittenDirectVoiceCatalog.ENGINE, displayName = "Bella", languageCode = "en-US", sampleRate = 24_000, gender = "female")
        val advertised = MarmaladeTtsService.advertisableVoices(listOf(row), { true }, { emptySet() }, { emptySet() }) {
            isRetiredOnDisk(it, files)
        }
        assertEquals(listOf(row), advertised)
    }

    @Test
    fun `once the grace period is over Kitten retires like everyone's`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, emptySet())
        assertTrue(isRetiredOnDisk(bella, files))
        assertEquals(RetiredKitten.retirements.getValue(bella).target, liveVoiceId(bella, files))
        assertEquals(RetiredEngineFiles.ENGINES, RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(emptySet())))
    }

    // ---- #267: Kokoro speaks only as Siwis ----------------------------------

    @Test
    fun `every kept Kokoro voice is kept as Siwis, and what named it moves there`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)
        val start = ScreenReaderGrace.updateAtStart(files, setOf(bella, sara, dora, mary), { talkBack }, siwisCleared = true)
        assertEquals(setOf(bella, siwis), start.kept)
        assertEquals(mapOf(sara to siwis, dora to siwis), start.moves)
        assertEquals(setOf(bella, siwis), ScreenReaderGrace.read(files))
        // The next start: the aliases are on Siwis now; nothing moves, she stays.
        val next = ScreenReaderGrace.updateAtStart(files, setOf(bella, siwis, mary), { false }, siwisCleared = true)
        assertEquals(setOf(bella, siwis), next.kept)
        assertEquals(emptyMap<String, String>(), next.moves)
        // Switching the last alias on her to Pocket ends hers.
        assertEquals(setOf(bella), ScreenReaderGrace.updateAtStart(files, setOf(bella, mary), { talkBack }, siwisCleared = true).kept)
    }

    @Test
    fun `a Kokoro voice whose language has a Pocket moves to that Pocket, not to Siwis`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        speakingPocket(files, PocketLanguages.PORTUGUESE.engine)
        val start = ScreenReaderGrace.updateAtStart(files, setOf(sara, dora), { talkBack }, siwisCleared = true)
        assertEquals(setOf(siwis), start.kept)
        assertEquals(mapOf(sara to siwis), start.moves)
    }

    @Test
    fun `no screen reader keeps no Kokoro voice and moves nothing to Siwis`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val start = ScreenReaderGrace.updateAtStart(files, setOf(sara, siwis), { false })
        assertEquals(ScreenReaderGrace.Start(emptySet(), emptyMap()), start)
    }

    @Test
    fun `a state an earlier 2_0_0 build stored with another Kokoro voice moves to Siwis`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(sara))
        val start = ScreenReaderGrace.updateAtStart(files, setOf(sara, mary), { false }, siwisCleared = true)
        assertEquals(setOf(siwis), start.kept)
        assertEquals(mapOf(sara to siwis), start.moves)
    }

    @Test
    fun `Kokoro German's Thorsten stays Thorsten for a screen-reader user, with or without Kokoro`() {
        assertFalse(ScreenReaderGrace.KOKORO_GERMAN_MOVES_TO_SIWIS)
        assertEquals(thorsten, ScreenReaderGrace.graceVoiceFor(thorsten))
        // Kokoro German alone: Thorsten is kept (Max, 2026-11-27).
        val germanOnly = dir().withEngines(KokoroGermanVoiceCatalog.ENGINE)
        val alone = ScreenReaderGrace.updateAtStart(germanOnly, setOf(thorsten), { talkBack })
        assertEquals(setOf(thorsten), alone.kept)
        assertEquals(emptyMap<String, String>(), alone.moves)
        assertEquals(setOf(KokoroGermanVoiceCatalog.ENGINE), ScreenReaderGrace.protectedEngines(alone.kept))
        assertTrue(ScreenReaderGrace.isKept(germanOnly, thorsten))
        // Beside Kokoro he still stays himself, not Siwis.
        val both = dir().withEngines(KokoroGermanVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)
        val start = ScreenReaderGrace.updateAtStart(both, setOf(thorsten), { talkBack })
        assertEquals(setOf(thorsten), start.kept)
        assertEquals(emptyMap<String, String>(), start.moves)
        // No screen reader: no grace period, nothing kept.
        val noReader = dir().withEngines(KokoroGermanVoiceCatalog.ENGINE)
        val off = ScreenReaderGrace.updateAtStart(noReader, setOf(thorsten), { false })
        assertEquals(emptySet<String>(), off.kept)
    }

    @Test
    fun `no Kokoro voice but Siwis is ever kept, spoken or advertised`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        // Undecided: Siwis on disk counts, the others never.
        assertTrue(ScreenReaderGrace.isKept(files, siwis, siwisCleared = true))
        assertFalse(ScreenReaderGrace.isKept(files, sara, siwisCleared = true))
        assertEquals(siwis, liveVoiceId(sara, files, siwisCleared = true))
        ScreenReaderGrace.write(files, setOf(siwis, sara))
        assertFalse(ScreenReaderGrace.isKept(files, sara, siwisCleared = true))
        assertTrue(isRetiredOnDisk(sara, files, siwisCleared = true))
        assertFalse(isRetiredOnDisk(siwis, files, siwisCleared = true))
        // A client that saved another Kokoro voice is spoken as Siwis.
        assertEquals(siwis, liveVoiceId(KokoroDirectVoiceCatalog.voiceId("af_bella"), files, siwisCleared = true))
        assertEquals(siwis, liveVoiceId(sara, files, siwisCleared = true))
        ScreenReaderGrace.write(files, setOf(siwis))
        assertTrue(isRetiredOnDisk(sara, files, siwisCleared = true))
        // advertisableAtStart asks EngineRegistry, which registers Kokoro only while she is cleared.
        if (ScreenReaderGrace.SIWIS_CLEARED) {
            assertEquals(listOf(siwis), ScreenReaderGrace.advertisableAtStart(KokoroDirectVoiceCatalog.voices, files).map { it.id })
        }
        // Once she isn't kept, every Kokoro voice retires.
        ScreenReaderGrace.write(files, emptySet())
        assertTrue(isRetiredOnDisk(siwis, files, siwisCleared = true))
        assertEquals(RetiredKokoro.retirements.getValue(sara).target, liveVoiceId(sara, files, siwisCleared = true))
    }

    @Test
    fun `Siwis seeds her row only while she can be kept`() {
        val files = dir()
        assertFalse(ScreenReaderGrace.siwisMayBeKept(files, siwisCleared = true))
        files.withEngines(KokoroDirectVoiceCatalog.ENGINE)
        assertTrue(ScreenReaderGrace.siwisMayBeKept(files, siwisCleared = true))
        ScreenReaderGrace.write(files, setOf(siwis))
        assertTrue(ScreenReaderGrace.siwisMayBeKept(files, siwisCleared = true))
        ScreenReaderGrace.write(files, setOf(bella))
        assertFalse(ScreenReaderGrace.siwisMayBeKept(files, siwisCleared = true))
    }

    @Test
    fun `Siwis reads Kokoro's languages with its phonemizer, French and the rest as French`() {
        assertEquals("en-us", ScreenReaderGrace.siwisPhonemization("en"))
        assertEquals("it", ScreenReaderGrace.siwisPhonemization("it"))
        assertEquals("pt-br", ScreenReaderGrace.siwisPhonemization("pt"))
        assertEquals("es", ScreenReaderGrace.siwisPhonemization("es"))
        assertEquals("de", ScreenReaderGrace.siwisPhonemization("de"))
        assertEquals("ja", ScreenReaderGrace.siwisPhonemization("ja"))
        assertNull(ScreenReaderGrace.siwisPhonemization("fr"))
        assertNull(ScreenReaderGrace.siwisPhonemization("nl"))
        // Hidden in 2.0.0 (#264).
        assertNull(ScreenReaderGrace.siwisPhonemization("hi"))
        assertNull(ScreenReaderGrace.siwisPhonemization("zh"))
    }

    @Test
    fun `system TTS offers Siwis for each language she reads, after any voice of that language`() {
        // Production entry points (localeDefaultVoice, availability) read the switch itself.
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val siwisRow = KokoroDirectVoiceCatalog.voices.single { it.id == siwis }
        val bellaRow = KittenDirectVoiceCatalog.voices.single { it.id == bella }
        val tags = ScreenReaderGrace.languagesOf(siwisRow)
        assertEquals("fr-FR", tags.first())
        assertTrue(tags.containsAll(listOf("en-US", "it-IT", "pt-BR", "es-ES", "de-DE", "ja-JP")))
        assertFalse("hi-IN" in tags || "zh-CN" in tags)
        assertEquals(listOf("en-US"), ScreenReaderGrace.languagesOf(bellaRow))
        val italian = TtsLocales.availability("ita", "ITA", listOf(siwisRow).flatMap(ScreenReaderGrace::languagesOf))
        assertEquals(android.speech.tts.TextToSpeech.LANG_COUNTRY_AVAILABLE, italian)
        assertEquals(
            android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED,
            TtsLocales.availability("kor", null, listOf(siwisRow).flatMap(ScreenReaderGrace::languagesOf)),
        )
        // Italian and English: Siwis when nothing else speaks them; English prefers Kitten's Bella.
        assertEquals(siwis, MarmaladeTtsService.localeDefaultVoice("ita", "ITA", listOf(siwisRow))?.id)
        assertEquals(siwis, MarmaladeTtsService.localeDefaultVoice("eng", "USA", listOf(siwisRow))?.id)
        assertEquals(bella, MarmaladeTtsService.localeDefaultVoice("eng", "USA", listOf(siwisRow, bellaRow))?.id)
        assertEquals(siwis, MarmaladeTtsService.englishDefaultVoiceId(null, "USA", listOf(siwisRow)))
        val pocketItalian = PocketLanguages.ITALIAN.voices.first()
        assertEquals(pocketItalian.id, MarmaladeTtsService.localeDefaultVoice("ita", "ITA", listOf(siwisRow, pocketItalian))?.id)
        assertNull(ScreenReaderGrace.siwisFor("kor", listOf(siwisRow)))
        assertNull(ScreenReaderGrace.siwisFor("ita", listOf(bellaRow)))
    }

    @Test
    fun `an Italian phone's Kokoro Sara is kept as Siwis, and a second phone language nothing spoke keeps nothing`() {
        // advertisableAtStart and systemVoices read the switch through EngineRegistry and localeDefaultVoice.
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val rows = KokoroDirectVoiceCatalog.voices
        // Undecided: 1.3.x's Kokoro voices are all advertisable for the decision.
        val before = ScreenReaderGrace.advertisableAtStart(rows, files, siwisCleared = true)
        assertTrue(before.any { it.id == sara } && before.any { it.id == siwis })
        // A Korean second language: no Kokoro voice spoke it in 1.3.x.
        assertEquals(emptySet<String>(), ScreenReaderGrace.systemVoices(listOf(Locale.US, Locale.KOREA), before, siwisLanguages = emptySet()))
        val italian = ScreenReaderGrace.systemVoices(listOf(Locale.ITALY), before, siwisLanguages = emptySet())
        assertEquals(setOf(sara), italian)
        assertEquals(setOf(siwis), ScreenReaderGrace.updateAtStart(files, italian, { talkBack }, siwisCleared = true).kept)
        // The next start: only Siwis is advertisable, and she answers for Italian.
        val after = ScreenReaderGrace.advertisableAtStart(rows, files, siwisCleared = true)
        assertEquals(listOf(siwis), after.map { it.id })
        val next = ScreenReaderGrace.systemVoices(listOf(Locale.ITALY), after, ScreenReaderGrace.siwisLanguagesKept(files))
        assertEquals(setOf(siwis), ScreenReaderGrace.updateAtStart(files, next, { false }).kept)
    }

    @Test
    fun `Siwis kept for an Italian alias ends when the alias leaves her, whatever other language the phone has`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val rows = KokoroDirectVoiceCatalog.voices
        assertEquals(setOf(siwis), ScreenReaderGrace.updateAtStart(files, setOf(sara), { talkBack }, siwisCleared = true).kept)
        assertEquals(setOf("it"), ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true))
        // A Spanish second language: she reads it, but no Kokoro voice of hers was Spanish.
        val spanish = ScreenReaderGrace.systemVoices(
            listOf(Locale("es", "ES")),
            ScreenReaderGrace.advertisableAtStart(rows, files, siwisCleared = true),
            ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true),
        )
        assertEquals(emptySet<String>(), spanish)
        assertEquals(setOf(siwis), ScreenReaderGrace.updateAtStart(files, setOf(siwis), { false }, siwisCleared = true).kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(files, setOf(mary) + spanish, { false }, siwisCleared = true).kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true))
    }

    /**
     * #365: a Hindi Kokoro voice kept as Siwis stores "hi" with her languages,
     * but Hindi is hidden ([HiddenLanguages]): she answers for Italian, so the
     * app makes an alias for that, and none for Hindi.
     */
    @Test
    fun `Siwis's open languages never include a hidden one`() {
        assumeTrue("hi" in HiddenLanguages.CODES)
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val hindi = KokoroDirectVoiceCatalog.voiceId("hf_alpha")
        assertEquals(setOf(siwis), ScreenReaderGrace.updateAtStart(files, setOf(sara, hindi), { talkBack }, siwisCleared = true).kept)
        assertEquals(setOf("it", "hi"), ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true))
        assertEquals(listOf("it"), ScreenReaderGrace.siwisOpenLanguages(files, siwisCleared = true))
    }

    @Test
    fun `a saved Kokoro voice whose Pocket is installed speaks that Pocket, not Siwis`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(siwis))
        assertEquals(siwis, liveVoiceId(dora, files, siwisCleared = true))
        speakingPocket(files, PocketLanguages.PORTUGUESE.engine)
        assertEquals(RetiredKokoro.retirements.getValue(dora).target, liveVoiceId(dora, files, siwisCleared = true))
        assertEquals(siwis, liveVoiceId(sara, files, siwisCleared = true))
    }

    @Test
    fun `a later start still moves an alias left on another Kokoro voice, unless its Pocket speaks`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        // A start cut short after storing Siwis, before moving the aliases.
        ScreenReaderGrace.write(files, setOf(siwis))
        speakingPocket(files, PocketLanguages.PORTUGUESE.engine)
        val start = ScreenReaderGrace.updateAtStart(files, setOf(sara, dora), { false }, siwisCleared = true)
        assertEquals(setOf(siwis), start.kept)
        assertEquals(mapOf(sara to siwis), start.moves)
    }

    @Test
    fun `Siwis's row is seeded for a state an earlier 2_0_0 build stored with another Kokoro voice`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(sara))
        assertTrue(ScreenReaderGrace.siwisMayBeKept(files, siwisCleared = true))
    }

    // ---- #279: a second phone language 1.3.4's Kokoro spoke ---------------

    private val alpha = KokoroDirectVoiceCatalog.voiceId("jf_alpha")
    private val heart = KokoroDirectVoiceCatalog.voiceId("af_heart")
    private val sky = KokoroDirectVoiceCatalog.voiceId("af_sky")
    private val rosie = KittenDirectVoiceCatalog.voiceId("Rosie")

    /**
     * A 1.3.4 install's voice table: Kitten's voices and every Kokoro speaker
     * but af_sky, the one Kokoro voice 1.3.x had retired (2.0.0's catalog
     * retires more, #171, so its rows are built from the keys here).
     */
    private fun voiceTable134(): List<VoiceMeta> = KittenDirectVoiceCatalog.voices +
        listOf("af_heart", "af_bella", "ef_dora", "ff_siwis", "if_sara", "jf_alpha", "jf_nezumi", "jm_kumo", "pf_dora").map { key ->
            VoiceMeta(
                id = KokoroDirectVoiceCatalog.voiceId(key),
                engine = KokoroDirectVoiceCatalog.ENGINE,
                displayName = KokoroDirectVoiceCatalog.prettyName(key),
                languageCode = KokoroDirectVoiceCatalog.languageFor(key)!!,
                sampleRate = 24_000,
                gender = KokoroDirectVoiceCatalog.genderFor(key),
                sortOrder = KokoroDirectVoiceCatalog.speakerIdFor(key),
            )
        }

    /** What start-up passes [ScreenReaderGrace.updateAtStart] as referenced, for a phone with [locales]. */
    private fun referencedAtStart(files: File, aliases: Set<String>, locales: List<Locale>, rows: List<VoiceMeta>): Set<String> =
        aliases + ScreenReaderGrace.systemVoices(
            locales,
            ScreenReaderGrace.advertisableAtStart(rows, files, siwisCleared = true),
            ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true),
        )

    @Test
    fun `af_sky, the one Kokoro voice 1_3_x had retired, is no system voice at the decision, Japanese Alpha is`() {
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val skyRow = KokoroDirectVoiceCatalog.voices.first().copy(id = sky, languageCode = "en-US")
        val before = ScreenReaderGrace.advertisableAtStart(voiceTable134() + skyRow, files, siwisCleared = true).map { it.id }
        assertFalse(sky in before)
        assertTrue(alpha in before)
    }

    @Test
    fun `an en-US and ja-JP phone keeps the Japanese voice 1_3_4's system TTS spoke, as Siwis for Japanese`() {
        // The upgrade recording's 6a (#279): aliases on Kitten's Rosie and
        // Kokoro's Heart, phone languages en-US then ja-JP. 1.3.4 answered a
        // ja-JP request with Kokoro's Alpha (localeDefaultVoice: the first
        // ja-JP voice), so the decision counts her for Japanese.
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)
        val referenced = referencedAtStart(files, setOf(rosie, heart, bella), listOf(Locale.US, Locale.JAPAN), voiceTable134())
        assertTrue(alpha in referenced)
        assertEquals(setOf(rosie, heart, bella, alpha), ScreenReaderGrace.decide(referenced, talkBack, allOnDisk, noPocket, siwisCleared = true))
        val start = ScreenReaderGrace.updateAtStart(files, referenced, { talkBack }, siwisCleared = true)
        assertEquals(setOf(rosie, bella, siwis), start.kept)
        assertEquals(setOf("en", "ja"), ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true))
    }

    @Test
    fun `a Kitten user whose Kokoro only spoke Japanese keeps Kokoro, as Siwis, for Japanese`() {
        // Before #279 the decision missed Alpha, kept only Kitten, and the
        // next start deleted Kokoro: Japanese went silent at the update.
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)
        val referenced = referencedAtStart(files, setOf(rosie), listOf(Locale.US, Locale.JAPAN), voiceTable134())
        assertEquals(setOf(rosie, siwis), ScreenReaderGrace.updateAtStart(files, referenced, { talkBack }, siwisCleared = true).kept)
        assertEquals(setOf("ja"), ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = true))
        assertTrue(KokoroDirectVoiceCatalog.ENGINE in ScreenReaderGrace.protectedEngines(ScreenReaderGrace.read(files)!!))
        // The next start: Siwis still answers for Japanese, so she stays.
        val next = referencedAtStart(files, setOf(rosie), listOf(Locale.US, Locale.JAPAN), voiceTable134())
        assertEquals(setOf(rosie, siwis), next)
        assertEquals(setOf(rosie, siwis), ScreenReaderGrace.updateAtStart(files, next, { false }, siwisCleared = true).kept)
    }

    @Test
    fun `a Japanese Pocket that speaks moves the Japanese voice at the update instead`() {
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)
        speakingPocket(files, PocketLanguages.JAPANESE.engine)
        val referenced = referencedAtStart(files, setOf(rosie), listOf(Locale.US, Locale.JAPAN), voiceTable134())
        assertEquals(setOf(rosie), ScreenReaderGrace.updateAtStart(files, referenced, { talkBack }, siwisCleared = true).kept)
    }

    /**
     * #342: Siwis stood in for the Kokoro voices of the languages she
     * replaced; her replacement is their Pocket. #359: the alias on her goes
     * where its own voice retires (Italian Pocket's first woman), not by her
     * own retirement to French.
     */
    @Test
    fun `Siwis kept for an Italian alias ends once Italian Pocket speaks, and the alias moves on to it`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val start = ScreenReaderGrace.updateAtStart(files, setOf(sara), { talkBack }, siwisCleared = true)
        assertEquals(setOf(siwis), start.kept)
        ScreenReaderGrace.recordSiwisOrigins(files, mapOf("a1" to sara), defaultVoice = null, start.moves)
        assertEquals(mapOf("a1" to sara), ScreenReaderGrace.siwisOrigins(files))
        // French Pocket is no replacement for her Italian.
        speakingPocket(files, PocketLanguages.FRENCH.engine)
        assertTrue(ScreenReaderGrace.isKept(files, siwis, siwisCleared = true))
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisStandInEnds(files, setOf("a1"), siwisCleared = true))
        assertEquals(setOf(siwis), ScreenReaderGrace.updateAtStart(files, setOf(siwis), { talkBack }, siwisCleared = true).kept)
        speakingPocket(files, PocketLanguages.ITALIAN.engine)
        assertFalse(ScreenReaderGrace.isKept(files, siwis, siwisCleared = true))
        val italianWoman = PocketLanguages.ITALIAN.voiceId(PocketLanguages.fallbackKeysFor(PocketLanguages.ITALIAN.engine, "female").first())
        assertEquals(mapOf("a1" to italianWoman), ScreenReaderGrace.siwisStandInEnds(files, setOf("a1"), siwisCleared = true))
        // An alias no longer on her isn't moved.
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisStandInEnds(files, emptySet(), siwisCleared = true))
        assertEquals(
            ScreenReaderGrace.Start(emptySet(), emptyMap()),
            ScreenReaderGrace.updateAtStart(files, setOf(siwis), { talkBack }, siwisCleared = true),
        )
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
    }

    /** #359: a hidden language's retirement is held (#264), so its alias goes back to the Kokoro voice it had, as a non-grace user's stays. */
    @Test
    fun `a Hindi alias on Siwis goes back to its own Kokoro voice once she is kept no more`() {
        val files = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        val hindi = KokoroDirectVoiceCatalog.voiceId("hf_alpha")
        val start = ScreenReaderGrace.updateAtStart(files, setOf(hindi), { talkBack }, siwisCleared = true)
        assertEquals(setOf(siwis), start.kept)
        ScreenReaderGrace.recordSiwisOrigins(files, mapOf("a1" to hindi), defaultVoice = null, start.moves)
        assertEquals(emptyMap<String, String>(), ScreenReaderGrace.siwisStandInEnds(files, setOf("a1"), siwisCleared = true))
        assertEquals(mapOf("a1" to hindi), ScreenReaderGrace.siwisStandInEnds(files, setOf("a1"), siwisCleared = false))
    }

    // ---- #272: Siwis held (SIWIS_CLEARED = false) --------------------------

    @Test
    fun `with Siwis held, Kokoro takes no part and no Kokoro voice is kept, moved or spoken`() {
        assertEquals(ScreenReaderGrace.enginesFor(ScreenReaderGrace.SIWIS_CLEARED), ScreenReaderGrace.ENGINES)
        assertTrue(KokoroDirectVoiceCatalog.ENGINE in ScreenReaderGrace.enginesFor(siwisCleared = true))
        assertEquals(
            listOf(KittenDirectVoiceCatalog.ENGINE, KokoroGermanVoiceCatalog.ENGINE),
            ScreenReaderGrace.enginesFor(siwisCleared = false),
        )
        assertEquals(sara, ScreenReaderGrace.graceVoiceFor(sara, siwisCleared = false))
        assertFalse(ScreenReaderGrace.isGraceEngineVoice(siwis, siwisCleared = false))
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE, KokoroGermanVoiceCatalog.ENGINE)
        // Undecided: Siwis on disk doesn't count, she isn't advertised, and her row isn't seeded.
        assertFalse(ScreenReaderGrace.isKept(files, siwis, siwisCleared = false))
        assertFalse(ScreenReaderGrace.siwisMayBeKept(files, siwisCleared = false))
        assertEquals(emptyList<String>(), ScreenReaderGrace.advertisableAtStart(KokoroDirectVoiceCatalog.voices, files, siwisCleared = false).map { it.id })
        // The decision keeps Kitten and Thorsten only; nothing moves to Siwis.
        val start = ScreenReaderGrace.updateAtStart(files, setOf(bella, sara, siwis, thorsten, mary), { talkBack }, siwisCleared = false)
        assertEquals(setOf(bella, thorsten), start.kept)
        assertEquals(emptyMap<String, String>(), start.moves)
        assertEquals(setOf(bella, thorsten), ScreenReaderGrace.read(files))
        assertFalse(File(files, ScreenReaderGrace.SIWIS_LANGUAGES_FILE).exists())
        // Kokoro's voices retire as everyone's; its files go, Kokoro German's and Kitten's stay.
        assertTrue(isRetiredOnDisk(siwis, files, siwisCleared = false))
        assertEquals(RetiredKokoro.retirements.getValue(sara).target, liveVoiceId(sara, files, siwisCleared = false))
        val deletable = RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(start.kept))
        assertTrue(KokoroDirectVoiceCatalog.ENGINE in deletable)
        assertFalse(KokoroGermanVoiceCatalog.ENGINE in deletable || KittenDirectVoiceCatalog.ENGINE in deletable)
        // System TTS never offers her.
        val siwisRow = KokoroDirectVoiceCatalog.voices.single { it.id == siwis }
        assertNull(ScreenReaderGrace.siwisFor("ita", listOf(siwisRow), siwisCleared = false))
        assertEquals(listOf("fr-FR"), ScreenReaderGrace.languagesOf(siwisRow, siwisCleared = false))
        assertEquals(emptySet<String>(), ScreenReaderGrace.siwisLanguagesKept(files, siwisCleared = false))
    }

    @Test
    fun `with Siwis held, Thorsten stays Thorsten even if Kokoro German were to move to her`() {
        assertEquals(siwis, ScreenReaderGrace.graceVoiceFor(thorsten, siwisCleared = true, kokoroGermanMovesToSiwis = true))
        assertEquals(thorsten, ScreenReaderGrace.graceVoiceFor(thorsten, siwisCleared = false, kokoroGermanMovesToSiwis = true))
        assertEquals(thorsten, ScreenReaderGrace.graceVoiceFor(thorsten, siwisCleared = false, kokoroGermanMovesToSiwis = false))
        val germanOnly = dir().withEngines(KokoroGermanVoiceCatalog.ENGINE)
        assertEquals(setOf(thorsten), ScreenReaderGrace.decide(setOf(thorsten), talkBack, { it == KokoroGermanVoiceCatalog.ENGINE }, noPocket, siwisCleared = false))
        val start = ScreenReaderGrace.updateAtStart(germanOnly, setOf(thorsten), { talkBack }, siwisCleared = false)
        assertEquals(ScreenReaderGrace.Start(setOf(thorsten), emptyMap()), start)
        assertTrue(ScreenReaderGrace.isKept(germanOnly, thorsten, siwisCleared = false))
        assertEquals(thorsten, liveVoiceId(thorsten, germanOnly, siwisCleared = false))
    }

    @Test
    fun `a device that kept Siwis under a cleared build drops her once she is held, and what named her retires as everyone's`() {
        val files = dir().withEngines(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)
        // The cleared build (an RC): Sara kept as Siwis, the alias moved onto her.
        assertEquals(setOf(bella, siwis), ScreenReaderGrace.updateAtStart(files, setOf(bella, sara), { talkBack }, siwisCleared = true).kept)
        assertTrue(File(files, ScreenReaderGrace.SIWIS_LANGUAGES_FILE).exists())
        ScreenReaderGrace.recordSiwisOrigins(files, mapOf("a1" to sara), defaultVoice = null, mapOf(sara to siwis))
        // The held build's first start, TalkBack off: Siwis drops; Bella stays.
        val next = ScreenReaderGrace.updateAtStart(files, setOf(bella, siwis), { false }, siwisCleared = false)
        // The alias recorded on her goes where Sara retires for everyone (#359), installed or not.
        assertEquals(mapOf("a1" to RetiredKokoro.retirements.getValue(sara).target), ScreenReaderGrace.siwisStandInEnds(files, setOf("a1"), siwisCleared = false))
        assertEquals(ScreenReaderGrace.Start(setOf(bella), emptyMap()), next)
        assertEquals(setOf(bella), ScreenReaderGrace.read(files))
        assertFalse(File(files, ScreenReaderGrace.SIWIS_LANGUAGES_FILE).exists())
        // Anything else naming her retires as for any Kokoro user: to French's first woman, since
        // Pocket French's Siwis is withheld (#274), never onto Pocket's Siwis.
        assertTrue(siwis in movableRetirements)
        assertEquals(PocketLanguages.FRENCH.voiceId(PocketLanguages.fallbackKeysFor(PocketLanguages.FRENCH.engine, "female").first()),
            RetiredKokoro.retirements.getValue(siwis).target)
        assertFalse(RetiredKokoro.retirements.getValue(siwis).target == PocketLanguages.FRENCH.voiceId("siwis"))
        assertFalse(ScreenReaderGrace.isKept(files, siwis, siwisCleared = false))
        assertTrue(isRetiredOnDisk(siwis, files, siwisCleared = false))
        assertEquals(RetiredKokoro.retirements.getValue(siwis).target, liveVoiceId(siwis, files, siwisCleared = false))
        assertEquals(RetiredKokoro.retirements.getValue(sara).target, liveVoiceId(sara, files, siwisCleared = false))
        assertTrue(KokoroDirectVoiceCatalog.ENGINE in RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(next.kept)))
        // Siwis alone: the grace period ends (espeak-ng's data goes, the install-Pocket notice counts).
        val siwisOnly = dir().withEngines(KokoroDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(siwisOnly, setOf(siwis))
        assertEquals(emptySet<String>(), ScreenReaderGrace.updateAtStart(siwisOnly, setOf(siwis), { false }, siwisCleared = false).kept)
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(siwisOnly))
    }
}
