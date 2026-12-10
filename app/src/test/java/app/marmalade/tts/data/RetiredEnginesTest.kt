package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Issue #13 "E": what pointed at a retired debug engine moves to its
 * replacement; issues #19 and #2: likewise for a retired voice. #209 and
 * #235: Kokoro's and Kitten's voices move to other engines.
 */
class RetiredEnginesTest {

    private val retired = mapOf("kokoro-stream-dev" to "kokoro-direct-v1_0")

    @Test
    fun `the Kokoro stream prototype retires onto Kokoro's ids, which retire onward`() {
        assertEquals("kokoro-stream-dev", RetiredKokoro.STREAM_DEV_ENGINE)
        assertTrue("${RetiredKokoro.ENGINE}:af_heart" in allRetirements)
        assertFalse(RetiredKokoro.STREAM_DEV_ENGINE in app.marmalade.tts.engine.EngineRegistry.ENGINE_NAMES)
    }

    private fun alias(id: String, voiceId: String) = VoiceAlias(
        id = id,
        name = id,
        engine = voiceId.substringBefore(':'),
        voiceId = voiceId,
        speed = 1.0f,
        effectPreset = "none",
        createdAt = 0L,
        fallbackAliasId = "other",
    )

    private fun voice(id: String) = VoiceMeta(
        id = id,
        engine = id.substringBefore(':'),
        displayName = id,
        languageCode = "en-US",
        sampleRate = 24_000,
        gender = null,
    )

    /** In-memory voice rows; [deleteByEngine]/[deleteById] are all the migrations write. */
    private class MemoryVoiceDao(initial: List<VoiceMeta>) : VoiceMetaDao {
        val rows = MutableStateFlow(initial)
        override fun getAll() = rows
        override fun getByEngine(engine: String) = rows.map { list -> list.filter { it.engine == engine } }
        override suspend fun findById(id: String) = rows.value.firstOrNull { it.id == id }
        override suspend fun count() = rows.value.size
        override suspend fun upsert(voice: VoiceMeta) = upsertAll(listOf(voice))
        override suspend fun upsertAll(voices: List<VoiceMeta>) {
            rows.value = rows.value.filterNot { old -> voices.any { it.id == old.id } } + voices
        }
        override suspend fun deleteByEngine(engine: String) {
            rows.value = rows.value.filterNot { it.engine == engine }
        }
        override suspend fun deleteById(id: String) {
            rows.value = rows.value.filterNot { it.id == id }
        }
    }

    @Test
    fun `a voice id on a retired engine keeps its key on the replacement`() {
        assertEquals("kokoro-direct-v1_0:af_heart", retiredVoiceReplacement("kokoro-stream-dev:af_heart", retired))
        assertEquals("kokoro-direct-v1_0:am_michael", retiredVoiceReplacement("kokoro-stream-dev:am_michael", retired))
    }

    @Test
    fun `ids on other engines, look-alike prefixes and bare names are left alone`() {
        assertNull(retiredVoiceReplacement("kokoro-direct-v1_0:af_heart", retired))
        assertNull(retiredVoiceReplacement("kokoro-stream-dev-2:af_heart", retired))
        assertNull(retiredVoiceReplacement("kokoro-stream-dev", retired))
        assertNull(retiredVoiceReplacement("", retired))
        assertNull(retiredVoiceReplacement("kokoro-stream-dev:af_heart", emptyMap()))
    }

    @Test
    fun `migration re-points aliases and the default voice and drops the retired rows, idempotently`() = runTest {
        val aliases = FakeAliasDao(
            listOf(
                alias("primary", "kokoro-stream-dev:af_heart"),
                alias("michael", "kokoro-stream-dev:am_michael"),
                alias("javert", PocketVoiceCatalog.voiceId("javert")),
            ),
        )
        val voices = MemoryVoiceDao(
            listOf(voice("kokoro-stream-dev:af_heart"), voice("kokoro-direct-v1_0:af_heart")),
        )
        val settings = FakeSettings("kokoro-stream-dev:af_heart")

        repeat(2) { migrateRetiredEngines(retired, aliases, voices, settings) }

        assertEquals(
            mapOf(
                "primary" to "kokoro-direct-v1_0:af_heart",
                "michael" to "kokoro-direct-v1_0:am_michael",
                "javert" to PocketVoiceCatalog.voiceId("javert"),
            ),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        assertEquals(
            mapOf("primary" to "kokoro-direct-v1_0", "michael" to "kokoro-direct-v1_0", "javert" to PocketVoiceCatalog.ENGINE),
            aliases.getAll().first().associate { it.id to it.engine },
        )
        // Everything else about an alias stays.
        assertEquals("other", aliases.getAll().first().first { it.id == "primary" }.fallbackAliasId)
        assertEquals("kokoro-direct-v1_0:af_heart", settings.defaultVoiceId.first())
        assertEquals(listOf("kokoro-direct-v1_0:af_heart"), voices.rows.value.map { it.id })
    }

    @Test
    fun `an empty retirement map touches nothing`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", "kokoro-stream-dev:af_heart")))
        val voices = MemoryVoiceDao(listOf(voice("kokoro-stream-dev:af_heart")))
        val settings = FakeSettings("kokoro-stream-dev:af_heart")
        migrateRetiredEngines(emptyMap(), aliases, voices, settings)
        assertEquals("kokoro-stream-dev:af_heart", aliases.getAll().first().single().voiceId)
        assertEquals("kokoro-stream-dev:af_heart", settings.defaultVoiceId.first())
        assertEquals(1, voices.rows.value.size)
    }

    // -- Retired voices (issue #19: Pocket's `marius` → `alba`) ------------

    private val marius = PocketVoiceCatalog.voiceId("marius")
    private val alba = PocketVoiceCatalog.voiceId("alba")

