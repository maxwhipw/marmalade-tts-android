package app.marmalade.tts.phonemizer

import android.util.Log
import app.marmalade.tts.engine.pocket.PocketNumbers
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// -----------------------------------------------------------------------------
// EspeakPhonemizer — sentence-mode espeak driver.
//
// Calls into the espeak C API via a small JNI shim in app/src/main/cpp/.
// The shim itself only does dlopen()/dlsym(); libespeak-ng.so is compiled
// from source (pinned submodule, GPL-3.0-or-later) and ships INSIDE the
// APK — Play forbids downloading executable code, so the lib can't live in
// the engine bundles the way it used to. The espeak-ng-data is the
// app-level shared full-language tree (build-generated APK asset, seeded
// by SharedEspeakData); espeak data still present in downloaded engine
// bundles is ignored legacy.
// Shipping the lib makes the distributed APK a GPL-3.0-or-later combined
// work; every source file here stays Apache-2.0. See NOTICE.md.
//
// Architecture:
//
//   Kotlin                JNI shim               espeak (GPL, in APK)
//   ──────                ────────               ────────────────────
//   EspeakPhonemizer ───▶ libespeak-jni.so ───▶ libespeak-ng.so
//   (Apache-2.0 source)   (Apache-2.0 source)    (dlopen'd from the APK's
//                                                nativeLibraryDir)
//
// Only one espeak engine instance can be alive in a process — espeak's
// internal state is global. The companion-level [nativeLock] serialises
// every native call across wrapper instances, the open/close lifetime is
// refcounted (last close tears down), and voice-select + phonemize run
// as one atomic unit so concurrent engines can't phonemize with each
// other's language.
// -----------------------------------------------------------------------------

private const val TAG = "EspeakPhonemizer"

