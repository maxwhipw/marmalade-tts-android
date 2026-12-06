package app.marmalade.tts.lang

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.VoiceDecision.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [VoiceForLanguage] — which voice reads an article or a shared text (Max,
 * 2026-09-28: "Reader should load a language-supported engine if the default
 * alias does not support it", then the same for plain-text shares). The
 * device evidence: Chinese text with primary alias "Heart" (kokoro af_heart,
 * English) was phonemized as Chinese but spoken by the English speaker.
 */
class VoiceForLanguageTest {


    // English is Pocket's since Kokoro's English voices retired (#171).
    private val heart = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.voiceId("kathleen") }
    // Mandarin is the VITS Chaowen pack's since Kokoro's Mandarin retired (#171,
    // #173); a second Mandarin voice, for the tests that need two, is made up.
    private val vits = VitsVoiceCatalog.ENGINE
    private val chaowen = VitsVoiceCatalog.voices.first { it.id == VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id) }
    private val secondZh = chaowen.copy(id = VitsVoiceCatalog.voiceId("zh-second"), displayName = "Second")
    private val portuguese = PocketLanguages.PORTUGUESE.voices.first()

    private val heartAlias = alias("id-heart", heart, speed = 1.1f, createdAt = 1)

    // -- Language matching --------------------------------------------------------

    @Test
    fun `the language of a tag is its first part`() {
        assertEquals("pt", VoiceForLanguage.languageOf("pt-BR"))
        assertEquals("en", VoiceForLanguage.languageOf("en_GB"))
        assertNull(VoiceForLanguage.languageOf(" "))
    }

    // -- Choice order ---------------------------------------------------------------

    @Test
    fun `a language with no alias moves to an installed voice that speaks it`() {
        val decision = choose("zh", mapOf("en" to heartAlias), pickable = listOf(heart, chaowen, secondZh))

        assertEquals(VoiceChoice.Installed(chaowen.id, vits), decision.voice)
        assertEquals(Reason.InstalledVoice, decision.reason)
    }

    @Test
    fun `the language's primary beats an installed voice`() {
        val zhAlias = alias("id-ni", secondZh, speed = 0.9f, createdAt = 2)
        val decision = choose("zh", mapOf("en" to heartAlias, "zh" to zhAlias), pickable = listOf(heart, chaowen, secondZh))

        assertEquals(VoiceChoice.Alias("id-ni", secondZh.id, vits, 0.9f), decision.voice)
        assertEquals(Reason.LanguagePrimary, decision.reason)
        // The main alias is read as "the primary".
        assertEquals(VoiceChoice.Primary, choose("en", mapOf("en" to heartAlias, "zh" to zhAlias), pickable = listOf(heart)).voice)
    }

    /** A primary whose voice isn't on disk can't speak: an installed one does. */
    @Test
    fun `a primary whose voice is not pickable is skipped`() {
        val stale = alias("id-stale", secondZh, createdAt = 2)
        val decision = choose("zh", mapOf("en" to heartAlias, "zh" to stale), pickable = listOf(heart, chaowen))

        assertEquals(VoiceChoice.Installed(chaowen.id, vits), decision.voice)
    }

    @Test
    fun `nothing that speaks it keeps the main alias`() {
        val decision = choose("zh", mapOf("en" to heartAlias), pickable = listOf(heart, portuguese))

        assertEquals(VoiceChoice.Primary, decision.voice)
        assertEquals(Reason.NoVoiceForLanguage, decision.reason)
    }

    /** No alias at all: the service speaks its default voice, and a language's own voice goes first. */
    @Test
    fun `no alias still moves off the service default voice`() {
        assertEquals(VoiceChoice.Installed(chaowen.id, vits), choose("zh", emptyMap(), pickable = listOf(chaowen)).voice)
    }

    /**
     * Max's privacy rule: the auto-pick never sends text to a cloud provider
     * on its own. Only a cloud alias the user made this language's primary is
     * used, and the one that is the main alias.
     */
    @Test
    fun `an installed cloud voice is never picked, a cloud primary of the language is`() {
        val cloudZh = VoiceMeta(
            id = "cloud-api-v1:venice:tts-kokoro:zf_xiaobei",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "Xiaobei",
            languageCode = "zh-CN",
            sampleRate = 24_000,
            gender = "female",
        )
        assertEquals(VoiceChoice.Primary, choose("zh", mapOf("en" to heartAlias), pickable = listOf(heart, cloudZh)).voice)

        val cloudAlias = alias("id-cloud", cloudZh, createdAt = 2)
        val decision = choose("zh", mapOf("en" to heartAlias, "zh" to cloudAlias), pickable = listOf(heart, chaowen))
        assertEquals("id-cloud", (decision.voice as VoiceChoice.Alias).aliasId)
    }

    /**
     * Max 2026-12-03 (#325): a cloud voice is never a fallback, so a cloud
     * main alias doesn't read a language nothing here speaks: an on-device
     * alias does, else an installed voice, else the default voice.
     */
    @Test
    fun `nothing that speaks it never goes to a cloud main alias`() {
        val nova = VoiceMeta(
            id = "cloud-api-v1:openai:gpt-4o-mini-tts:nova",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "Nova",
            languageCode = "en-US",
            sampleRate = 24_000,
            gender = null,
        )
        val novaAlias = alias("id-nova", nova)
        val ptAlias = alias("id-pt", portuguese, speed = 1.2f, createdAt = 2)
        val withAlias = choose("zh", mapOf("en" to novaAlias, "pt" to ptAlias), pickable = listOf(nova, portuguese))
        assertEquals(VoiceChoice.Alias("id-pt", portuguese.id, portuguese.engine, 1.2f), withAlias.voice)
        assertEquals(Reason.NoVoiceForLanguage, withAlias.reason)
        assertEquals(
            VoiceChoice.Installed(heart.id, heart.engine),
            choose("zh", mapOf("en" to novaAlias), pickable = listOf(nova, heart)).voice,
        )
        // Nothing on the phone speaks it: no voice (#368), never the default voice that isn't there.
        assertEquals(VoiceChoice.None, choose("zh", mapOf("en" to novaAlias), pickable = listOf(nova)).voice)
        // Its own language is still its.
        assertEquals(VoiceChoice.Primary, choose("en", mapOf("en" to novaAlias), pickable = listOf(nova)).voice)
    }

    // -- Nothing can speak (#368, Max q14: no alias that has no voice) -----------------

    /** Setup skipped, nothing installed: no voice, where the default voice (Alba) used to be tried. */
    @Test
    fun `no alias and nothing installed is no voice`() {
        val decision = choose("en", emptyMap(), pickable = emptyList())

        assertEquals(VoiceChoice.None, decision.voice)
        assertEquals(Reason.NoVoiceForLanguage, decision.reason)
    }

    /** The main alias's engine was uninstalled: it isn't tried, and with nothing else there is no voice. */
    @Test
    fun `a main alias with no voice is not tried`() {
        assertEquals(VoiceChoice.None, choose("en", mapOf("en" to heartAlias), pickable = emptyList(), mainSpeaks = false).voice)
        assertEquals(VoiceChoice.None, choose("zh", mapOf("en" to heartAlias), pickable = emptyList(), mainSpeaks = false).voice)
    }

    /** As Speak does (#364): any alias that speaks comes before "no voice". */
    @Test
    fun `a main alias with no voice hands over to an alias that speaks`() {
        val ptAlias = alias("id-pt", portuguese, speed = 1.2f, createdAt = 2)
        val decision = choose("en", mapOf("en" to heartAlias, "pt" to ptAlias), pickable = listOf(portuguese), mainSpeaks = false)

        assertEquals(VoiceChoice.Alias("id-pt", portuguese.id, portuguese.engine, 1.2f), decision.voice)
    }

    /** The main alias is its language's primary but can't speak: an installed voice of the language reads. */
    @Test
    fun `a main alias with no voice gives its language to an installed voice`() {
        val other = PocketVoiceCatalog.voices.first { it.id != heart.id }
        val decision = choose("en", mapOf("en" to heartAlias), pickable = listOf(other), mainSpeaks = false)

        assertEquals(VoiceChoice.Installed(other.id, other.engine), decision.voice)
        assertEquals(Reason.InstalledVoice, decision.reason)
    }

    @Test
    fun `the log line says when there is no voice`() {
        assertEquals(
            "share lang=en main=${heart.id} -> no voice",
            VoiceForLanguage.describe("share", choose("en", mapOf("en" to heartAlias), emptyList(), mainSpeaks = false), heart.id),
        )
    }

    @Test
    fun `German finds Pocket German, the voice shared with system TTS`() {
        // #59 made the detector return de; the reader and system TTS (#60)
        // both reach Pocket German through installedVoiceFor. A primary on
        // Pocket's Kathleen hears German's default: Kathleen is English Pocket's alone (#259).
        val pocketDe = PocketLanguages.GERMAN
        val german = pocketDe.voices
        val decision = choose("de", mapOf("en" to heartAlias), pickable = listOf(heart, portuguese) + german)

        assertEquals(VoiceChoice.Installed(pocketDe.defaultVoiceId, pocketDe.engine), decision.voice)
        assertEquals(german.first(), VoiceForLanguage.installedVoiceFor("de", listOf(heart, portuguese) + german))
    }

    @Test
    fun `installedVoiceFor never returns a cloud voice`() {
        val cloudPortuguese = portuguese.copy(id = "cloud-api:p:m:pf_dora", engine = CloudApiVoiceCatalog.ENGINE)

        assertNull(VoiceForLanguage.installedVoiceFor("pt", listOf(heart, cloudPortuguese)))
        assertEquals(portuguese, VoiceForLanguage.installedVoiceFor("pt", listOf(cloudPortuguese, portuguese)))
    }

    // -- Log line ----------------------------------------------------------------

    @Test
    fun `the log line names the language, the primary and the choice`() {
        val decision = choose("zh", mapOf("en" to heartAlias), pickable = listOf(chaowen))

        assertEquals(
            "article lang=zh main=${heart.id} -> ${chaowen.id} (installed voice)",
            VoiceForLanguage.describe("article", decision, heart.id),
        )
    }

    // -- Helpers ------------------------------------------------------------------

    /** On an English phone. */
    private fun choose(language: String, primaries: Map<String, VoiceAlias>, pickable: List<VoiceMeta>, mainSpeaks: Boolean = true) =
        VoiceForLanguage.choose(language, PrimaryAliases(primaries, emptyMap(), primaries.values.toList(), home = "en"), pickable, mainSpeaks)

    private fun alias(id: String, voice: VoiceMeta, speed: Float = 1.0f, createdAt: Long = 0L) =
        VoiceAlias(
            id = id,
            name = id,
            engine = voice.engine,
            voiceId = voice.id,
            speed = speed,
            effectPreset = "NONE",
            createdAt = createdAt,
        )
}
