package app.marmalade.tts.lang

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.LocaleList
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.ui.screen.FakeSettings
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** [UserLanguageRepository.signals] reading Android across versions (#159). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UserLanguageRepositoryTest {

    private val app: Context get() = RuntimeEnvironment.getApplication()

    private fun signals(context: Context = app) = UserLanguageRepository(context, FakeSettings(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)).signals()

    private val systemList: List<Locale>
        get() = Resources.getSystem().configuration.locales.let { list -> (0 until list.size()).map { list[it] } }

    @Test
    @Config(sdk = [28])
    fun `before Android 13 the system list comes from Resources, with no app language`() {
        val signals = signals()
        assertEquals(systemList, signals.system)
        assertTrue(signals.system.isNotEmpty())
        assertTrue(signals.app.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun `with no per-app language, the app signal is empty and the system list is read`() {
        val signals = signals()
        assertTrue(signals.app.isEmpty())
        assertTrue(signals.system.isNotEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun `a per-app language is read on Android 13+`() {
        app.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("fr")
        assertEquals(listOf(Locale.FRENCH), signals().app)
    }

    @Test
    @Config(sdk = [33])
    fun `a missing LocaleManager falls back to the system list from Resources`() {
        val noLocaleManager = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.LOCALE_SERVICE) null else super.getSystemService(name)
        }
        val signals = signals(noLocaleManager)
        assertEquals(systemList, signals.system)
        assertTrue(signals.app.isEmpty())
    }
}
