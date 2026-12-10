package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #385 (Max, 2026-12-09): Ramone, shipped since 1.x, shows as Lukas. An alias the app named after him
 * follows the rename; an alias the user named stays as it is.
 */
class VoiceRenamesTest {

    private val ramone = PocketVoiceCatalog.voiceId("ramone")

    private fun alias(id: String, name: String, voiceId: String = ramone) = VoiceAlias(
        id = id,
        name = name,
        engine = voiceId.substringBefore(':'),
        voiceId = voiceId,
        speed = 1.0f,
        effectPreset = "none",
        createdAt = 0L,
    )

    private suspend fun names(aliases: FakeAliasDao) = aliases.getAll().first().associate { it.id to it.name }

    @Test
    fun `an alias the app named Ramone becomes Lukas, a name the user gave stays`() = runTest {
        val aliases = FakeAliasDao(
            listOf(
                alias("auto", "Ramone"),
                alias("user", "Narrator"),
                // The user's own choice of words around his name isn't the app's name.
                alias("mine", "Ramone reads"),
                // On another voice, "Ramone" is the user's name for it.
                alias("other", "Ramone 3", PocketVoiceCatalog.voiceId("alba")),
            ),
        )
        val settings = FakeSettings(ramone)

        renameAutoNamedAliases(aliases, settings)

        assertEquals(mapOf("auto" to "Lukas", "user" to "Narrator", "mine" to "Ramone reads", "other" to "Ramone 3"), names(aliases))
        assertEquals("Lukas", SharedVoices.byKey("ramone")!!.displayName)
        // The rest of the alias is untouched.
        assertEquals(alias("auto", "Lukas"), aliases.getAll().first().first { it.id == "auto" })
    }

    @Test
    fun `numbered names keep their number, and a taken name gets the next free one`() = runTest {
        val aliases = FakeAliasDao(
            listOf(
                alias("one", "Ramone"),
                alias("two", "Ramone 2"),
                alias("taken", "Lukas", PocketVoiceCatalog.voiceId("alba")),
            ),
        )

        renameAutoNamedAliases(aliases, FakeSettings(ramone))

        // "Lukas" is the user's alias on Alba, so the first takes the next free name, "Lukas 2", and the second,
        // whose own "Lukas 2" is now taken, "Lukas 3".
        assertEquals(mapOf("one" to "Lukas 2", "two" to "Lukas 3", "taken" to "Lukas"), names(aliases))
        assertEquals(3, names(aliases).values.toSet().size)
    }

    @Test
    fun `it runs once, so an alias the user later names Ramone keeps the name`() = runTest {
        val aliases = FakeAliasDao(listOf(alias("auto", "Ramone")))
        val settings = FakeSettings(ramone)
        renameAutoNamedAliases(aliases, settings)
        assertEquals(setOf("ramone"), settings.voiceRenamesApplied.first())

        aliases.upsert(alias("auto", "Ramone"))
        renameAutoNamedAliases(aliases, settings)

        assertEquals(mapOf("auto" to "Ramone"), names(aliases))
    }
}
