package app.marmalade.tts.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** #128: tracking query parameters go before any fetch; nothing else changes. */
class TrackingParametersTest {

    @Test
    fun `utm and click ids go, the rest stays in order`() {
        assertEquals(
            "https://news.example/a?id=7&page=2#top",
            TrackingParameters.strip("https://news.example/a?utm_source=x&id=7&fbclid=Y&page=2&gclid=z&utm_medium=email#top"),
        )
    }

    @Test
    fun `a query of only trackers is dropped with its question mark`() {
        assertEquals("https://news.example/a", TrackingParameters.strip("https://news.example/a?utm_campaign=c&mc_eid=1"))
        assertEquals("https://news.example/a#s", TrackingParameters.strip("https://news.example/a?igshid=1#s"))
    }

    @Test
    fun `names match without case and after decoding`() {
        assertEquals("https://e.example/?q=1", TrackingParameters.strip("https://e.example/?UTM_Source=a&q=1&utm%5Fterm=b&MSCLKID=c"))
    }

    @Test
    fun `a url with nothing to strip comes back as the same string`() {
        val url = "https://e.example/a?q=caf%C3%A9&&ref=feed&utm=keep#x?utm_source=frag"
        assertSame(url, TrackingParameters.strip(url))
        val bare = "https://e.example/a"
        assertSame(bare, TrackingParameters.strip(bare))
    }

    @Test
    fun `values that merely contain tracker names are kept`() {
        val url = "https://e.example/search?q=utm_source&tag=fbclid"
        assertSame(url, TrackingParameters.strip(url))
    }
}
