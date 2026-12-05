package app.marmalade.tts.phonemizer

// -----------------------------------------------------------------------------
// DegreeFixups — "20 °C" in words, before espeak (#138).
//
// espeak-ng 1.52 reads the degree sign but spells the scale letter: "20 °C"
// is "veinte grados C", "vingt degrés C", "zwanzig Grad C", "twenty degrees
// C" (checked with tools/espeak-shim-check, 2026-11-04). Written out, every
// voice reads it ("veinte grados Celsius"). The unit agrees with the number
// ("un grado", not espeak's "uno grados"), and a minus is said: espeak drops
// the minus of "-5°" in Spanish.
//
// A TEXT fixup like EsTextFixups, at the espeak choke point, so every
// espeak path gets it: the grace period's Kokoro, Kokoro German and Kitten
// (VITS hasn't gone through espeak since #235). Numbers the text rules or
// German's normalizer already spelled out ("twenty °C", "zwanzig °C") keep
// their words and only the sign and letter change ("one °C", "eins °C"
// take the singular). A bare degree ("20°") is left to espeak: it reads the
// sign, and "1°" may be an ordinal. Languages with no entry are left alone.
// -----------------------------------------------------------------------------

object DegreeFixups {

    private class Words(
        /** "1 °C": the whole phrase, article included ("un grado"). */
        val one: String,
        val many: String,
        val minus: String,
        /** The words for one, as the text rules or a normalizer write it. */
        val ones: Set<String>,
        /** Whether a number below 2 takes the singular (French: "1,5 degré"). */
        val singularBelowTwo: Boolean = false,
    )

    private val WORDS: Map<String, Words> = mapOf(
        "en" to Words("one degree", "degrees", "minus", setOf("one")),
        "es" to Words("un grado", "grados", "menos", setOf("un", "uno")),
        "fr" to Words("un degré", "degrés", "moins", setOf("un", "une"), singularBelowTwo = true),
        "it" to Words("un grado", "gradi", "meno", setOf("un", "uno")),
        "pt" to Words("um grau", "graus", "menos", setOf("um", "uma")),
        "de" to Words("ein Grad", "Grad", "minus", setOf("ein", "eins")),
    )

    /**
     * A number, its sign and the scale: "-5 °C", "21,5°C", "70 °F". Not
     * "°Celsius", and not a range's spaced dash ("15 - 20 °C").
     */
    private val NUMBER_DEGREES =
        Regex("""(?<![\p{L}\p{N}.,])([-−])?([0-9]+(?:[.,][0-9]+)?)\s?°\s?([CF])(?!\p{L})""")

    /** The sign and scale after a number already in words ("zwanzig °C"), or after none. */
    private val DEGREES = Regex("""(?:(?<!\p{L})(\p{L}+)\s?|\s?)°\s?([CF])(?!\p{L})""")

    /** Apply the fixup for text about to be phonemized with espeak [voice] ("es", "fr-fr", "en-us"). */
    fun apply(text: String, voice: String): String {
        if ('°' !in text) return text
        val w = WORDS[voice.substringBefore('-').lowercase()] ?: return text
        val withNumbers = NUMBER_DEGREES.replace(text) { m ->
            val sign = if (m.groupValues[1].isEmpty()) "" else w.minus + " "
            val n = m.groupValues[2]
            val value = n.replace(',', '.').toDouble()
            val unit = when {
                n == "1" -> w.one
                w.singularBelowTwo && value < 2 -> n + " " + w.one.substringAfter(' ')
                else -> n + " " + w.many
            }
            sign + unit + " " + scale(m.groupValues[3])
        }
        return DEGREES.replace(withNumbers) { m ->
            val word = m.groupValues[1]
            val unit = when {
                word.lowercase() in w.ones -> w.one
                word.isEmpty() -> " " + w.many
                else -> word + " " + w.many
            }
            unit + " " + scale(m.groupValues[2])
        }
    }

    private fun scale(letter: String) = if (letter == "F") "Fahrenheit" else "Celsius"
}
