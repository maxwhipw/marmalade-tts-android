package app.marmalade.tts.service

import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [TtsRouter.resolveAlias]'s caller-named alias, which the reader uses to
 * read an article in a voice that speaks its language.
 */
class TtsRouterTest {

    private val settings = FakePreprocessSettings()

    private val kathleen = alias(id = "uuid-kathleen", name = "Kathleen", voiceId = "pocket-tts-en-v2026_04:kathleen")

    private fun alias(id: String, name: String, voiceId: String) =
        VoiceAlias(
            id = id,
            name = name,
            engine = voiceId.substringBefore(':'),
            voiceId = voiceId,
            speed = 1f,
            effectPreset = "NONE",
            createdAt = 0L,
        )

    private fun routerWith(vararg aliases: VoiceAlias, noVoice: Set<String> = emptySet()) = TtsRouter(
        aliasDao = MapAliasDao(aliases.toList()),
        primaryAliases = fakePrimaryAliases(settings, MapAliasDao(aliases.toList()), works = { it !in noVoice }),
        emptyVoiceCheck = { voiceId -> EmptyVoice.NoVoice.takeIf { voiceId in noVoice } },
    )

    // -- An alias named by the caller (the reader's article-language switch) ---

    @Test
    fun `a named alias wins over the primary`() = runBlocking {
        val fr = alias("uuid-fr", "Estelle", "pocket-tts-fr:estelle")
        val router = routerWith(kathleen, fr)
        settings.setOldPrimary(kathleen.id)

        assertEquals(fr, router.resolveAlias(fr.id))
        assertEquals(kathleen, router.resolveAlias(null))
    }

    /** Deleted mid-article: read on in the primary rather than fail. */
    @Test
    fun `a named alias that no longer exists falls back to the primary`() = runBlocking {
        val router = routerWith(kathleen)
        settings.setOldPrimary(kathleen.id)

        assertEquals(kathleen, router.resolveAlias("uuid-deleted"))
    }

    /** #346 q14: an alias whose voice went away (its engine deleted) is read past like a deleted one. */
    @Test
    fun `a named alias with no voice falls back to the primary`() = runBlocking {
        val fr = alias("uuid-fr", "Estelle", "pocket-tts-fr:estelle")
        val router = routerWith(kathleen, fr, noVoice = setOf(fr.voiceId))
        settings.setOldPrimary(kathleen.id)

        assertEquals(kathleen, router.resolveAlias(fr.id))
    }

    /** Max 2026-12-03 (#325): a cloud voice never stands in, also not for a deleted alias. */
    @Test
    fun `a named alias that no longer exists never falls back to a cloud primary`() = runBlocking {
        val nova = alias("uuid-nova", "Nova", "cloud-api-v1:openai:gpt-4o-mini-tts:nova")
        val router = routerWith(nova)
        settings.setOldPrimary(nova.id)

        assertEquals(null, router.resolveAlias("uuid-deleted"))
        assertEquals("unnamed: the main alias, as asked", nova, router.resolveAlias(null))
    }

    private class MapAliasDao(private val rows: List<VoiceAlias>) : VoiceAliasDao {
        override fun getAll(): Flow<List<VoiceAlias>> = flowOf(rows)
        override suspend fun findById(id: String) = rows.firstOrNull { it.id == id }
        override suspend fun findByName(name: String) = rows.firstOrNull { it.name == name }
        override suspend fun upsert(alias: VoiceAlias) = Unit
        override suspend fun insert(alias: VoiceAlias) = Unit
        override suspend fun update(alias: VoiceAlias) = 0
        override suspend fun delete(id: String) = Unit
        override suspend fun repointEngine(fromEngine: String, toEngine: String) = Unit
        override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) = Unit
    }
}
