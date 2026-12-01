package app.marmalade.tts.ui

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Sizes in the user's language's units (#312 L20). */
@RunWith(RobolectricTestRunner::class)
class ByteSizesTest {

    private fun context(locale: Locale): Context {
        val app = ApplicationProvider.getApplicationContext<Context>()
        return app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) })
    }

    @Test
    fun `sizes use the language's own units`() {
        assertTrue(formatBytes(context(Locale.ENGLISH), 45_000_000L).endsWith("MB"))
        assertTrue(formatBytes(context(Locale.FRENCH), 45_000_000L).endsWith("Mo"))
    }

    @Test
    fun `an unknown size is a dash`() {
        assertEquals("—", formatBytes(context(Locale.ENGLISH), -1L))
    }
}
