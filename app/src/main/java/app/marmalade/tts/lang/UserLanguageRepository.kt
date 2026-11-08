package app.marmalade.tts.lang

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.util.Log
import android.view.inputmethod.InputMethodManager
import app.marmalade.tts.data.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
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

    /** The screen's tick box: [UserLanguages.tick], in one DataStore edit. */
    suspend fun tick(code: String, ticked: Boolean) =
        settings.updateUserLanguageChoices { UserLanguages.tick(signals(), it, code, ticked) }

    /** What Android says now. `open` for tests, which hand in their own phone. */
    open fun signals(): LanguageSignals {
        val (app, system) = phoneLanguages()
        return LanguageSignals(app, system, keyboardLanguages())
    }

    /**
     * The app's own language and the system list: `LocaleManager` on 13+,
     * which knows the per-app language. If it is missing, throws or has no
     * system list (#159), the system list from `Resources` as before 13,
     * with no app language.
     */
    private fun phoneLanguages(): Pair<List<Locale>, List<Locale>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val manager = context.getSystemService(LocaleManager::class.java)
                manager.applicationLocales.toList() to manager.systemLocales.toList()
            }.onFailure { Log.w(TAG, "LocaleManager unreadable, using Resources' system list", it) }
                .getOrNull()?.takeIf { (_, system) -> system.isNotEmpty() }?.let { return it }
        }
        return emptyList<Locale>() to Resources.getSystem().configuration.locales.toList()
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
                UserLanguages.keyboardLocale(subtype.languageTag.orEmpty(), subtype.locale.orEmpty())
            }
    }.getOrDefault(emptyList())

    private fun LocaleList.toList(): List<Locale> = (0 until size()).map { get(it) }

    private companion object {
        const val TAG = "UserLanguages"
    }
}
