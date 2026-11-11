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
 * ([KYUTAI_DONOR_VOICE_KEYS]; each WAV is the donor's published clip from
 * `kyutai/tts-voices` `voice-donations/`, unchanged) and `jenny`, a 17 s
 * reference cut from the Jenny (Dioco) TTS dataset, whose licence requires
 * the voice be called "Jenny", and where practical "Jenny (Dioco)", so that
 * is its name ([displayNameFor]; the VITS pack's is "Jenny (Dioco, VITS)",
 * issue #64). See `LICENSES/pocket-tts.md` for the
 * per-voice source/license map.
 *
 * Pocket TTS is a different beast from the sherpa-onnx-backed engines:
 *  - It runs on Microsoft `onnxruntime-android` directly (no sherpa-onnx).
 *  - It uses a 5-graph pipeline (text conditioner + flow_lm + flow + mimi
 *    encoder + mimi decoder) with Latent Space Diffusion inference.
 *  - The predefined voices are reference WAVs in `voices/<name>.wav`
 *    inside the bundle. The engine turns a WAV into a `[numFrames, 1024]`
 *    embedding through `mimi_encoder` and caches it in
 *    `voice_cache/<name>.emb`; since v27 the bundle ships those files
 *    (issue #38), so the encoder only runs for a voice whose `.emb` is
 *    missing or unreadable.
 *  - Users can ALSO clone new voices from their own audio (recorder or
 *    file picker) — that path lands in v0.3.0 once the inference loop is
 *    in. Cloned voices get inserted into `voice_meta` at clone time.
 *
 * Voice IDs use the convention `"<engine>:<name>"`, where `<name>` is the
 * lowercase upstream voice key (also the bundle's `voices/<name>.wav`
 * filename). Display names are the capitalized form of the same key.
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
     * The voice an app asking for English with no voice gets (#171: Pocket
     * takes English over from Kokoro). One constant: Max picks it by ear
     * (Mary, Stephen, Javert, Ramone); Mary for now. Not [DEFAULT_VOICE_ID],
     * which an older download (v21) must have: that stays Alba.
     */
    const val ENGLISH_DEFAULT_KEY = "mary"
    const val ENGLISH_DEFAULT_VOICE_ID = "$ENGINE:$ENGLISH_DEFAULT_KEY"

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
     * Where the VCTK voices retire to: Mary, the consented donor closest to
     * all three in a speaker-similarity check of the reference WAVs
     * (resemblyzer, 2026-11-09; cosine to Mary 0.714 azelma, 0.607 eponine,
     * 0.616 fantine, each the highest among javert/mary/rita/stephen/ramone).
     */
    const val VCTK_REPLACEMENT = "mary"

    /**
     * Voice keys added in the v27 bundle whose reference is a CC0 Kyutai
     * Unmute voice donation (issue #38): Kyutai donor `3973` → mary,
     * `spanish-limaperu` → rita, `thepolishdane` → stephen, `floyd2026` →
     * ramone. `javert` came from the same programme earlier.
     */
    val KYUTAI_DONOR_VOICE_KEYS: Set<String> = setOf("mary", "rita", "stephen", "ramone")

    /**
     * The predefined voices the app offers, in the order they appear in
     * `bundle.json#predefined_voices`. Order has no functional meaning for
     * Pocket (voices are addressed by name, not index — there's no
     * speaker-ID like in voices.bin), but keep the upstream order so the
     * voice picker stays stable across bundle refreshes. The upstream
     * `cosette` (Expresso) and `jean` (EARS) voices are CC-BY-NC-4.0 and
     * are intentionally absent — see the class doc.
     *
     * Gender annotations derived from autocorrelation-based F0 estimation
     * of the bundled `voices/<name>.wav` reference samples (median F0 over
     * voiced frames; threshold at ~150 Hz). The names don't reliably map
     * to the Les Misérables canonical genders — `alba` isn't a Les Mis
     * name at all, and the old bundle's `marius` (a male character, no longer
     * offered) had a female voice prompt. Trust the audio, not the name.
     * The v27 voices (issue #38) follow javert in the bundle's order; their
     * genders are the ones Max gave with the names.
     */
    val voices: List<VoiceMeta> = listOf(
        seed("alba", "male"),       //  ~133 Hz
        seed("javert", "male"),     //   ~96 Hz
        seed("mary", "female"),     //  ~203 Hz, US
        seed("rita", "female"),     //  ~200 Hz, Latin American (Spanish reference)
        seed("stephen", "male"),    //  ~123 Hz, US
        seed("ramone", "male"),     //  ~134 Hz, England
        seed("jenny", "female"),    //  ~179 Hz, Irish
    )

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
     * twin has no Mary) then falls back to Alba like any missing voice. Lets
     * a request speak the replacement even before start-up's migration has
     * moved the alias.
     */
    fun liveVoiceKey(voiceKey: String): String =
        retiredVoices[voiceId(voiceKey)]?.substringAfter(':') ?: voiceKey

    /**
     * The picker's credit line per voice key (#37), from
     * `LICENSES/pocket-tts.md`'s per-voice table. The CC BY voices name
     * their source; the CC0 donors (javert and the v27 Kyutai donors) stay
     * anonymous. Jenny's name already reads "Jenny (Dioco)", so that line
     * says "Dioco" without repeating it, and has no licence name (bespoke).
     * `marius` and the VCTK voices are absent: no longer offered.
     */
    fun creditFor(voiceKey: String): VoiceCredit? = when (voiceKey) {
        "alba" -> VoiceCredit(source = "Alba MacKenna (Kyutai)", license = "CC BY 4.0")
        "javert", in KYUTAI_DONOR_VOICE_KEYS -> VoiceCredit(donor = true, license = "CC0")
        "jenny" -> VoiceCredit(source = "Dioco")
        else -> null
    }

    /**
     * The UI name for [voiceKey] (`jenny`, `alba`, …), whether offered or not:
     * the capitalized key, except Jenny, whose licence asks for "Jenny
     * (Dioco)" where practical (issue #64). Read by [seed] and by
     * `VoicePathResolver`, so the picker and the alias editor agree. A `when`,
     * not a map: [voices] calls it while this object is still initializing.
     */
    fun displayNameFor(voiceKey: String): String = when (voiceKey) {
        "jenny" -> "Jenny (Dioco)"
        else -> voiceKey.replaceFirstChar { it.uppercase() }
    }

    private fun seed(name: String, gender: String): VoiceMeta = VoiceMeta(
        id = voiceId(name),
        engine = ENGINE,
        // The lowercase [name] is the machinery key (voice id, `voices/<name>.wav`
        // in the bundle); the UI gets [displayNameFor]'s form.
        displayName = displayNameFor(name),
        languageCode = LANGUAGE,
        sampleRate = SAMPLE_RATE,
        gender = gender,
        isInstalled = false,
    )
}
