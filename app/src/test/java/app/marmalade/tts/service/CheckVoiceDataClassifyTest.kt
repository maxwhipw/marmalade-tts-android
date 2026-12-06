package app.marmalade.tts.service

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [CheckVoiceDataActivity.classifyVoices] — the pure
 * classification behind the CHECK_TTS_DATA report. Settings gates the
 * Play-example button and Language picker on the available list, so
 * getting this wrong greys both out (the v1.0.0-beta.1 bug: the report
 * keyed off the vestigial VoiceMeta.isInstalled flag and always came
 * back empty; later, with VITS left out, a device with only a VITS pack did
 * too).
 */
class CheckVoiceDataClassifyTest {

    private fun voice(id: String, engine: String, lang: String) = VoiceMeta(
        id = id,
        engine = engine,
        displayName = id.substringAfter(':'),
        languageCode = lang,
        sampleRate = 24_000,
        gender = null,
    )

    private val pocket = PocketVoiceCatalog.ENGINE
    private val kathleen = voice(PocketVoiceCatalog.voiceId("kathleen"), pocket, "en-US")
    private val alba = voice(PocketVoiceCatalog.voiceId("alba"), pocket, "en-US")

    /** An alias on every voice system TTS may use (#343: a language is available through an alias). */
    private val anAliasOnEach: (List<VoiceMeta>) -> Collection<String> = { it.flatMap(ScreenReaderGrace::languagesOf) }

    /** English Pocket installed with only Kathleen's voice file. */
    private val kathleenOnDisk: (String) -> Collection<String> = { if (it == pocket) listOf("kathleen") else emptyList() }

