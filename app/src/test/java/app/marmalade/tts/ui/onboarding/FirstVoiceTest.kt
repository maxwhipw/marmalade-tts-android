package app.marmalade.tts.ui.onboarding

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceMeta
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The voice step's ordering and the first alias's name (#87). */
class FirstVoiceTest {

    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val pocket = PocketVoiceCatalog.ENGINE
    private val vits = VitsVoiceCatalog.ENGINE

    @Test
    fun `kitten lists its best-first order, so Rosie is the default`() {
        val groups = firstVoiceGroups(
            voices = KittenDirectVoiceCatalog.voices.reversed(),
            engineOrder = listOf(kitten),
            languages = listOf(Locale.US),
            recommendedEngines = setOf(kitten),
        )

        assertEquals(KittenDirectVoiceCatalog.voices.map { it.id }, groups.single().voices.map { it.id })
        assertEquals("Rosie", groups.defaultVoice()?.displayName)
        assertTrue(groups.single().isRecommended)
    }

    @Test
    fun `a British phone hears the British voices first, then the other English ones`() {
        val voices = firstVoiceGroups(
            voices = listOf(
                voice("k:us1", name = "Us One"),
                voice("k:gb2", name = "Gb Two", language = "en-GB"),
                voice("k:us2", name = "Us Two"),
                voice("k:gb1", name = "Gb One", language = "en-GB"),
            ),
            engineOrder = listOf(kitten),
            languages = listOf(Locale.UK),
            recommendedEngines = emptySet(),
        ).single().voices

        assertEquals(listOf("Gb One", "Gb Two", "Us One", "Us Two"), voices.map { it.displayName })
    }

    @Test
    fun `a phone language no engine speaks keeps the engine order`() {
        val groups = firstVoiceGroups(
            voices = KittenDirectVoiceCatalog.voices + PocketVoiceCatalog.voices,
            engineOrder = listOf(kitten, pocket),
            languages = listOf(Locale.GERMANY),
            recommendedEngines = emptySet(),
        )

        assertEquals(listOf(kitten, pocket), groups.map { it.engine.name })
        assertEquals("Rosie", groups.defaultVoice()?.displayName)
    }

    @Test
    fun `a German and English user leads with Pocket German, then English Pocket`() {
        val german = PocketLanguages.GERMAN
        val groups = firstVoiceGroups(
            voices = PocketVoiceCatalog.voices + german.voices + KittenDirectVoiceCatalog.voices,
            engineOrder = listOf(kitten, PocketVoiceCatalog.ENGINE, german.engine),
            languages = listOf(Locale.GERMANY, Locale.US),
            recommendedEngines = setOf(german.engine, PocketVoiceCatalog.ENGINE),
        )

        assertEquals(listOf(german.engine, kitten, PocketVoiceCatalog.ENGINE), groups.map { it.engine.name })
        // Its first voice: German's featured native speaker (#175).
        assertEquals(german.voices.first().id, groups.defaultVoice()?.id)
        assertEquals(listOf(true, false, true), groups.map { it.isRecommended })
    }

    @Test
    fun `each language's voices follow the list's order within an engine`() {
        val voices = firstVoiceGroups(
            voices = VitsVoiceCatalog.voices,
            engineOrder = listOf(vits),
            languages = listOf(Locale("uk", "UA"), Locale("sv", "SE")),
            recommendedEngines = setOf(vits),
        ).single().voices

        val ukrainian = voices.takeWhile { it.languageCode == "uk-UA" }
        assertEquals(VitsVoiceCatalog.voices.count { it.languageCode == "uk-UA" }, ukrainian.size)
        assertEquals("then the Swedish voices", "sv-SE", voices[ukrainian.size].languageCode)
    }

    @Test
    fun `voices of engines outside the order or the catalog are left out`() {
        val stray = voice("cloud-api:openai:tts-1:alloy", engine = "cloud-api", name = "alloy")
        val groups = firstVoiceGroups(
            voices = KittenDirectVoiceCatalog.voices + stray,
            engineOrder = listOf(kitten, "cloud-api"),
            languages = listOf(Locale.US),
            recommendedEngines = emptySet(),
        )

        assertEquals(listOf(kitten), groups.map { it.engine.name })
    }

    @Test
    fun `nothing installed gives no groups and no default`() {
        val groups = firstVoiceGroups(emptyList(), listOf(kitten), listOf(Locale.US), setOf(kitten))
        assertTrue(groups.isEmpty())
        assertEquals(null, groups.defaultVoice())
    }

    @Test
    fun `the alias takes the voice's name, minus what alias names don't allow`() {
        assertEquals("Alba", aliasNameFor(voice("p:alba", name = "Alba")))
        assertEquals("Jenny Dioco", aliasNameFor(voice("v:jenny", name = "Jenny (Dioco)")))
        // spokenName drops a leading flag.
        assertEquals("Heart", aliasNameFor(voice("k:heart", name = "🇺🇸 Heart")))
        assertEquals("default", aliasNameFor(voice("x:?", name = "(?)")))
    }

    private fun voice(id: String, engine: String = kitten, name: String, language: String = "en-US") = VoiceMeta(
        id = id,
        engine = engine,
        displayName = name,
        languageCode = language,
        sampleRate = 24_000,
        gender = null,
    )
}
