package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta

/**
 * Static catalog of the predefined voices the app offers from the
 * `pocket-tts-en-v2026_09-mixed` bundle (engines release v27; v29 is the
 * same files as tar.gz, ~118 MB compressed, ~225 MB on-disk).
 *
 * Upstream pocket-tts defines 8 predefined voices; `cosette` (Expresso) and
 * `jean` (EARS) are **CC-BY-NC-4.0 (non-commercial)** and were dropped before
 * the public release so the store build distributes no non-commercial voice
 * data. Of the rest the bundle keeps `alba` (alba-mackenna, CC-BY-4.0),
 * `azelma`/`eponine`/`fantine` (VCTK, CC-BY-4.0) and `javert`
 * (voice-donations, CC0). `marius` (voice-donations, CC0) was dropped on
 * 2026-10-09 (issue #19) because it sounds much worse than the others; v21
 * still carried its WAV, v27 doesn't. [retiredVoices] moves anything that
 * pointed at it onto [DEFAULT_VOICE_ID]. The VCTK three stopped being
 * offered in #160 (consent; see [VCTK_VOICE_KEYS]); their files stay in the
 * bundle, unread.
 *
 * v27 adds five voices Max picked from issue #30's candidates (issue #38),
 * named by him: four CC0 donors to Kyutai's Unmute voice-donation project
 * (mary, rita, stephen, ramone; each WAV is the donor's published clip from
 * `kyutai/tts-voices` `voice-donations/`, unchanged; Mary and Stephen left
 * the app in #269, [KYUTAI_DONOR_VOICE_KEYS] are the two left) and `jenny`, a 17 s
 * reference cut from the Jenny (Dioco) TTS dataset, whose licence requires
 * the voice be called "Jenny", and where practical "Jenny (Dioco)", so that
 * is its name ([displayNameFor], issue #64). See `LICENSES/pocket-tts.md` for the
 * per-voice source/license map.
 *
 * Pocket TTS is a different beast from the sherpa-onnx-backed engines:
 *  - It runs on Microsoft `onnxruntime-android` directly (no sherpa-onnx).
 *  - It runs a 4-graph pipeline on the phone (text conditioner + flow_lm +
 *    flow + mimi decoder) with Latent Space Diffusion inference.
 *  - A voice is a `[numFrames, 1024]` embedding of a consented reference
 *    recording, made in-house. The APK carries each voice as a shared latent
 *    and the download only the speaker projection that turns it into the
 *    embedding (`engine/pocket/PocketVoiceLatents`, engines release v35,
 *    #203). Nothing on the phone encodes audio into a voice (#241): older
 *    downloads, which carried reference WAVs, `.emb`s and `mimi_encoder`,
 *    speak nothing until updated.
 *
 * Voice IDs use the convention `"<engine>:<name>"`, where `<name>` is the
 * lowercase upstream voice key. Display names are the capitalized form of the
 * same key.
 */
object PocketVoiceCatalog {

    const val ENGINE = "pocket-tts-en-v2026_04"
    const val LANGUAGE = "en-US"

    /**
     * Sample rate documented in the bundle's `bundle.json` (`sample_rate: 24000`).
     * The mimi_decoder produces 24 kHz mono float samples — we convert to
     * PCM16 in the engine before the AudioTrack write.
     */
    const val SAMPLE_RATE = 24000

    /**
     * Pre-checked voice for first-launch / "any voice" requests. Alba is
     * upstream pocket-tts's documented default — a warm low-mid male
     * voice (~133 Hz median F0) that demos well across short and long
     * inputs.
     */
    const val DEFAULT_VOICE_ID = "pocket-tts-en-v2026_04:alba"

    fun voiceId(name: String): String = "$ENGINE:$name"

    /**
     * The app-wide default voice (#171, #235): what an app asking for English
     * with no voice gets, and the default voice while the user has picked
     * none. Alba (Max, 2026-11-27, #269: the English default is Alba for men
     * and Kathleen for women; an old English voice lands on the one of its
     * gender, [PocketLanguages.fallbackKeysFor]). Mary until #269. The same
     * voice as [DEFAULT_VOICE_ID] now, a separate constant because the two
     * mean different things: this is the user-facing default, that one the
     * voice every English download must have.
     */
    const val ENGLISH_DEFAULT_KEY = "alba"
    const val ENGLISH_DEFAULT_VOICE_ID = "$ENGINE:$ENGLISH_DEFAULT_KEY"

