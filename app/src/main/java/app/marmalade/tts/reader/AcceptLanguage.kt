package app.marmalade.tts.reader

import android.os.LocaleList
import java.util.Locale

/**
 * The reader's Accept-Language, built the way a browser builds it (#347 q17,
 * Max 2026-12-05: "behave like other web browsers: send the phone's
 * language/locale list"): the phone's languages in order, each followed by
 * its bare language, deduplicated, with q-values falling by 0.1 from the
 * second on: `[en-US, fr]` → `en-US,en;q=0.9,fr;q=0.8`. Unicode extensions
 * (Android's regional preferences, `-u-mu-celsius`) are dropped, as browsers
 * do. At most [MAX_TAGS] tags, so the lowest q stays above zero.
 */
internal object AcceptLanguage {

    const val MAX_TAGS = 8

    fun header(locales: List<Locale>): String {
        val tags = LinkedHashSet<String>()
        for (locale in locales) {
            if (locale.language.isEmpty() || locale.language == "und") continue
            val tag = locale.stripExtensions().toLanguageTag()
            tags += tag
            tags += tag.substringBefore('-')
        }
        return tags.take(MAX_TAGS).mapIndexed { i, tag -> if (i == 0) tag else "$tag;q=0.${10 - i}" }
            .joinToString(",")
    }

    /** The phone's language list, as Settings → Languages orders it. */
    fun deviceLocales(): List<Locale> {
        val list = LocaleList.getDefault()
        return List(list.size()) { list[it] }
    }
}
