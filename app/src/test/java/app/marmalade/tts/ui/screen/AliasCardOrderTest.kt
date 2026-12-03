package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.aliasCardOrder
import app.marmalade.tts.data.db.VoiceAlias
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Aliases tab's card order (#296, #308 L14): ids, never names. */
class AliasCardOrderTest {

    // Names differ from ids, as they do on a phone (ids are UUIDs).
    private fun alias(id: String, name: String) = VoiceAlias(
        id = id, name = name, engine = PocketVoiceCatalog.ENGINE, voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )

    private val greta = alias("id-1", "Greta")
    private val news = alias("id-2", "News")
    private val alba = alias("id-3", "Alba")

    private fun names(list: List<VoiceAlias>) = list.map { it.name }

    @Test
    fun `the primary comes first though it was created last`() {
        assertEquals(listOf("Alba", "Greta", "News"), names(aliasCardOrder(listOf(greta, news, alba), setOf("id-3"), emptySet())))
    }

    @Test
    fun `aliases routing an app come before unrouted ones, creation order inside each group`() {
        assertEquals(
            listOf("Alba", "News", "Greta"),
            names(aliasCardOrder(listOf(greta, news, alba), setOf("id-3"), setOf("id-2"))),
        )
    }

    @Test
    fun `no primary keeps creation order apart from routing`() {
        assertEquals(listOf("Greta", "News", "Alba"), names(aliasCardOrder(listOf(greta, news, alba), emptySet(), emptySet())))
    }
}