    /**
     * English's default for women (Max, 2026-11-27, #269): Kathleen, ref8. An
     * old English woman's voice lands on her; she leads English Pocket's
     * women ([SharedVoices], so [PocketLanguages.fallbackKeysFor] gives her
     * first, which `PocketVoiceCatalogTest` checks).
     */
    const val ENGLISH_WOMEN_DEFAULT_KEY = "kathleen"

    /**
     * Voice keys whose reference prompts come from the CSTR VCTK corpus. No
     * longer offered (#160, Max 2026-11-09): their speakers weren't asked
     * about becoming app voices (the 2011 Voice Bank donor call told them
     * their voice would stay "exclusive to you"). The bundle keeps their
     * WAVs and embeddings, unread; [retiredVoices] moves anything that named
     * one onto [VCTK_REPLACEMENT].
     */
    val VCTK_VOICE_KEYS: Set<String> = setOf("azelma", "eponine", "fantine")

    /**
     * Where the VCTK voices (all three women) retire to: Kathleen, English's
     * default for women (Max, 2026-11-27, #269). Until #269 Mary, the donor
     * closest to all three by speaker similarity (resemblyzer, 2026-11-09);
     * Mary has left the app.
     */
    const val VCTK_REPLACEMENT = ENGLISH_WOMEN_DEFAULT_KEY

    /**
     * The voice keys the v27 bundle added whose reference is a CC0 Kyutai
     * Unmute voice donation (issue #38) and that the app still ships:
     * `spanish-limaperu` → rita, `floyd2026` → ramone. `javert` came from the
     * same programme earlier. Mary (donor `3973`) and Stephen
     * (`thepolishdane`) left the app in #269 (Max, 2026-11-27).
     */
    val KYUTAI_DONOR_VOICE_KEYS: Set<String> = setOf("rita", "ramone")

    /**
     * The voices English Pocket offers ([SharedVoices.forEngine], #175): the
     * shared voices recorded in English (#259), with `sortOrder` their
     * position. Until #175 these were the seven above, by name; the shared set
     * keeps their keys, names, genders and credits (Rita, a Spanish speaker,
     * moved to Spanish Pocket in #259). The upstream `cosette`
     * (Expresso) and `jean` (EARS) voices are CC-BY-NC-4.0 and were never
     * offered; see the class doc.
     */
    val voices: List<VoiceMeta> = SharedVoices.forEngine(ENGINE).mapIndexed { i, v ->
        VoiceMeta(
            id = voiceId(v.key),
            engine = ENGINE,
            displayName = v.displayName,
            languageCode = LANGUAGE,
            sampleRate = SAMPLE_RATE,
            gender = v.gender,
            sortOrder = i,
        )
    }

    /**
     * Voices the app no longer offers (retired id → replacement id), applied
     * on every start by [migrateRetiredVoices]. `marius` went for quality
     * (issue #19), onto [DEFAULT_VOICE_ID]; the VCTK voices for consent
     * (#160), onto [VCTK_REPLACEMENT].
     */
    val retiredVoices: Map<String, String> =
        mapOf(voiceId("marius") to DEFAULT_VOICE_ID) +
            VCTK_VOICE_KEYS.associate { voiceId(it) to voiceId(VCTK_REPLACEMENT) }

    /**
     * The key a request for [voiceKey] renders with: its replacement when
     * [retiredVoices] retired it, else itself. Keys are shared by every Pocket
     * engine (the languages and the developer twin too), so PocketEngine
     * applies this whatever its engine; a replacement the install lacks (the
     * twin has no Kathleen) then falls back to Alba like any missing voice. Lets
     * a request speak the replacement even before start-up's migration has
     * moved the alias.
     */
    fun liveVoiceKey(voiceKey: String): String =
        retiredVoices[voiceId(voiceKey)]?.substringAfter(':') ?: voiceKey

    /**
     * The picker's credit line per voice key (#37): the shared voice's
     * ([SharedVoices]; the CC BY voices name their source, the CC0 Unmute
     * donors stay anonymous, Jenny's says "Dioco", her name already reading
     * "Jenny (Dioco)"). `marius` and the VCTK voices have none: no longer offered.
     */
    fun creditFor(voiceKey: String): VoiceCredit? = SharedVoices.byKey(voiceKey)?.credit

    /**
     * The UI name for [voiceKey] (`jenny`, `alba`, …), whether offered or not:
     * the shared voice's name (Jenny's licence asks for "Jenny (Dioco)" where
     * practical, issue #64), else the capitalized key. Read by
     * `VoicePathResolver` too, so the picker and the alias editor agree.
     */
    fun displayNameFor(voiceKey: String): String =
        SharedVoices.byKey(voiceKey)?.displayName ?: voiceKey.replaceFirstChar { it.uppercase() }
}
