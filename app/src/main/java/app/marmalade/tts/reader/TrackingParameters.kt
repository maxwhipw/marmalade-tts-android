package app.marmalade.tts.reader

import java.net.URLDecoder

/**
 * Drops known tracking query parameters (`utm_*`, `fbclid`, `gclid`, …) from
 * a URL before the reader fetches it (#128). Every fetch goes through it,
 * the user's own shares included, and every redirect hop too.
 *
 * Only names on the list go; everything else, including its exact encoding
 * and order, is kept, and a URL with nothing to strip comes back unchanged.
 * Names are matched without case, after percent-decoding.
 */
internal object TrackingParameters {

    private val NAMES = setOf(
        // Google Ads / Analytics / Search
        "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "srsltid", "_ga", "_gl",
        // Meta, Microsoft, Yandex, TikTok, X, LinkedIn, Pinterest
        "fbclid", "igshid", "msclkid", "yclid", "ttclid", "twclid", "li_fat_id", "epik",
        // Mailchimp, HubSpot, Marketo, Vero, Omeda
        "mc_cid", "mc_eid", "_hsenc", "_hsmi", "__hssc", "__hstc", "__hsfp", "hsctatracking",
        "mkt_tok", "vero_id", "vero_conv", "oly_anon_id", "oly_enc_id",
    )

    fun strip(url: String): String {
        val fragmentAt = url.indexOf('#').takeIf { it >= 0 } ?: url.length
        val queryAt = url.indexOf('?').takeIf { it in 0 until fragmentAt } ?: return url
        val params = url.substring(queryAt + 1, fragmentAt).split('&')
        val kept = params.filterNot { isTracking(it.substringBefore('=')) }
        if (kept.size == params.size) return url
        val query = if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        return url.substring(0, queryAt) + query + url.substring(fragmentAt)
    }

    private fun isTracking(rawName: String): Boolean {
        val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName).lowercase()
        return name.startsWith("utm_") || name in NAMES
    }
}
