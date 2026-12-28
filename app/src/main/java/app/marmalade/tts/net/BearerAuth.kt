package app.marmalade.tts.net

import java.io.IOException

/**
 * The `Authorization` header of the app's keyed requests (#423).
 *
 * HttpURLConnection refuses a header value holding a control character (a key
 * copied over two lines) with an IllegalArgumentException whose message is the
 * whole value. Uncaught, that crashed the app; caught, it put the key in the
 * log. So a key never reaches `setRequestProperty` unchecked.
 */
object BearerAuth {

    /**
     * [key] without what a copy adds to it: whitespace, control characters and
     * invisible ones (zero-width spaces, a byte order mark). No provider's key
     * contains any.
     */
    fun cleanKey(key: String): String =
        key.filterNot { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT }

    /**
     * The header's value for [key], cleaned again for one stored before saving
     * cleaned it. Throws an IOException that doesn't contain the key when it
     * still can't be sent.
     */
    fun header(key: String): String {
        val clean = cleanKey(key)
        if (clean.isEmpty() || clean.any { it !in '!'..'~' }) {
            throw IOException("The API key has a character that can't be sent in a header")
        }
        return "Bearer $clean"
    }
}
