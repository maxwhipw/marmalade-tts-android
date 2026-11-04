package app.marmalade.tts

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.ui.ReaderRequest
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.w3c.dom.Element

/**
 * #128 (SEC-6): only our own share trampoline and notification count as the
 * user's own share. They start MainActivity through a non-exported alias, which Android
 * lets no other app start; a reader link arriving any other way came from
 * another app.
 */
@RunWith(RobolectricTestRunner::class)
class ReaderEntryTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun `only a start through our alias is ours`() {
        assertTrue(MainActivity.isOwnReaderStart(context, MainActivity.readerIntent(context)))
        assertFalse(MainActivity.isOwnReaderStart(context, Intent(context, MainActivity::class.java)))
        assertFalse(
            MainActivity.isOwnReaderStart(context, Intent().setClassName("com.example.other", MainActivity.READER_ENTRY)),
        )
        assertFalse(MainActivity.isOwnReaderStart(context, null))
    }

    @Test
    fun `a request without the flag counts as another app`() {
        assertTrue(ReaderRequest.of("https://example.com/a", null)!!.fromAnotherApp)
    }

    @Test
    fun `the alias is not exported and points at MainActivity`() {
        val ns = "http://schemas.android.com/apk/res/android"
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement
        val aliases = manifest.getElementsByTagName("activity-alias")
        val alias = (0 until aliases.length).map { aliases.item(it) as Element }
            .single { it.getAttributeNS(ns, "name") == MainActivity.READER_ENTRY }
        assertEquals("false", alias.getAttributeNS(ns, "exported"))
        assertEquals(MainActivity::class.java.name, alias.getAttributeNS(ns, "targetActivity"))
        assertEquals("no intent filters: nothing else can resolve to it", 0, alias.getElementsByTagName("intent-filter").length)
    }
}
