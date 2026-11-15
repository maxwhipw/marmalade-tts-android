package app.marmalade.tts.phonemizer

import org.json.JSONObject

/**
 * Loads the normalizer's golden vectors in `german/fixtures.json` (copied verbatim from
 * scratch/kokoro-german-lab/fixtures/fixtures.json, then #138's ordinal
 * endings: "am vierzehnten Mai", where misaki says "vierzehnte", with the
 * changed span's IPA from the real espeak via tools/espeak-shim-check). Parsing uses `org.json`,
 * so callers must run under Robolectric — the plain-JVM `org.json` stub
 * returns empty objects. (The file's G2P vectors were Kokoro German's, #209.)
 */
internal object GermanFixtures {

    data class IoVec(val input: String, val expected: String)

    private val root: JSONObject by lazy {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("german/fixtures.json")) {
            "missing test resource german/fixtures.json"
        }
        JSONObject(stream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    fun normalizer(): List<IoVec> {
        val arr = root.getJSONArray("normalizer")
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            IoVec(o.getString("input"), o.getString("expected"))
        }
    }
}
