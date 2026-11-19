package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VoicePathResolver
import app.marmalade.tts.data.cloud.CloudModel
import app.marmalade.tts.data.cloud.CloudProvider
import app.marmalade.tts.data.cloud.CloudProviderDirectory
import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for the drill-down model shared by the alias editor's sheet and
 * the full-screen picker.
 *
 * The rule worth pinning is the degenerate middle level: a source with one
 * model must be skipped in BOTH directions. Skipping it on the way in but not
 * on the way out makes Back look broken — you tap it and the same voice list
 * comes back, because you only moved from (source, model) to (source, null),
 * which renders a one-item model list nobody asked for.
 */
class VoiceTreeTest {

    private val venice = CloudProvider(
        id = "venice",
        displayName = "Venice",
        baseUrl = "https://api.venice.ai/api/v1",
        keyHint = "",
        discoverVoices = true,
        models = listOf(
            CloudModel("tts-kokoro", "Kokoro", listOf("af_heart", "am_adam"), 24_000),
            CloudModel("tts-elevenlabs-turbo-v2-5", "ElevenLabs", listOf("Alice"), 44_100),
        ),
    )

    private val cloudPaths = VoicePathResolver(
        CloudProviderDirectory { id -> venice.takeIf { id == "venice" } },
    )

    /** No cloud providers configured — on-device ids resolve from the catalog. */
    private val localPaths = VoicePathResolver { null }

    private fun localVoice(name: String) = VoiceMeta(
        id = PocketVoiceCatalog.voiceId(name.lowercase()),
        engine = PocketVoiceCatalog.ENGINE,
        displayName = name,
        languageCode = "en-US",
        sampleRate = 24_000,
        gender = null,
    )

    private fun cloudVoice(model: String, name: String) = VoiceMeta(
        id = CloudApiVoiceCatalog.voiceId("venice", model, name),
        engine = CloudApiVoiceCatalog.ENGINE,
        displayName = name,
        languageCode = "en-US",
        sampleRate = 24_000,
        gender = null,
    )

    @Test
    fun `on-device engine yields one source with one model`() {
        val tree = buildVoiceTree(listOf(localVoice("Mary"), localVoice("Rita")), localPaths)

        assertEquals(1, tree.size)
        assertEquals(1, tree.single().models.size)
        assertEquals(2, tree.single().voiceCount)
        assertTrue(!tree.single().isCloud)
    }

    @Test
    fun `a cloud provider splits into one model per hosted model`() {
        val tree = buildVoiceTree(
            listOf(
                cloudVoice("tts-kokoro", "af_heart"),
                cloudVoice("tts-kokoro", "am_adam"),
                cloudVoice("tts-elevenlabs-turbo-v2-5", "Alice"),
            ),
            cloudPaths,
        )

        val source = tree.single()
        assertTrue(source.isCloud)
        assertEquals(2, source.models.size)
        assertEquals(3, source.voiceCount)
    }

    @Test
    fun `on-device sources sort above cloud ones`() {
        val tree = buildVoiceTree(
            listOf(cloudVoice("tts-kokoro", "af_heart"), localVoice("Mary")),
            cloudPaths,
        )

        assertEquals(listOf(false, true), tree.map { it.isCloud })
    }

    @Test
    fun `voices sort by display name within a model`() {
        val tree = buildVoiceTree(
            listOf(localVoice("Stephen"), localVoice("mary"), localVoice("Rita")),
            localPaths,
        )

        assertEquals(
            listOf("mary", "Rita", "Stephen"),
            tree.single().models.single().voices.map { it.displayName },
        )
    }

    @Test
    fun `curated sortOrder outranks display name within a model`() {
        // A catalog's curated order rides on sortOrder; alphabetical is only
        // the fallback (999 default).
        val tree = buildVoiceTree(
            listOf(
                localVoice("Alba"),
                localVoice("Ramone").copy(sortOrder = 0),
                localVoice("Javert").copy(sortOrder = 1),
            ),
            localPaths,
        )

        assertEquals(
            listOf("Ramone", "Javert", "Alba"),
            tree.single().models.single().voices.map { it.displayName },
        )
    }

    @Test
    fun `entering a single-model source skips straight to its voices`() {
        val tree = buildVoiceTree(listOf(localVoice("Mary")), localPaths)
        val source = tree.single()

        val state = VoicePickerState().selectSourceIn(tree, source.name)

        assertEquals(source.name, state.source)
        assertEquals(source.models.single().name, state.model)
    }

    @Test
    fun `entering a multi-model source stops at the model list`() {
        val tree = buildVoiceTree(
            listOf(cloudVoice("tts-kokoro", "af_heart"), cloudVoice("tts-elevenlabs-turbo-v2-5", "Alice")),
            cloudPaths,
        )

        val state = VoicePickerState().selectSourceIn(tree, tree.single().name)

        assertEquals(tree.single().name, state.source)
        assertNull(state.model)
    }

