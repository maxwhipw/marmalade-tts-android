package app.marmalade.tts.engine.kokoro

import android.content.Context
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.phonemizer.SharedEspeakData
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

// -----------------------------------------------------------------------------
// KokoroGermanEngine — native German Kokoro (`kokoro-de-v1_0`)
// -----------------------------------------------------------------------------
//
// Thorsten-Voice/Kokoro (Apache-2.0): a German fine-tune of Kokoro-82M v1.0,
// exported to the SAME ONNX graph contract as `kokoro-direct-v1_0` (tokens
// int64 [1,N] / style float32 [1,256] / speed float32 [1] → audio + pred_dur,
// 24 kHz) and quantized QDQ int8. The fine-tune touched the whole acoustic
// stack, so it can never share weights with the multilingual engine — it is a
// separate downloadable engine with its own directory and `voices.bin`.
//
// Everything about running the model — ORT session setup (CPU-EP-only because
// the bundle's model-format.txt starts with "qdq"), both render paths and
// their pre-roll, style-row mmap, tail trim — is inherited unchanged from
// [KokoroDirectEngine]. The v25 bundle is the whole model (model.onnx); the
// v28 bundle (not yet published) is the v26-style streaming layout:
// planner-rest + textenc + gen and genstats/thorsten.bin, no model.onnx and
// no textenc-en (German never uses the English student). The base picks the
// path from the files. This subclass only redirects the catalog-shaped seams:
//
//   * one speaker → [speakerIdFor] is always 0, and [genStatsVoiceKeys] is
//     just "thorsten" (the layout check and the stats lookup);
//   * German-only → [espeakVoiceFor] is always "de", so the base
//     [KokoroDirectEngine.espeakPhonemes] routes every span through
//     [app.marmalade.tts.phonemizer.GermanG2P] (normalizer + override lexicon +
//     tied espeak-de + postprocess + the ʏ→y vocab repair). The bundle ships
//     no lexicon-zh.txt or openjtalk_dic, so the base's zh/ja pipelines never
//     load and never fire. An explicit phonemization language still wins,
//     as in the base: the grace warning reads Thorsten's English warning
//     as en-us ([app.marmalade.tts.engine.GraceWarning]).
//
// Speed is a Tempo time-stretch on the output like the base engine
// (supportsNativeSpeed = false, inherited) — the model's speed tensor is fed
// 1.0.
// -----------------------------------------------------------------------------

@Singleton
class KokoroGermanEngine @Inject constructor(
    @ApplicationContext ctx: Context,
    settings: SettingsRepository,
    sharedEspeak: SharedEspeakData,
) : KokoroDirectEngine(ctx, settings, sharedEspeak) {

    override val engineName: String = KokoroGermanVoiceCatalog.ENGINE
    override val sampleRate: Int = KokoroGermanVoiceCatalog.SAMPLE_RATE

    /** Single speaker: voices.bin holds exactly one style table (row 0). */
    override fun speakerIdFor(voiceKey: String): Int = 0

    /** Thorsten, the one voice: not the multilingual engine's Siwis-only rule. */
    override fun spokenKey(voiceKey: String): String = voiceKey

    /** German, the voice's own language; a phonemization language a caller passes (the grace warning's en-us) still wins. */
    override fun espeakVoiceFor(voiceKey: String): String = "de"

    override val warmupVoiceKey: String = KokoroGermanVoiceCatalog.THORSTEN_VOICE_KEY

    /** The streaming bundle's one generator-stats file: genstats/thorsten.bin. */
    override val genStatsVoiceKeys: List<String> = listOf(KokoroGermanVoiceCatalog.THORSTEN_VOICE_KEY)
}
