package app.marmalade.tts.net

import java.io.IOException
import java.io.InputStream

/**
 * What the app's own requests (cloud speech, the provider list and voice
 * lists, engine downloads) send and accept. The reader's article fetch has
 * its own browser-like headers ([app.marmalade.tts.reader.ArticleFetcher]),
 * except Wikimedia's sites, which get this name plus a contact link
 * ([app.marmalade.tts.reader.ReaderUserAgent.WIKIMEDIA_NAME]).
 */
object HttpLimits {

    /**
     * One fixed User-Agent for every user (Fa M7). Android's default names the
     * phone model, Android version and build, which providers don't need.
     */
    const val USER_AGENT = "MarmaladeTTS"

    /**
     * [input] read whole, failing with an IOException once it passes
     * [maxBytes] (Fa L13): a misbehaving server can't fill memory in the
     * process that also serves system TTS.
     */
    fun readCapped(input: InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) throw IOException("Response larger than $maxBytes bytes")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
