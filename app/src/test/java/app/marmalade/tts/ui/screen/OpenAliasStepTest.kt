package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import org.junit.Assert.assertEquals
import org.junit.Test

/** A tap on an alias notice reaching the Aliases tab (#302; review F10, F13). */
class OpenAliasStepTest {

    private fun alias(id: String) = VoiceAlias(
        id = id, name = id, engine = PocketVoiceCatalog.ENGINE, voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )

    private val aliases = listOf(alias("alba"), alias("greta"))

    @Test
    fun `nothing asked, or the aliases not read yet - wait`() {
        assertEquals(OpenAliasStep.Wait, openAliasStep(null, loaded = true, aliases, unsavedEdits = false))
        assertEquals(OpenAliasStep.Wait, openAliasStep("greta", loaded = false, emptyList(), unsavedEdits = false))
    }

    @Test
    fun `the alias exists - its editor opens`() {
        assertEquals(OpenAliasStep.Open(aliases[1]), openAliasStep("greta", loaded = true, aliases, unsavedEdits = false))
    }

    @Test
    fun `a deleted alias - the request is dropped and the user stays on the list`() {
        assertEquals(OpenAliasStep.Drop, openAliasStep("gone", loaded = true, aliases, unsavedEdits = false))
        assertEquals(OpenAliasStep.Drop, openAliasStep("gone", loaded = true, emptyList(), unsavedEdits = false))
    }

    @Test
    fun `an editor with unsaved edits is never replaced`() {
        assertEquals(OpenAliasStep.Drop, openAliasStep("greta", loaded = true, aliases, unsavedEdits = true))
    }
}