class EspeakPhonemizer(
    private val libPath: String,
    private val dataPath: String,
    private val voice: String = "en-us",
    private val fixupModel: EnPhonemeFixups.Model,
) {

    private val opened = AtomicBoolean(false)

    init {
        // Load both APK-resident libs through System.loadLibrary so they
        // resolve under both packaging modes (extractNativeLibs=true →
        // physical .so under nativeLibraryDir, =false → mapped straight
        // from inside the APK; AGP defaults to the second). The shim
        // then dlopens libespeak-ng.so by basename to get a handle for
        // dlsym — Android's linker finds the already-loaded library in
        // the app's namespace either way.
        if (!libsLoaded) {
            try {
                System.loadLibrary("espeak-ng")
                System.loadLibrary("espeak-jni")
                libsLoaded = true
            } catch (t: Throwable) {
                Log.e(TAG, "failed to load espeak native libs", t)
                throw IllegalStateException("espeak native libs missing from APK", t)
            }
        }
        require(File(dataPath).isDirectory) { "espeak-ng-data not found at $dataPath" }
    }

    /**
     * Initialise espeak. Returns the engine's native sample rate (≥0) or
     * a negative status code on failure (-1 dlopen, -2 missing symbols,
     * -3 espeak_Initialize failed, -4 voice not found).
     *
     * espeak is ONE process-global instance behind every wrapper, so the
     * lifetime is refcounted at companion level: only the first open()
     * actually initialises the native engine, and only the last [close]
     * tears it down. Every engine passes the SAME dataPath — the app-level
     * shared full-language tree from [SharedEspeakData] — so first-opener
     * order no longer decides which languages exist (it briefly did, when
     * the baked English-only Kitten seed could open before Kokoro's full
     * bundle data). Before refcounting, one engine's release closed espeak
     * out from under the other loaded engine, whose phonemize() then
     * returned "" — silent no-audio until reload.
     */
    fun open(): Int = synchronized(nativeLock) {
        if (opened.get()) return globalRate
        if (openCount > 0) {
            openCount++
            opened.set(true)
            Log.i(TAG, "espeak open: joined running instance (refs=$openCount)")
            return globalRate
        }
        val rate = nativeOpen(libPath, dataPath, normalizeVoice(voice))
        if (rate < 0) {
            Log.e(TAG, "espeak open failed: rate=$rate libPath=$libPath dataPath=$dataPath voice=$voice")
            opened.set(false)
        } else {
            openCount = 1
            globalRate = rate
            opened.set(true)
            // nativeOpen sets espeak's (global) voice to [voice]. Record it
            // in the shared cache so a sibling instance's setVoice can tell
            // whether the global voice already matches.
            activeVoice = normalizeVoice(voice)
            Log.i(TAG, "espeak open: ${nativeVersion()} sampleRate=$rate voice=$voice")
        }
        return rate
    }

    /**
     * Sentence-mode phonemization in [voice]. The entire [text] string is
     * consumed in one call so espeak applies its sentence-level rules —
     * initialism spell-out ("TLS" → "tee-el-ess"), liaison ("the apple" →
     * /ði/), prosody marks. Returns the resulting IPA string, possibly
     * empty.
     *
     * Voice-select + phonemize execute atomically under [nativeLock]:
     * espeak's active voice is process-global state shared by every
     * engine, and the engines' synth locks are per-engine — without the
     * pairing, a concurrent Kokoro-French + Kitten-English synthesis
     * interleaved chunks and phonemized them with each other's language
     * rules. The voice switch is a cheap no-op when [voice] already
     * matches ([activeVoice] cache); a genuine switch costs ~50 ms.
     *
     * espeak's language-switch flags are removed here, for every caller:
     * a French sentence with an English loanword comes back as
     * `(en)ˈʌpdeɪt(fr)`, and no acoustic model has a phoneme for the
     * flag's letters — Kitten encoded them as real vocab. So are ASCII
     * digits ([stripDigits], #48) and dots inside a word ([stripInWordDots],
     * #62).
     *
     * The text first goes through [textFor]: Spanish's old-spelling accents
     * (a standalone "á" otherwise reads as "a acentuada"), comparison signs,
     * "#1" and "&" ([SymbolWords]), dates and prices in French, Spanish,
     * Portuguese and Italian, and degrees. Then control characters go, and a
     * clause too long for espeak's buffers is cut ([EspeakInput], #464).
     */
    fun phonemize(text: String, voice: String, tie: Boolean = false): String {
        if (!opened.get()) {
            Log.w(TAG, "phonemize called on a closed phonemizer")
            return ""
        }
        val input = EspeakInput.withoutControls(textFor(text, voice))
        val raw = stripInWordDots(
            stripDigits(
                stripLanguageFlags(
                    synchronized(nativeLock) {
                        applyVoiceLocked(voice)
                        // Joined as the shim joins the clauses of one text.
                        EspeakInput.pieces(input)
                            .mapNotNull { piece -> nativePhonemize(piece, tie)?.takeIf(String::isNotEmpty) }
                            .joinToString(" ")
                    },
                ),
            ),
        )
        // espeak's English LTS gets some common informal words wrong
        // ("yeah" → /jɛh/); see EnPhonemeFixups. The replacement differs
        // per acoustic model, hence [fixupModel] on the constructor.
        return if (voice.startsWith("en")) EnPhonemeFixups.apply(raw, fixupModel) else raw
    }

    /**
     * Pre-switch espeak's active voice (language code, e.g. `"en-us"`,
     * `"ja"`, `"cmn"`) so the first chunk doesn't pay the ~50 ms language
     * load mid-synthesis. Purely a warm-up: [phonemize] re-asserts the
     * voice atomically per call, so correctness never depends on this.
     * Returns true on success.
     */
    fun setVoice(name: String): Boolean {
        if (!opened.get()) {
            Log.w(TAG, "setVoice called on a closed phonemizer")
            return false
        }
        synchronized(nativeLock) {
            return applyVoiceLocked(name)
        }
    }

    /** Caller holds [nativeLock]. */
    private fun applyVoiceLocked(name: String): Boolean {
        val voice = normalizeVoice(name)
        if (voice == activeVoice) return true
        val status = nativeSetVoice(voice)
        return if (status == 0) {
            activeVoice = voice
            true
        } else {
            Log.w(TAG, "setVoice($voice) failed with status=$status; keeping $activeVoice")
            false
        }
    }

    /** Linked espeak version (diagnostic only). Null if not yet opened. */
    fun version(): String? = if (opened.get()) synchronized(nativeLock) { nativeVersion() } else null

    fun close() {
        synchronized(nativeLock) {
            if (!opened.compareAndSet(true, false)) return
            openCount--
            if (openCount <= 0) {
                openCount = 0
                nativeClose()
                // espeak is torn down — the global voice is gone, so the next
                // open()/setVoice (possibly from a sibling instance) must apply.
                activeVoice = null
            } else {
                Log.i(TAG, "espeak close: sibling still open (refs=$openCount); keeping instance")
            }
        }
    }

    // -- JNI surface ---------------------------------------------------------
    //
    // Implemented in app/src/main/cpp/espeak_jni.c. The function names
    // here must match the JNIEXPORT functions there exactly (after the
    // Java_<class>_ prefix is added by the JVM).

    private external fun nativeOpen(libPath: String, dataPath: String, voice: String): Int
    /**
     * [tie] inserts `^` between the characters of one multi-character
     * phoneme (espeak's espeakPHONEMES_TIE) so diphthongs/affricates can
     * be told apart from adjacent single phonemes. Only the Kokoro
     * non-English path asks for it — see [KokoroEspeakG2P].
     */
    private external fun nativePhonemize(text: String, tie: Boolean): String?
    private external fun nativeSetVoice(voice: String): Int
    private external fun nativeVersion(): String?
    private external fun nativeClose()

    companion object {
        /**
         * The libespeak-ng.so basename. Passed straight through to dlopen
         * inside the JNI shim; Android's dynamic linker resolves it
         * against the app's namespace (works with extractNativeLibs both
         * true and false). The actual loading is done by System.loadLibrary
         * in [init] — this string just gets dlopen a handle for dlsym.
         */
        const val APK_LIB_NAME: String = "libespeak-ng.so"

        /**
         * The text espeak [voice] is given for [text]: Spanish's old-spelling
         * accents ([EsTextFixups]), then "<", ">", "#1" and "&" in words where
         * espeak drops or misreads them ([SymbolWords], #140), then French,
         * Spanish, Portuguese and Italian dates and prices in words (Pocket's spell-out,
         * [PocketNumbers.datesAndMoney], #102), then degrees ([DegreeFixups]).
         * Since #136 those four languages reach espeak with their digits and
         * symbols as written, and espeak reads "3/11/2026" as "tres barra
         * once barra…" and "R$ 12,50" as "ere dólar doce coma cincuenta".
         */
        internal fun textFor(text: String, voice: String): String {
            val es = if (voice.startsWith("es")) EsTextFixups.apply(text) else text
            val symbols = SymbolWords.apply(es, voice)
            return DegreeFixups.apply(PocketNumbers.datesAndMoney(symbols, voice.substringBefore('-').lowercase()), voice)
        }

        /**
         * espeak language-switch flags in raw output: `(en)` / `(fr)`, or
         * `(^e^n)` in tie mode (the tie char lands inside the flag). The JNI
         * shim never re-injects parentheses and espeak drops input ones,
         * so any paren group in the output IS a flag. misaki/piper remove
         * them the same way (`language_switch='remove-flags'`).
         */
        private val LANG_SWITCH_FLAG = Regex("""\([\^a-z0-9-]+\)""")

        /** Remove espeak language-switch flags; see [LANG_SWITCH_FLAG]. */
        internal fun stripLanguageFlags(ipa: String): String = LANG_SWITCH_FLAG.replace(ipa, "")

        /**
         * Remove ASCII digits from raw espeak IPA (#48). espeak spells numbers
         * out, so a digit in its output is dictionary notation passed through
         * literally: German "aneinander-geklebt" → `ˌan1a^ɪnˈandɜ…` (de_list
         * `an1aIn'and3`), a lone Cyrillic letter on an English voice ("л") →
         * `ˈɛl1`. No model has a phoneme for them. Runs after
         * [stripLanguageFlags], whose pattern allows digits.
         */
        internal fun stripDigits(ipa: String): String =
            if (ipa.none { it in '0'..'9' }) ipa else ipa.filterNot { it in '0'..'9' }

        /** A dot written against the phoneme before it; see [stripInWordDots]. */
        private val IN_WORD_DOT = Regex("""(?<=\S)\.""")

        /**
         * Remove the dots espeak writes inside a word (#62). Its Hindi
         * retroflex flap (ड़, ढ़) is the phoneme `r.`, which has no IPA
         * symbol in the phoneme table, so its name passes through: पढ़ें →
         * `pˈʌr.hẽː`. Kokoro reads that `.` as a full stop mid-word. The
         * JNI shim puts every punctuation mark it re-injects after a space
         * (`… hɛː . `), so a dot against a phoneme is never a clause end.
         */
        internal fun stripInWordDots(ipa: String): String =
            if ('.' !in ipa) ipa else IN_WORD_DOT.replace(ipa, "")

        @Volatile private var libsLoaded: Boolean = false

        /**
         * Serialises every native call across all wrapper instances (the
         * native engine is one process-wide global), and guards the
         * refcount + voice cache. Held for the setVoice+phonemize pair so
         * voice selection can't interleave between engines.
         */
        private val nativeLock = Any()

        /** Live open() count across all instances. Guarded by [nativeLock]. */
        private var openCount: Int = 0

        /**
         * Sample rate reported by the running native instance — returned
         * to openers that join an already-running espeak. Guarded by
         * [nativeLock].
         */
        private var globalRate: Int = -1

        /**
         * The voice currently loaded in the process-global espeak instance,
         * or null when espeak is closed / its voice is unknown. Shared across
         * every [EspeakPhonemizer] (one per engine) because they all drive the
         * same global espeak — a per-instance cache desynced when another
         * engine changed the voice, leaking e.g. Kokoro's "ja" into Kitten and
         * spelling English out letter-by-letter. null forces the next
         * [setVoice] to apply unconditionally.
         */
        @Volatile private var activeVoice: String? = null

        /**
         * Map language codes to names `espeak_SetVoiceByName` actually
         * resolves. Lookup matches only the voice's display name, its
         * identifier, or the voice FILE's basename — never the `language`
         * attributes inside the file. `en-us` works because the file is
         * `lang/gmw/en-US`, but French lives in `lang/roa/fr` (no `fr-fr`
         * file: status 2, VOICE_NOT_FOUND) and British English in
         * `lang/gmw/en` (the `en-GB-*` files are regional variants).
         * Without this, setVoice(fr-fr) failed silently and French text
         * kept phonemizing as English.
         */
        internal fun normalizeVoice(name: String): String = when (name.lowercase()) {
            "fr-fr" -> "fr"
            "en-gb" -> "en"
            else -> name
        }
    }
}
