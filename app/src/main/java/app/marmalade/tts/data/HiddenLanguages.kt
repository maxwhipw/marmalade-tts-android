package app.marmalade.tts.data

import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.UserLanguages

/**
 * Languages this release holds back, THE switches (#264, Max 2026-11-27): an
 * on-device engine or voice pack of a language listed here is offered nowhere,
 * developer mode and both flavours included. Nothing is deleted: the engine,
 * the pack, their voices, credits and licence records, and the voices that
 * retire onto them ([RetiredKokoro.retirements]) all stay, so deleting a line here
 * brings the language back as it was.
 *
 * What a hidden language loses:
 *  - its engine leaves every engine list ([app.marmalade.tts.install.EngineCatalog.visibleTo]),
 *    the languages a user can add, and the first-voice offer ([app.marmalade.tts.install.FirstVoice]);
 *  - its voice pack leaves every pack list ([VoicePackCatalog.releasedForEngine]
 *    and the developer view) and stops being its language's preferred pack;
 *    the VITS engine is listed only while one of its packs is (released, or
 *    staged in F-Droid developer mode): with Chinese and Ukrainian both
 *    hidden it is listed nowhere;
 *  - its voices are neither pickable ([pickableVoices]) nor advertised to
 *    system TTS ([app.marmalade.tts.service.MarmaladeTtsService.advertisableVoices]),
 *    so its language is unsupported there, even with its download on disk;
 *  - no audition sample ([VoiceSampleSet]) and no licence-screen entry
 *    ([LicenseCatalog]) for it;
 *  - a retired voice whose replacement is hidden isn't moved
 *    ([movableRetirements]): a 1.3.x alias on a Kokoro Hindi or Mandarin voice
 *    keeps that voice, which speaks nowhere (it still maps onto the hidden
 *    voice, whose engine isn't installed, so it fails as not installed); the
 *    voices-changed card neither names nor offers a hidden voice. Bring the
 *    language back and the next start moves those aliases onto its voices,
 *    card and all.
 *
 * A download already on disk (only test builds could fetch one) stays there,
 * unused, ready for the language's return.
 *
 * Bringing one back: delete its line below. The app follows; the tests that
 * pin the hidden state (`HiddenLanguagesTest`, and the #264 lines in the
 * catalog, sample and card tests) say what to put back. Chinese also needs its
 * audition clip again: `scripts/voice-samples/render.py prune` dropped
 * `vits-marmalade-v1/zh-chaowen-medium.opus` and its manifest row in #264
 * (restore both from git, or re-render), as `VoiceSamplesTest` will report.
 *
 * `scripts/release-smoke/` and `scripts/voice-samples/` read this file's
 * switches (`scripts/hidden_languages.py`), so keep each code a quoted string
 * on a line of its own in [CODES].
 */
object HiddenLanguages {

    /** ISO-639-1 codes ([UserLanguages.code]) of the hidden languages. */
    val CODES: Set<String> = setOf(
        // Hindi: out of 1.4.0 for the time being; it waits on more consented
        // voices and a better model (Max, 2026-11-27).
        "hi",
        // Chinese: hidden until Max decides, pending data-curator's research
        // into consented Chinese voices (Max, 2026-11-27). Chaowen's download
        // isn't published yet either.
        "zh",
        // Ukrainian: the VITS pack is held by data-curator: no speaker has
        // cleared the replication bar (#307). Its download isn't published.
        "uk",
    )

    /** Whether the language of [languageTag] (BCP-47, e.g. `zh-CN`) is hidden. */
    fun hides(languageTag: String): Boolean = UserLanguages.code(languageTag) in CODES

    /** Whether [engine] is a Pocket language engine of a hidden language (Pocket Hindi). */
    fun hidesEngine(engine: String): Boolean = PocketLanguages.byEngine(engine)?.code in CODES

    /** Whether the voice pack [packId] speaks a hidden language (Chaowen). */
    fun hidesPack(packId: String): Boolean = VoicePackCatalog.byId(packId)?.let { hides(it.languageCode) } == true

    /** Whether [voiceId] (`engine:key`) belongs to a hidden engine or pack. Cloud and retired ids never do. */
    fun hidesVoice(voiceId: String): Boolean = hiddenLanguageOf(voiceId) != null

    /**
     * The hidden language ([CODES]) [voiceId] speaks, when it belongs to a
     * hidden engine or pack; else null. Cloud and retired ids never do.
     * Names the language in an empty alias's note (#294, [emptyVoiceOf]).
     */
    fun hiddenLanguageOf(voiceId: String): String? {
        val engine = PocketLanguages.byEngine(voiceId.substringBefore(':'))?.code
        val pack = VitsVoiceCatalog.packIdOf(voiceId)?.let(VoicePackCatalog::byId)?.languageCode?.let(UserLanguages::code)
        return listOfNotNull(engine, pack).firstOrNull { it in CODES }
    }
}
