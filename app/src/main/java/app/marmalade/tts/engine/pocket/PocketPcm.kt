package app.marmalade.tts.engine.pocket

/**
 * mimi_decoder's float output → the PCM16 every later stage works on.
 */
internal object PocketPcm {

    /**
     * Hard clip at ±1.0: a sample above full scale becomes 32767, so a
     * louder stretch comes out flat-topped. Clamped so a rogue sample doesn't
     * wrap around into a loud click.
     */
    fun toPcm16(samples: FloatArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1f, 1f)
            out[i] = (clamped * 32767f).toInt().toShort()
        }
        return out
    }
}
