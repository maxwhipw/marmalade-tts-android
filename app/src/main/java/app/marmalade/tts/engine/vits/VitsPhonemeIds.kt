package app.marmalade.tts.engine.vits

import java.text.Normalizer

/**
 * Text → phoneme-id mapping for Piper-class VITS checkpoints.
 *
 * Pure functions only — no ORT, no Android. The engine ([VitsDirectEngine])
 * hands each chunk here.
 *
 * ## Why this is reimplemented rather than ported
 *
 * The maintained Piper fork (OHF-Voice/piper1-gpl) is GPL-3.0 and no line of
 * it is used or distributed. What follows is a fresh Kotlin implementation of
 * the *semantics* (as documented by the MIT-era `rhasspy/piper-phonemize`
 * behaviour and verified against the real checkpoints on desktop).
 *
 * Two kinds of pack remain: **grapheme** ("text") packs, trained on
 * characters ([encodeText]), and **pinyin** packs ([encodePinyin]). The
 * espeak IPA path (clauses phonemized by espeak-ng, language-switch flags
 * dropped, terminators appended) went with espeak in #235.
 *
 * Phonemes absent from the map are skipped and counted so the engine can log
 * them once per utterance instead of failing the synth — a missing symbol
 * costs one sound, not the sentence.
 */
object VitsPhonemeIds {

