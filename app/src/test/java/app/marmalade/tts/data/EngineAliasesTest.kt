package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePack
import app.marmalade.tts.install.VoicePackCatalog
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** One alias per downloaded engine, the last one protected (#357, [EngineAliases]). */
class EngineAliasesTest {

    private val en = PocketVoiceCatalog.ENGINE
    private val fr = PocketLanguages.FRENCH.engine
    private val alba = PocketVoiceCatalog.voiceId("alba")
    private val kathleen = PocketVoiceCatalog.voiceId("kathleen")
    private val estelle = PocketLanguages.FRENCH.voiceId("estelle")
    private val nova = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova")

    private fun alias(id: String, voiceId: String) = VoiceAlias(
        id = id, name = id, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )

    private fun voice(id: String, name: String, language: String = "en-US", sortOrder: Int = 0) = VoiceMeta(
        id = id, engine = id.substringBefore(':'), displayName = name, languageCode = language,
        sampleRate = 24_000, gender = null, sortOrder = sortOrder,
    )

    private val all = { _: String -> true }
    private val same = { v: String -> v }

    /** The slot of an alias, with [live] and [works]. */
    private fun slots(live: (String) -> String = same, works: (String) -> Boolean = all) = { a: VoiceAlias -> EngineAliases.aliasSlot(a, live, works) }

    private val bySlot = { v: VoiceMeta -> EngineAliases.slotOf(v.id) }

    @Test
    fun `a slot is the engine, a VITS pack, and no cloud voice`() {
        assertEquals(en, EngineAliases.slotOf(alba))
        val uk = VitsVoiceCatalog.voiceId("${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}${VoicePack.SPEAKER_SEPARATOR}0")
        assertEquals("${VitsVoiceCatalog.ENGINE}/${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}", EngineAliases.slotOf(uk))
        assertNull(EngineAliases.slotOf(nova))
        assertNull(EngineAliases.slotOf("no-engine"))
    }

    @Test
    fun `the only alias on an engine is protected, with two neither is`() {
        val one = listOf(alias("a", alba), alias("j", estelle))
        assertEquals(setOf("a", "j"), EngineAliases.protectedIds(one, slots()))
        val two = one + alias("k", kathleen)
        assertEquals(setOf("j"), EngineAliases.protectedIds(two, slots()))
    }

    @Test
    fun `an alias that can't speak, an uninstalled engine's, is never protected and doesn't count`() {
        val aliases = listOf(alias("a", alba), alias("j", estelle), alias("j2", PocketLanguages.FRENCH.voiceId("aurelie")))
        val frenchGone = { v: String -> !v.startsWith(fr) }
        assertEquals(setOf("a"), EngineAliases.protectedIds(aliases, slots(works = frenchGone)))
        // English's second alias has no voice: the first is the last working one.
        val withEmpty = listOf(alias("a", alba), alias("dead", kathleen))
        assertEquals(setOf("a"), EngineAliases.protectedIds(withEmpty, slots { it != kathleen }))
    }

    @Test
    fun `a cloud alias is never protected, the app's last alias included`() {
        assertEquals(emptySet<String>(), EngineAliases.protectedIds(listOf(alias("n", nova)), slots()))
    }

    @Test
    fun `an alias counts on the engine of the voice that speaks for it`() {
        // A retired Kitten voice now speaking as Kathleen counts as English Pocket's.
        val bella = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID
        val live = { v: String -> if (v == bella) kathleen else v }
        assertEquals(setOf("b"), EngineAliases.protectedIds(listOf(alias("b", bella)), slots(live)))
        assertEquals(
            emptyList<VoiceMeta>(),
            EngineAliases.missing(listOf(voice(alba, "Alba")), bySlot, listOf(alias("b", bella)), slots(live)),
        )
    }

    @Test
    fun `missing gives each uncovered slot's first voice`() {
        val voices = listOf(voice(kathleen, "Kathleen"), voice(alba, "Alba"), voice(estelle, "Estelle", "fr-FR"))
        assertEquals(listOf(kathleen, estelle), EngineAliases.missing(voices, bySlot, emptyList(), slots()).map { it.id })
        assertEquals(listOf(estelle), EngineAliases.missing(voices, bySlot, listOf(alias("a", alba)), slots()).map { it.id })
        // An alias with no voice covers nothing.
        assertEquals(listOf(kathleen), EngineAliases.missing(voices, bySlot, listOf(alias("j", estelle), alias("a", alba)), slots { it != alba }).map { it.id })
    }

    @Test
    fun `voices in the user's language and region come first`() {
        val voices = listOf(
            voice("p:us", "Us", "en-US", sortOrder = 0),
            voice("p:gb", "Gb", "en-GB", sortOrder = 1),
            voice("p:fr", "Fr", "fr-FR", sortOrder = 2),
        )
        assertEquals(listOf("p:gb", "p:us", "p:fr"), voices.sortedWith(EngineAliases.voiceOrder(listOf(Locale.UK))).map { it.id })
        assertEquals(listOf("p:fr", "p:us", "p:gb"), voices.sortedWith(EngineAliases.voiceOrder(listOf(Locale.FRANCE))).map { it.id })
    }

    @Test
    fun `a name taken by another alias gets a number`() {
        val alba = voice(alba, "Alba")
        assertEquals("Alba", EngineAliases.uniqueName(alba, setOf("Kathleen")))
        assertEquals("Alba 2", EngineAliases.uniqueName(alba, setOf("Alba")))
        assertEquals("Alba 3", EngineAliases.uniqueName(alba, setOf("Alba", "Alba 2")))
    }
}
