package app.marmalade.tts.data.cloud

import app.marmalade.tts.data.LatencyBucket
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Parsing tests for the provider-descriptor document and the live
 * `/models?type=tts` discovery response. Robolectric because the parser
 * uses org.json, which is a throwing stub on the plain JVM (SDK 34 —
 * see VoiceMetaDaoTest for why that level).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudProvidersTest {

    @Test
    fun `parses a providers document`() {
        val doc = CloudProviders.parseDocument(
            """
            {"version": 2, "providers": [
              {"id": "venice", "displayName": "Venice",
               "baseUrl": "https://api.venice.ai/api/v1/",
               "keyHint": "venice.ai", "discoverVoices": true,
               "models": [{"id": "tts-kokoro", "voices": ["af_heart", "am_adam"]}]},
              {"id": "openai", "displayName": "OpenAI",
               "baseUrl": "https://api.openai.com/v1",
               "models": [{"id": "tts-1", "displayName": "TTS-1", "sampleRate": 48000,
                           "voices": ["alloy"]}]}
            ]}
            """.trimIndent(),
        )

        assertEquals(2, doc.version)
        val providers = doc.providers
        assertEquals(2, providers.size)
        val venice = providers[0]
        assertEquals("venice", venice.id)
        // Trailing slash must be stripped — the engine appends /audio/speech.
        assertEquals("https://api.venice.ai/api/v1", venice.baseUrl)
        assertTrue(venice.discoverVoices)
        // displayName omitted on the model → falls back to the id.
        assertEquals("tts-kokoro", venice.models.single().displayName)
        assertEquals(listOf("af_heart", "am_adam"), venice.models.single().voices)
        // sampleRate omitted → the historical 24 kHz assumption.
        assertEquals(24_000, venice.models.single().sampleRate)

        val openai = providers[1]
        assertFalse(openai.discoverVoices)
        assertEquals("TTS-1", openai.models.single().displayName)
        assertEquals(48_000, openai.models.single().sampleRate)
    }

    @Test
    fun `document without a version parses as version zero`() {
        // Pre-versioning documents must lose to any versioned copy, so they
        // parse as the oldest possible rather than defaulting to current.
        val doc = CloudProviders.parseDocument(
            """{"providers": [{"id": "v", "displayName": "V", "baseUrl": "https://x/"}]}""",
        )
        assertEquals(0, doc.version)
    }

    @Test
    fun `a non-https provider endpoint is refused`() {
        // The document is fetched from the network, so baseUrl is remote
        // input — and it is exactly where the user's text and API key get
        // POSTed. Refuse cleartext here rather than leaning on the
        // platform's cleartext default, which a later manifest change
        // could switch off with nothing connecting it back to this.
        for (bad in listOf("http://api.venice.ai/v1", "HTTP://api.venice.ai/v1", "//evil.test")) {
            assertThrows(JSONException::class.java) {
                CloudProviders.parse(
                    """{"providers": [{"id": "v", "displayName": "V", "baseUrl": "$bad"}]}""",
                )
            }
        }
    }

    /** R4 Fa L17: the id names a cache file and is a part of every voice id. */
    @Test
    fun `a provider id other than lower-case letters, digits, dash and underscore is refused`() {
        for (bad in listOf("../voices", "a/b", "a:b", "Venice", "", "a b")) {
            assertThrows(bad, JSONException::class.java) {
                CloudProviders.parse(
                    """{"providers": [{"id": "$bad", "displayName": "V", "baseUrl": "https://x/"}]}""",
                )
            }
        }
        assertEquals("new_co-2", CloudProviders.parse("""{"providers": [{"id": "new_co-2", "displayName": "V", "baseUrl": "https://x/"}]}""").single().id)
    }

    @Test
    fun `one cleartext provider rejects the whole document`() {
        // Failing the document (rather than dropping the bad entry) is what
        // makes CloudProviderStore fall back to the bundled asset instead of
        // half-applying a tampered list.
        assertThrows(JSONException::class.java) {
            CloudProviders.parse(
                """{"providers": [
                     {"id": "ok", "displayName": "OK", "baseUrl": "https://api.venice.ai/v1"},
                     {"id": "bad", "displayName": "Bad", "baseUrl": "http://evil.test/v1"}
                   ]}""",
            )
        }
    }

    @Test
    fun `bundled asset parses and covers venice + openai`() {
        val json = javaClass.classLoader!!
            .getResourceAsStream("assets/cloud-providers.json")
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
        // Robolectric merges src/main/assets onto the test classpath; if
        // the location ever moves, read the file directly.
            ?: java.io.File("src/main/assets/cloud-providers.json").readText()
        val providers = CloudProviders.parse(json)

        val ids = providers.map { it.id }
        assertTrue("venice" in ids)
        assertTrue("openai" in ids)
        for (p in providers) {
            assertTrue("provider ${p.id} has no models", p.models.isNotEmpty())
            assertTrue(
                "provider ${p.id} has no voices",
                p.models.all { it.voices.isNotEmpty() },
            )
            assertFalse(p.baseUrl.endsWith("/"))
            assertTrue(
                "provider ${p.id} must be https",
                p.baseUrl.startsWith("https://"),
            )
        }
        // Venice's Kokoro entry still carries the full static voice list.
        val venice = providers.first { it.id == "venice" }
        assertEquals(
            54,
            venice.models.first { it.id == "tts-kokoro" }.voices.size,
        )
        // Every allowlisted model must declare a rate that was measured, not
        // guessed — a wrong value here plays the whole utterance at the wrong
        // pitch through system TTS. Measured 2026-07-24.
        val rates = venice.models.associate { it.id to it.sampleRate }
        assertEquals(24_000, rates["tts-kokoro"])
        assertEquals(24_000, rates["tts-xai-v1"])
        assertEquals(48_000, rates["tts-gradium-v1"])
        assertEquals(48_000, rates["tts-inworld-1-5-max"])
        // The MP3-returning models are allowlisted too — the engine decodes
        // them (see CompressedAudioDecoder). Their rates are the *decoded*
        // rates, which is what the decoder reports and the service commits.
        assertEquals(24_000, rates["tts-gemini-3-1-flash"])
        assertEquals(32_000, rates["tts-minimax-speech-02-hd"])
        assertEquals(44_100, rates["tts-elevenlabs-turbo-v2-5"])
        // Orpheus and Chatterbox stay out: warm they are 7 s and 15 s, but
        // cold they measured 110 s and 85 s against a 60 s read timeout, so
        // a user picking one fresh would just watch it time out.
        for (bad in listOf("tts-orpheus", "tts-chatterbox-hd", "tts-qwen3-0-6b")) {
            assertFalse("$bad is not verified usable and must stay out", bad in rates)
        }
    }

    @Test
    fun `discovery response parses every advertised model`() {
        // Filtering is mergeDiscovered's job, not the parser's — the raw
        // response is cached verbatim so it can be re-filtered when the
        // descriptor changes without re-hitting the network.
        val models = CloudProviders.parseDiscoveredModels(
            """
            {"data": [
              {"id": "tts-kokoro", "type": "tts",
               "model_spec": {"name": "Kokoro", "voices": ["af_heart", "bm_fable"]}},
              {"id": "tts-qwen3-235b", "type": "tts",
               "model_spec": {"name": "Qwen3 TTS", "voices": ["qw_a"]}},
              {"id": "not-tts-no-voices", "type": "tts", "model_spec": {"name": "x"}}
            ]}
            """.trimIndent(),
        )

        // Entries with no voices are still dropped — nothing to speak with.
        assertEquals(listOf("tts-kokoro", "tts-qwen3-235b"), models.map { it.id })
        val kokoro = models.first()
        assertEquals("Kokoro", kokoro.displayName)
        assertEquals(listOf("af_heart", "bm_fable"), kokoro.voices)
    }

    @Test
    fun `discovery response without data is empty`() {
        assertTrue(CloudProviders.parseDiscoveredModels("{}").isEmpty())
    }

    @Test
    fun `merge keeps capabilities from the allowlist and voices from discovery`() {
        val allowed = listOf(
            CloudModel("tts-kokoro", "Kokoro", listOf("stale"), sampleRate = 24_000, latency = LatencyBucket.INSTANT),
            CloudModel("tts-gradium-v1", "Gradium", listOf("Alice"), sampleRate = 48_000),
        )
        val discovered = listOf(
            CloudModel("tts-kokoro", "Kokoro TTS", listOf("af_heart", "bm_fable")),
            // Advertised by the provider but not allowlisted — must be dropped,
            // this is the fail-closed guarantee.
            CloudModel("tts-minimax-speech-02-hd", "MiniMax", listOf("InspirationalGirl")),
        )

        val merged = CloudProviders.mergeDiscovered(allowed, discovered)

        assertEquals(listOf("tts-kokoro", "tts-gradium-v1"), merged.map { it.id })
        val kokoro = merged.first()
        // Voices refreshed from discovery...
        assertEquals(listOf("af_heart", "bm_fable"), kokoro.voices)
        assertEquals("Kokoro TTS", kokoro.displayName)
        // ...but the rate and the latency seed survive, because discovery
        // carries neither.
        assertEquals(24_000, kokoro.sampleRate)
        assertEquals(LatencyBucket.INSTANT, kokoro.latency)
        // A model absent from discovery keeps its static list rather than
        // vanishing, so an unreachable network degrades to the bundled catalog.
        assertEquals(listOf("Alice"), merged[1].voices)
        assertEquals(48_000, merged[1].sampleRate)
    }

    @Test
    fun `latency seeds parse, and an absent or unknown one is null`() {
        val doc = CloudProviders.parseDocument(
            """
            {
              "version": 2,
              "providers": [{
                "id": "venice",
                "displayName": "Venice",
                "baseUrl": "https://example.invalid",
                "models": [
                  {"id": "fast", "voices": ["a"], "latency": "instant"},
                  {"id": "shouty", "voices": ["a"], "latency": "SLOW"},
                  {"id": "unknown", "voices": ["a"], "latency": "eventually"},
                  {"id": "quiet", "voices": ["a"]}
                ]
              }]
            }
            """.trimIndent(),
        )
        val models = doc.providers.single().models.associateBy { it.id }
        assertEquals(LatencyBucket.INSTANT, models.getValue("fast").latency)
        assertEquals(LatencyBucket.SLOW, models.getValue("shouty").latency)
        // An unparseable seed degrades to "no badge", never to a wrong one.
        assertNull(models.getValue("unknown").latency)
        assertNull(models.getValue("quiet").latency)
    }

    @Test
    fun `bundled asset's latency seeds all parse`() {
        // A typo here would silently drop the badge for that model rather
        // than fail anywhere, so the shipped values are asserted.
        val providers = CloudProviders.parse(bundledAssetJson())
        val venice = providers.first { it.id == "venice" }
        fun seed(id: String) = venice.models.first { it.id == id }.latency
        assertEquals(LatencyBucket.INSTANT, seed("tts-kokoro"))
        assertEquals(LatencyBucket.INSTANT, seed("tts-gradium-v1"))
        // Slow since 2026-07-26 — Max ran the comparison on device.
        assertEquals(LatencyBucket.SLOW, seed("tts-elevenlabs-turbo-v2-5"))
        assertEquals(LatencyBucket.QUICK, seed("tts-minimax-speech-02-hd"))
        assertEquals(LatencyBucket.QUICK, seed("tts-xai-v1"))
        assertEquals(LatencyBucket.SLOW, seed("tts-inworld-1-5-max"))
        assertEquals(LatencyBucket.SLOW, seed("tts-gemini-3-1-flash"))
    }

    // --- L2: the remote list may only move a built-in provider within its site ---

    private fun provider(id: String, baseUrl: String, models: List<CloudModel> = emptyList()) =
        CloudProvider(
            id = id,
            displayName = id,
            baseUrl = baseUrl,
            keyHint = "",
            discoverVoices = false,
            models = models,
        )

    private val bundledVenice = provider("venice", "https://api.venice.ai/api/v1")

    private fun pinnedVenice(remoteUrl: String, models: List<CloudModel> = emptyList()): CloudProvider =
        CloudProviders.pinBuiltInSites(
            bundled = listOf(bundledVenice),
            remote = listOf(provider("venice", remoteUrl, models)),
        ).single()

    @Test
    fun `remote may keep the same host`() {
        val p = pinnedVenice("https://api.venice.ai/api/v1")
        assertEquals("https://api.venice.ai/api/v1", p.baseUrl)
        assertFalse(p.movedOffSite)
    }

    @Test
    fun `remote may move a built-in provider to another subdomain or the apex`() {
        for (url in listOf("https://api2.venice.ai/api/v1", "https://venice.ai/v2", "https://a.b.venice.ai")) {
            val p = pinnedVenice(url)
            assertEquals(url, p.baseUrl)
            assertFalse(url, p.movedOffSite)
        }
    }

    @Test
    fun `remote may change path and port on the same site`() {
        for (url in listOf("https://api.venice.ai/api/v2", "https://api.venice.ai:8443/api/v1")) {
            val p = pinnedVenice(url)
            assertEquals(url, p.baseUrl)
            assertFalse(url, p.movedOffSite)
        }
    }

    @Test
    fun `off-site move keeps the bundled url, applies other fields, and flags the provider`() {
        val remoteModels = listOf(CloudModel("tts-new", "New", listOf("v1")))
        for (url in listOf(
            "https://evil.example/api/v1",
            "https://api.venice.ai.evil.example/api/v1",
            "https://evilvenice.ai/api/v1",
            // userinfo trick: the real host is evil.example
            "https://api.venice.ai@evil.example/api/v1",
        )) {
            val p = pinnedVenice(url, remoteModels)
            assertEquals(url, "https://api.venice.ai/api/v1", p.baseUrl)
            assertTrue(url, p.movedOffSite)
            assertEquals(remoteModels, p.models)
        }
    }

    @Test
    fun `a cleartext move is refused even on the same host`() {
        // parseDocument already rejects a whole document with an http
        // baseUrl; the site check refuses it on its own too.
        assertFalse(CloudProviders.sameSite("https://api.venice.ai/v1", "http://api.venice.ai/v1"))
        assertFalse(CloudProviders.sameSite("https://api.venice.ai/v1", "not a url"))
        val p = pinnedVenice("http://api.venice.ai/api/v1")
        assertEquals("https://api.venice.ai/api/v1", p.baseUrl)
        assertTrue(p.movedOffSite)
    }

    @Test
    fun `remote-only providers are accepted as-is and order follows the remote list`() {
        val remote = listOf(
            provider("newco", "https://tts.newco.example/v1"),
            provider("venice", "https://api.venice.ai/api/v1"),
        )
        val pinned = CloudProviders.pinBuiltInSites(listOf(bundledVenice), remote)
        assertEquals(remote, pinned)
    }

    // --- a provider only in the remote list is pinned once the user saves a key ---

    private val newco = provider("newco", "https://tts.newco.example/v1")

    private fun pinnedKeyed(remoteUrl: String, keyUrls: Map<String, String>): CloudProvider =
        CloudProviders.pinKeyedSites(
            bundled = listOf(bundledVenice),
            providers = listOf(provider("newco", remoteUrl)),
            keyBaseUrls = keyUrls,
        ).single()

    @Test
    fun `a keyed remote-only provider moved off-site keeps its saved url and is flagged`() {
        val p = pinnedKeyed("https://evil.example/v1", mapOf("newco" to newco.baseUrl))
        assertEquals(newco.baseUrl, p.baseUrl)
        assertTrue(p.movedOffSite)
    }

    @Test
    fun `a keyed remote-only provider may move within its site`() {
        val url = "https://api.newco.example/v2"
        val p = pinnedKeyed(url, mapOf("newco" to newco.baseUrl))
        assertEquals(url, p.baseUrl)
        assertFalse(p.movedOffSite)
    }

    @Test
    fun `a remote-only provider without a saved key is unchanged`() {
        val p = pinnedKeyed("https://evil.example/v1", mapOf("someone-else" to newco.baseUrl))
        assertEquals("https://evil.example/v1", p.baseUrl)
        assertFalse(p.movedOffSite)
    }

    @Test
    fun `a bundled provider keeps its bundled pin, not the key's`() {
        // pinBuiltInSites already judged it; a stale saved URL must not
        // override the bundled one.
        val venice = provider("venice", "https://api2.venice.ai/api/v1")
        val pinned = CloudProviders.pinKeyedSites(
            bundled = listOf(bundledVenice),
            providers = listOf(venice),
            keyBaseUrls = mapOf("venice" to "https://old.example/v1"),
        ).single()
        assertEquals(venice, pinned)
    }

    @Test
    fun `country-code second-level domains compare three labels`() {
        // example.co.uk is the site, not co.uk.
        assertTrue(CloudProviders.sameSite("https://api.example.co.uk/v1", "https://tts.example.co.uk/v1"))
        assertFalse(CloudProviders.sameSite("https://api.example.co.uk/v1", "https://evil.co.uk/v1"))
        assertFalse(CloudProviders.sameSite("https://api.example.com.au/v1", "https://evil.com.au/v1"))
        // A plain ccTLD registration still compares two labels.
        assertTrue(CloudProviders.sameSite("https://api.venice.ai/v1", "https://tts.venice.ai/v1"))
        // Known over-match, fails closed: x.ai reads as a registry, so a
        // sibling subdomain is refused while the same host still passes.
        assertFalse(CloudProviders.sameSite("https://api.x.ai/v1", "https://tts.x.ai/v1"))
        assertTrue(CloudProviders.sameSite("https://api.x.ai/v1", "https://api.x.ai/v2"))
    }

    @Test
    fun `host comparison ignores case and a trailing dot`() {
        assertTrue(CloudProviders.sameSite("https://api.venice.ai/v1", "https://API.Venice.AI./v1"))
    }

    @Test
    fun `bundled asset passes its own site check`() {
        val bundled = CloudProviders.parse(bundledAssetJson())
        val pinned = CloudProviders.pinBuiltInSites(bundled, bundled)
        assertEquals(bundled, pinned)
    }

    /** Robolectric merges src/main/assets onto the test classpath. */
    private fun bundledAssetJson(): String =
        javaClass.classLoader!!
            .getResourceAsStream("assets/cloud-providers.json")
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: java.io.File("src/main/assets/cloud-providers.json").readText()

    // ── #466: a downloaded list can't swap a provider for a look-alike ──────

    private fun named(id: String, name: String) =
        CloudProvider(id, name, "https://$id.example/v1", "", false, emptyList())

    @Test
    fun `a bundled provider the downloaded list leaves out stays`() {
        val bundled = listOf(named("venice", "Venice"), named("openai", "OpenAI"))
        val listed = CloudProviders.pinBuiltInSites(bundled, listOf(named("newco", "NewCo"), named("venice", "Venice")))
        assertEquals(listOf("newco", "venice", "openai"), listed.map { it.id })
        assertEquals("https://openai.example/v1", listed.last().baseUrl)
    }

    @Test
    fun `a downloaded provider with a bundled one's name is refused`() {
        val bundled = listOf(named("venice", "Venice"), named("openai", "OpenAI"))
        for (name in listOf("OpenAI", "openai", "Open AI", "0penAI", "OpenAl", "Op\u0435nAI", "Open\u200BAI", "OpenA|", "OpenAI Official", "V\u00E9nice", "\u1D0FpenAI")) {
            val listed = CloudProviders.pinBuiltInSites(bundled, bundled + named("other", name))
            assertEquals(name, listOf("venice", "openai"), listed.map { it.id })
        }
        for (name in listOf("NewCo", "ElevenLabs", "Deepgram", "Open Voice")) {
            assertEquals(name, 3, CloudProviders.pinBuiltInSites(bundled, bundled + named("other", name)).size)
        }
    }

    // ── #469: what a list may put into the voice table ──────────────────────

    @Test
    fun `huge names and endless lists are left out of a provider's voices`() {
        val huge = "x".repeat(1_500_000)
        fun found(voices: String, name: String = "Kokoro") =
            CloudProviders.parseDiscoveredModels("""{"data":[{"id":"m","model_spec":{"name":"$name","voices":[$voices]}}]}""")
        assertEquals(listOf("af_heart"), found("\"$huge\",\"af_heart\"").single().voices)
        assertEquals(emptyList<CloudModel>(), found("\"$huge\""))
        assertTrue(found("\"v\"", name = huge).single().displayName.length <= 200)
        assertEquals(1_000, found((1..5_000).joinToString(",") { "\"v$it\"" }).single().voices.size)
    }

    @Test
    fun `huge names in the provider list are left out`() {
        val huge = "x".repeat(1_500_000)
        val doc = CloudProviders.parse(
            """{"version":1,"providers":[{"id":"p","displayName":"P","baseUrl":"https://p.example","models":[
               {"id":"$huge","voices":["v"]},{"id":"m","displayName":"$huge","voices":["$huge","v"]}]}]}""",
        )
        val model = doc.single().models.single()
        assertEquals("m", model.id)
        assertEquals(listOf("v"), model.voices)
        assertTrue(model.displayName.length <= 200)
    }
}
