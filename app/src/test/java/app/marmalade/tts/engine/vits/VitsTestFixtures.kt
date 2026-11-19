package app.marmalade.tts.engine.vits

/**
 * Shared access to the checked-in real pack configs used by the VITS tests,
 * verbatim, so the tests assert against the real phoneme maps and inference
 * scales rather than a hand-written approximation of them.
 */
internal object VitsTestFixtures {

    /**
     * The verbatim `model.onnx.json` of any checked-in pack, by pack id. The
     * multi-speaker pack is here for the `speaker_id_map` assertions too: the
     * catalog pins curated display names against numeric sids, and the only
     * way to know those sids are right is to read the real checkpoint config.
     */
    fun configJson(packId: String): String = readResource(
        if (packId.endsWith(".json")) packId else "vits/$packId.model.onnx.json",
    )

    /** Parsed form of [configJson]. Needs `org.json` — Robolectric only. */
    fun config(packId: String): VitsPackConfig =
        VitsPackConfig.parse(configJson(packId), origin = packId)

    private fun readResource(path: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) {
            "missing test resource $path"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
}