    @Test
    fun `voice migration moves aliases and the default voice and drops the retired row, idempotently`() = runTest {
        val aliases = FakeAliasDao(
            listOf(
                alias("primary", marius),
                alias("javert", PocketVoiceCatalog.voiceId("javert")),
                alias("german", PocketLanguages.GERMAN.voiceId("thorsten")),
            ),
        )
        val voices = MemoryVoiceDao(listOf(voice(marius), voice(alba)))
        val settings = FakeSettings(marius)

        repeat(2) { migrateRetiredVoices(PocketVoiceCatalog.retiredVoices, aliases, voices, settings) }

        assertEquals(
            mapOf(
                "primary" to alba,
                "javert" to PocketVoiceCatalog.voiceId("javert"),
                "german" to PocketLanguages.GERMAN.voiceId("thorsten"),
            ),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        // The alias keeps its id, engine and everything else.
        val primary = aliases.getAll().first().single { it.id == "primary" }
        assertEquals(PocketVoiceCatalog.ENGINE, primary.engine)
        assertEquals("other", primary.fallbackAliasId)
        assertEquals(alba, settings.defaultVoiceId.first())
        assertEquals(listOf(alba), voices.rows.value.map { it.id })
    }

    @Test
    fun `voice migration leaves a default voice on another voice alone`() = runTest {
        val settings = FakeSettings(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        migrateRetiredVoices(PocketVoiceCatalog.retiredVoices, FakeAliasDao(), MemoryVoiceDao(emptyList()), settings)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, settings.defaultVoiceId.first())
    }

    // -- Shared voices that leave the library (#175) ---------------------------

    @Test
    fun `the reseed drops rows of Pocket voices no longer offered, keeping retired ids and other engines`() = runTest {
        val en = PocketVoiceCatalog.ENGINE
        val ja = PocketLanguages.JAPANESE.engine
        val ids = listOf(
            "$en:kathleen", "$en:withdrawn", "$en:azelma",
            "$ja:kurage", "$ja:rita", "$ja:withdrawn", VitsVoiceCatalog.voiceId("withdrawn"),
        )
        val voices = MemoryVoiceDao(ids.map(::voice))
        repeat(2) { pruneWithdrawnPocketVoices(voices) }
        assertEquals(ids - "$en:withdrawn" - "$ja:withdrawn", voices.rows.value.map { it.id })
    }

    @Test
    fun `aliases on a voice that left the library move to its replacement on each engine`() = runTest {
        val es = PocketLanguages.SPANISH.engine
        val ja = PocketLanguages.JAPANESE.engine
        val retired = SharedVoices.retirementsFor(mapOf("withdrawn" to "zerocool"))
        val aliases = FakeAliasDao(listOf(alias("es", "$es:withdrawn"), alias("ja", "$ja:withdrawn")))
        val voices = MemoryVoiceDao(listOf(voice("$es:withdrawn"), voice("$es:zerocool")))
        val settings = FakeSettings("$ja:withdrawn")
        migrateRetiredVoices(retired, aliases, voices, settings)
        // Javier where Spanish Pocket offers him; where it doesn't (#259), Japanese's first man, else its default.
        assertEquals(mapOf("es" to "$es:zerocool", "ja" to "$ja:mahiro"), aliases.getAll().first().associate { it.id to it.voiceId })
        assertEquals("$ja:mahiro", settings.defaultVoiceId.first())
        assertEquals(listOf("$es:zerocool"), voices.rows.value.map { it.id })
    }

    @Test
    fun `an English Pocket alias on Rita moves to Kathleen, and her row goes (#259)`() = runTest {
        val rita = PocketVoiceCatalog.voiceId("rita")
        // a2, on a Spanish voice, stays (Spanish Rita until #385 held her).
        val aliases = FakeAliasDao(listOf(alias("a1", rita).copy(name = "Rita"), alias("a2", PocketLanguages.SPANISH.voiceId("chujus"))))
        val voices = MemoryVoiceDao(listOf(voice(rita), voice(pocketKathleen)))
        val settings = FakeSettings(rita)
        // What start-up runs: the reseed's prune keeps the retired row for the migration to delete.
        pruneWithdrawnPocketVoices(voices)
        assertEquals(listOf(rita, pocketKathleen), voices.rows.value.map { it.id })
        repeat(2) { migrateRetiredVoices(resolveRetirements(allRetirements) { true }, aliases, voices, settings) }
        assertEquals(
            mapOf("a1" to pocketKathleen, "a2" to PocketLanguages.SPANISH.voiceId("chujus")),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        assertEquals(pocketKathleen, settings.defaultVoiceId.first())
        assertEquals(listOf(pocketKathleen), voices.rows.value.map { it.id })
        assertEquals(
            listOf(RetiredVoiceMove("Rita", rita, pocketKathleen), RetiredVoiceMove(null, rita, pocketKathleen)),
            settings.retiredVoiceMoves.first(),
        )
        // System TTS and the in-app resolver speak a request for her as Kathleen too.
        assertEquals(pocketKathleen, allRetiredVoices[rita])
    }

    @Test
    fun `the removed Pocket developer twin moves onto English Pocket and its download goes (#241)`() = runTest {
        val twin = RetiredPocketDev.ENGINE
        val aliases = FakeAliasDao(listOf(alias("clean", "$twin:ramone"), alias("vctk", "$twin:eponine")))
        val voices = MemoryVoiceDao(listOf(voice("$twin:ramone"), voice(PocketVoiceCatalog.voiceId("ramone"))))
        val settings = FakeSettings("$twin:alba")
        // What start-up runs: the engine move, then the voice retirements.
        migrateRetiredEngines(mapOf(twin to PocketVoiceCatalog.ENGINE), aliases, voices, settings)
        migrateRetiredVoices(allRetiredVoices, aliases, voices, settings)
        assertEquals(
            mapOf("clean" to PocketVoiceCatalog.voiceId("ramone"), "vctk" to PocketVoiceCatalog.voiceId("kathleen")),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        assertEquals(PocketVoiceCatalog.voiceId("alba"), settings.defaultVoiceId.first())
        assertEquals(listOf(PocketVoiceCatalog.voiceId("ramone")), voices.rows.value.map { it.id })
        assertTrue(twin in RetiredEngineFiles.ENGINES)
    }

    @Test
    fun `aliases on the voices held out of 2_0_0 move to their engine's first voice of that gender (#385)`() = runTest {
        val en = PocketVoiceCatalog.ENGINE
        val fr = PocketLanguages.FRENCH.engine
        val nl = PocketLanguages.DUTCH.engine
        val es = PocketLanguages.SPANISH.engine
        val ja = PocketLanguages.JAPANESE.engine
        val held = mapOf(
            "greggy" to "$en:greggy", "nicolas" to "$fr:ssa150803", "ronnie" to "$nl:ronnie", "pim" to "$nl:pim",
            "bertram" to "$en:midlands_bedfordshire_dialect", "manahen" to "$es:manahen", "yesid" to "$es:yesid",
            "rita" to "$es:rita", "matsukaze" to "$ja:matsukaze",
        )
        val aliases = FakeAliasDao(held.map { (id, voice) -> alias(id, voice).copy(name = id.replaceFirstChar(Char::uppercase)) })
        val settings = FakeSettings("$nl:ronnie")
        // What start-up runs for them: the retirements SharedVoices derives for a voice no engine offers.
        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)
        assertEquals(
            // Each engine's first voice of the gender, else its default: English's first man, Alba; French's,
            // Julien (2181); Spanish's, Javier (zerocool, featured as its default), who also takes Rita, a woman,
            // since Spanish has none left; Dutch and Japanese have no man, so their default, Alex and Mahiro.
            mapOf(
                "greggy" to "$en:alba", "nicolas" to "$fr:2181", "ronnie" to "$nl:alex", "pim" to "$nl:alex",
                "bertram" to "$en:alba", "manahen" to "$es:zerocool", "yesid" to "$es:zerocool",
                "rita" to "$es:zerocool", "matsukaze" to "$ja:mahiro",
            ),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        // Names stay: aliases are the user's (Max, 2026-11-28 Q8).
        assertEquals(held.keys.map { it.replaceFirstChar(Char::uppercase) }, aliases.getAll().first().map { it.name })
        assertEquals("$nl:alex", settings.defaultVoiceId.first())
    }

    // -- Kokoro leaves for other engines (#171) -----------------------------

    private val bella = RetiredKokoro.voiceId("af_bella")
    private val pocketKathleen = PocketVoiceCatalog.voiceId("kathleen")
    private val pocketAlba = PocketVoiceCatalog.voiceId("alba")
    private val pocketJavert = PocketVoiceCatalog.voiceId("javert")

    /** An English voice English Pocket offers: what the tests' settings start on (Javert until #276 withheld him). */
    private val pocketRamone = PocketVoiceCatalog.voiceId("ramone")
    private val pocketJenny = PocketVoiceCatalog.voiceId("jenny")
    private val lewis = RetiredKokoro.voiceId("bm_lewis")

    /** A v21 English Pocket download's voices that were still offered until #276: Alba and Javert (withheld since). */
    private val v21 = setOf(PocketVoiceCatalog.voiceId("alba"), pocketJavert)

    /** What MarmaladeTtsApplication runs at start, on an install where [canSpeak] tells what's on disk. */
    private suspend fun start(aliases: FakeAliasDao, voices: MemoryVoiceDao, settings: FakeSettings, canSpeak: (String) -> Boolean) {
        migrateRetiredVoices(resolveRetirements(movableRetirements, canSpeak), aliases, voices, settings, intended = movableRetiredVoices, canSpeak = canSpeak)
        promoteRetiredVoiceFallbacks(canSpeak, aliases, settings)
        pruneRetiredVoiceOrigins(canSpeak, aliases, settings)
    }

    // -- #299: an empty alias's "was" names the voice the user had --

    @Test
    fun `an alias moved onto a voice the phone can't speak keeps the voice it had, the empty note's was (#299)`() = runTest {
        val siwis = RetiredKokoro.voiceId("ff_siwis")
        val estelle = RetiredKokoro.retirements.getValue(siwis).target
        assertEquals(PocketLanguages.FRENCH.voiceId("estelle"), estelle)
        val bella = RetiredKitten.voiceId("Bella")
        val aliases = FakeAliasDao(listOf(alias("a1", siwis).copy(name = "Amélie"), alias("a2", bella).copy(name = "Book")))
        val settings = FakeSettings(siwis)
        // Pocket English is on the phone, French isn't: Bella's alias lands on Kathleen, who speaks.
        val canSpeak = { id: String -> id.startsWith(PocketVoiceCatalog.ENGINE + ":") }

        repeat(2) { start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak) }

        val moved = aliases.getAll().first().associate { it.id to it.voiceId }
        assertEquals(estelle, moved["a1"])
        assertEquals(mapOf("a1" to RetiredVoiceOrigin("a1", siwis, estelle)), settings.retiredVoiceOrigins.first())
        val origins = settings.retiredVoiceOrigins.first()
        assertEquals(siwis, voiceTheAliasHad("a1", estelle, origins))
        // An alias that landed on a voice it speaks, or has no record, names its own voice.
        assertEquals(moved["a2"], voiceTheAliasHad("a2", moved.getValue("a2"), origins))
        assertEquals(estelle, voiceTheAliasHad(null, estelle, origins))
        // The 2.0.0 flow clears the card's record; this one stays.
        settings.clearRetiredVoiceMoves()
        start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak)
        assertEquals(siwis, voiceTheAliasHad("a1", estelle, settings.retiredVoiceOrigins.first()))
    }

    @Test
    fun `the record goes once the voice speaks, the alias has another voice, or is gone (#299)`() = runTest {
        val siwis = RetiredKokoro.voiceId("ff_siwis")
        val sara = RetiredKokoro.voiceId("if_sara")
        val nicola = RetiredKokoro.voiceId("im_nicola")
        val aliases = FakeAliasDao(listOf(alias("a1", siwis), alias("a2", sara), alias("a3", nicola)))
        val settings = FakeSettings(siwis)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { false }
        assertEquals(setOf("a1", "a2", "a3"), settings.retiredVoiceOrigins.first().keys)

        // a1: French downloaded, so the user hears Estelle from now on.
        // a2: the user picked another voice. a3: deleted.
        val estelle = aliases.getAll().first().single { it.id == "a1" }.voiceId
        aliases.upsert(aliases.getAll().first().single { it.id == "a2" }.copy(voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID))
        aliases.delete("a3")
        start(aliases, MemoryVoiceDao(emptyList()), settings) { it == estelle }

        assertEquals(emptyMap<String, RetiredVoiceOrigin>(), settings.retiredVoiceOrigins.first())
    }

    // -- #274: only the voices Max has cleared ship; a user on a held voice moves --

    @Test
    fun `aliases and the default voice on held voices move to their engine's voice of the same gender, else its default`() = runTest {
        val fr = PocketLanguages.FRENCH
        val pt = PocketLanguages.PORTUGUESE
        val ja = PocketLanguages.JAPANESE
        val es = PocketLanguages.SPANISH
        val held = mapOf(
            fr.voiceId("siwis") to fr.voiceId("estelle"),       // French's first woman
            fr.voiceId("aurelie") to fr.voiceId("estelle"),
            pt.voiceId("edresson") to pt.voiceId("cadu"),       // Portuguese's first man, also its default now
            ja.voiceId("fm44") to ja.voiceId("mahiro"),         // no Japanese man since #385 held Matsukaze: its default
            es.voiceId("sharvard_f") to es.voiceId("zerocool"), // no Spanish woman since #385 held Rita: its default
            es.voiceId("sharvard_m") to es.voiceId("zerocool"), // Spanish's first man: Javier, featured as its default
        )
        for ((from, to) in held) assertEquals(from, to, allRetiredVoices[from])
        val aliases = FakeAliasDao(held.keys.mapIndexed { i, id -> alias("a$i", id).copy(name = "Alias $i") })
        val settings = FakeSettings(pt.voiceId("edresson"))
        val voices = MemoryVoiceDao(held.keys.map(::voice))

        repeat(2) { start(aliases, voices, settings) { true } }

        assertEquals(held.values.toList(), aliases.getAll().first().sortedBy { it.id }.map { it.voiceId })
        assertEquals(held.values.map { it.substringBefore(':') }, aliases.getAll().first().sortedBy { it.id }.map { it.engine })
        assertEquals(pt.voiceId("cadu"), settings.defaultVoiceId.first())
        // The voices-changed card lists each move once (six aliases and the default voice); the rows go.
        assertEquals(held.size + 1, settings.retiredVoiceMoves.first().size)
        assertEquals(emptyList<VoiceMeta>(), voices.rows.value)
    }

    @Test
    fun `no retirement anywhere lands on a withheld voice, but hidden Hindi's Rasa (#264, #274)`() {
        val withheldNotHidden = VoiceLibraryData.withheld - AWAITING_200
        for ((from, retirement) in allRetirements) {
            for (to in listOf(retirement.target) + retirement.fallbacks) {
                assertFalse("$from -> $to", to.substringAfter(':') in withheldNotHidden)
            }
        }
        // Every held voice, on every Pocket engine, is a retired id there.
        for (key in withheldNotHidden) for (engine in SharedVoices.engines) {
            assertTrue("$engine:$key", "$engine:$key" in allRetirements)
        }
    }

    @Test
    fun `with Pocket installed a Bella alias moves to Pocket's Kathleen, engine and all`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader", speed = 1.3f)))
        val voices = MemoryVoiceDao(listOf(voice(bella)))
        val settings = FakeSettings(bella)

        repeat(2) { start(aliases, voices, settings) { true } }

        val primary = aliases.getAll().first().single()
        assertEquals(pocketKathleen, primary.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, primary.engine)
        // Same alias (per-app routes and fallbacks key off its id), same settings.
        assertEquals("primary", primary.id)
        assertEquals(1.3f, primary.speed, 0f)
        assertEquals("other", primary.fallbackAliasId)
        assertEquals(pocketKathleen, settings.defaultVoiceId.first())
        assertNull(voices.findById(bella))
        assertEquals(
            listOf(RetiredVoiceMove("Reader", bella, pocketKathleen), RetiredVoiceMove(null, bella, pocketKathleen)),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `a Kokoro man, American or British, moves to Alba, English's default for men (#269)`() = runTest {
        val adam = RetiredKokoro.voiceId("am_adam")
        val aliases = FakeAliasDao(listOf(alias("primary", lewis).copy(name = "Reader"), alias("a2", adam).copy(name = "Adam")))
        val settings = FakeSettings(adam)
        repeat(2) { start(aliases, MemoryVoiceDao(emptyList()), settings) { true } }
        assertEquals(mapOf("Reader" to pocketAlba, "Adam" to pocketAlba), aliases.getAll().first().associate { it.name to it.voiceId })
        assertEquals(pocketAlba, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", lewis, pocketAlba), RetiredVoiceMove("Adam", adam, pocketAlba), RetiredVoiceMove(null, adam, pocketAlba)),
            settings.retiredVoiceMoves.first(),
        )
        // No fallback (#241: a download speaks every voice its engine offers, or none).
        assertEquals(Retirement(pocketAlba), allRetirements[lewis])
    }

    @Test
    fun `without Pocket a Bella alias waits on Kathleen, with no fallback to speak meanwhile (#235)`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader")))
        val settings = FakeSettings(bella)
        repeat(2) { start(aliases, MemoryVoiceDao(emptyList()), settings) { false } }
        assertEquals(pocketKathleen, aliases.getAll().first().single().voiceId)
        assertEquals(pocketKathleen, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", bella, pocketKathleen), RetiredVoiceMove(null, bella, pocketKathleen)),
            settings.retiredVoiceMoves.first(),
        )
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    // The fallback machinery (#160, #198) on Japanese Pocket, the one language with more than one woman since
    // #276: withheld Ritsu's target is its first woman, Mahiro, and its next woman, Kurage, stands in where
    // Mahiro can't speak. Spanish had Andrea after Rita and English Jenny after Kathleen until #276 and #274
    // withheld them; English women now wait on Kathleen, and Spanish has no woman since #385 withheld Rita.
    private val jaRitsu = PocketLanguages.JAPANESE.voiceId("ritsu")
    private val jaMahiro = PocketLanguages.JAPANESE.voiceId("mahiro")
    private val jaKurage = PocketLanguages.JAPANESE.voiceId("kurage")
    /** A Japanese voice the user picks by hand (Matsukaze until #385 held him). */
    private val jaEi = PocketLanguages.JAPANESE.voiceId("ei")

    @Test
    fun `a fallback the user has since changed is left alone when the target arrives`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", jaRitsu).copy(name = "Reader")))
        val settings = FakeSettings(pocketRamone)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { it == jaKurage }
        aliases.upsert(aliases.getAll().first().single().copy(voiceId = jaEi))

        start(aliases, MemoryVoiceDao(emptyList()), settings) { true }

        assertEquals(jaEi, aliases.getAll().first().single().voiceId)
        assertEquals(pocketRamone, settings.defaultVoiceId.first())
        // Settled without being applied: the card's line stays as it was.
        assertEquals(listOf(RetiredVoiceMove("Reader", jaRitsu, jaKurage, jaMahiro)), settings.retiredVoiceMoves.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    @Test
    fun `dismissing the card doesn't cancel the move to the target`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", jaRitsu).copy(name = "Reader")))
        val settings = FakeSettings(pocketRamone)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { it == jaKurage }
        assertEquals(jaKurage, aliases.getAll().first().single().voiceId)
        settings.clearRetiredVoiceMoves()

        start(aliases, MemoryVoiceDao(emptyList()), settings) { true }

        assertEquals(jaMahiro, aliases.getAll().first().single().voiceId)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    @Test
    fun `a voice on a download without its target takes the next woman, and moves on once the target's files arrive (#160)`() = runTest {
        assertEquals(listOf(jaKurage, PocketLanguages.JAPANESE.voiceId("ei")), allRetirements.getValue(jaRitsu).fallbacks)
        val aliases = FakeAliasDao(listOf(alias("a1", jaRitsu).copy(name = "Reader")))
        val settings = FakeSettings(jaRitsu)
        var mahiroFiles = false
        // Kurage but no Mahiro: Kurage until Mahiro arrives, never a man (#198).
        val canSpeak = { id: String -> id == jaKurage || (mahiroFiles && id == jaMahiro) }

        start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak)
        assertEquals(jaKurage, aliases.getAll().first().single().voiceId)
        assertEquals(
            listOf(RetiredVoiceMove("Reader", jaRitsu, jaKurage, jaMahiro), RetiredVoiceMove(null, jaRitsu, jaKurage, jaMahiro)),
            settings.retiredVoiceMoves.first(),
        )

        mahiroFiles = true
        start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak)
        assertEquals(jaMahiro, aliases.getAll().first().single().voiceId)
        assertEquals(jaMahiro, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", jaRitsu, jaMahiro), RetiredVoiceMove(null, jaRitsu, jaMahiro)),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `with nothing installed the alias waits on Kathleen and the record has no separate intention`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader")))
        val settings = FakeSettings(pocketRamone)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { false }
        assertEquals(pocketKathleen, aliases.getAll().first().single().voiceId)
        assertEquals(listOf(RetiredVoiceMove("Reader", bella, pocketKathleen)), settings.retiredVoiceMoves.first())
    }

    @Test
    fun `an install that can't speak the target keeps it, a woman never Alba or Jenny, a man Alba, Spanish its first woman`() = runTest {
        val emma = RetiredKokoro.voiceId("bf_emma")
        val dora = RetiredKokoro.voiceId("ef_dora")
        // A v21 English Pocket (Alba and Javert only): since #241 it speaks none, but a canSpeak saying otherwise
        // still leaves the women on Kathleen (#198: never Alba), and Jenny (withheld) is no fallback.
        val resolved = resolveRetirements(allRetirements) { it in v21 }
        assertEquals(pocketAlba, resolved[lewis])
        assertEquals(pocketKathleen, resolved[bella])
        assertEquals(pocketKathleen, resolved[emma])
        assertEquals(PocketLanguages.SPANISH.voiceId(PocketLanguages.fallbackKeysFor(PocketLanguages.SPANISH.engine, "female").first()), resolved[dora])
        assertEquals(pocketKathleen, resolveRetirements(allRetirements) { it == pocketJenny }[bella])
        assertEquals(pocketKathleen, resolveRetirements(allRetirements) { it == pocketJenny }[emma])
    }

    @Test
    fun `Mary and Stephen leave the app, and aliases on them move to Kathleen and Alba, on every engine by gender (#269)`() = runTest {
        val en = PocketVoiceCatalog.ENGINE
        assertEquals(mapOf("mary" to "kathleen", "stephen" to null), VoiceLibraryData.retired)
        assertEquals(pocketKathleen, allRetiredVoices["$en:mary"])
        assertEquals(pocketAlba, allRetiredVoices["$en:stephen"])
        // Null retires a man's voice onto each engine's first man, else its default: FM44 (#274) and Matsukaze (#385)
        // are withheld, so Japanese has no man and Stephen there goes to its default, Mahiro.
        assertEquals("${PocketLanguages.JAPANESE.engine}:mahiro", allRetiredVoices["${PocketLanguages.JAPANESE.engine}:stephen"])
        for (language in PocketLanguages.all) {
            // Each engine's first voice of their gender (its default where it has none).
            val women = PocketLanguages.fallbackKeysFor(language.engine, "female").first()
            val men = PocketLanguages.fallbackKeysFor(language.engine, "male").first()
            assertEquals(language.engine, language.voiceId(women), allRetiredVoices[language.voiceId("mary")])
            assertEquals(language.engine, language.voiceId(men), allRetiredVoices[language.voiceId("stephen")])
        }
        val aliases = FakeAliasDao(listOf(alias("a1", "$en:mary").copy(name = "Mary"), alias("a2", "$en:stephen").copy(name = "Stephen")))
        val voices = MemoryVoiceDao(listOf(voice("$en:mary"), voice("$en:stephen"), voice(pocketKathleen)))
        val settings = FakeSettings("$en:stephen")
        repeat(2) { start(aliases, voices, settings) { true } }
        assertEquals(mapOf("Mary" to pocketKathleen, "Stephen" to pocketAlba), aliases.getAll().first().associate { it.name to it.voiceId })
        assertEquals(pocketAlba, settings.defaultVoiceId.first())
        assertEquals(listOf(pocketKathleen), voices.rows.value.map { it.id })
        assertEquals(
            setOf(RetiredVoiceMove("Mary", "$en:mary", pocketKathleen), RetiredVoiceMove("Stephen", "$en:stephen", pocketAlba), RetiredVoiceMove(null, "$en:stephen", pocketAlba)),
            settings.retiredVoiceMoves.first().toSet(),
        )
        // Neither is offered anywhere, and the APK carries no latent of theirs.
        assertTrue(SharedVoices.engines.none { e -> SharedVoices.forEngine(e).any { it.key in setOf("mary", "stephen") } })
        assertFalse("mary" in app.marmalade.tts.engine.pocket.PocketVoiceLatentsData.voices)
        assertFalse("stephen" in app.marmalade.tts.engine.pocket.PocketVoiceLatentsData.voices)
    }

    @Test
    fun `no retired woman's voice can resolve to a voice recorded as male (#198)`() {
        fun genderOf(voiceId: String): String? {
            val engine = voiceId.substringBefore(':')
            return when {
                PocketLanguages.isPocket(engine) || engine == SmallPocket.ENGINE ->
                    requireNotNull(SharedVoices.byKey(voiceId.substringAfter(':'))) { "unknown voice $voiceId" }.gender
                else -> null // Chaowen: one speaker for all of Mandarin (#173)
            }
        }
        val kokoroWomen = RetiredKokoro.retirements.filterKeys { it.substringAfter(':')[1] == 'f' }
        assertEquals(11 + 4 + 1 + 1 + 2 + 1 + 4 + 1 + 4, kokoroWomen.size)
        // Kitten's women (#235): its catalog said so, and so do their names.
        val kittenWomen = RetiredKitten.retirements.filterKeys { it.substringAfter(':') in setOf("Rosie", "Kiki", "Bella", "Luna") }
        assertEquals(4, kittenWomen.size)
        // Pocket's VCTK voices are women's (seeded "female", ~214/164/211 Hz, until #160), on every engine that had them.
        val vctkWomen = allRetirements.filterKeys { it.substringAfter(':') in PocketVoiceCatalog.VCTK_VOICE_KEYS }
        // English Pocket, small Pocket (#219) and the Kyutai languages.
        assertEquals(3 * (2 + PocketLanguages.all.count { it.ownVoices.isEmpty() }), vctkWomen.size)
        // #259: an engine with no woman of its own takes its default, a man, until it has one (Portuguese today,
        // German, which offers only Thorsten in 2.0.0, #261, and Spanish since #385 held Rita: Javier).
        val noWoman = SharedVoices.engines.filter { e -> SharedVoices.forEngine(e).none { it.gender == "female" } }
        assertEquals(listOf(PocketLanguages.GERMAN.engine, PocketLanguages.SPANISH.engine, PocketLanguages.PORTUGUESE.engine), noWoman)
        val ownLanguageWomen = allRetirements.filterKeys { it in SharedVoices.ownLanguageRetirements && genderOf(it) == "female" }
        for ((from, retirement) in kokoroWomen + kittenWomen + vctkWomen + ownLanguageWomen) {
            for (to in listOf(retirement.target) + retirement.fallbacks) {
                if (to.substringBefore(':') in noWoman) continue
                assertTrue("$from may resolve to $to", genderOf(to) != "male")
            }
        }
    }

    // -- #209: Kokoro is removed; every voice of both engines moves -----------

    /** Kokoro's 53 voice keys, as `voices.bin` packed them, and Kokoro German's one. */
    private val allKokoroVoiceIds: List<String> = (
        "af_alloy af_aoede af_bella af_heart af_jessica af_kore af_nicole af_nova af_river af_sarah af_sky " +
            "am_adam am_echo am_eric am_fenrir am_liam am_michael am_onyx am_puck am_santa " +
            "bf_alice bf_emma bf_isabella bf_lily bm_daniel bm_fable bm_george bm_lewis ef_dora em_alex ff_siwis " +
            "hf_alpha hf_beta hm_omega hm_psi if_sara im_nicola jf_alpha jf_gongitsune jf_nezumi jf_tebukuro jm_kumo " +
            "pf_dora pm_alex pm_santa zf_xiaobei zf_xiaoni zf_xiaoxiao zf_xiaoyi zm_yunjian zm_yunxi zm_yunxia zm_yunyang"
        ).split(' ').map(RetiredKokoro::voiceId) + "${RetiredKokoro.GERMAN_ENGINE}:thorsten"

    @Test
    fun `every Kokoro voice id retires to a voice of the same language and gender`() {
        assertEquals(54, allKokoroVoiceIds.size)
        assertEquals(allKokoroVoiceIds.toSet(), RetiredKokoro.retirements.keys)
        val engineByLetter = mapOf(
            'a' to PocketVoiceCatalog.ENGINE, 'b' to PocketVoiceCatalog.ENGINE,
            'e' to PocketLanguages.SPANISH.engine, 'f' to PocketLanguages.FRENCH.engine,
            'h' to PocketLanguages.HINDI.engine, 'i' to PocketLanguages.ITALIAN.engine,
            'j' to PocketLanguages.JAPANESE.engine, 'p' to PocketLanguages.PORTUGUESE.engine,
            'z' to VitsVoiceCatalog.ENGINE,
        )
        for (id in allKokoroVoiceIds) {
            val key = id.substringAfter(':')
            val target = RetiredKokoro.retirements.getValue(id).target
            val engine = if (key == "thorsten") PocketLanguages.GERMAN.engine else engineByLetter.getValue(key[0])
            assertEquals(id, engine, target.substringBefore(':'))
            // Mandarin has one consented voice, Chaowen, for women and men alike (#173).
            if (engine == VitsVoiceCatalog.ENGINE) continue
            // #259: no Italian man or Portuguese woman yet, so their engine's default (pending Max); since #385 no
            // Spanish woman (Rita held) or Japanese man (Matsukaze held), so their default, Javier and Mahiro.
            if (key in setOf("im_nicola", "pf_dora", "ef_dora", "jm_kumo")) continue
            val gender = if (key == "thorsten" || key[1] == 'm') "male" else "female"
            assertEquals(id, gender, SharedVoices.byKey(target.substringAfter(':'))?.gender)
        }
    }

    /** Withheld targets #200 must replace (Rasa's clip isn't hers, data-curator #86). */
    private val AWAITING_200 = setOf("rasa_female", "rasa_male")

    /** `scripts/voice-library/config.json`'s `withheld` keys (#203), read as SharedVoicesTest does. */
    private val withheld: Set<String> = Regex(""""([a-z0-9_]+)": "[^"]*"""")
        .findAll(File("../scripts/voice-library/config.json").readText().substringAfter("\"withheld\": {").substringBefore("}"))
        .mapTo(HashSet()) { it.groupValues[1] }

    @Test
    fun `every Kokoro target is a voice its engine offers, never withheld, with no fallback`() {
        val offered = (
            PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
            ).map { it.id }.toSet()
        for ((from, retirement) in RetiredKokoro.retirements) {
            val target = retirement.target
            assertTrue("$from -> $target", target in offered)
            // Not a voice the build withholds (#203, #274), except Hindi's Rasa until #200 gives Hindi a clear voice.
            val key = target.substringAfter(':')
            assertTrue("$from -> $target", key !in withheld || key in AWAITING_200)
            // A gender default (#269) is offered by its own engine, so nothing stands in for it meanwhile.
            assertEquals(from, emptyList<String>(), retirement.fallbacks)
        }
    }

    @Test
    fun `a 1_3_4 install's Kokoro aliases and default voice move to Pocket, recorded for the card`() = runTest {
        val siwis = RetiredKokoro.voiceId("ff_siwis")
        val sara = RetiredKokoro.voiceId("if_sara")
        val nicola = RetiredKokoro.voiceId("im_nicola")
        val dora = RetiredKokoro.voiceId("pf_dora")
        val alex = RetiredKokoro.voiceId("pm_alex")
        val thorsten = "${RetiredKokoro.GERMAN_ENGINE}:thorsten"
        val aliases = FakeAliasDao(
            listOf(
                alias("a1", siwis).copy(name = "Siwis"),
                alias("a2", sara).copy(name = "Sara"),
                alias("a3", nicola).copy(name = "Nicola"),
                alias("a4", dora).copy(name = "Dora"),
                alias("a5", thorsten).copy(name = "Thorsten"),
            ),
        )
        val voices = MemoryVoiceDao(listOf(siwis, sara, nicola, dora, alex, thorsten).map(::voice))
        val settings = FakeSettings(alex)

        repeat(2) { start(aliases, voices, settings) { true } }

        // Every alias and the default voice land on the table's pick, engine and all.
        val pick = { id: String -> RetiredKokoro.retirements.getValue(id).target }
        val moved = aliases.getAll().first().associate { it.name to (it.engine to it.voiceId) }
        assertEquals(
            mapOf("Siwis" to siwis, "Sara" to sara, "Nicola" to nicola, "Dora" to dora, "Thorsten" to thorsten)
                .mapValues { (_, from) -> pick(from).substringBefore(':') to pick(from) },
            moved,
        )
        assertTrue(moved.values.all { (engine, _) -> PocketLanguages.isPocket(engine) })
        assertEquals(pick(alex), settings.defaultVoiceId.first())
        assertEquals(emptyList<VoiceMeta>(), voices.rows.value)
        assertEquals(6, settings.retiredVoiceMoves.first().size)
        assertTrue(settings.retiredVoiceMoves.first().all { it.intended == null })
    }

    @Test
    fun `a Sara alias goes to Paola, Italian Pocket's one voice, and waits on her without a fallback`() = runTest {
        val sara = RetiredKokoro.voiceId("if_sara")
        val retirement = RetiredKokoro.retirements.getValue(sara)
        // #259: Italian Pocket offers only Paola, so there is no other woman to fall back on.
        assertEquals(PocketLanguages.ITALIAN.voiceId("paola"), retirement.target)
        assertEquals(emptyList<String>(), retirement.fallbacks)
        val aliases = FakeAliasDao(listOf(alias("a1", sara).copy(name = "Sara")))
        val settings = FakeSettings(pocketRamone)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { false }
        assertEquals(retirement.target, aliases.getAll().first().single().voiceId)
        assertEquals(listOf(RetiredVoiceMove("Sara", sara, retirement.target)), settings.retiredVoiceMoves.first())
    }

    @Test
    fun `the removed engines' downloads are deleted, leftovers included, once`() {
        val files = kotlin.io.path.createTempDirectory("retired-engines").toFile()
        try {
            fun put(path: String, bytes: Int) = java.io.File(files, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }
            put("engines/${RetiredKokoro.ENGINE}/gen.ort", 300)
            put("engines/${RetiredKokoro.ENGINE}/genstats/ff_siwis.bin", 20)
            put("engines/${RetiredKokoro.GERMAN_ENGINE}.tmp/voices.bin", 7)
            put("engines/${RetiredKokoro.GERMAN_ENGINE}/model.onnx", 100)
            // #235: Kitten's bundle, and a Kitten Mini copy the installer moved aside.
            put("engines/${RetiredKitten.ENGINE}/gen.onnx", 50)
            put("engines/${RetiredKitten.MINI_ENGINE}.old/gen.onnx", 3)
            val pocket = put("engines/${PocketVoiceCatalog.ENGINE}/bundle.json", 9)
            val lookAlike = put("engines/${RetiredKokoro.ENGINE}-other/x", 5)

            assertEquals(480L, RetiredEngineFiles.delete(files))
            assertEquals(
                listOf("${RetiredKokoro.ENGINE}-other", PocketVoiceCatalog.ENGINE),
                java.io.File(files, "engines").list()!!.sorted(),
            )
            assertTrue(pocket.isFile && lookAlike.isFile)
            assertEquals(0L, RetiredEngineFiles.delete(files))
        } finally {
            files.deleteRecursively()
        }
    }

    /** R4 Fa L7: a 1.3.x Pocket download keeps its other files, never its voice encoder. */
    @Test
    fun `a Pocket download's voice encoder is deleted, nothing else`() {
        val files = kotlin.io.path.createTempDirectory("pocket-encoders").toFile()
        try {
            fun put(path: String, bytes: Int) = java.io.File(files, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }
            val english = PocketVoiceCatalog.ENGINE
            val german = PocketLanguages.GERMAN.engine
            put("engines/$english/mimi_encoder_int8.onnx", 40)
            put("engines/$german/mimi_encoder.onnx", 2)
            val kept = listOf(
                put("engines/$english/mimi_decoder_int8.onnx", 9),
                put("engines/$english/bundle.json", 3),
                // Only the engines named, and only their own directory.
                put("engines/${RetiredKokoro.ENGINE}/encoder.onnx", 5),
                put("engines/$english/voices/encoder.onnx", 1),
            )

            assertEquals(42L, RetiredEngineFiles.deletePocketEncoders(files, listOf(english, german)))
            assertTrue(kept.all { it.isFile })
            assertFalse(java.io.File(files, "engines/$english/mimi_encoder_int8.onnx").exists())
            assertEquals(0L, RetiredEngineFiles.deletePocketEncoders(files, listOf(english, german)))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun `an install without an engines directory has nothing to delete`() {
        val files = kotlin.io.path.createTempDirectory("no-engines").toFile()
        try {
            assertEquals(0L, RetiredEngineFiles.delete(files))
        } finally {
            files.deleteRecursively()
        }
    }

    // -- #171/#173: Kokoro's Mandarin goes to the VITS Chaowen pack --------

    private val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)

    @Test
    fun `all eight Kokoro Mandarin voices go to Chaowen, men included, with no fallback`() {
        val mandarin = RetiredKokoro.retirements.filterKeys { it.substringAfter(':').startsWith("z") }
        assertEquals(8, mandarin.size)
        for ((from, retirement) in mandarin) {
            assertEquals(from, chaowen, retirement.target)
            assertEquals(from, emptyList<String>(), retirement.fallbacks)
            // Nothing to speak meanwhile (Kitten was the last resort until #235): Chaowen stands.
            assertEquals(from, chaowen, retirement.resolve { false })
        }
    }

    // -- #171/#172: Kokoro's Hindi and Japanese go to their Pocket engines --
    // -- #264: while Hindi and Chinese are hidden, their moves are held -----

    @Test
    fun `without Pocket Japanese its Kokoro voices wait on the Pocket voice, while a Hindi alias keeps its Kokoro voice`() = runTest {
        val hfAlpha = RetiredKokoro.voiceId("hf_alpha")
        val jmKumo = RetiredKokoro.voiceId("jm_kumo")
        // Japanese's men's voice: its default, Mahiro, since #385 held Matsukaze (FM44 withheld since #274).
        val japaneseMan = PocketLanguages.JAPANESE.voiceId("mahiro")
        val aliases = FakeAliasDao(
            listOf(alias("a1", hfAlpha).copy(name = "Hindi"), alias("a2", jmKumo).copy(name = "Japanese")),
        )
        val settings = FakeSettings(hfAlpha)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { false }
        assertEquals(mapOf("Hindi" to hfAlpha, "Japanese" to japaneseMan), aliases.getAll().first().associate { it.name to it.voiceId })
        assertEquals(listOf(RetiredVoiceMove("Japanese", jmKumo, japaneseMan)), settings.retiredVoiceMoves.first())
        assertEquals(hfAlpha, settings.defaultVoiceId.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    @Test
    fun `start-up moves no voice onto a hidden language's voice, so Rasa and Chaowen get nobody (#264)`() {
        assertTrue(movableRetirements.values.none { r -> HiddenLanguages.hidesVoice(r.target) || r.fallbacks.any(HiddenLanguages::hidesVoice) })
        // Held, not dropped: the table still names them, for the language's return, and the runtime
        // mapping keeps them, so the old voice is never advertised and fails as not installed.
        assertEquals(PocketLanguages.HINDI.voiceId("rasa_female"), RetiredKokoro.retirements.getValue(RetiredKokoro.voiceId("hf_alpha")).target)
        for (key in listOf("hf_alpha", "hf_beta", "hm_omega", "hm_psi", "zf_xiaobei", "zm_yunyang")) {
            assertFalse(key, RetiredKokoro.voiceId(key) in movableRetirements)
            assertTrue(key, RetiredKokoro.voiceId(key) in allRetirements)
        }
    }

    @Test
    fun `a held Hindi alias speaks nowhere, mapped onto Pocket Hindi, which isn't installed`() {
        val files = kotlin.io.path.createTempDirectory("held").toFile()
        try {
            java.io.File(files, "engines/${PocketVoiceCatalog.ENGINE}").mkdirs()
            val hfAlpha = RetiredKokoro.voiceId("hf_alpha")
            val live = liveVoiceId(hfAlpha, files)
            // Not English Pocket (the default engine an unknown Kokoro id would reach): Pocket Hindi, not on disk.
            assertEquals(PocketLanguages.HINDI.engine, live.substringBefore(':'))
            assertFalse(canSpeakOnDisk(files, live))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun `with the Chaowen pack on disk a Mandarin alias still keeps its Kokoro voice while Chinese is hidden`() = runTest {
        val files = kotlin.io.path.createTempDirectory("chaowen").toFile()
        try {
            // Only a test build could have fetched the pack; the alias isn't moved onto it.
            java.io.File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id}").mkdirs()
            val xiaobei = RetiredKokoro.voiceId("zf_xiaobei")
            assertTrue(canSpeakOnDisk(files, chaowen))

            val aliases = FakeAliasDao(listOf(alias("primary", xiaobei).copy(name = "Reader")))
            val settings = FakeSettings(pocketRamone)
            start(aliases, MemoryVoiceDao(emptyList()), settings) { canSpeakOnDisk(files, it) }
            assertEquals(xiaobei, aliases.getAll().first().single().voiceId)
            assertEquals(emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun `a pending move onto a hidden language's voice isn't promoted, even with its files on disk`() = runTest {
        val hfAlpha = RetiredKokoro.voiceId("hf_alpha")
        val rasa = PocketLanguages.HINDI.voiceId("rasa_female")
        // What a test build of 2.0.0 from before #264 recorded: Hindi on a fallback, waiting on Rasa.
        val aliases = FakeAliasDao(listOf(alias("a1", pocketRamone).copy(name = "Hindi")))
        val settings = FakeSettings(pocketRamone)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Hindi", hfAlpha, pocketRamone, intended = rasa)))
        promoteRetiredVoiceFallbacks({ true }, aliases, settings)
        assertEquals(pocketRamone, aliases.getAll().first().single().voiceId)
        assertEquals(1, settings.pendingRetiredVoicePromotions.first().size)
    }

    @Test
    fun `every catalog's retired voices are applied at start`() {
        assertEquals(
            PocketVoiceCatalog.retiredVoices + SmallPocket.retiredVoices +
                PocketLanguages.all.flatMap { it.retiredVoices.entries }.associate { it.toPair() } +
                SharedVoices.ownLanguageRetirements + SharedVoices.retiredVoices +
                VitsVoiceCatalog.retiredVoices + RetiredKokoro.retirements.mapValues { it.value.target } +
                RetiredKitten.retirements.mapValues { it.value.target },
            allRetiredVoices,
        )
        // Start-up applies all but those onto a hidden language's voice (#264).
        assertEquals(allRetiredVoices.filterValues { !HiddenLanguages.hidesVoice(it) }, movableRetiredVoices)
        // Every replacement is a voice its catalog still offers.
        val offered = (
            PocketVoiceCatalog.voices + SmallPocket.voices +
                PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
            ).map { it.id }.toSet()
        for ((from, to) in allRetiredVoices) {
            assertTrue(from, to in offered)
            assertTrue(from, from !in offered)
        }
    }

    // -- voices retired for consent (#160) --------------------------------

    /**
     * The 36 voices Max dropped on 2026-11-09, under every engine id they have
     * (the developer twin's went with it in #241: [migrateRetiredEngines]).
     */
    private val consentDropped: Set<String> = buildSet {
        val vctk = listOf("azelma", "eponine", "fantine")
        vctk.forEach { add(PocketVoiceCatalog.voiceId(it)) }
        // Hindi and Japanese (#172) never had English Pocket's voices.
        PocketLanguages.all.filter { it.ownVoices.isEmpty() }.forEach { language -> vctk.forEach { add(language.voiceId(it)) } }
        listOf(
            "af_nicole", "af_alloy", "af_nova", "am_echo", "am_onyx", "bm_fable", "af_aoede", "af_kore",
            "am_fenrir", "am_puck", "af_jessica", "af_river", "af_sarah", "am_eric", "am_liam", "bf_alice",
            "bf_lily", "bm_daniel", "bm_george", "jf_gongitsune", "jf_nezumi", "jf_tebukuro", "jm_kumo",
        ).forEach { add(RetiredKokoro.voiceId(it)) }
        (0..9).forEach { add(VitsVoiceCatalog.voiceId("no-nvcc-medium#$it")) }
    }

    @Test
    fun `after an upgrade no dropped voice is offered on either flavor, developer mode or not`() = runTest {
        assertEquals(3 * (1 + PocketLanguages.all.count { it.ownVoices.isEmpty() }) + 23 + 10, consentDropped.size)
        val seeded = PocketVoiceCatalog.voices +
            PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
        // An install from before #160: the dropped voices' rows are still there.
        val voices = MemoryVoiceDao(seeded + consentDropped.map(::voice))
        migrateRetiredVoices(allRetiredVoices, FakeAliasDao(), voices, FakeSettings(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID))

        // Everything on disk, the Norwegian pack and the VCTK files included.
        val assets = InstalledVoiceAssets(
            engines = voices.rows.value.map { it.engine }.toSet(),
            packs = VoicePackCatalog.all.map { it.id }.toSet() + "no-nvcc-medium",
            pocketVoices = PocketVoiceCatalog.voices.map { it.id.substringAfter(':') }.toSet(),
        )
        for (flavor in listOf("fdroid", "play")) {
            for (developer in listOf(false, true)) {
                val pickable = voices.rows.value.pickableVoices(assets, developer, flavor).map { it.id }
                assertTrue("$flavor developer=$developer", pickable.isNotEmpty())
                assertEquals("$flavor developer=$developer", emptyList<String>(), pickable.filter { it in consentDropped })
            }
        }
        // Nothing the start-up migration left behind names one.
        assertTrue(voices.rows.value.none { it.id in consentDropped })
        assertTrue(consentDropped.all { it in allRetiredVoices })
    }

    @Test
    fun `the migration records what it moved, once`() = runTest {
        val nicole = RetiredKokoro.voiceId("af_nicole")
        val azelma = PocketVoiceCatalog.voiceId("azelma")
        val aliases = FakeAliasDao(
            listOf(
                alias("a1", nicole).copy(name = "Reader"),
                alias("a2", pocketRamone).copy(name = "Ramone"),
            ),
        )
        val settings = FakeSettings(azelma)

        repeat(2) { migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings) }

        assertEquals(
            listOf(
                RetiredVoiceMove("Reader", nicole, pocketKathleen),
                RetiredVoiceMove(null, azelma, pocketKathleen),
            ),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `a start cut short after recording records nothing twice`() = runTest {
        val nicole = RetiredKokoro.voiceId("af_nicole")
        val aliases = FakeAliasDao(listOf(alias("a1", nicole).copy(name = "Reader")))
        val settings = FakeSettings(pocketRamone)
        // The record was written, then the process died before the alias moved.
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", nicole, pocketKathleen)))

        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)

        assertEquals(listOf(RetiredVoiceMove("Reader", nicole, pocketKathleen)), settings.retiredVoiceMoves.first())
        assertEquals(pocketKathleen, aliases.getAll().first().single().voiceId)
    }

    @Test
    fun `an older Pocket download without Kathleen waits on Kathleen with the VCTK voices, never Alba (#198)`() = runTest {
        val azelma = PocketVoiceCatalog.voiceId("azelma")
        val kathleen = pocketKathleen
        val alba = PocketVoiceCatalog.voiceId("alba")
        val german = PocketLanguages.GERMAN
        // Pocket installed, Kathleen's files absent: Kathleen still (Jenny stood in until #274 withheld her).
        val noKathleen = resolveRetirements(allRetirements) { it != kathleen }
        assertEquals(kathleen, noKathleen[azelma])
        assertEquals(emptyList<String>(), allRetirements.getValue(azelma).fallbacks)
        // German Pocket offers no Kathleen (#259) and, in 2.0.0, no woman at all (#261: Thorsten only): its
        // default, Thorsten, who has no fallback but waits.
        assertEquals(german.voiceId("thorsten"), noKathleen[german.voiceId("azelma")])
        assertEquals(german.voiceId("thorsten"), resolveRetirements(allRetirements) { false }[german.voiceId("azelma")])
        // v21 (Alba and Javert only): the alias waits on Kathleen.
        assertEquals(kathleen, resolveRetirements(allRetirements) { it in v21 }[azelma])
        // A current install keeps the targets, and so does one with nothing installed.
        assertEquals(allRetiredVoices, resolveRetirements(allRetirements) { true })
        assertEquals(allRetiredVoices, resolveRetirements(allRetirements) { false })
        // Marius, a man's voice, still falls to Alba.
        assertEquals(alba, resolveRetirements(allRetirements) { it in v21 }[PocketVoiceCatalog.voiceId("marius")])
    }

    @Test
    fun `a user on none of the dropped voices gets no record`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("a1", PocketLanguages.FRENCH.voiceId("estelle"))))
        val settings = FakeSettings(pocketKathleen)
        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
    }

    @Test
    fun `the moves record round-trips through its stored form`() {
        val moves = listOf(
            RetiredVoiceMove("Morning: news, read slowly", "kokoro-direct-v1_0:am_echo", "kokoro-direct-v1_0:am_santa"),
            RetiredVoiceMove(null, "pocket-tts-de:fantine", "pocket-tts-de:mary"),
            RetiredVoiceMove("Reader", "kokoro-direct-v1_0:bm_lewis", "pocket-tts-en-v2026_04:javert", "pocket-tts-en-v2026_04:ramone"),
        )
        assertEquals(moves, RetiredVoiceMove.decode(RetiredVoiceMove.encode(moves)))
        assertEquals(emptyList<RetiredVoiceMove>(), RetiredVoiceMove.decode(null))
        // A record written before #171 (three fields) still reads.
        assertEquals(
            listOf(RetiredVoiceMove("A", "x:a", "x:b")),
            RetiredVoiceMove.decode(listOf("A", "x:a", "x:b").joinToString("\u001F")),
        )
    }

    @Test
    fun `an empty voice retirement map touches nothing`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", marius)))
        val voices = MemoryVoiceDao(listOf(voice(marius)))
        val settings = FakeSettings(marius)
        migrateRetiredVoices(emptyMap(), aliases, voices, settings)
        assertEquals(marius, aliases.getAll().first().single().voiceId)
        assertEquals(marius, settings.defaultVoiceId.first())
        assertEquals(1, voices.rows.value.size)
    }

    // -- #235: Kitten is removed; its eight voices move to English Pocket ----

    private val kittenWomenNames = listOf("Rosie", "Kiki", "Bella", "Luna")
    private val kittenMenNames = listOf("Bruno", "Hugo", "Jasper", "Leo")

    @Test
    fun `every Kitten voice retires to English Pocket's default for its gender, women Kathleen, men Alba (#269)`() {
        assertEquals((kittenWomenNames + kittenMenNames).toSet(), RetiredKitten.GENDERS.keys)
        assertEquals(RetiredKitten.GENDERS.keys.map(RetiredKitten::voiceId).toSet(), RetiredKitten.retirements.keys)
        assertEquals(kittenWomenNames.toSet(), RetiredKitten.GENDERS.filterValues { it == "female" }.keys)
        for (name in kittenWomenNames) {
            val id = RetiredKitten.voiceId(name)
            assertEquals(name, Retirement(pocketKathleen), allRetirements[id])
        }
        for (name in kittenMenNames) {
            val id = RetiredKitten.voiceId(name)
            assertEquals(name, Retirement(pocketAlba), allRetirements[id])
        }
        // The ids are `<engine>:<capitalized name>`, as Kitten stored them.
        assertEquals("kitten-direct-v0_8:Bella", RetiredKitten.voiceId("Bella"))
    }

    @Test
    fun `an install with no Pocket keeps every Kitten voice's target, for the card to name`() {
        val nothing = resolveRetirements(RetiredKitten.retirements) { false }
        assertEquals(RetiredKitten.retirements.mapValues { it.value.target }, nothing)
        // A woman on a v21 download waits on Kathleen too: never Alba (#198).
        assertEquals(pocketKathleen, resolveRetirements(allRetirements) { it in v21 }[RetiredKitten.voiceId("Rosie")])
    }

    @Test
    fun `a 1_3_x install's Kitten default voice and aliases move to Kathleen and Alba, Kitten Mini's too`() = runTest {
        val bellaKitten = RetiredKitten.voiceId("Bella")
        val leo = RetiredKitten.voiceId("Leo")
        val miniKiki = "${RetiredKitten.MINI_ENGINE}:Kiki"
        val aliases = FakeAliasDao(
            listOf(
                alias("a1", leo).copy(name = "Leo"),
                alias("a2", miniKiki).copy(name = "Mini"),
                alias("a3", pocketRamone).copy(name = "Ramone"),
            ),
        )
        val voices = MemoryVoiceDao(listOf(bellaKitten, leo, miniKiki, pocketKathleen).map(::voice))
        // 1.3.x's default voice was Kitten's Bella (stored by start-up when it was unset, #269).
        val settings = FakeSettings(bellaKitten)

        repeat(2) {
            // What MarmaladeTtsApplication runs first: Kitten Mini onto Kitten's ids.
            migrateRetiredEngines(mapOf(RetiredKitten.MINI_ENGINE to RetiredKitten.ENGINE), aliases, voices, settings)
            start(aliases, voices, settings) { true }
        }

        assertEquals(
            mapOf("Leo" to pocketAlba, "Mini" to pocketKathleen, "Ramone" to pocketRamone),
            aliases.getAll().first().associate { it.name to it.voiceId },
        )
        assertTrue(aliases.getAll().first().all { it.engine == PocketVoiceCatalog.ENGINE })
        assertEquals(pocketKathleen, settings.defaultVoiceId.first())
        assertEquals(listOf(pocketKathleen), voices.rows.value.map { it.id })
        assertEquals(
            listOf(
                RetiredVoiceMove("Leo", leo, pocketAlba),
                RetiredVoiceMove("Mini", RetiredKitten.voiceId("Kiki"), pocketKathleen),
                RetiredVoiceMove(null, bellaKitten, pocketKathleen),
            ),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `both Kitten engines' downloads are among the removed engines' files`() {
        assertTrue(RetiredEngineFiles.ENGINES.containsAll(listOf(RetiredKitten.ENGINE, RetiredKitten.MINI_ENGINE)))
        assertEquals(RetiredKitten.ENGINES, listOf(RetiredKitten.ENGINE, RetiredKitten.MINI_ENGINE))
        assertTrue(RetiredEngineFiles.ENGINES.containsAll(RetiredKokoro.ENGINES))
    }

    @Test
    fun `the espeak-ng data tree is deleted, its bytes counted, and a second run finds nothing`() {
        val files = kotlin.io.path.createTempDirectory("espeak-data").toFile()
        try {
            fun put(path: String, bytes: Int) = java.io.File(files, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }
            put("${RetiredEngineFiles.ESPEAK_DATA_DIR}/phontab", 40)
            put("${RetiredEngineFiles.ESPEAK_DATA_DIR}/voices/en", 2)
            val other = put("engines/${PocketVoiceCatalog.ENGINE}/bundle.json", 9)

            assertEquals("espeak-ng-data", RetiredEngineFiles.ESPEAK_DATA_DIR)
            assertEquals(42L, RetiredEngineFiles.deleteEspeakData(files))
            assertFalse(java.io.File(files, RetiredEngineFiles.ESPEAK_DATA_DIR).exists())
            assertTrue(other.isFile)
            assertEquals(0L, RetiredEngineFiles.deleteEspeakData(files))
        } finally {
            files.deleteRecursively()
        }
    }

    // -- #235: the Jenny and espeak-mode VITS packs are retired -------------

    @Test
    fun `the Jenny pack's voice goes to Kathleen and Ukrainian Lada x_low to the same speaker in the medium pack`() {
        val jenny = VitsVoiceCatalog.voiceId(VitsVoiceCatalog.JENNY_PACK_ID)
        val ladaXLow = VitsVoiceCatalog.voiceId("uk-lada-x_low")
        val ladaMedium = VitsVoiceCatalog.voiceId("${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}#0")
        assertEquals(pocketKathleen, VitsVoiceCatalog.retiredVoices[jenny])
        assertEquals(ladaMedium, VitsVoiceCatalog.retiredVoices[ladaXLow])
        // A VITS retirement has no fallback: an install without the target waits on it.
        assertEquals(Retirement(pocketKathleen), allRetirements[jenny])
        assertEquals(Retirement(ladaMedium), allRetirements[ladaXLow])
        // Ukrainian is hidden in 2.0.0 (#307), so start-up leaves a Lada x_low alias where it is.
        assertFalse(ladaXLow in movableRetirements)
        assertEquals(pocketKathleen, resolveRetirements(allRetirements) { false }[jenny])
        // Every other espeak-mode pack's voices go to the app's default voice, Alba (no other voice speaks their languages).
        for (id in listOf("kk-issai-high#3", "is-bui-medium", "sv-nst-medium").map(VitsVoiceCatalog::voiceId)) {
            assertEquals(id, PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, VitsVoiceCatalog.retiredVoices[id])
        }
        assertTrue(VitsVoiceCatalog.JENNY_PACK_ID in VitsVoiceCatalog.RETIRED_PACK_IDS)
        assertTrue(VitsVoiceCatalog.ENGINE_RETIRED_PACK_IDS.all { it in VitsVoiceCatalog.RETIRED_PACK_IDS })
        assertTrue("no-nvcc-medium" !in VitsVoiceCatalog.ENGINE_RETIRED_PACK_IDS)
    }
}