    @Test
    fun `back out of a single-model source clears both levels at once`() {
        val tree = buildVoiceTree(listOf(localVoice("Mary")), localPaths)
        val entered = VoicePickerState().selectSourceIn(tree, tree.single().name)

        val state = entered.back(tree)

        assertNull(state.source)
        assertNull(state.model)
        assertTrue(state.atTopLevel())
    }

    @Test
    fun `back out of a multi-model source unwinds one level at a time`() {
        val tree = buildVoiceTree(
            listOf(cloudVoice("tts-kokoro", "af_heart"), cloudVoice("tts-elevenlabs-turbo-v2-5", "Alice")),
            cloudPaths,
        )
        val atVoices = VoicePickerState(source = tree.single().name, model = "Kokoro")

        val atModels = atVoices.back(tree)
        assertEquals(tree.single().name, atModels.source)
        assertNull(atModels.model)

        assertTrue(atModels.back(tree).atTopLevel())
    }

    @Test
    fun `back clears an active search before touching the hierarchy`() {
        val tree = buildVoiceTree(listOf(localVoice("Mary")), localPaths)
        val searching = VoicePickerState(source = tree.single().name, query = "bel")

        val state = searching.back(tree)

        assertEquals("", state.query)
        assertEquals(tree.single().name, state.source)
    }

    @Test
    fun `search matches voice, model and source names`() {
        val tree = buildVoiceTree(
            listOf(
                cloudVoice("tts-kokoro", "af_heart"),
                cloudVoice("tts-elevenlabs-turbo-v2-5", "Alice"),
                localVoice("Mary"),
            ),
            cloudPaths,
        )

        assertEquals(listOf("Alice"), searchVoiceTree(tree, "ali").map { it.voice.displayName })
        // Matching the model name returns every voice under it, even though
        // none of them is called "kokoro".
        assertEquals(listOf("af_heart"), searchVoiceTree(tree, "kokoro").map { it.voice.displayName })
        // Matching the source returns everything it hosts.
        assertEquals(2, searchVoiceTree(tree, "venice").size)
    }

    @Test
    fun `search hits carry the path that disambiguates duplicate names`() {
        val tree = buildVoiceTree(
            listOf(cloudVoice("tts-elevenlabs-turbo-v2-5", "Alice")),
            cloudPaths,
        )

        val hit = searchVoiceTree(tree, "alice").single()

        assertTrue("expected source and model in '${hit.path}'", hit.path.contains("›"))
    }

    @Test
    fun `an on-device search hit names its engine once`() {
        val tree = buildVoiceTree(listOf(localVoice("Mary")), localPaths)

        val hit = searchVoiceTree(tree, "mary").single()

        // #64: "Kitten Nano › Kitten Nano" (an engine named twice) read as noise next to the name.
        assertEquals(tree.single().name, hit.path)
    }

    @Test
    fun `blank search matches nothing rather than everything`() {
        val tree = buildVoiceTree(listOf(localVoice("Mary")), localPaths)

        assertTrue(searchVoiceTree(tree, "   ").isEmpty())
    }

    @Test
    fun `language sections keep the list's order and never split a language`() {
        // The leaf list is already sorted by each catalog's curated sortOrder,
        // so sectioning must preserve that order rather than re-sort. Sections
        // are also what the headers are drawn from: a language appearing twice
        // would draw its header twice.
        val voices = listOf(
            multiLangVoice("Lada", "uk-UA"),
            multiLangVoice("Salka", "is-IS"),
            multiLangVoice("Bui", "is-IS"),
            multiLangVoice("NST", "sv-SE"),
        )

        val sections = groupVoicesByLanguage(voices)

        assertEquals(listOf("uk-UA", "is-IS", "sv-SE"), sections.map { it.languageCode })
        assertEquals(listOf("Salka", "Bui"), sections[1].voices.map { it.displayName })
        assertEquals(voices.size, sections.sumOf { it.voices.size })
    }

    @Test
    fun `a single-language list is one section, which the UI draws unlabelled`() {
        val sections = groupVoicesByLanguage(listOf(localVoice("Mary"), localVoice("Javert")))

        assertEquals(1, sections.size)
        assertEquals("en-US", sections.single().languageCode)
        assertTrue(groupVoicesByLanguage(emptyList()).isEmpty())
    }

    private fun multiLangVoice(name: String, language: String) = VoiceMeta(
        id = "vits-marmalade-v1:$name",
        engine = "vits-marmalade-v1",
        displayName = name,
        languageCode = language,
        sampleRate = 22_050,
        gender = null,
    )
}
