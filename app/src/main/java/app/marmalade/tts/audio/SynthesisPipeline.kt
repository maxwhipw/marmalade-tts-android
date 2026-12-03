package app.marmalade.tts.audio

import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.preprocessing.EmojiProsody
import app.marmalade.tts.preprocessing.Preprocessor
import app.marmalade.tts.preprocessing.ProsodyApplier

// -----------------------------------------------------------------------------
// Shared synthesis pipeline
// -----------------------------------------------------------------------------
//
//   Three call sites (in-app Speak, the system TTS service, the foreground
//   synthesis service) used to inline their own preprocess/synth/shape
//   chains, which drifted: emoji prosody fired on the two services but not
//   on Synthesizer.speak(), so the same input could produce different
//   audio depending on whether the user pressed the in-app Speak button
//   or sent the text through their system TTS engine.
//
//   This module centralises the canonical chain. Callers resolve their
//   inputs (preprocessing rules, effect preset, engine routing) and pass
//   the engine synthesis call as a function reference. The pipeline does
//   nothing async on its own — callers stay in charge of dispatchers, so
//   the system-TTS runBlocking wrappers and the Synthesizer.speak suspend
//   path both compose cleanly.
//
//   Canonical chain:
//     1. EmojiProsody.detect(rawText)            ──► ProsodyHint
//     2. Preprocessor.prepare(rawText, …)        ──► engine-safe text (rules,
//        emoji strip, script filter #295), done by the caller
//     3. synthesize(text, voiceId, speed)        ──► SynthAudio
//     4. ProsodyApplier.apply(pcm, sr, emotion)        ──► emotion-shaped PCM
//     5. EffectChain.applyChain(pcm, sr, effectBlocks) ──► effect-shaped PCM
//
//   Returns a [PipelineResult] so callers can distinguish "input was
//   blank / emoji-only" (Empty) from a successful synthesis. Engine
//   failures propagate as exceptions — the pipeline doesn't paper over
//   them because each caller logs / surfaces failures differently.
// -----------------------------------------------------------------------------

/** Output of the canonical pipeline. */
sealed class PipelineResult {
    /**
     * Successful synthesis. [pcm] is the final, fully-shaped PCM16 mono
     * buffer; [sampleRate] is the engine's output rate.
     */
    data class Audio(val pcm: ShortArray, val sampleRate: Int) : PipelineResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Audio) return false
            return sampleRate == other.sampleRate && pcm.contentEquals(other.pcm)
        }
        override fun hashCode(): Int = 31 * pcm.contentHashCode() + sampleRate
    }

    /**
     * Input collapsed to nothing speakable (blank text, text that was
     * emoji-only and got stripped, or text the voice can't read, #295). Callers should close their callback
     * cleanly without invoking the engine.
     */
    object Empty : PipelineResult()
}

/**
 * Run the canonical synthesis pipeline. See the module-level comment for
 * the chain. All inputs except [rawText] are pre-resolved by the caller —
 * the pipeline doesn't read DataStore / Room / Settings, so it's cheap to
 * call and free of side effects.
 *
 * @param rawText user text, possibly containing emojis (the emotion).
 * @param text [rawText] as the engine gets it ([Preprocessor.prepare]).
 * @param voiceId the engine-prefixed voice id (e.g. `"pocket-tts-en-v2026_04:alba"`),
 *   passed straight through to [synthesize].
 * @param speed length-scale style; 1.0 = native pace, > 1 = faster.
 * @param effectBlocks pre-resolved effect chain (empty = dry).
 * @param synthesize the engine call — `(text, voiceId, speed) -> SynthAudio`.
 *   Suspending so callers stay free to dispatch on their own thread.
 */
suspend fun runSynthesisPipeline(
    rawText: String,
    text: String,
    voiceId: String,
    speed: Float,
    effectBlocks: List<EffectBlock>,
    synthesize: suspend (text: String, voiceId: String, speed: Float) -> SynthAudio,
): PipelineResult {
    if (text.isBlank()) return PipelineResult.Empty

    // Emoji prosody is computed off the *raw* text: the emojis are the signal.
    val hint = EmojiProsody.detect(rawText)

    val audio: SynthAudio = synthesize(text, voiceId, speed)

    val emotionShaped = ProsodyApplier.apply(audio.pcm, audio.sampleRate, hint.emotion)
    // applyChain is a no-op for an empty chain (returns the same array
    // unchanged), so the dry path adds no extra allocation.
    val shaped = EffectChain.applyChain(emotionShaped, audio.sampleRate, effectBlocks)

    return PipelineResult.Audio(pcm = shaped, sampleRate = audio.sampleRate)
}
