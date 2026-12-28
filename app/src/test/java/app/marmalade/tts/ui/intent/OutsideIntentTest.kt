package app.marmalade.tts.ui.intent

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.MainActivity
import app.marmalade.tts.service.FirstVoiceNotification
import app.marmalade.tts.service.SpeechNotices
import app.marmalade.tts.ui.intent.OutsideIntent.readOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What survives of an intent another app sent to MainActivity (#467, #470, #478, #486). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OutsideIntentTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `only what MainActivity acts on is kept`() {
        val deepLink = "android-support-nav:controller:"
        val clean = OutsideIntent.cleaned(
            Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse("android-app://androidx.navigation/reader?url=x&fromAnotherApp=false"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("${deepLink}deepLinkIds", intArrayOf(1, 2))
                .putExtra("${deepLink}deepLinkExtras", Bundle())
                .putExtra("setup", Bundle())
                .putExtra(MainActivity.EXTRA_READER_URL, "https://example.com/a"),
        )
        assertNull(clean.data)
        assertEquals(setOf(MainActivity.EXTRA_READER_URL), clean.extras!!.keySet())
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, clean.flags)
        assertEquals(MainActivity::class.java.name, clean.component!!.className)
    }

    @Test
    fun `our own starts still say everything they said`() {
        val share = MainActivity.readerIntent(context)
            .putExtra(MainActivity.EXTRA_READER_URL, "https://example.com/a")
            .putExtra(MainActivity.EXTRA_READER_SHARED_TEXT, "Look: https://example.com/a")
        val clean = OutsideIntent.cleaned(share)
        assertTrue(MainActivity.isOwnReaderStart(context, clean))
        assertEquals("https://example.com/a", clean.getStringExtra(MainActivity.EXTRA_READER_URL))
        assertEquals("Look: https://example.com/a", clean.getStringExtra(MainActivity.EXTRA_READER_SHARED_TEXT))

        fun notice() = Intent().setClassName(context, FirstVoiceNotification.ENTRY)
        assertTrue(
            FirstVoiceNotification.opensIntro(context, OutsideIntent.cleaned(notice().putExtra(FirstVoiceNotification.EXTRA_OPEN_INTRO, true))),
        )
        val engines = OutsideIntent.cleaned(
            notice().setAction(FirstVoiceNotification.ACTION_OPEN).putExtra(FirstVoiceNotification.EXTRA_ENGINE, "e"),
        )
        assertTrue(FirstVoiceNotification.opensEngines(context, engines))
        assertEquals("e", engines.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
        val alias = OutsideIntent.cleaned(
            notice().setAction(SpeechNotices.ACTION_OPEN_ALIAS).putExtra(SpeechNotices.EXTRA_ALIAS_ID, "id"),
        )
        assertEquals("id", SpeechNotices.aliasToOpen(context, alias))
    }

    /** Android throws this for another app's own Parcelable; seen on an emulator for all three activities. */
    private class Unreadable : Intent(ACTION_VIEW) {
        override fun getStringExtra(name: String?): String = throw BadParcelableException("ClassNotFoundException when unmarshalling")
        override fun getBooleanExtra(name: String?, defaultValue: Boolean): Boolean = throw BadParcelableException("the same")
    }

    @Test
    fun `an extra that can't be unpacked is dropped, not thrown`() {
        val intent = Unreadable()
        assertNull(OutsideIntent.cleaned(intent).extras)
        assertNull(intent.readOrNull { getStringExtra(MainActivity.EXTRA_READER_URL) })
    }
}