    /** #343: an installed voice no alias uses makes no language available; its language is reported unavailable. */
    @Test
    fun `a voice no alias uses is unavailable`() {
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen, alba),
            isEngineInstalled = { it == pocket },
            installedPocketVoices = kathleenOnDisk,
            installedVitsPacks = { emptyList() },
            aliasLanguages = { emptyList() },
        )
        assertEquals(emptyList<String>(), available)
        assertEquals(listOf("eng-USA"), unavailable)
    }

    @Test
    fun `voices of installed engines are available`() {
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen, alba),
            isEngineInstalled = { it == pocket },
            installedPocketVoices = kathleenOnDisk,
            installedVitsPacks = { emptyList() },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(listOf("eng-USA"), available)
        assertEquals(emptyList<String>(), unavailable)
    }

    @Test
    fun `nothing installed reports english as unavailable baseline`() {
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen),
            isEngineInstalled = { false },
            installedPocketVoices = { emptyList() },
            installedVitsPacks = { emptyList() },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(emptyList<String>(), available)
        assertEquals(listOf("eng-USA"), unavailable)
    }

    @Test
    fun `available wins even when an unavailable voice reported the language first`() {
        // Alba (no voice file) reports en-US before Kathleen (on disk);
        // eng-USA must still land in available only.
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(
                alba,
                voice("pocket-tts-fr:estelle", "pocket-tts-fr", "fr-FR"),
                kathleen,
            ),
            isEngineInstalled = { it == pocket },
            installedPocketVoices = kathleenOnDisk,
            installedVitsPacks = { emptyList() },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(listOf("eng-USA"), available)
        assertEquals(listOf("fra-FRA"), unavailable)
    }

    @Test
    fun `a grace user's Siwis makes every language she reads available (#267)`() {
        // classifyVoices reads ScreenReaderGrace.SIWIS_CLEARED itself (#272).
        org.junit.Assume.assumeTrue(app.marmalade.tts.data.ScreenReaderGrace.SIWIS_CLEARED)
        val siwis = app.marmalade.tts.data.KokoroDirectVoiceCatalog.voices.single { it.id == app.marmalade.tts.data.ScreenReaderGrace.SIWIS }
        val (available, _) = CheckVoiceDataActivity.classifyVoices(
            listOf(siwis),
            isEngineInstalled = { true },
            installedPocketVoices = { emptyList() },
            installedVitsPacks = { emptyList() },
            isRetired = { false },
            aliasLanguages = anAliasOnEach,
        )
        assertTrue(available.containsAll(listOf("fra-FRA", "eng-USA", "ita-ITA", "por-BRA")))
        assertFalse(available.any { it.startsWith("hin") || it.startsWith("zho") })
    }

    @Test
    fun `unparseable language codes are dropped`() {
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen.copy(languageCode = "xx-YY")),
            isEngineInstalled = { it == pocket },
            installedPocketVoices = kathleenOnDisk,
            installedVitsPacks = { emptyList() },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(emptyList<String>(), available)
        assertEquals(listOf("eng-USA"), unavailable)
    }

    // -- VITS: judged per pack, released only (the same filter onGetVoices uses)

    private val chaowenPack = VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id
    private val ukrainianPack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id
    private val chaowen = VitsVoiceCatalog.voices.single { it.id == VitsVoiceCatalog.voiceId(chaowenPack) }
    private val ukrainian = VitsVoiceCatalog.voices.first { VitsVoiceCatalog.packIdOf(it.id) == ukrainianPack }

    /**
     * An installed released pack was available with no other engine installed. Chaowen's language is
     * hidden (#264): not even unavailable, or Android would offer Chinese as installable.
     */
    @Test
    fun `a hidden language is in neither list, even with its pack installed`() {
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen, chaowen),
            isEngineInstalled = { false },
            installedPocketVoices = { emptyList() },
            installedVitsPacks = { listOf(chaowenPack) },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(emptyList<String>(), available)
        assertEquals(listOf("eng-USA"), unavailable)
    }

    @Test
    fun `Pocket Hindi's voices put Hindi in neither list`() {
        val rasa = voice(PocketLanguages.HINDI.voiceId("rasa_female"), PocketLanguages.HINDI.engine, "hi-IN")
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen, rasa),
            isEngineInstalled = { true },
            installedPocketVoices = { listOf("kathleen", "rasa_female") },
            installedVitsPacks = { emptyList() },
            aliasLanguages = anAliasOnEach,
        )
        assertFalse("hin-IND" in available || "hin-IND" in unavailable)
        assertTrue("eng-USA" in available)
    }

    @Test
    fun `a VITS voice whose own pack is absent is unavailable`() {
        val (available, _) = CheckVoiceDataActivity.classifyVoices(
            listOf(chaowen),
            isEngineInstalled = { false },
            installedPocketVoices = { emptyList() },
            // Some other pack is on disk — the engine is "installed", Chaowen isn't.
            installedVitsPacks = { listOf(ukrainianPack) },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(emptyList<String>(), available)
    }

    @Test
    fun `an installed but unreleased VITS pack is never available`() {
        // Relabelled en-US so the row has a tag TtsLocales maps (Ukrainian
        // isn't one) — release is judged by pack id, so only the gate is
        // left to keep it out of the available list.
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(ukrainian.copy(languageCode = "en-US")),
            isEngineInstalled = { false },
            installedPocketVoices = { emptyList() },
            installedVitsPacks = { listOf(ukrainianPack) },
            aliasLanguages = anAliasOnEach,
        )
        assertEquals(emptyList<String>(), available)
        assertEquals(listOf("eng-USA"), unavailable)
    }

    // -- Pocket: built-in voices judged per file (#44)

    @Test
    fun `only the Pocket voices on disk are advertised`() {
        // A v21 download: five voice files, one of them (alba) among today's
        // offered voices; the VCTK three are no longer offered (#160), nor is
        // javert (withheld, #276).
        // Kathleen isn't there, so offering her would speak with Alba.
        val v21 = listOf("alba", "azelma", "eponine", "fantine", "javert")
        val advertised = MarmaladeTtsService.advertisableVoices(
            PocketVoiceCatalog.voices,
            isEngineInstalled = { it == pocket },
            installedPocketVoices = { v21 },
            installedVitsPacks = { emptyList() },
        ).map { it.id.substringAfter(':') }
        assertEquals(listOf("alba"), advertised)
    }

    @Test
    fun `no Pocket voice is advertised while the engine isn't installed`() {
        val advertised = MarmaladeTtsService.advertisableVoices(
            PocketVoiceCatalog.voices,
            isEngineInstalled = { false },
            installedPocketVoices = { listOf("alba") },
            installedVitsPacks = { emptyList() },
        )
        assertEquals(emptyList<VoiceMeta>(), advertised)
    }

    /** #328 re-check F3, #343: what the aliases speak is available (a keyed cloud primary's German), given the voices on the phone. */
    @Test
    fun `the aliases' languages are available`() {
        var seen: List<VoiceMeta>? = null
        val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
            listOf(kathleen, alba),
            isEngineInstalled = { it == pocket },
            installedPocketVoices = kathleenOnDisk,
            installedVitsPacks = { emptyList() },
            aliasLanguages = { seen = it; listOf("en-US", "de") },
        )
        assertEquals(listOf("eng-USA", TtsLocales.bcp47ToTtsTag("de")), available)
        assertEquals(emptyList<String>(), unavailable)
        assertEquals(listOf(kathleen), seen)
    }

    /**
     * q24 (decided 2026-12-06, after #351): the report agrees with
     * onIsLanguageAvailable on English. Available only with an on-device
     * alias listed (the baseline: every on-device voice reads it) or an
     * English alias of its own; else missing data, which the report gives as
     * unavailable. They disagreed on a French-only phone: English available
     * to apps, unavailable in the report.
     */
    @Test
    fun `english - the report agrees with the service's answer`() {
        fun listed(id: String, voiceId: String, language: String, primary: Boolean = true) = AppVoices.of(
            listOf(app.marmalade.tts.data.db.VoiceAlias(id = id, name = id, engine = voiceId.substringBefore(':'), voiceId = voiceId, speed = 1f, effectPreset = "NONE", createdAt = 0L)),
            if (primary) setOf(id) else emptySet(),
            { language },
            listOf(kathleen, voice(PocketLanguages.FRENCH.defaultVoiceId, PocketLanguages.FRENCH.engine, "fr-FR")),
            { it },
            { true },
        ).single()
        val french = listed("estelle", PocketLanguages.FRENCH.defaultVoiceId, "fr")
        val english = listed("kath", kathleen.id, "en")
        val englishCloud = listed("nova", "cloud-api-v1:openai:gpt-4o-mini-tts:nova", "en")
        val japaneseCloud = listed("nova-ja", "cloud-api-v1:openai:gpt-4o-mini-tts:nova", "ja")
        for (aliases in listOf(listOf(french), listOf(english), listOf(englishCloud), listOf(japaneseCloud), emptyList(), listOf(japaneseCloud, french))) {
            val service = TtsLocales.availability("eng", "USA", aliases.flatMap { it.languages }, baseline = aliases.any { !it.cloud })
            val (available, unavailable) = CheckVoiceDataActivity.classifyVoices(
                listOf(kathleen),
                isEngineInstalled = { true },
                installedPocketVoices = { listOf("kathleen") },
                installedVitsPacks = { emptyList() },
                aliasLanguages = { AppVoices.languages(aliases) },
            )
            val name = aliases.map { it.name }.toString()
            // Language level: an English alias tagged plain "en" is reported as "eng", and answered LANG_AVAILABLE.
            val reported = available.any { it.substringBefore('-') == "eng" }
            if (service >= android.speech.tts.TextToSpeech.LANG_AVAILABLE) {
                assertTrue("$name $available", reported)
            } else {
                assertEquals(name, android.speech.tts.TextToSpeech.LANG_MISSING_DATA, service)
                assertFalse("$name $available", reported)
                assertTrue("$name $unavailable", "eng-USA" in unavailable)
            }
        }
    }
}
