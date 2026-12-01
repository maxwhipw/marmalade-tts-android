package app.marmalade.tts.engine.pocket

import org.json.JSONObject
import java.io.File

/**
 * Parsed representation of `bundle.json` for a Pocket TTS install.
 *
 * The bundle contains static metadata (sample rate, frame rate, latent
 * dim, predefined voices) AND two state manifests describing the
 * shape/dtype/fill policy of every persistent state tensor for
 * `flow_lm_main` (18 entries, the transformer's KV cache) and
 * `mimi_decoder` (56 entries, the streaming Mimi codec's conv + attention
 * buffers). We drive state initialization off these manifests rather than
 * hard-coding them — both because the manifest is the source of truth
 * for fill policies (cache slots want NaN, offset trackers want zeros,
 * bool flags want ones, etc.) and because future bundles might add or
 * reshape state entries.
 *
 * Why a plain JSONObject parse instead of kotlinx.serialization or Moshi:
 * the file is parsed exactly once per engine load and the project hasn't
 * yet pulled in a JSON library beyond the framework's `org.json`. Adding
 * one for ~150 lines of read-once metadata isn't worth the dependency.
 */
data class PocketBundle(
    /** PCM sample rate emitted by `mimi_decoder`. 24 kHz for english_2026-04. */
    val sampleRate: Int,
    /** Latent frame rate (Hz). 12.5 for english_2026-04. */
    val frameRate: Double,
    /** Samples per latent frame. 1920 for english_2026-04 (= sampleRate / frameRate). */
    val samplesPerFrame: Int,
    /** Latent dim (sequence channel). 32. */
    val latentDim: Int,
    /**
     * Transformer model dim: the width of the text embeddings, the BOS row,
     * every voice embedding and the speaker projection's output. 1024 for
     * the 100M models; 512 / 224 / 112 for Kyutai's small English models
     * (#219).
     */
    val conditioningDim: Int,
    /**
     * Maximum tokens per chunk before the upstream chunker splits the input.
     * 50 for english_2026-04. v0.3.0-alpha.2 doesn't ship a chunker; inputs
     * over this size emit a warning and run anyway.
     */
    val maxTokenPerChunk: Int,
    /**
     * When true, prepend the learned `bos_before_voice` 1024-d embedding to
     * the voice embedding along the time axis before voice conditioning.
     * `english_2026-04` sets this to true. Skipping the prepend is a real
     * quality regression (NekoSpeak's bug #1 per ADR research).
     */
    val insertBosBeforeVoice: Boolean,
    /** When true, replace `;` with `,` before tokenizing. */
    val removeSemicolons: Boolean,
    /**
     * Per-character rewrites applied before tokenizing (`""` deletes), from
     * Kyutai's language configs (#68): quotes, brackets and guillemets the
     * training text never had are dropped, curly apostrophes straightened,
     * dashes turned into commas; their embeddings are untrained, and the
     * model speaks filler where they occur. Empty for English, whose bundle
     * has no such block.
     */
    val replaceCharacters: Map<Char, String> = emptyMap(),
    /** The checkpoint the bundle was exported from (`english_2026-09`, `german`), for the load log. */
    val language: String = "",
    /** When true, prepend 8 spaces to inputs with <5 words. */
    val padWithSpacesForShortInputs: Boolean,
    /**
     * Upstream `append_terminal_punctuation`: add a `.` after a final letter
     * or digit. False for Saryps' Hindi (#172), whose model never saw
     * punctuation and whose tokenizer has no `.`.
     */
    val appendTerminalPunctuation: Boolean = true,
    /** Upstream `capitalize_first_letter`. False for takuma104's Japanese (#172). */
    val capitalizeFirstLetter: Boolean = true,
    /**
     * Optional model recommendation for frames-to-generate after the EOS
     * logit threshold first fires. When null (english_2026-04's case),
     * fall back to 3 frames (or 5 for ≤4-word inputs per Python's heuristic).
     */
    val modelRecommendedFramesAfterEos: Int?,
    /**
     * ONNX filenames to load for each of the 4 graphs. Bundles built before
     * v0.3.0-alpha.7 omitted this block; in that case defaults preserve the
     * original `*_int8.onnx` convention so existing installs keep working
     * without re-download. The v0.3.0-alpha.7 "mixed" bundle declares this
     * block explicitly with fp32 names for everything except `flow_lm_main`,
     * which stays int8 (the selective-quant strategy from upstream PR #147).
     */
    val onnxFiles: OnnxFiles,
    /**
     * Diagnostic label for the bundle's quantization strategy. Defaults
     * to `"int8"` (the original all-quantized bundle). The mixed bundle
     * sets `"mixed-fp32-mimi"`. Surfaced in logs at engine load so device
     * A/B traces are self-describing.
     */
    val quantizationVariant: String,
    /**
     * Per-tensor state spec for the 18 `flow_lm_main` state slots
     * (`state_0`..`state_17` / `out_state_0`..`out_state_17`).
     */
    val flowLmStateManifest: List<StateSpec>,
    /**
     * Per-tensor state spec for the 56 `mimi_decoder` state slots
     * (`state_0`..`state_55` / `out_state_0`..`out_state_55`).
     */
    val mimiStateManifest: List<StateSpec>,
    /**
     * Width of `flow_lm_main`'s `conditioning` output, the flow head's `c`
     * input (`flow_conditioning_dim`). The 100M models' equals
     * [conditioningDim]; the small models' is 64 whatever their width
     * (#219), so their bundles say so.
     */
    val flowConditioningDim: Int = conditioningDim,
    /**
     * The `eos_logit` a frame must pass to start an end of speech
     * ([PocketEosGate]). Kyutai's 100M models end on −4; pocket-tts 4.x's
     * small models on −1 (#219), from `eos_threshold`.
     */
    val eosThreshold: Float = PocketEosGate.THRESHOLD,
    /**
     * Frames at the start of a chunk whose `eos_logit` can't end it
     * (`min_frames_before_eos`): pocket-tts 4.x's small models ignore frames
     * 0–5 (#219); 0 for the 100M models, as before.
     */
    val minFramesBeforeEos: Int = 0,
    /**
     * The time axis of `mimi_decoder`'s attention caches, its ring
     * (`mimi_ring_axis`): [MIMI_RING_AXIS] in the 100M exports, 2 in the
     * small models' (#219), whose caches are `[2,1,1000,heads,32]`.
     */
    val mimiRingAxis: Int = MIMI_RING_AXIS,
) {
    /**
     * Filenames for the 4 ONNX graphs the engine loads. Naming is variant-
     * specific — e.g. the original int8 bundle uses `*_int8.onnx`, the
     * mixed bundle uses clean fp32 names for everything except `flow_lm_main`.
     */
    data class OnnxFiles(
        val textConditioner: String,
        /**
         * Whether the block names a voice encoder graph (a download before
         * engines release v35, #203). No Pocket engine loads such a download
         * (#241: the app carries no cloning capability).
         */
        val namesEncoder: Boolean,
        val mimiDecoder: String,
        val flowLmMain: String,
        val flowLmFlow: String,
    )
    /**
     * A single state tensor's shape/dtype/fill spec. Drives both the
     * initial value (`fill` → see [StateFill]) and the wire shape passed
     * to ONNX Runtime when calling the session.
     */
    data class StateSpec(
        val index: Int,
        val inputName: String,
        val outputName: String,
        val dtype: StateDtype,
        val fill: StateFill,
        /**
         * Static shape from the manifest. Dimensions of `0` are intentional —
         * they denote empty/length-tracker tensors (e.g. `current_end`
         * starts at shape `[0]` and the model uses it as a position counter).
         */
        val shape: LongArray,
        /** Module path from the manifest (e.g. `decoder_transformer…/cache`); "" if absent. */
        val path: String = "",
    ) {
        // By content, so two loads of one bundle.json compare equal (PocketEngine's
        // reload mid-render checks that it got the same model back).
        override fun equals(other: Any?): Boolean = other is StateSpec && index == other.index &&
            inputName == other.inputName && outputName == other.outputName && dtype == other.dtype &&
            fill == other.fill && shape.contentEquals(other.shape) && path == other.path

        override fun hashCode(): Int =
            listOf(index, inputName, outputName, dtype, fill, path).hashCode() * 31 + shape.contentHashCode()
    }

    enum class StateDtype { FLOAT32, INT64, BOOL }

    /**
     * Fill policy from `bundle.json`. Each kind maps to a different
     * initialization at engine reset time:
     *  - `NAN`: float NaN (used for KV caches; the model masks reads to
     *    the valid prefix so NaN never reaches softmax).
     *  - `ZEROS`: numeric zero (offset trackers, conv stream buffers).
     *  - `ONES`: one (the bool "first" flags in streaming convolutions —
     *    stored as `0x01` bytes for the BOOL dtype).
     *  - `EMPTY`: a literally zero-element tensor; the model uses these
     *    as length sentinels (`current_end[0]`, `previous[1,128,0]`).
     */
    enum class StateFill { NAN, ZEROS, ONES, EMPTY }

    companion object {

        /** The 100M exports' decoder ring axis: their caches are `[2,1,heads,ring,64]`. */
        const val MIMI_RING_AXIS: Int = 3

        /**
         * Parse a bundle.json file from disk. Throws [IllegalStateException]
         * with the bundle-relative path on any structural failure — the
         * caller (PocketEngine.ensureModelLoaded) surfaces that as an
         * engine-init failure so the UI can flag a corrupt install.
         */
        fun load(file: File): PocketBundle {
            val text = file.readText(Charsets.UTF_8)
            val json = try {
                JSONObject(text)
            } catch (t: Throwable) {
                throw IllegalStateException("bundle.json is not valid JSON at $file", t)
            }
            return PocketBundle(
                sampleRate = json.getInt("sample_rate"),
                frameRate = json.getDouble("frame_rate"),
                samplesPerFrame = json.getInt("samples_per_frame"),
                latentDim = json.getInt("latent_dim"),
                conditioningDim = json.getInt("conditioning_dim"),
                maxTokenPerChunk = json.getInt("max_token_per_chunk"),
                insertBosBeforeVoice = json.optBoolean("insert_bos_before_voice", false),
                removeSemicolons = json.optBoolean("remove_semicolons", false),
                padWithSpacesForShortInputs = json.optBoolean("pad_with_spaces_for_short_inputs", false),
                appendTerminalPunctuation = json.optBoolean("append_terminal_punctuation", true),
                capitalizeFirstLetter = json.optBoolean("capitalize_first_letter", true),
                replaceCharacters = parseReplaceCharacters(json.optJSONObject("replace_characters")),
                language = json.optString("language", ""),
                modelRecommendedFramesAfterEos = if (json.isNull("model_recommended_frames_after_eos")) {
                    null
                } else {
                    json.getInt("model_recommended_frames_after_eos")
                },
                onnxFiles = parseOnnxFiles(json.optJSONObject("onnx_files")),
                quantizationVariant = json.optString("quantization_variant", "int8"),
                flowLmStateManifest = parseManifest(json.getJSONArray("flow_lm_state_manifest")),
                mimiStateManifest = parseManifest(json.getJSONArray("mimi_state_manifest")),
                flowConditioningDim = json.optInt("flow_conditioning_dim", json.getInt("conditioning_dim")),
                eosThreshold = json.optDouble("eos_threshold", PocketEosGate.THRESHOLD.toDouble()).toFloat(),
                minFramesBeforeEos = json.optInt("min_frames_before_eos", 0),
                mimiRingAxis = json.optInt("mimi_ring_axis", MIMI_RING_AXIS),
            )
        }

        /**
         * Parse the optional `onnx_files` block. Pre-v0.3.0-alpha.7 bundles
         * omit it: the original `*_int8.onnx` filenames, encoder included, so
         * such a download reads as holding one.
         */
        private fun parseOnnxFiles(obj: org.json.JSONObject?): OnnxFiles {
            if (obj == null) {
                return OnnxFiles(
                    textConditioner = "text_conditioner_int8.onnx",
                    namesEncoder = true,
                    mimiDecoder = "mimi_decoder_int8.onnx",
                    flowLmMain = "flow_lm_main_int8.onnx",
                    flowLmFlow = "flow_lm_flow_int8.onnx",
                )
            }
            return OnnxFiles(
                textConditioner = obj.getString("text_conditioner"),
                namesEncoder = obj.keys().asSequence().any { "encoder" in it },
                mimiDecoder = obj.getString("mimi_decoder"),
                flowLmMain = obj.getString("flow_lm_main"),
                flowLmFlow = obj.getString("flow_lm_flow"),
            )
        }

        /** `{"«": "", "’": "'"}` → char map. Upstream builds it with `str.maketrans`, so every key is one character. */
        private fun parseReplaceCharacters(obj: JSONObject?): Map<Char, String> {
            if (obj == null) return emptyMap()
            val out = LinkedHashMap<Char, String>()
            for (key in obj.keys()) {
                check(key.length == 1) { "replace_characters key '$key' is not one character" }
                out[key[0]] = obj.getString(key)
            }
            return out
        }

        private fun parseManifest(arr: org.json.JSONArray): List<StateSpec> {
            return List(arr.length()) { i ->
                val entry = arr.getJSONObject(i)
                val shapeArr = entry.getJSONArray("shape")
                val shape = LongArray(shapeArr.length()) { j -> shapeArr.getLong(j) }
                StateSpec(
                    index = entry.getInt("index"),
                    inputName = entry.getString("input_name"),
                    outputName = entry.getString("output_name"),
                    dtype = when (val s = entry.getString("dtype")) {
                        "float32" -> StateDtype.FLOAT32
                        "int64" -> StateDtype.INT64
                        "bool" -> StateDtype.BOOL
                        else -> throw IllegalStateException("Unknown manifest dtype '$s' at index $i")
                    },
                    fill = when (val s = entry.getString("fill")) {
                        "nan" -> StateFill.NAN
                        "zeros" -> StateFill.ZEROS
                        "ones" -> StateFill.ONES
                        "empty" -> StateFill.EMPTY
                        else -> throw IllegalStateException("Unknown manifest fill '$s' at index $i")
                    },
                    shape = shape,
                    path = entry.optString("path", ""),
                )
            }
        }
    }
}
