package app.marmalade.tts.audio

import app.marmalade.tts.preprocessing.Emotion
import app.marmalade.tts.preprocessing.ProsodyApplier

/** [blocks] over a finished clip: one chunk, then the tail. The app itself only streams. */
fun EffectChain.applyChain(pcm: ShortArray, sampleRate: Int, blocks: List<EffectBlock>): ShortArray {
    if (blocks.isEmpty()) return pcm
    val chain = StreamingEffectChain(blocks, sampleRate)
    return chain.process(pcm) + chain.flush()
}

/** [emotion]'s shaping over a finished clip; the app itself only streams. */
fun ProsodyApplier.shapeWhole(pcm: ShortArray, sampleRate: Int, emotion: Emotion): ShortArray {
    if (emotion == Emotion.Neutral) return pcm
    val stream = ProsodyApplier.Stream(sampleRate, emotion)
    return stream.process(pcm) + stream.finish()
}
