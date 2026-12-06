package app.marmalade.tts.reader

import java.net.URL
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [ArticleFetcher], driven against a real
 * [LoopbackHttpServer] on an ephemeral loopback port.
 *
 * No live-internet access anywhere in here: every URL is 127.0.0.1. That's
 * both a hermeticity requirement (F-Droid's builder has no network) and the
 * only honest way to test the redirect loop and the size cap.
 */
class ArticleFetcherTest {

    /**
     * No https upgrade: the loopback server speaks plaintext only. The upgrade
     * itself is covered by the `upgradeToHttps` tests and the hop-rewrite test
     * at the bottom. The loopback server stands in for a public site; the
     * public-hosts tests below use the real check.
     */
    private val fetcher = ArticleFetcher(secureHop = { it }, isPublicHost = { true }, locales = PHONE)

    /** The app's own host check ([PublicAddress.isPublicHost]). */
    private val realHostCheck = ArticleFetcher(secureHop = { it }, locales = PHONE)

    private fun html(body: String) = "<html><body>$body</body></html>".toByteArray()

    private fun ok(body: ByteArray, contentType: String = "text/html; charset=utf-8") =
        LoopbackHttpServer.Response(
            status = 200,
            headers = listOf("Content-Type" to contentType),
            body = body,
        )

    private fun redirect(status: Int, location: String) =
        LoopbackHttpServer.Response(status = status, headers = listOf("Location" to location))

    // -- happy path --------------------------------------------------------

    @Test
    fun `200 returns raw bytes, final url, status and content type`() = runTest {
        val body = html("<p>hello</p>")
        LoopbackHttpServer { ok(body) }.use { server ->
            val result = fetcher.fetch(server.url("/article"))

            assertTrue("expected Success, got $result", result is FetchResult.Success)
            result as FetchResult.Success
            assertArrayEquals(body, result.bytes)
            assertEquals(server.url("/article"), result.finalUrl)
            assertEquals(200, result.statusCode)
            assertEquals("text/html; charset=utf-8", result.contentType)
        }
    }

    @Test
    fun `bytes are not decoded so a non-utf8 body survives intact`() = runTest {
        // "café" in ISO-8859-1 — byte 0xE9 is not valid UTF-8, so any
        // premature decode would replace it with U+FFFD.
        val body = "café".toByteArray(Charsets.ISO_8859_1)
        LoopbackHttpServer { ok(body, contentType = "text/html") }.use { server ->
            val result = fetcher.fetch(server.url("/latin1")) as FetchResult.Success
            assertArrayEquals(body, result.bytes)
        }
    }

    // -- Accept-Language (#347 q17) ------------------------------------------

    @Test
    fun `each request asks for the phone's languages, as a browser does`() = runTest {
        val french = ArticleFetcher(
            secureHop = { it },
            isPublicHost = { true },
            locales = { listOf(Locale.CANADA_FRENCH, Locale.US) },
        )
        LoopbackHttpServer { path -> if (path == "/hop") redirect(302, "/end") else ok(html("<p>x</p>")) }.use { server ->
            french.fetch(server.url("/hop")) as FetchResult.Success
            // The last hop's request, after a redirect.
            assertEquals("fr-CA,fr;q=0.9,en-US;q=0.8,en;q=0.7", server.lastHeaders["accept-language"])
        }
    }

    // -- User-Agent per hop (#358) -------------------------------------------

    @Test
    fun `each hop's user agent follows that hop's host, across redirects both ways`() = runTest {
        // "localhost" stands in for a Wikimedia host, 127.0.0.1 for any other site.
        val perHost = ArticleFetcher(
            secureHop = { it },
            isPublicHost = { true },
            locales = PHONE,
            userAgentFor = { host -> if (host == "localhost") "Honest" else "Browser" },
        )
        val seen = mutableListOf<Pair<String, String?>>()
        lateinit var server: LoopbackHttpServer
        server = LoopbackHttpServer { path ->
            seen += path to server.lastHeaders["user-agent"]
            when (path) {
                "/share" -> redirect(302, server.url("/wiki").replace("127.0.0.1", "localhost"))
                "/wiki" -> redirect(302, server.url("/elsewhere"))
                else -> ok(html("<p>x</p>"))
            }
        }
        server.use {
            perHost.fetch(server.url("/share")) as FetchResult.Success
            assertEquals(listOf("/share" to "Browser", "/wiki" to "Honest", "/elsewhere" to "Browser"), seen)
        }
    }

    // -- tracking parameters (#128) -----------------------------------------

    @Test
    fun `tracking parameters are stripped before the request, the rest kept`() = runTest {
        val seen = mutableListOf<String>()
        LoopbackHttpServer { path ->
            seen += path
            if (path.startsWith("/hop")) redirect(302, "/end?ref=feed&utm_medium=email&gclid=abc") else ok(html("<p>x</p>"))
        }.use { server ->
            val result = fetcher.fetch(server.url("/hop?utm_source=news&id=7&fbclid=XYZ&UTM_Campaign=a&mc_eid=1#top"))

            assertTrue("expected Success, got $result", result is FetchResult.Success)
            assertEquals(listOf("/hop?id=7", "/end?ref=feed"), seen)
        }
    }

    // -- public hosts only, the user's own shares included (#128, #144) -------

    @Test
    fun `a loopback address is refused before any request`() = runTest {
        LoopbackHttpServer { ok(html("<p>router admin</p>")) }.use { server ->
            val result = realHostCheck.fetch(server.url("/admin"))

            assertTrue("expected NotPublic, got $result", result === FetchResult.NotPublic)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `a redirect from a public host into a private one is refused before it is requested`() = runTest {
        // 127.0.0.1 stands in for a public site, "localhost" for the home network.
        val onlyLoopbackPublic = ArticleFetcher(secureHop = { it }, isPublicHost = { it == "127.0.0.1" }, locales = PHONE)
        LoopbackHttpServer { path ->
            if (path == "/start") redirect(302, "http://localhost:1/admin") else ok(html("<p>x</p>"))
        }.use { server ->
            val result = onlyLoopbackPublic.fetch(server.url("/start"))

            assertTrue("expected NotPublic, got $result", result === FetchResult.NotPublic)
            assertEquals(1, server.requestCount)
        }
    }

    /**
     * java.net.URL reads `127.0.0.1\@public.invalid` as user info plus the
     * host public.invalid; the OkHttp that connects on Android reads the
     * backslash as a slash and the host as 127.0.0.1. Every host passes the
     * public check here, so only the authority rule can refuse these.
     * (`.invalid` never resolves, so a regression fails without touching
     * the internet.)
     */
    private val everyHostPublic = fetcher

    private val ambiguous = listOf(
        "http://127.0.0.1\\@public.invalid/x",
        "http://127.0.0.1:8080\\@public.invalid/x",
        "http://user:secret@public.invalid/x",
        "http://127.0.0.1@public.invalid/x",
        "http://public.invalid\\.127.0.0.1/x",
    )

    @Test
    fun `a link with user info or a backslash in its authority is refused`() = runTest {
        for (link in ambiguous) {
            val result = everyHostPublic.fetch(link)
            assertTrue("$link: expected NotPublic, got $result", result === FetchResult.NotPublic)
        }
    }

    @Test
    fun `a redirect to user info or a backslash authority is refused before it is requested`() = runTest {
        for (target in ambiguous) {
            LoopbackHttpServer { path ->
                if (path == "/start") redirect(302, target) else ok(html("<p>x</p>"))
            }.use { server ->
                val result = everyHostPublic.fetch(server.url("/start"))

                assertTrue("$target: expected NotPublic, got $result", result === FetchResult.NotPublic)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun `an at sign in the path is not user info`() = runTest {
        LoopbackHttpServer { ok(html("<p>post</p>")) }.use { server ->
            val result = everyHostPublic.fetch(server.url("/@writer/post"))
            assertTrue("expected Success, got $result", result is FetchResult.Success)
        }
    }

    /**
     * Offline, a share's host doesn't resolve. That's a network failure
     * ("check your connection"), not "a private network".
     */
    @Test
    fun `a host that doesn't resolve is a network error, not a private one`() = runTest {
        val offline = ArticleFetcher(secureHop = { it }, isPublicHost = { throw java.net.UnknownHostException(it) }, locales = PHONE)
        LoopbackHttpServer { ok(html("<p>x</p>")) }.use { server ->
            val result = offline.fetch(server.url("/article"))

            assertTrue("expected NetworkError, got $result", result is FetchResult.NetworkError)
            assertEquals(0, server.requestCount)
        }
    }

    // -- redirects ---------------------------------------------------------

    @Test
    fun `redirect chain is followed and the final url is reported`() = runTest {
        val body = html("<p>final</p>")
        LoopbackHttpServer { path ->
            when (path) {
                "/one" -> redirect(301, "/two")
                "/two" -> redirect(302, "/three")
                "/three" -> redirect(308, "/end")
                else -> ok(body)
            }
        }.use { server ->
            val result = fetcher.fetch(server.url("/one"))

            assertTrue("expected Success, got $result", result is FetchResult.Success)
            result as FetchResult.Success
            assertEquals(server.url("/end"), result.finalUrl)
            assertArrayEquals(body, result.bytes)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun `relative location header is resolved against the current url`() = runTest {
        val body = html("<p>resolved</p>")
        LoopbackHttpServer { path ->
            when (path) {
                "/section/old" -> redirect(301, "new")
                "/section/new" -> ok(body)
                else -> LoopbackHttpServer.Response(status = 404)
            }
        }.use { server ->
            val result = fetcher.fetch(server.url("/section/old"))

            assertTrue("expected Success, got $result", result is FetchResult.Success)
            assertEquals(server.url("/section/new"), (result as FetchResult.Success).finalUrl)
        }
    }

    @Test
    fun `five redirects are allowed`() = runTest {
        val body = html("<p>ok</p>")
        LoopbackHttpServer { path ->
            val hop = path.removePrefix("/hop").toIntOrNull()
            when {
                hop == null -> LoopbackHttpServer.Response(status = 404)
                hop < 5 -> redirect(302, "/hop${hop + 1}")
                else -> ok(body)
            }
        }.use { server ->
            val result = fetcher.fetch(server.url("/hop0"))
            assertTrue("expected Success, got $result", result is FetchResult.Success)
        }
    }

    @Test
    fun `more than five redirects gives up`() = runTest {
        LoopbackHttpServer { path ->
            val hop = path.removePrefix("/hop").toIntOrNull() ?: 0
            redirect(302, "/hop${hop + 1}")
        }.use { server ->
            val result = fetcher.fetch(server.url("/hop0"))
            assertEquals(FetchResult.TooManyRedirects, result)
        }
    }

    @Test
    fun `redirect to a non http scheme is refused`() = runTest {
        LoopbackHttpServer { redirect(302, "ftp://files.example.org/doc.txt") }.use { server ->
            val result = fetcher.fetch(server.url("/start"))
            assertTrue("expected NetworkError, got $result", result is FetchResult.NetworkError)
        }
    }

    @Test
    fun `redirect with no location header is reported as an http error`() = runTest {
        LoopbackHttpServer { LoopbackHttpServer.Response(status = 302) }.use { server ->
            assertEquals(FetchResult.HttpError(302), fetcher.fetch(server.url("/nowhere")))
        }
    }

    // -- failures ----------------------------------------------------------

    @Test
    fun `404 is an http error`() = runTest {
        LoopbackHttpServer { LoopbackHttpServer.Response(status = 404) }.use { server ->
            assertEquals(FetchResult.HttpError(404), fetcher.fetch(server.url("/missing")))
        }
    }

    @Test
    fun `body over the cap fails as TooLarge`() = runTest {
        val oversize = ByteArray((ArticleFetcher.MAX_BODY_BYTES + 1024L).toInt()) { 'a'.code.toByte() }
        LoopbackHttpServer { ok(oversize) }.use { server ->
            assertEquals(FetchResult.TooLarge, fetcher.fetch(server.url("/huge")))
        }
    }

    @Test
    fun `a body at exactly the cap still succeeds`() = runTest {
        val atCap = ByteArray(ArticleFetcher.MAX_BODY_BYTES.toInt()) { 'a'.code.toByte() }
        LoopbackHttpServer { ok(atCap) }.use { server ->
            val result = fetcher.fetch(server.url("/big"))
            assertTrue("expected Success, got $result", result is FetchResult.Success)
            assertEquals(atCap.size, (result as FetchResult.Success).bytes.size)
        }
    }

    @Test
    fun `image and pdf content types are rejected before the body is read`() = runTest {
        LoopbackHttpServer { ok(ByteArray(16), contentType = "image/png") }.use { server ->
            assertEquals(
                FetchResult.NotHtml("image/png"),
                fetcher.fetch(server.url("/photo.png")),
            )
        }
        LoopbackHttpServer { ok(ByteArray(16), contentType = "application/pdf") }.use { server ->
            assertEquals(
                FetchResult.NotHtml("application/pdf"),
                fetcher.fetch(server.url("/paper.pdf")),
            )
        }
    }

    @Test
    fun `missing or ambiguous content type is treated as html`() = runTest {
        val body = html("<p>no content type</p>")
        LoopbackHttpServer { LoopbackHttpServer.Response(status = 200, body = body) }.use { s ->
            assertTrue(fetcher.fetch(s.url("/bare")) is FetchResult.Success)
        }
        LoopbackHttpServer { ok(body, contentType = "application/octet-stream") }.use { s ->
            assertTrue(fetcher.fetch(s.url("/blob")) is FetchResult.Success)
        }
    }

    @Test
    fun `non http schemes are refused without opening a connection`() = runTest {
        val result = fetcher.fetch("ftp://files.example.org/doc.txt")
        assertTrue("expected NetworkError, got $result", result is FetchResult.NetworkError)
    }

    @Test
    fun `a dead port is a network error, not a crash`() = runTest {
        // Bind and immediately release a port so nothing is listening on it.
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val result = fetcher.fetch("http://127.0.0.1:$deadPort/article")
        assertTrue("expected NetworkError, got $result", result is FetchResult.NetworkError)
    }

    // -- https upgrade -----------------------------------------------------

    @Test
    fun `upgradeToHttps swaps the scheme and keeps the rest of the url`() {
        assertEquals(
            "https://example.com/a/b?c=1&d=2#frag",
            upgraded("http://example.com/a/b?c=1&d=2#frag"),
        )
        assertEquals("https://example.com/", upgraded("HTTP://example.com/"))
    }

    @Test
    fun `upgradeToHttps drops an explicit port 80 but keeps any other port`() {
        assertEquals("https://example.com/a", upgraded("http://example.com:80/a"))
        assertEquals("https://example.com:8080/a", upgraded("http://example.com:8080/a"))
    }

    @Test
    fun `upgradeToHttps leaves an https url alone`() {
        assertEquals("https://example.com:8443/a?b", upgraded("https://example.com:8443/a?b"))
    }

    // Compared as strings: URL.equals resolves hostnames, which a hermetic
    // test must never do.
    private fun upgraded(url: String) = ArticleFetcher.upgradeToHttps(URL(url)).toString()

    /**
     * The production fetcher upgrades with [ArticleFetcher.upgradeToHttps];
     * this proves the seam is applied to the shared URL AND every redirect
     * target, and that what it returns is what is requested and reported.
     * The stand-in rewrite maps `/plain/…` to `/tls/…` so the loopback server
     * can observe it without speaking TLS.
     */
    @Test
    fun `every hop is rewritten before it is requested`() = runTest {
        val seen = mutableListOf<String>()
        val rewriting = ArticleFetcher(
            secureHop = { url ->
                seen += url.path
                URL(url.toString().replace("/plain/", "/tls/"))
            },
            isPublicHost = { true },
            locales = PHONE,
        )
        val body = html("<p>secure</p>")
        LoopbackHttpServer { path ->
            when (path) {
                "/tls/one" -> redirect(301, "/plain/two")
                "/tls/two" -> ok(body)
                else -> LoopbackHttpServer.Response(status = 404)
            }
        }.use { server ->
            val result = rewriting.fetch(server.url("/plain/one"))

            assertTrue("expected Success, got $result", result is FetchResult.Success)
            assertEquals(server.url("/tls/two"), (result as FetchResult.Success).finalUrl)
            assertEquals(listOf("/plain/one", "/plain/two"), seen)
            assertEquals(2, server.requestCount)
        }
    }

    // -- C L3 / Fa L14 / B L4: a deadline over the whole fetch, and a cancel closes it ----------

    /** Answers 200, then sends one byte every 100 ms until the client hangs up. */
    private class TricklingServer : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        @Volatile var clientGone = false
        private val thread = Thread {
            try {
                socket.accept().use { client ->
                    val input = client.getInputStream()
                    // Up to the blank line that ends the request head.
                    var crlf = 0
                    while (crlf < 4) {
                        val c = input.read()
                        if (c < 0) break
                        crlf = if ((c == '\r'.code && crlf % 2 == 0) || (c == '\n'.code && crlf % 2 == 1)) crlf + 1 else 0
                    }
                    val out = client.getOutputStream()
                    // No Content-Length, as CloudApiEngineTest's stalling server: with one, the
                    // JDK's disconnect() first drains the keep-alive body (Android's doesn't).
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    try {
                        while (true) {
                            out.write('a'.code)
                            out.flush()
                            Thread.sleep(100)
                        }
                    } catch (e: java.io.IOException) {
                        clientGone = true
                    }
                }
            } catch (e: Exception) {
                // closed
            }
        }.apply { isDaemon = true; start() }

        fun url(path: String) = "http://127.0.0.1:${socket.localPort}$path"

        override fun close() {
            socket.close()
            thread.join(2_000)
        }
    }

    @Test
    fun `a server that trickles its body is cut off at the deadline`() = kotlinx.coroutines.runBlocking {
        val quick = ArticleFetcher(secureHop = { it }, isPublicHost = { true }, deadlineMs = 1_000, locales = PHONE)
        TricklingServer().use { server ->
            val started = System.nanoTime()
            val result = quick.fetch(server.url("/slow"))
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("expected NetworkError, got $result", result is FetchResult.NetworkError)
            assertTrue("took $tookMs ms", tookMs < 5_000)
        }
    }

    @Test
    fun `cancelling a fetch closes its connection at once`() = kotlinx.coroutines.runBlocking {
        TricklingServer().use { server ->
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { fetcher.fetch(server.url("/slow")) }
            kotlinx.coroutines.delay(500)
            val started = System.nanoTime()
            job.cancel()
            job.join()
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("cancel took $tookMs ms", tookMs < 2_000)
            // The server sees the hang-up on its next write.
            val until = System.nanoTime() + 3_000_000_000L
            while (!server.clientGone && System.nanoTime() < until) Thread.sleep(50)
            assertTrue("connection closed", server.clientGone)
        }
    }

    private companion object {
        val PHONE: () -> List<Locale> = { listOf(Locale.US) }
    }
}