    /** Result of an encode: [encodeText] or [encodePinyin]. */
    data class Encoded(
        /** The model's `input` tensor contents, pad-interspersed and wrapped. */
        val ids: IntArray,
        /**
         * Phonemes absent from the pack's map, as codepoint → occurrence
         * count, in first-seen order. Empty on a clean encode.
         */
        val missing: Map<Int, Int>,
        /**
         * Whether [ids] hold anything to say: a letter or digit (a syllable
         * in [encodePinyin]). False for a chunk of only punctuation and
         * characters the map lacks, on which the model would make some sound
         * all the same (#443).
         */
        val speaks: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Encoded) return false
            return ids.contentEquals(other.ids) && missing == other.missing && speaks == other.speaks
        }

        override fun hashCode(): Int = 31 * (31 * ids.contentHashCode() + missing.hashCode()) + speaks.hashCode()
    }

    /**
     * Map raw [text] to the id sequence of a **grapheme** ("text") pack.
     *
     * These checkpoints learned characters→audio, so there is no phonemizer in
     * the path at all. Reimplemented from the semantics of the MIT-era
     * `rhasspy/piper-phonemize` `phonemize_codepoints` with its default
     * `CASING_FOLD`, as documented in each pack's `PROVENANCE.md`:
     *
     *  1. Case-fold the text. **Deviation:** the JDK has no case-folding API
     *     (`java.lang.Character` offers only `toLowerCase`), so this uses
     *     locale-independent [String.lowercase], which agrees with full
     *     case-folding for every script these packs cover. It differs for a
     *     handful of characters elsewhere — German `ß` folds to `ss` but
     *     lowercases to itself — which costs at most one character's id in a
     *     language no text-mode pack ships.
     *  2. NFD-normalise, because the map's keys are decomposed single
     *     codepoints (Ukrainian's stress mark is its own entry).
     *  3. Walk codepoints and map each through `phoneme_id_map`, with the
     *     `^ _ (p _)* $` interspersal the espeak path used.
     *
     * What this deliberately does NOT do, unlike the espeak path did:
     *  - no clause splitting: the model was trained on punctuated text and the
     *    punctuation marks are themselves entries in the map, so they flow
     *    through as literal characters;
     *  - no terminator synthesis, for the same reason — adding a full stop
     *    would put a sound in the input the writer didn't;
     *  - no `(lang)`-flag stripping: those are espeak artefacts and cannot
     *    appear in user text (a literal parenthesis is just a character, and
     *    typically one the map doesn't have, so it is skipped and counted).
     *
     * Missing codepoints are skipped and tallied.
     */
    fun encodeText(text: String, idMap: Map<String, List<Int>>): Encoded {
        val padIds = marker(idMap, VitsPackConfig.PAD)
        val bosIds = marker(idMap, VitsPackConfig.BOS)
        val eosIds = marker(idMap, VitsPackConfig.EOS)

        val ids = IntList(initialCapacity = 64)
        val missing = LinkedHashMap<Int, Int>()

        ids.addAll(bosIds)
        ids.addAll(padIds)

        val normalized = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        var speaks = false
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            i += Character.charCount(cp)
            if (appendPhoneme(cp, idMap, padIds, ids, missing) && Character.isLetterOrDigit(cp)) speaks = true
        }

        ids.addAll(eosIds)
        return Encoded(ids = ids.toIntArray(), missing = missing, speaks = speaks)
    }

    /**
     * Map [units] to the id sequence of a **pinyin** pack (`phoneme_type:
     * "pinyin"`, Piper 1.5's Mandarin).
     *
     * The layout differs from [encodeText]: `^ (unit _)* $`, where a syllable's
     * unit is its initial, final and tone ids together (`zh ong 1 _`) and a
     * mark's unit is its one id (`， _`). No pad after `^`. Read off the desktop
     * pipeline's ids for chaowen and pinned by `MandarinPinyinParityTest`.
     *
     * A token missing from the map (only a pack whose table differs from
     * chaowen's could have one) drops that token, tallied by its first code
     * point as in [encodeText].
     */
    fun encodePinyin(units: List<PinyinUnit>, idMap: Map<String, List<Int>>): Encoded {
        val padIds = marker(idMap, VitsPackConfig.PAD)
        val ids = IntList(initialCapacity = units.size * 4 + 2)
        val missing = LinkedHashMap<Int, Int>()
        var speaks = false
        ids.addAll(marker(idMap, VitsPackConfig.BOS))
        for (unit in units) {
            val tokens = when (unit) {
                is PinyinUnit.Syllable -> listOf(unit.initial, unit.final, unit.tone.toString())
                is PinyinUnit.Mark -> listOf(unit.token)
            }
            for (token in tokens) {
                val mapped = idMap[token]
                if (mapped == null) {
                    val cp = token.codePointAt(0)
                    missing[cp] = (missing[cp] ?: 0) + 1
                } else {
                    ids.addAll(mapped)
                    if (unit is PinyinUnit.Syllable) speaks = true
                }
            }
            ids.addAll(padIds)
        }
        ids.addAll(marker(idMap, VitsPackConfig.EOS))
        return Encoded(ids = ids.toIntArray(), missing = missing, speaks = speaks)
    }

    /** Format a missing-phoneme tally as `U+0069×2, U+02C8×1` for logging. */
    fun describeMissing(missing: Map<Int, Int>): String =
        missing.entries.joinToString(", ") { (cp, count) ->
            "U+%04X×%d".format(cp, count)
        }

    /** A wrapping marker's ids, or a loud failure — [VitsPackConfig] requires them. */
    private fun marker(idMap: Map<String, List<Int>>, key: String): List<Int> =
        idMap[key] ?: error("phoneme_id_map has no '$key' entry")

    /** Whether [codePoint] is in [idMap]; its ids are then in [out]. */
    private fun appendPhoneme(
        codePoint: Int,
        idMap: Map<String, List<Int>>,
        padIds: List<Int>,
        out: IntList,
        missing: LinkedHashMap<Int, Int>,
    ): Boolean {
        val key = String(Character.toChars(codePoint))
        val mapped = idMap[key]
        if (mapped == null) {
            missing[codePoint] = (missing[codePoint] ?: 0) + 1
            return false
        }
        out.addAll(mapped)
        out.addAll(padIds)
        return true
    }

    /**
     * Minimal growable int buffer. An `ArrayList<Int>` would box every id;
     * this is the primitive-cursor pattern the Kokoro and Kitten encoders
     * used, just factored out because the length isn't known up front (pad
     * interspersal and multi-id phonemes both change the ratio).
     */
    private class IntList(initialCapacity: Int) {
        private var buf = IntArray(initialCapacity.coerceAtLeast(8))
        private var size = 0

        fun addAll(values: List<Int>) {
            ensure(size + values.size)
            for (v in values) buf[size++] = v
        }

        fun toIntArray(): IntArray = buf.copyOf(size)

        private fun ensure(capacity: Int) {
            if (capacity <= buf.size) return
            buf = buf.copyOf(maxOf(buf.size * 2, capacity))
        }
    }
}
