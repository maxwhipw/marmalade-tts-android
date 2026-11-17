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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Issue #13 "E": what pointed at a retired debug engine moves to its
 * replacement; issues #19 and #2: likewise for a retired voice.
 */
class RetiredEnginesTest {

    private val retired = mapOf("kokoro-stream-dev" to "kokoro-direct-v1_0")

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
                alias("kitten", "kitten-direct-v0_8:bella"),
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
                "kitten" to "kitten-direct-v0_8:bella",
            ),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        assertEquals(
            mapOf("primary" to "kokoro-direct-v1_0", "michael" to "kokoro-direct-v1_0", "kitten" to "kitten-direct-v0_8"),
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
                alias("kitten", "kitten-direct-v0_8:bella"),
            ),
        )
        val voices = MemoryVoiceDao(listOf(voice(marius), voice(alba)))
        val settings = FakeSettings(marius)

        repeat(2) { migrateRetiredVoices(PocketVoiceCatalog.retiredVoices, aliases, voices, settings) }

        assertEquals(
            mapOf(
                "primary" to alba,
                "javert" to PocketVoiceCatalog.voiceId("javert"),
                "kitten" to "kitten-direct-v0_8:bella",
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
        val settings = FakeSettings("kitten-direct-v0_8:bella")
        migrateRetiredVoices(PocketVoiceCatalog.retiredVoices, FakeAliasDao(), MemoryVoiceDao(emptyList()), settings)
        assertEquals("kitten-direct-v0_8:bella", settings.defaultVoiceId.first())
    }

    // -- Shared voices that leave the library (#175) ---------------------------

    @Test
    fun `the reseed drops rows of Pocket voices no longer offered, keeping retired ids and other engines`() = runTest {
        val en = PocketVoiceCatalog.ENGINE
        val ja = PocketLanguages.JAPANESE.engine
        val ids = listOf(
            "$en:mary", "$en:withdrawn", "$en:azelma",
            "$ja:kurage", "$ja:rita", "$ja:withdrawn", "kitten-direct-v0_8:withdrawn",
        )
        val voices = MemoryVoiceDao(ids.map(::voice))
        repeat(2) { pruneWithdrawnPocketVoices(voices) }
        assertEquals(ids - "$en:withdrawn" - "$ja:withdrawn", voices.rows.value.map { it.id })
    }

    @Test
    fun `aliases on a voice that left the library move to its replacement on each engine`() = runTest {
        val ja = PocketLanguages.JAPANESE.engine
        val hi = PocketLanguages.HINDI.engine
        val retired = SharedVoices.retirementsFor(mapOf("withdrawn" to "rita"))
        val aliases = FakeAliasDao(listOf(alias("ja", "$ja:withdrawn"), alias("hi", "$hi:withdrawn")))
        val voices = MemoryVoiceDao(listOf(voice("$ja:withdrawn"), voice("$ja:rita")))
        val settings = FakeSettings("$hi:withdrawn")
        migrateRetiredVoices(retired, aliases, voices, settings)
        assertEquals(mapOf("ja" to "$ja:rita", "hi" to "$hi:rita"), aliases.getAll().first().associate { it.id to it.voiceId })
        assertEquals("$hi:rita", settings.defaultVoiceId.first())
        assertEquals(listOf("$ja:rita"), voices.rows.value.map { it.id })
    }

    @Test
    fun `start-up moves Hindi Jessica and Pierre to their replacements and records the moves, leaving French alone (#206)`() = runTest {
        val hi = PocketLanguages.HINDI
        val fr = PocketLanguages.FRENCH
        val aliases = FakeAliasDao(listOf(alias("hi", hi.voiceId("jessica")), alias("fr", fr.voiceId("jessica"))))
        val ids = listOf(hi.voiceId("jessica"), hi.voiceId("pierre"), hi.voiceId("camille"), fr.voiceId("jessica"))
        val voices = MemoryVoiceDao(ids.map(::voice))
        val settings = FakeSettings(hi.voiceId("pierre"))
        // The reseed keeps the rows until their aliases have moved.
        pruneWithdrawnPocketVoices(voices)
        assertEquals(ids, voices.rows.value.map { it.id })
        migrateRetiredVoices(resolveRetirements(allRetirements) { true }, aliases, voices, settings, intended = allRetiredVoices)
        assertEquals(
            mapOf("hi" to hi.voiceId("camille"), "fr" to fr.voiceId("jessica")),
            aliases.getAll().first().associate { it.id to it.voiceId },
        )
        assertEquals(hi.voiceId("erick"), settings.defaultVoiceId.first())
        assertEquals(listOf(hi.voiceId("camille"), fr.voiceId("jessica")), voices.rows.value.map { it.id })
        assertEquals(
            listOf(
                RetiredVoiceMove("hi", hi.voiceId("jessica"), hi.voiceId("camille")),
                RetiredVoiceMove(null, hi.voiceId("pierre"), hi.voiceId("erick")),
            ),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `the clean Pocket twin retires the same voices under its own ids`() {
        assertEquals(
            mapOf(PocketDevVoiceCatalog.voiceId("marius") to PocketDevVoiceCatalog.voiceId("alba")),
            PocketDevVoiceCatalog.retiredVoices.filterKeys { it.endsWith(":marius") },
        )
        assertEquals(PocketVoiceCatalog.retiredVoices.size, PocketDevVoiceCatalog.retiredVoices.size)
    }

    // -- Kokoro leaves for other engines (#171) -----------------------------

    private val bella = RetiredKokoro.voiceId("af_bella")
    private val pocketMary = PocketVoiceCatalog.voiceId("mary")
    private val kittenRosie = KittenDirectVoiceCatalog.voiceId("Rosie")

    /** What MarmaladeTtsApplication runs at start, on an install where [canSpeak] tells what's on disk. */
    private suspend fun start(aliases: FakeAliasDao, voices: MemoryVoiceDao, settings: FakeSettings, canSpeak: (String) -> Boolean) {
        migrateRetiredVoices(resolveRetirements(allRetirements, canSpeak), aliases, voices, settings, intended = allRetiredVoices)
        promoteRetiredVoiceFallbacks(canSpeak, aliases, settings)
    }

    @Test
    fun `with Pocket installed a Bella alias moves to Pocket's Mary, engine and all`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader", speed = 1.3f)))
        val voices = MemoryVoiceDao(listOf(voice(bella)))
        val settings = FakeSettings(bella)

        repeat(2) { start(aliases, voices, settings) { true } }

        val primary = aliases.getAll().first().single()
        assertEquals(pocketMary, primary.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, primary.engine)
        // Same alias (per-app routes and fallbacks key off its id), same settings.
        assertEquals("primary", primary.id)
        assertEquals(1.3f, primary.speed, 0f)
        assertEquals("other", primary.fallbackAliasId)
        assertEquals(pocketMary, settings.defaultVoiceId.first())
        assertNull(voices.findById(bella))
        assertEquals(
            listOf(RetiredVoiceMove("Reader", bella, pocketMary), RetiredVoiceMove(null, bella, pocketMary)),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `without Pocket it falls back to Kitten and the record names Mary, then moves on once Pocket arrives`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader")))
        val voices = MemoryVoiceDao(emptyList())
        val settings = FakeSettings(bella)
        var pocketInstalled = false
        val canSpeak = { id: String -> id.startsWith("kitten") || (pocketInstalled && id.startsWith(PocketVoiceCatalog.ENGINE)) }

        repeat(2) { start(aliases, voices, settings, canSpeak) }
        assertEquals(kittenRosie, aliases.getAll().first().single().voiceId)
        assertEquals(KittenDirectVoiceCatalog.ENGINE, aliases.getAll().first().single().engine)
        assertEquals(kittenRosie, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", bella, kittenRosie, pocketMary), RetiredVoiceMove(null, bella, kittenRosie, pocketMary)),
            settings.retiredVoiceMoves.first(),
        )

        // The user downloads Pocket: the next start finishes the move.
        pocketInstalled = true
        repeat(2) { start(aliases, voices, settings, canSpeak) }
        assertEquals(pocketMary, aliases.getAll().first().single().voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, aliases.getAll().first().single().engine)
        assertEquals(pocketMary, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", bella, pocketMary), RetiredVoiceMove(null, bella, pocketMary)),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `a fallback the user has since changed is left alone when Pocket arrives`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader")))
        val settings = FakeSettings("kitten-direct-v0_8:Luna")
        start(aliases, MemoryVoiceDao(emptyList()), settings) { it.startsWith("kitten") }
        val luna = KittenDirectVoiceCatalog.voiceId("Luna")
        aliases.upsert(aliases.getAll().first().single().copy(voiceId = luna))

        start(aliases, MemoryVoiceDao(emptyList()), settings) { true }

        assertEquals(luna, aliases.getAll().first().single().voiceId)
        assertEquals("kitten-direct-v0_8:Luna", settings.defaultVoiceId.first())
        // Settled without being applied: the card's line stays as it was.
        assertEquals(listOf(RetiredVoiceMove("Reader", bella, kittenRosie, pocketMary)), settings.retiredVoiceMoves.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    @Test
    fun `dismissing the card doesn't cancel the move to Mary`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader")))
        val settings = FakeSettings(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { it.startsWith("kitten") }
        settings.clearRetiredVoiceMoves()

        start(aliases, MemoryVoiceDao(emptyList()), settings) { true }

        assertEquals(pocketMary, aliases.getAll().first().single().voiceId)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
        assertEquals(emptyList<RetiredVoiceMove>(), settings.pendingRetiredVoicePromotions.first())
    }

    @Test
    fun `a VCTK voice on an older Pocket download moves on to Mary once Mary's files arrive (#160)`() = runTest {
        val azelma = PocketVoiceCatalog.voiceId("azelma")
        val aliases = FakeAliasDao(listOf(alias("a1", azelma).copy(name = "Reader")))
        val settings = FakeSettings(azelma)
        var maryFiles = false
        // A v21 English Pocket (no Mary, no Jenny) and Kitten: Rosie until Mary arrives, never Alba (#198).
        val v21 = setOf(PocketVoiceCatalog.voiceId("alba"), PocketVoiceCatalog.voiceId("javert"), kittenRosie)
        val canSpeak = { id: String -> id in v21 || (maryFiles && id == pocketMary) }

        start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak)
        assertEquals(kittenRosie, aliases.getAll().first().single().voiceId)
        assertEquals(
            listOf(RetiredVoiceMove("Reader", azelma, kittenRosie, pocketMary), RetiredVoiceMove(null, azelma, kittenRosie, pocketMary)),
            settings.retiredVoiceMoves.first(),
        )

        maryFiles = true
        start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak)
        assertEquals(pocketMary, aliases.getAll().first().single().voiceId)
        assertEquals(pocketMary, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", azelma, pocketMary), RetiredVoiceMove(null, azelma, pocketMary)),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `with nothing installed the alias waits on Mary and the record has no separate intention`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("primary", bella).copy(name = "Reader")))
        val settings = FakeSettings(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { false }
        assertEquals(pocketMary, aliases.getAll().first().single().voiceId)
        assertEquals(listOf(RetiredVoiceMove("Reader", bella, pocketMary)), settings.retiredVoiceMoves.first())
    }

    @Test
    fun `on a download without the donor a woman takes Kitten's Rosie, never Alba or Jenny, a man Javert, and Spanish falls to Kitten`() = runTest {
        val emma = RetiredKokoro.voiceId("bf_emma")
        val lewis = RetiredKokoro.voiceId("bm_lewis")
        val dora = RetiredKokoro.voiceId("ef_dora")
        val alba = PocketVoiceCatalog.voiceId("alba")
        val javert = PocketVoiceCatalog.voiceId("javert")
        val pocketJenny = PocketVoiceCatalog.voiceId("jenny")
        // A v21 English Pocket (Alba and Javert only), with and without Kitten.
        for (kitten in listOf(true, false)) {
            val v21 = setOf(alba, javert) + if (kitten) setOf(kittenRosie) else emptySet()
            val resolved = resolveRetirements(allRetirements) { it in v21 }
            assertEquals(javert, resolved[lewis])
            // #198: Alba's voice is male. Without Kitten the woman waits on her donor (the card offers it).
            assertEquals(if (kitten) kittenRosie else pocketMary, resolved[bella])
            assertEquals(if (kitten) kittenRosie else pocketMary, resolved[emma])
            assertEquals(if (kitten) kittenRosie else "pocket-tts-es:rita", resolved[dora])
        }
        // Jenny is parked (Max, 2026-11-14): no Kokoro woman moves to her, so without Mary they wait on Mary.
        assertEquals(pocketMary, resolveRetirements(allRetirements) { it == pocketJenny }[bella])
        assertEquals(pocketMary, resolveRetirements(allRetirements) { it == pocketJenny }[emma])
    }

    @Test
    fun `no retired woman's voice can resolve to a voice recorded as male (#198)`() {
        fun genderOf(voiceId: String): String? {
            val engine = voiceId.substringBefore(':')
            return when {
                PocketLanguages.isPocket(engine) || engine == PocketDevVoiceCatalog.ENGINE || engine == SmallPocket.ENGINE ->
                    requireNotNull(SharedVoices.byKey(voiceId.substringAfter(':'))) { "unknown voice $voiceId" }.gender
                engine == KittenDirectVoiceCatalog.ENGINE ->
                    KittenDirectVoiceCatalog.voices.single { it.id == voiceId }.gender
                else -> null // Chaowen: one speaker for all of Mandarin (#173)
            }
        }
        val kokoroWomen = RetiredKokoro.retirements.filterKeys { it.substringAfter(':')[1] == 'f' }
        assertEquals(11 + 4 + 1 + 1 + 2 + 1 + 4 + 1 + 4, kokoroWomen.size)
        // Pocket's VCTK voices are women's (seeded "female", ~214/164/211 Hz, until #160), on every engine that had them.
        val vctkWomen = allRetirements.filterKeys { it.substringAfter(':') in PocketVoiceCatalog.VCTK_VOICE_KEYS }
        // English Pocket, its developer twin, small Pocket (#219) and the Kyutai languages.
        assertEquals(3 * (3 + PocketLanguages.all.count { it.ownVoices.isEmpty() }), vctkWomen.size)
        for ((from, retirement) in kokoroWomen + vctkWomen) {
            for (to in listOf(retirement.target) + retirement.fallbacks + Retirement.LAST_RESORT) {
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
    fun `every Kokoro target is a voice its engine offers, never Alba or withheld, with fallbacks of its gender`() {
        val offered = (
            PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
            ).map { it.id }.toSet()
        for ((from, retirement) in RetiredKokoro.retirements) {
            val target = retirement.target
            assertTrue("$from -> $target", target in offered)
            // Alba isn't on data-curator's clear list (O13), so no Kokoro voice moves to her, nor to a
            // voice the build withholds (#203), except Hindi's Rasa until #200 gives Hindi a clear voice.
            val key = target.substringAfter(':')
            assertTrue("$from -> $target", key != "alba")
            assertTrue("$from -> $target", key !in withheld || key in AWAITING_200)
            val gender = SharedVoices.byKey(target.substringAfter(':'))?.gender ?: continue
            for (fallback in retirement.fallbacks.filter { PocketLanguages.isPocket(it.substringBefore(':')) }) {
                assertEquals("$from: $fallback", gender, SharedVoices.byKey(fallback.substringAfter(':'))?.gender)
            }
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
    fun `without Pocket Italian a Sara alias speaks a woman, never Alba, and waits on her pick`() = runTest {
        val sara = RetiredKokoro.voiceId("if_sara")
        val retirement = RetiredKokoro.retirements.getValue(sara)
        // A pre-v35 Italian download without the pick: Mary, then Jenny, then Kitten's Rosie.
        assertEquals(
            listOf(PocketLanguages.ITALIAN.voiceId("mary"), PocketLanguages.ITALIAN.voiceId("jenny")),
            retirement.fallbacks,
        )
        val aliases = FakeAliasDao(listOf(alias("a1", sara).copy(name = "Sara")))
        val settings = FakeSettings(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        start(aliases, MemoryVoiceDao(emptyList()), settings) { it.startsWith(KittenDirectVoiceCatalog.ENGINE) }
        assertEquals(kittenRosie, aliases.getAll().first().single().voiceId)
        assertEquals(
            listOf(RetiredVoiceMove("Sara", sara, kittenRosie, retirement.target)),
            settings.retiredVoiceMoves.first(),
        )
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
            val kitten = put("engines/${KittenDirectVoiceCatalog.ENGINE}/gen.onnx", 50)
            val lookAlike = put("engines/${RetiredKokoro.ENGINE}-other/x", 5)

            assertEquals(427L, RetiredEngineFiles.delete(files))
            assertEquals(
                listOf(KittenDirectVoiceCatalog.ENGINE, "${RetiredKokoro.ENGINE}-other"),
                java.io.File(files, "engines").list()!!.sorted(),
            )
            assertTrue(kitten.isFile && lookAlike.isFile)
            assertEquals(0L, RetiredEngineFiles.delete(files))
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
    fun `all eight Kokoro Mandarin voices go to Chaowen, men included, with Kitten as the last resort`() {
        val mandarin = RetiredKokoro.retirements.filterKeys { it.substringAfter(':').startsWith("z") }
        assertEquals(8, mandarin.size)
        for ((from, retirement) in mandarin) {
            assertEquals(from, chaowen, retirement.target)
            assertEquals(from, kittenRosie, retirement.resolve { it.startsWith(KittenDirectVoiceCatalog.ENGINE) })
        }
    }

    // -- #171/#172: Kokoro's Hindi and Japanese go to their Pocket engines --

    @Test
    fun `without Pocket Hindi or Japanese, their Kokoro voices speak Kitten and the record names the Pocket voice`() = runTest {
        val hfAlpha = RetiredKokoro.voiceId("hf_alpha")
        val jmKumo = RetiredKokoro.voiceId("jm_kumo")
        val rasa = PocketLanguages.HINDI.voiceId("rasa_female")
        val fm44 = PocketLanguages.JAPANESE.voiceId("fm44")
        val aliases = FakeAliasDao(
            listOf(alias("a1", hfAlpha).copy(name = "Hindi"), alias("a2", jmKumo).copy(name = "Japanese")),
        )
        val settings = FakeSettings(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        var pocketInstalled = false
        val canSpeak = { id: String ->
            id.startsWith(KittenDirectVoiceCatalog.ENGINE) || (pocketInstalled && id.substringBefore(':') in PocketLanguages.engineNames)
        }
        start(aliases, MemoryVoiceDao(emptyList()), settings, canSpeak)
        assertEquals(listOf(kittenRosie, kittenRosie), aliases.getAll().first().map { it.voiceId })
        assertEquals(
            setOf(RetiredVoiceMove("Hindi", hfAlpha, kittenRosie, rasa), RetiredVoiceMove("Japanese", jmKumo, kittenRosie, fm44)),
            settings.retiredVoiceMoves.first().toSet(),
        )

        pocketInstalled = true
        promoteRetiredVoiceFallbacks(canSpeak, aliases, settings)
        val moved = aliases.getAll().first().associate { it.name to it.voiceId }
        assertEquals(mapOf("Hindi" to rasa, "Japanese" to fm44), moved)
    }

    @Test
    fun `with VITS installed but not the Chaowen pack, Mandarin speaks Kitten and the record names Chaowen`() = runTest {
        val files = kotlin.io.path.createTempDirectory("chaowen").toFile()
        try {
            java.io.File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
            java.io.File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM.id}").mkdirs()
            val xiaobei = RetiredKokoro.voiceId("zf_xiaobei")
            assertEquals(kittenRosie, liveVoiceId(xiaobei, files))

            val aliases = FakeAliasDao(listOf(alias("primary", xiaobei).copy(name = "Reader")))
            val settings = FakeSettings(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
            start(aliases, MemoryVoiceDao(emptyList()), settings) { canSpeakOnDisk(files, it) }
            assertEquals(kittenRosie, aliases.getAll().first().single().voiceId)
            assertEquals(listOf(RetiredVoiceMove("Reader", xiaobei, kittenRosie, chaowen)), settings.retiredVoiceMoves.first())

            java.io.File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id}").mkdirs()
            assertEquals(chaowen, liveVoiceId(xiaobei, files))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun `with Kitten installed no retired voice is left on one that can't speak`() {
        val kittenOnly = resolveRetirements(allRetirements) { it.startsWith(KittenDirectVoiceCatalog.ENGINE) }
        for ((from, to) in kittenOnly) assertTrue("$from -> $to", to.startsWith(KittenDirectVoiceCatalog.ENGINE))
    }

    @Test
    fun `every catalog's retired voices are applied at start`() {
        assertEquals(
            PocketVoiceCatalog.retiredVoices + PocketDevVoiceCatalog.retiredVoices + SmallPocket.retiredVoices +
                PocketLanguages.all.flatMap { it.retiredVoices.entries }.associate { it.toPair() } +
                VitsVoiceCatalog.retiredVoices + RetiredKokoro.retirements.mapValues { it.value.target },
            allRetiredVoices,
        )
        // Every replacement is a voice its catalog still offers.
        val offered = (
            PocketVoiceCatalog.voices + PocketDevVoiceCatalog.voices + SmallPocket.voices +
                PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
            ).map { it.id }.toSet()
        for ((from, to) in allRetiredVoices) {
            assertTrue(from, to in offered)
            assertTrue(from, from !in offered)
        }
    }

    // -- voices retired for consent (#160) --------------------------------

    /** The 36 voices Max dropped on 2026-11-09, under every engine id they had. */
    private val consentDropped: Set<String> = buildSet {
        val vctk = listOf("azelma", "eponine", "fantine")
        vctk.forEach { add(PocketVoiceCatalog.voiceId(it)); add(PocketDevVoiceCatalog.voiceId(it)) }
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
        assertEquals(3 * (2 + PocketLanguages.all.count { it.ownVoices.isEmpty() }) + 23 + 10, consentDropped.size)
        val seeded = PocketVoiceCatalog.voices + PocketDevVoiceCatalog.voices +
            PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
        // An install from before #160: the dropped voices' rows are still there.
        val voices = MemoryVoiceDao(seeded + consentDropped.map(::voice))
        migrateRetiredVoices(allRetiredVoices, FakeAliasDao(), voices, FakeSettings("kitten-direct-v0_8:bella"))

        // Everything on disk, the Norwegian pack and the VCTK files included.
        val assets = InstalledVoiceAssets(
            engines = voices.rows.value.map { it.engine }.toSet(),
            packs = VoicePackCatalog.all.map { it.id }.toSet() + "no-nvcc-medium",
            pocketVoices = PocketDevVoiceCatalog.BUNDLE_VOICE_KEYS + PocketVoiceCatalog.voices.map { it.id.substringAfter(':') },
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
                alias("a2", "kitten-direct-v0_8:bella").copy(name = "Kitten"),
            ),
        )
        val settings = FakeSettings(azelma)

        repeat(2) { migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings) }

        assertEquals(
            listOf(
                RetiredVoiceMove("Reader", nicole, pocketMary),
                RetiredVoiceMove(null, azelma, PocketVoiceCatalog.voiceId("mary")),
            ),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `a start cut short after recording records nothing twice`() = runTest {
        val nicole = RetiredKokoro.voiceId("af_nicole")
        val aliases = FakeAliasDao(listOf(alias("a1", nicole).copy(name = "Reader")))
        val settings = FakeSettings("kitten-direct-v0_8:bella")
        // The record was written, then the process died before the alias moved.
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", nicole, pocketMary)))

        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)

        assertEquals(listOf(RetiredVoiceMove("Reader", nicole, pocketMary)), settings.retiredVoiceMoves.first())
        assertEquals(pocketMary, aliases.getAll().first().single().voiceId)
    }

    @Test
    fun `an older Pocket download without Mary retires the VCTK voices onto Jenny, else Kitten, never Alba (#198)`() = runTest {
        val azelma = PocketVoiceCatalog.voiceId("azelma")
        val mary = PocketVoiceCatalog.voiceId("mary")
        val alba = PocketVoiceCatalog.voiceId("alba")
        val german = PocketLanguages.GERMAN
        // Pocket installed, Mary's files absent: Jenny.
        val noMary = resolveRetirements(allRetirements) { it != mary }
        assertEquals(PocketVoiceCatalog.voiceId("jenny"), noMary[azelma])
        assertEquals(german.voiceId("mary"), noMary[german.voiceId("azelma")])
        // v21 (Alba and Javert only): Kitten's Rosie, or with no Kitten the alias waits on Mary.
        val v21 = setOf(alba, PocketVoiceCatalog.voiceId("javert"))
        assertEquals(kittenRosie, resolveRetirements(allRetirements) { it in v21 + kittenRosie }[azelma])
        assertEquals(mary, resolveRetirements(allRetirements) { it in v21 }[azelma])
        assertEquals(german.voiceId("jenny"), resolveRetirements(allRetirements) { it != german.voiceId("mary") }[german.voiceId("azelma")])
        // A current install keeps the targets, and so does one with nothing installed.
        assertEquals(allRetiredVoices, resolveRetirements(allRetirements) { true })
        assertEquals(allRetiredVoices, resolveRetirements(allRetirements) { false })
        // Marius, a man's voice, still falls to Alba.
        assertEquals(alba, resolveRetirements(allRetirements) { it in v21 }[PocketVoiceCatalog.voiceId("marius")])
    }

    @Test
    fun `a user on none of the dropped voices gets no record`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("a1", PocketLanguages.FRENCH.voiceId("siwis"))))
        val settings = FakeSettings(PocketVoiceCatalog.voiceId("mary"))
        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
    }

    @Test
    fun `the moves record round-trips through its stored form`() {
        val moves = listOf(
            RetiredVoiceMove("Morning: news, read slowly", "kokoro-direct-v1_0:am_echo", "kokoro-direct-v1_0:am_santa"),
            RetiredVoiceMove(null, "pocket-tts-de:fantine", "pocket-tts-de:mary"),
            RetiredVoiceMove("Reader", "kokoro-direct-v1_0:af_bella", "kitten-direct-v0_8:Rosie", "pocket-tts-en-v2026_04:mary"),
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
}
