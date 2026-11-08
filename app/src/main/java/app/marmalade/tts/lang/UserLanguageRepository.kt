package app.marmalade.tts.lang

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.view.inputmethod.InputMethodManager
import app.marmalade.tts.data.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * The user's languages on this phone (#155): Android's signals, read fresh on
 * every use so a language added in Settings shows on the next visit, merged
 * with the user's edits in "Languages you speak" by [UserLanguages].
 *
 * Only what the app *offers* reads this: setup and the Engines tab. System
 * TTS requests from other apps never do; any installed engine still serves
 * the language they name.
 */
@Singleton
open class UserLanguageRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
) {
    /** The ticked languages, first first; English when none. */
    val languages: Flow<List<Locale>> = settings.userLanguageChoices.map { UserLanguages.of(signals(), it) }

    /** Every row of "Languages you speak". */
    val rows: Flow<List<UserLanguage>> = settings.userLanguageChoices.map { UserLanguages.rows(signals(), it) }

    suspend fun add(code: String) = edit { UserLanguages.add(it, code) }

    suspend fun remove(code: String) = edit { UserLanguages.remove(it, code) }

    suspend fun setTicked(code: String, ticked: Boolean) = edit { UserLanguages.setTicked(it, code, ticked) }

    private suspend fun edit(change: (LanguageChoices) -> LanguageChoices) {
        settings.setUserLanguageChoices(change(settings.userLanguageChoices.first()))
    }

    /** What Android says now. `open` for tests, which hand in their own phone. */
    open fun signals(): LanguageSignals {
        val (app, system) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val manager = context.getSystemService(LocaleManager::class.java)
            manager.applicationLocales.toList() to manager.systemLocales.toList()
        } else {
            emptyList<Locale>() to Resources.getSystem().configuration.locales.toList()
        }
        return LanguageSignals(app, system, keyboardLanguages())
    }

    /**
     * The enabled keyboards' languages: subtypes with mode "keyboard" (voice
     * input and handwriting subtypes are other modes). Seeing the input
     * methods needs the manifest's `android.view.InputMethod` query. Gboard
     * reports its languages; FUTO Keyboard reports none.
     */
    private fun keyboardLanguages(): List<Locale> = runCatching {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm.enabledInputMethodList
            .flatMap { imm.getEnabledInputMethodSubtypeList(it, true) }
            .filter { it.mode == "keyboard" }
            .mapNotNull { subtype ->
                @Suppress("DEPRECATION") // the old locale string is all some keyboards fill in
                val tag = subtype.languageTag.ifEmpty { subtype.locale.replace('_', '-') }
                tag.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag)
            }
    }.getOrDefault(emptyList())

    private fun LocaleList.toList(): List<Locale> = (0 until size()).map { get(it) }
}
