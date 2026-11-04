package app.marmalade.tts.lang

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Language-routing evaluation (#134, the CLI's #44): how often English text
 * that comes with no language gets routed to another language, and how often
 * genuinely foreign text does get routed, on the fixture in
 * `src/test/resources/langroute` (copied verbatim from marmalade-tts-cli
 * `ts/test/fixtures/langroute`, README there). A port of the CLI's
 * `ts/test/langroute_eval.ts`, with one difference: Android detects on the
 * raw text (before the preprocessing rules), so the fixture is scored raw,
 * where the CLI scores it after Pocket's preprocessing.
 *
 * A quarter of the fixture (an FNV-1a hash of the text, the CLI's split) is
 * held out and reported apart. [LangRouteEvalTest] prints the tables and
 * asserts the acceptance thresholds. Parsing uses `org.json`, so callers run
 * under Robolectric (the plain-JVM `org.json` is a stub).
 */
internal object LangRouteEval {

    enum class Split { TUNE, HOLDOUT }

    data class Line(val text: String, val category: String, val split: Split)

    /** One reply: its fragments in order, each with its true language. */
    data class Reply(val frags: List<Pair<String, String>>, val kind: String, val split: Split)

    data class Fixture(val english: List<Line>, val foreign: List<Line>, val replies: List<Reply>)

    /** The English categories whose misroutes must be zero. */
    val ZERO_CATEGORIES = listOf("proper_nouns", "products", "loanwords", "status")

    /** The shipped detector, its Han tiebreak pinned to a non-CJK locale. */
    val detector: LangDetector by lazy {
        LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)
    }

    /** FNV-1a: a stable split that no one picks by hand. */
    fun split(text: String): Split {
        var h = 0x811c9dc5.toInt()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and 0xFF)
            h *= 0x01000193
        }
        return if (h.toUInt() % 4u == 0u) Split.HOLDOUT else Split.TUNE
    }

    private fun resource(path: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("langroute/$path")) {
            "missing test resource langroute/$path"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun textLines(path: String): List<String> =
        resource(path).split('\n').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    private val EN_FILES = listOf(
        "assistant", "loanwords", "products", "proper_nouns", "short_replies", "status", "technical",
    )
    private val FOREIGN_LANGS = listOf("de", "es", "fr", "it", "ja", "pt", "zh")

    val fixture: Fixture by lazy { load() }

    private fun load(): Fixture {
        val english = mutableListOf<Line>()
        for (category in EN_FILES) {
            for (text in textLines("en/$category.txt")) english += Line(text, category, split(text))
        }
        val frames = JSONObject(resource("en/frames.json"))
        val frameList = frames.getJSONArray("frames").strings()
        val fillers = frames.getJSONObject("fillers")
        for (kind in fillers.keys()) {
            for (filler in fillers.getJSONArray(kind).strings()) {
                for (frame in frameList) {
                    // "{X} is ready." with a lowercase filler starts with a capital.
                    val text = frame.replace("{X}", filler).replaceFirstChar { it.uppercaseChar() }
                    english += Line(text, "frame_$kind", split(text))
                }
            }
        }
        val foreign = FOREIGN_LANGS.flatMap { lang -> textLines("foreign/$lang.txt").map { Line(it, lang, split(it)) } }
        val replies = mutableListOf<Reply>()
        for ((kind, file) in listOf("quoted" to "quoted.json", "foreign" to "foreign.json")) {
            val all = JSONArray(resource("replies/$file"))
            for (i in 0 until all.length()) {
                val r = all.getJSONArray(i)
                val frags = (0 until r.length()).map { r.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
                replies += Reply(frags, kind, split(frags.joinToString(" ") { it.second }))
            }
        }
        val en = JSONArray(resource("en/replies.json"))
        for (i in 0 until en.length()) {
            val texts = en.getJSONArray(i).strings()
            replies += Reply(texts.map { "en" to it }, "english", split(texts.joinToString(" ")))
        }
        return Fixture(english, foreign, replies)
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

    /** Trigram count of the text as the detector sees it (the length axis). */
    private fun trigrams(text: String): Int {
        val norm = StringBuilder()
        var pending = false
        for (ch in text.lowercase()) {
            if (ch.isLetter()) {
                if (pending && norm.isNotEmpty()) norm.append(' ')
                pending = false
                norm.append(ch)
            } else {
                pending = true
            }
        }
        return norm.length
    }

    val BUCKETS = listOf("<8" to 8, "8-15" to 16, "16-23" to 24, "24-39" to 40, "40+" to Int.MAX_VALUE)
    private fun bucket(text: String): String = trigrams(text).let { n -> BUCKETS.first { n < it.second }.first }

    /** A long foreign sentence: 6+ words, or 8+ characters of CJK. */
    private fun isLong(text: String, lang: String): Boolean =
        if (lang == "ja" || lang == "zh") {
            text.codePoints().filter { !Character.isWhitespace(it) && !isPunct(it) }.count() >= 8
        } else {
            text.split(Regex("\\s+")).count { w -> w.any { it.isLetter() } } >= 6
        }

    private fun isPunct(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
        Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION,
        -> true
        else -> false
    }

    /** k of n. */
    class Count {
        var k = 0
        var n = 0
        fun add(hit: Boolean) {
            n++
            if (hit) k++
        }
        val rate: Double get() = k.toDouble() / n
        override fun toString() = if (n == 0) "-" else "$k/$n (${"%.2f".format(100.0 * k / n)}%)"
    }

    class Metrics {
        /** English fragments routed to another language. */
        val enMisrouted = Count()
        val enByCategory = sortedMapOf<String, Count>()
        val enByLength = mutableMapOf<String, Count>()
        /** Foreign sentences decided as their own language. */
        val foreign = Count()
        val foreignLong = Count()
        val foreignShort = Count()
        val foreignByLang = sortedMapOf<String, Count>()
        /** The quoted foreign fragment of an English reply decided right. */
        val quoted = Count()
        /** English fragments of quoting replies routed away. */
        val quotedEnMisrouted = Count()
        /** Fragments of fully foreign replies decided right. */
        val foreignReplyFrags = Count()
        /** Fragments of English multi-fragment replies routed away. */
        val enReplyMisrouted = Count()
        /** The misrouted English lines: text → decided language. */
        val misrouted = mutableListOf<Pair<Line, String>>()
    }

    /** One routing method: a fresh run per utterance, fragments in order. */
    fun interface Method {
        fun start(): (String) -> String
    }

    /** Android before #134: the detector alone, an abstention keeps English. */
    val BEFORE = Method { { text -> detector.detect(text) ?: "en" } }

    fun evaluate(method: Method, which: Split? = null): Metrics {
        val m = Metrics()
        fun keep(s: Split) = which == null || s == which
        for (l in fixture.english.filter { keep(it.split) }) {
            val lang = method.start()(l.text)
            val bad = lang != "en"
            m.enMisrouted.add(bad)
            m.enByCategory.getOrPut(l.category) { Count() }.add(bad)
            m.enByLength.getOrPut(bucket(l.text)) { Count() }.add(bad)
            if (bad) m.misrouted += l to lang
        }
        for (l in fixture.foreign.filter { keep(it.split) }) {
            val ok = method.start()(l.text) == l.category
            m.foreign.add(ok)
            (if (isLong(l.text, l.category)) m.foreignLong else m.foreignShort).add(ok)
            m.foreignByLang.getOrPut(l.category) { Count() }.add(ok)
        }
        for (r in fixture.replies.filter { keep(it.split) }) {
            val next = method.start()
            for ((truth, text) in r.frags) {
                val lang = next(text)
                when (r.kind) {
                    "quoted" -> if (truth == "en") m.quotedEnMisrouted.add(lang != "en") else m.quoted.add(lang == truth)
                    "foreign" -> m.foreignReplyFrags.add(lang == truth)
                    else -> m.enReplyMisrouted.add(lang != "en")
                }
            }
        }
        return m
    }

    /** A markdown table: one row per metric, one column per run. */
    fun table(runs: List<Pair<String, Metrics>>): String {
        val rows = mutableListOf<Pair<String, (Metrics) -> Count?>>("EN misrouted, overall" to { it.enMisrouted })
        for (c in runs.flatMap { it.second.enByCategory.keys }.toSortedSet()) rows += "  EN $c" to { it.enByCategory[c] }
        for ((b, _) in BUCKETS) rows += "  EN $b trigrams" to { it.enByLength[b] }
        rows += "EN multi-fragment replies, fragments misrouted" to { it.enReplyMisrouted }
        rows += "Foreign routed right, all" to { it.foreign }
        rows += "  foreign 6+ words (CJK 8+ chars)" to { it.foreignLong }
        rows += "  foreign short" to { it.foreignShort }
        for (l in runs.flatMap { it.second.foreignByLang.keys }.toSortedSet()) rows += "  foreign $l" to { it.foreignByLang[l] }
        rows += "Quoted foreign in EN reply, routed right" to { it.quoted }
        rows += "  EN fragments around the quote, misrouted" to { it.quotedEnMisrouted }
        rows += "Foreign multi-fragment replies, fragments right" to { it.foreignReplyFrags }
        val head = "| metric | ${runs.joinToString(" | ") { it.first }} |\n|---|${runs.joinToString("") { "---|" }}"
        return (listOf(head) + rows.map { (name, f) -> "| $name | ${runs.joinToString(" | ") { (f(it.second) ?: "-").toString() }} |" })
            .joinToString("\n")
    }
}
