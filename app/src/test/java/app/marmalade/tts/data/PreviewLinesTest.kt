package app.marmalade.tts.data

import app.marmalade.tts.data.cloud.CloudModel
import app.marmalade.tts.data.cloud.CloudProvider
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.UserLanguages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A voice preview speaks the engine's language (#182). */
class PreviewLinesTest {

    /** Every row the app seeds (MarmaladeTtsApplication's catalog seed). */
    private val catalogVoices: List<VoiceMeta> =
        PocketVoiceCatalog.voices +
            PocketLanguages.all.flatMap { it.voices } +
            SmallPocket.voices +
            VitsVoiceCatalog.voices

    /** A Kokoro-style row, as a cloud Kokoro voice gets ("🇯🇵 Alpha", ja-JP). */
    private fun kokoroStyle(key: String): VoiceMeta {
        val model = CloudModel("tts-kokoro", "Kokoro", listOf(key))
        val venice = CloudProvider("venice", "Venice", "https://api.venice.ai/api/v1", "venice.ai", true, listOf(model))
        return CloudApiVoiceCatalog.voiceMeta(venice, model, key)
    }

    /** A single-speaker pack's voice. */
    private fun vits(packId: String): VoiceMeta =
        VitsVoiceCatalog.voices.first { it.id == VitsVoiceCatalog.voiceId(packId) }

    @Test
    fun `every language an engine or voice pack speaks has a line`() {
        val spoken = catalogVoices.mapTo(sortedSetOf()) { UserLanguages.code(it.languageCode) }
        assertEquals(emptySet<String>(), spoken - PreviewLines.lines.keys)
        // The issue's list, so a language can't drop out with its last voice.
        assertTrue(
            PreviewLines.lines.keys.containsAll(listOf("en", "es", "fr", "de", "it", "pt", "nl", "hi", "ja", "zh")),
        )
    }

    @Test
    fun `each language has one name slot and a nameless line`() {
        PreviewLines.lines.forEach { (code, line) ->
            assertEquals(code, 1, Regex("%s").findAll(line.named).count())
            assertFalse(code, "%" in line.plain)
            // Long enough to count as a latency sample (VoiceLatency.record).
            assertTrue(code, line.plain.length >= 10) // VoiceLatency.MIN_CHARS
        }
    }

    @Test
    fun `a non-Latin language's lines hold no Latin letters to spell out`() {
        listOf("hi", "ja", "zh", "uk", "kk").forEach { code ->
            val line = PreviewLines.lines.getValue(code)
            assertFalse(code, Regex("[A-Za-z]").containsMatchIn(line.named.replace("%s", "") + line.plain))
        }
    }

    @Test
    fun `a shared voice previews in the engine's language, not its speaker's`() {
        // Every offered voice is a native since #259; the line still follows the engine, for the rows
        // cross-language use would bring back.
        val kathleenOnSpanish = VoiceMeta("${PocketLanguages.SPANISH.engine}:kathleen", PocketLanguages.SPANISH.engine, "Kathleen", PocketLanguages.SPANISH.languageTag, 24000, null)
        assertEquals("Hola, soy Kathleen.", PreviewLines.lineFor(kathleenOnSpanish))
        assertEquals("Hola, soy Javier.", PreviewLines.lineFor(PocketLanguages.SPANISH.voices.first { it.id.endsWith(":zerocool") }))
        assertEquals("Hallo, ich bin Thorsten.", PreviewLines.lineFor(PocketLanguages.GERMAN.voices.first { it.id.endsWith(":thorsten") }))
        val english = PocketVoiceCatalog.voices.first { it.id.endsWith(":kathleen") }
        assertEquals("Hello, I'm Kathleen.", PreviewLines.lineFor(english))
    }

    @Test
    fun `Hindi, Japanese and Chinese voices with Latin names get the nameless line`() {
        PocketLanguages.HINDI.voices.forEach {
            assertEquals("नमस्ते, आपसे मिलकर खुशी हुई।", PreviewLines.lineFor(it))
        }
        PocketLanguages.JAPANESE.voices.forEach {
            assertEquals("はじめまして。よろしくお願いします。", PreviewLines.lineFor(it))
        }
        assertEquals("你好，很高兴认识你。", PreviewLines.lineFor(vits(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)))
        assertEquals("はじめまして。よろしくお願いします。", PreviewLines.lineFor(kokoroStyle("jf_alpha")))
    }

    @Test
    fun `a name in the line's own script goes in`() {
        val voice = VoiceMeta("x:y", "x", "まひろ", "ja-JP", 24_000, null)
        assertEquals("こんにちは、まひろです。", PreviewLines.lineFor(voice))
        val hindi = VoiceMeta("x:y", "x", "राधा", "hi-IN", 24_000, null)
        assertEquals("नमस्ते, मैं राधा हूँ।", PreviewLines.lineFor(hindi))
    }

    @Test
    fun `a VITS row's note and a Kokoro flag are not part of the name`() {
        // A VITS row as the Icelandic packs had it (#235 dropped them; the line stays).
        val icelandic = VoiceMeta("x:y", "x", "Búi (Icelandic)", "is-IS", 22_050, null)
        assertEquals("Halló, ég heiti Búi.", PreviewLines.lineFor(icelandic))
        assertEquals("Hola, soy Dora.", PreviewLines.lineFor(kokoroStyle("ef_dora")))
    }

    @Test
    fun `a name without letters, or a language without a line, still previews`() {
        assertEquals(
            "Bonjour, voici ma voix.",
            PreviewLines.lineFor(VoiceMeta("x:2181", "x", "2181", "fr-FR", 24_000, null)),
        )
        assertEquals(
            "Hello, I'm Ana.",
            PreviewLines.lineFor(VoiceMeta("x:ana", "x", "Ana", "ko-KR", 24_000, null)),
        )
    }
}
