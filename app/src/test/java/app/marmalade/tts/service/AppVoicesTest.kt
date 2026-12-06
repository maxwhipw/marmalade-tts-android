package app.marmalade.tts.service

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** #343 (Max 2026-12-05): "We don't expose voices to apps, we expose aliases to apps." */
class AppVoicesTest {

    private fun voice(id: String, language: String) = VoiceMeta(id, id.substringBefore(':'), id.substringAfter(':'), language, 24_000, null)

    private fun alias(name: String, voiceId: String, language: String? = null) = VoiceAlias(
        id = "id-$name", name = name, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    ).let { if (language != null) it.withLanguage(language) else it }

    private val alba = voice("pocket-tts-en-v2026_04:alba", "en-US")
    private val jane = voice("pocket-tts-en-v2026_04:jane", "en-GB")
    private val nova = "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:nova"

    private fun languageOf(alias: VoiceAlias): String =
        if (PrimaryAliases.isCloud(alias)) alias.cloudLanguage!! else PrimaryAliases.onDeviceLanguageOf(alias.voiceId) ?: "en"

    private fun of(
        aliases: List<VoiceAlias>,
        primaries: Set<String> = aliases.mapTo(HashSet()) { it.id },
        onPhone: List<VoiceMeta> = listOf(alba, jane),
        keyed: (String) -> Boolean = { true },
    ) = AppVoices.of(aliases, primaries, ::languageOf, onPhone, { it }, keyed)

    @Test
    fun `an on-device alias is listed by its name in its voice's language and region`() {
        val listed = of(listOf(alias("Narrator", alba.id), alias("Jane", jane.id)))
        assertEquals(listOf("Narrator" to "en-US", "Jane" to "en-GB"), listed.map { it.name to it.tag })
        assertEquals(listOf(listOf("en-US"), listOf("en-GB")), listed.map { it.languages })
    }

    @Test
    fun `an alias whose voice isn't on the phone is not listed`() {
        assertEquals(emptyList<String>(), of(listOf(alias("Estelle", "pocket-tts-fr:estelle"))).map { it.name })
    }

    @Test
    fun `a cloud alias is listed in its one language when its provider has a key, after the on-device ones`() {
        val aliases = listOf(alias("Nova · German", nova, "de"), alias("Narrator", alba.id))
        assertEquals(listOf("Narrator", "Nova · German"), of(aliases).map { it.name })
        assertEquals("de", of(aliases).last().tag)
        assertEquals(listOf("Narrator"), of(aliases, keyed = { it != "openai" }).map { it.name })
    }

    /** A cloud voice is never a fallback (#325): a cloud alias that is no primary is listed (an app may pick it) but counts for no language. */
    @Test
    fun `a cloud alias that is no primary counts for no language`() {
        val cloud = alias("Nova", nova, "de")
        assertEquals(listOf("de"), of(listOf(cloud)).single().languages)
        assertEquals(emptyList<String>(), of(listOf(cloud), primaries = emptySet()).single().languages)
    }

    /** #267: a screen-reader grace user's Siwis alias counts for every language she reads. */
    @Test
    fun `a grace user's Siwis alias counts for her languages`() {
        assumeTrue(ScreenReaderGrace.SIWIS_CLEARED)
        val siwis = voice(ScreenReaderGrace.SIWIS, "fr-FR")
        val listed = of(listOf(alias("Siwis", siwis.id)), onPhone = listOf(siwis)).single()
        assertEquals("fr-FR", listed.tag)
        assertEquals(ScreenReaderGrace.languagesOf(siwis), listed.languages)
    }
}
