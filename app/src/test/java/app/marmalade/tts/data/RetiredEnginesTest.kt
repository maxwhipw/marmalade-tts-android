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

    @Test
    fun `the clean Pocket twin retires the same voices under its own ids`() {
        assertEquals(
            mapOf(PocketDevVoiceCatalog.voiceId("marius") to PocketDevVoiceCatalog.voiceId("alba")),
            PocketDevVoiceCatalog.retiredVoices.filterKeys { it.endsWith(":marius") },
        )
        assertEquals(PocketVoiceCatalog.retiredVoices.size, PocketDevVoiceCatalog.retiredVoices.size)
    }

    // -- Kokoro's `af_sky` → `af_heart` (issue #2) ------------------------

    @Test
    fun `an upgrade moves a Sky alias and default voice to Heart and stops offering Sky`() = runTest {
        val sky = KokoroDirectVoiceCatalog.voiceId("af_sky")
        val heart = KokoroDirectVoiceCatalog.voiceId("af_heart")
        // An install from before 1.2: Sky seeded, an alias and the default voice on it.
        val aliases = FakeAliasDao(listOf(alias("primary", sky).copy(speed = 1.3f)))
        val voices = MemoryVoiceDao(KokoroDirectVoiceCatalog.voices + voice(sky))
        val settings = FakeSettings(sky)

        // What MarmaladeTtsApplication runs at start: the reseed, then the retirements.
        voices.upsertAll(KokoroDirectVoiceCatalog.voices)
        repeat(2) { migrateRetiredVoices(allRetiredVoices, aliases, voices, settings) }

        val primary = aliases.getAll().first().single()
        assertEquals(heart, primary.voiceId)
        // Same alias (per-app routes and fallbacks key off its id), same settings.
        assertEquals("primary", primary.id)
        assertEquals(KokoroDirectVoiceCatalog.ENGINE, primary.engine)
        assertEquals(1.3f, primary.speed, 0f)
        assertEquals("other", primary.fallbackAliasId)
        assertEquals(heart, settings.defaultVoiceId.first())
        assertNull(voices.findById(sky))
        assertEquals(KokoroDirectVoiceCatalog.voices.map { it.id }.toSet(), voices.rows.value.map { it.id }.toSet())
    }

    @Test
    fun `every catalog's retired voices are applied at start`() {
        assertEquals(
            PocketVoiceCatalog.retiredVoices + PocketDevVoiceCatalog.retiredVoices +
                PocketLanguages.all.flatMap { it.retiredVoices.entries }.associate { it.toPair() } +
                KokoroDirectVoiceCatalog.retiredVoices + VitsVoiceCatalog.retiredVoices,
            allRetiredVoices,
        )
        // Every replacement is a voice its catalog still offers.
        val offered = (
            PocketVoiceCatalog.voices + PocketDevVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } +
                KokoroDirectVoiceCatalog.voices + VitsVoiceCatalog.voices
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
        ).forEach { add(KokoroDirectVoiceCatalog.voiceId(it)) }
        (0..9).forEach { add(VitsVoiceCatalog.voiceId("no-nvcc-medium#$it")) }
    }

    @Test
    fun `after an upgrade no dropped voice is offered on either flavor, developer mode or not`() = runTest {
        assertEquals(3 * (2 + PocketLanguages.all.count { it.ownVoices.isEmpty() }) + 23 + 10, consentDropped.size)
        val seeded = KokoroDirectVoiceCatalog.voices + PocketVoiceCatalog.voices + PocketDevVoiceCatalog.voices +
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
        val nicole = KokoroDirectVoiceCatalog.voiceId("af_nicole")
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
                RetiredVoiceMove("Reader", nicole, KokoroDirectVoiceCatalog.voiceId("af_bella")),
                RetiredVoiceMove(null, azelma, PocketVoiceCatalog.voiceId("mary")),
            ),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `a start cut short after recording records nothing twice`() = runTest {
        val nicole = KokoroDirectVoiceCatalog.voiceId("af_nicole")
        val bella = KokoroDirectVoiceCatalog.voiceId("af_bella")
        val aliases = FakeAliasDao(listOf(alias("a1", nicole).copy(name = "Reader")))
        val settings = FakeSettings("kitten-direct-v0_8:bella")
        // The record was written, then the process died before the alias moved.
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reader", nicole, bella)))

        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)

        assertEquals(listOf(RetiredVoiceMove("Reader", nicole, bella)), settings.retiredVoiceMoves.first())
        assertEquals(bella, aliases.getAll().first().single().voiceId)
    }

    @Test
    fun `an older Pocket download without Mary retires the VCTK voices onto Alba`() = runTest {
        val azelma = PocketVoiceCatalog.voiceId("azelma")
        val mary = PocketVoiceCatalog.voiceId("mary")
        val alba = PocketVoiceCatalog.voiceId("alba")
        // v21: Pocket installed, Mary's files absent.
        val v21 = pocketRetirementsOnDisk(allRetiredVoices) { it != mary }
        assertEquals(alba, v21[azelma])
        assertEquals(PocketLanguages.all.first().voiceId("mary"), v21[PocketLanguages.all.first().voiceId("azelma")])
        // Kokoro and VITS entries pass through untouched.
        val notPocket = { m: Map<String, String> ->
            m.filterKeys { val e = it.substringBefore(':'); !PocketLanguages.isPocket(e) && e != PocketDevVoiceCatalog.ENGINE }
        }
        assertEquals(notPocket(allRetiredVoices), notPocket(v21))
        // A current install (or Pocket not installed) keeps the catalog mapping.
        assertEquals(allRetiredVoices, pocketRetirementsOnDisk(allRetiredVoices) { true })

        // The alias, the default voice and the record all say Alba: what the engine speaks.
        val aliases = FakeAliasDao(listOf(alias("a1", azelma).copy(name = "Reader")))
        val settings = FakeSettings(azelma)
        migrateRetiredVoices(v21, aliases, MemoryVoiceDao(emptyList()), settings)
        assertEquals(alba, aliases.getAll().first().single().voiceId)
        assertEquals(alba, settings.defaultVoiceId.first())
        assertEquals(
            listOf(RetiredVoiceMove("Reader", azelma, alba), RetiredVoiceMove(null, azelma, alba)),
            settings.retiredVoiceMoves.first(),
        )
    }

    @Test
    fun `a user on none of the dropped voices gets no record`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("a1", KokoroDirectVoiceCatalog.voiceId("af_heart"))))
        val settings = FakeSettings(PocketVoiceCatalog.voiceId("mary"))
        migrateRetiredVoices(allRetiredVoices, aliases, MemoryVoiceDao(emptyList()), settings)
        assertEquals(emptyList<RetiredVoiceMove>(), settings.retiredVoiceMoves.first())
    }

    @Test
    fun `the moves record round-trips through its stored form`() {
        val moves = listOf(
            RetiredVoiceMove("Morning: news, read slowly", "kokoro-direct-v1_0:am_echo", "kokoro-direct-v1_0:am_santa"),
            RetiredVoiceMove(null, "pocket-tts-de:fantine", "pocket-tts-de:mary"),
        )
        assertEquals(moves, RetiredVoiceMove.decode(RetiredVoiceMove.encode(moves)))
        assertEquals(emptyList<RetiredVoiceMove>(), RetiredVoiceMove.decode(null))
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
