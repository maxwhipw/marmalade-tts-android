package app.marmalade.tts.net

import app.marmalade.tts.data.cloud.UrlCloudJsonHttp
import app.marmalade.tts.engine.api.CloudHttpException
import app.marmalade.tts.engine.api.UrlCloudSpeechHttp
import app.marmalade.tts.reader.LoopbackHttpServer
import app.marmalade.tts.reader.LoopbackHttpServer.Response
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/** Fa M7, L12, L13: what the app's own requests send, follow and accept. */
class HttpLimitsTest {

    @Test
    fun `readCapped returns a body up to the cap and fails past it`() {
        val body = ByteArray(40_000) { it.toByte() }
        assertArrayEquals(body, HttpLimits.readCapped(ByteArrayInputStream(body), 40_000))
        try {
            HttpLimits.readCapped(ByteArrayInputStream(body), 39_999)
            fail("expected an IOException past the cap")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("39999"))
        }
    }

    @Test
    fun `cloud speech sends the fixed User-Agent and doesn't follow a redirect`() {
        LoopbackHttpServer { path ->
            if (path == "/speech") Response(302, listOf("Location" to "/elsewhere")) else Response(200)
        }.use { server ->
            try {
                UrlCloudSpeechHttp().post(server.url("/speech"), "k", "{}") {}.close()
                fail("a redirect must not be followed")
            } catch (e: CloudHttpException) {
                assertEquals(302, e.code)
            }
            assertEquals(1, server.requestCount)
            assertEquals(HttpLimits.USER_AGENT, server.lastHeaders["user-agent"])
        }
    }

    @Test
    fun `a keyed list request follows a redirect only on the same host, keeping the key and User-Agent`() {
        LoopbackHttpServer { path ->
            when (path) {
                "/models" -> Response(301, listOf("Location" to "/v1/models"))
                else -> Response(200, body = "[]".toByteArray())
            }
        }.use { server ->
            assertEquals("[]", UrlCloudJsonHttp().get(server.url("/models"), apiKey = "k"))
            assertEquals(2, server.requestCount)
            assertEquals("Bearer k", server.lastHeaders["authorization"])
            assertEquals(HttpLimits.USER_AGENT, server.lastHeaders["user-agent"])
        }
        LoopbackHttpServer { path ->
            when (path) {
                "/models" -> Response(302, listOf("Location" to "http://localhost:1/elsewhere"))
                else -> Response(200, body = "[]".toByteArray())
            }
        }.use { server ->
            try {
                UrlCloudJsonHttp().get(server.url("/models"), apiKey = "k")
                fail("a keyed redirect to another host must not be followed")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("302"))
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `an unkeyed list request follows a redirect`() {
        LoopbackHttpServer { path ->
            when (path) {
                "/list" -> Response(302, listOf("Location" to "/moved"))
                else -> Response(200, body = "[]".toByteArray())
            }
        }.use { server ->
            assertEquals("[]", UrlCloudJsonHttp().get(server.url("/list"), apiKey = null))
            assertEquals(HttpLimits.USER_AGENT, server.lastHeaders["user-agent"])
        }
    }
}
