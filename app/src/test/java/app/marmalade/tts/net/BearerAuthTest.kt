package app.marmalade.tts.net

import app.marmalade.tts.data.cloud.UrlCloudJsonHttp
import app.marmalade.tts.engine.api.UrlCloudSpeechHttp
import app.marmalade.tts.reader.LoopbackHttpServer
import app.marmalade.tts.reader.LoopbackHttpServer.Response
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #423: a header value the platform refuses comes back whole in its
 * IllegalArgumentException, so a key saved with a line break in it crashed the
 * voice list and landed in the log. All keys here are made up.
 */
class BearerAuthTest {

    /** What each of the two keyed requests throws for [key], or null when it is sent. */
    private fun failures(server: LoopbackHttpServer, key: String): List<Throwable?> = listOf(
        runCatching { UrlCloudJsonHttp().get(server.url("/models"), key) }.exceptionOrNull(),
        runCatching { UrlCloudSpeechHttp().post(server.url("/speech"), key, "{}") {}.close() }.exceptionOrNull(),
    )

    @Test
    fun `a key stored with a line break in it is sent without it`() {
        val sent = mutableListOf<String?>()
        LoopbackHttpServer { Response(200, body = "[]".toByteArray()) }.use { server ->
            for (key in listOf("sk-made\nup-1", "sk-made\r\n up-1", "sk-made\u00a0up-1", "\u200bsk-madeup-1\ufeff", "sk-made\u0000up-1")) {
                assertEquals(listOf(null, null), failures(server, key))
                sent += server.lastHeaders["authorization"]
            }
        }
        assertEquals(List(5) { "Bearer sk-madeup-1" }, sent)
    }

    @Test
    fun `a key that can't go in a header fails as an IOException that doesn't name it`() {
        LoopbackHttpServer { Response(200, body = "[]".toByteArray()) }.use { server ->
            for (key in listOf("sk-madéup-secret", "sk-made…up-secret", "\n")) {
                for (failure in failures(server, key)) {
                    assertTrue("$failure", failure is IOException)
                    assertFalse(failure!!.stackTraceToString().contains("secret"))
                }
            }
            assertEquals("nothing is sent", 0, server.requestCount)
        }
    }
}
