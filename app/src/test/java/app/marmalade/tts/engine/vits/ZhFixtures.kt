package app.marmalade.tts.engine.vits

/** The Mandarin front end's checked-in fixtures (`test/resources/vits/zh/`). */
internal object ZhFixtures {

    /** The subset of the pack's dictionary the parity and feature sentences touch. */
    fun dictionary(): PinyinDictionary = PinyinDictionary.parse(lines("vits/zh/pinyin-zh.subset.txt"))

    /** `features.tsv`: text → expected units in `hua1 er1 。` notation. */
    fun features(): List<Pair<String, String>> = rows("vits/zh/features.tsv")

    /** `parity.tsv`: chaowen sentence → the desktop pipeline's ids (BOS/EOS stripped). */
    fun parity(): List<Pair<String, IntArray>> = rows("vits/zh/parity.tsv").map { (text, ids) ->
        text to ids.split(' ').map(String::toInt).toIntArray()
    }

    private fun rows(path: String): List<Pair<String, String>> = lines(path)
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { it.substringBefore('\t') to it.substringAfter('\t') }
        .toList()

    private fun lines(path: String): Sequence<String> =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) { "missing test resource $path" }
            .bufferedReader(Charsets.UTF_8).readLines().asSequence()
}
