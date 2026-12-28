package app.marmalade.tts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.marmalade.tts.service.FirstVoiceNotification
import app.marmalade.tts.service.SpeechNotices
import app.marmalade.tts.ui.AppRoot
import app.marmalade.tts.ui.AppRootViewModel
import app.marmalade.tts.ui.OpenEnginesRequest
import app.marmalade.tts.ui.ReaderRequest
import app.marmalade.tts.ui.intent.OutsideIntent
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import app.marmalade.tts.ui.theme.ThemePreset
import app.marmalade.tts.ui.theme.resolveThemeIsDark
import dagger.hilt.android.AndroidEntryPoint

/**
 * Single Activity host for the Compose UI. `@AndroidEntryPoint` plumbs
 * Hilt through to every `hiltViewModel()` call in the screen composables,
 * and to the activity-scoped `viewModel<AppRootViewModel>()` we use to
 * read the theme preset + dark-mode override before any screen renders.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    /**
     * Set when we were started by [app.marmalade.tts.ui.intent.ShareIntentActivity]
     * with a shared link (or by the reader's playback notification). Held as
     * state (rather than read once from `intent`) so a second share arriving
     * at an already-running MainActivity — which lands in [onNewIntent] —
     * reopens the reader on the new link. AppRoot clears it once handled.
     */
    private val readerRequest = mutableStateOf<ReaderRequest?>(null)

    /** Set by a tap on the first-voice notification (#235, #270): open the Engines tab on its engine (#300). */
    private val openEnginesRequest = mutableStateOf<OpenEnginesRequest?>(null)
    /** The 2.0.0 upgrade notice was tapped (#268): AppRoot opens the upgrade intro, then clears it. */
    private val upgradeIntroRequest = mutableStateOf(false)
    /** An alias notice was tapped ("<alias> has no voice", #302B, or the fall-back one, #302C): AppRoot opens that alias (its id) in the editor, then clears it. */
    private val openAliasRequest = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before anything can read it, the ViewModels and Navigation included.
        // On every creation: after a process death Android hands back the
        // original intent.
        intent = OutsideIntent.cleaned(intent)
        super.onCreate(savedInstanceState)
        readerRequest.value = when {
            // A recreation — rotation, dark mode or locale change, a restore
            // after process death. The launch intent was handled the first
            // time round; `intent` still carries it, and re-reading it would
            // reopen (and after process death, restart) the reader unasked.
            // Only a request that never got handled carries over: one that
            // arrived while onboarding was still on screen.
            savedInstanceState != null -> savedInstanceState.pendingReaderRequest()
            // Relaunched from Recents: Android replays the original launch
            // intent, extras and all, but the share it carried is old news.
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0 -> null
            else -> readerRequestFrom(intent)
        }
        // Like the reader's request: only a fresh start acts on the intent.
        if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            handleFirstVoiceNotification(intent)
            upgradeIntroRequest.value = FirstVoiceNotification.opensIntro(this, intent)
            openAliasRequest.value = SpeechNotices.aliasToOpen(this, intent)
        }
        enableEdgeToEdge()
        setContent {
            val rootVm: AppRootViewModel = viewModel()
            val preset by rootVm.themePreset.collectAsStateWithLifecycle(
                initialValue = ThemePreset.MARMALADE,
            )
            val themeMode by rootVm.themeMode.collectAsStateWithLifecycle(initialValue = "system")
            val systemDark = isSystemInDarkTheme()
            val darkTheme = resolveThemeIsDark(themeMode, systemDark)
            // Default enableEdgeToEdge() keys system-bar icon contrast off the
            // SYSTEM dark setting; the in-app theme override can disagree with
            // it, leaving light icons on the light theme (or vice versa).
            LaunchedEffect(darkTheme) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkTheme }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            MarmaladeTtsTheme(darkTheme = darkTheme, themePreset = preset) {
                AppRoot(
                    viewModel = rootVm,
                    readerRequest = readerRequest.value,
                    onReaderRequestConsumed = { readerRequest.value = null },
                    openEnginesRequest = openEnginesRequest.value,
                    onOpenEnginesConsumed = { openEnginesRequest.value = null },
                    upgradeIntroRequested = upgradeIntroRequest.value,
                    onUpgradeIntroRequestConsumed = { upgradeIntroRequest.value = false },
                    openAliasRequest = openAliasRequest.value,
                    onOpenAliasConsumed = { openAliasRequest.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        val clean = OutsideIntent.cleaned(intent)
        super.onNewIntent(clean)
        setIntent(clean)
        readerRequest.value = readerRequestFrom(clean)
        handleFirstVoiceNotification(clean)
        if (FirstVoiceNotification.opensIntro(this, clean)) upgradeIntroRequest.value = true
        SpeechNotices.aliasToOpen(this, clean)?.let { openAliasRequest.value = it }
    }

    /**
     * A tap on the first-voice or engine-missing notification opens the
     * Engines tab, where the user picks what to download. It never downloads
     * by itself (#270, Max 2026-11-27). The 2.0.0 upgrade notice's tap opens
     * the upgrade flow instead ([FirstVoiceNotification.opensIntro], #268).
     */
    private fun handleFirstVoiceNotification(intent: Intent?) {
        if (FirstVoiceNotification.opensEngines(this, intent)) {
            openEnginesRequest.value = OpenEnginesRequest(FirstVoiceNotification.engineToShow(this, intent))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        readerRequest.value?.let {
            outState.putString(STATE_PENDING_READER_URL, it.url)
            outState.putString(STATE_PENDING_READER_TEXT, it.sharedText)
            outState.putBoolean(STATE_PENDING_READER_FROM_ANOTHER_APP, it.fromAnotherApp)
        }
    }

    /**
     * This activity is exported, so these extras can come from any app, not
     * just our own share trampoline — [ReaderRequest.of] validates them, and
     * only a start through [READER_ENTRY] counts as ours (#128).
     */
    private fun readerRequestFrom(intent: Intent?): ReaderRequest? = ReaderRequest.of(
        url = intent?.getStringExtra(EXTRA_READER_URL),
        sharedText = intent?.getStringExtra(EXTRA_READER_SHARED_TEXT),
        fromAnotherApp = !isOwnReaderStart(this, intent),
    )

    private fun Bundle.pendingReaderRequest(): ReaderRequest? = ReaderRequest.of(
        url = getString(STATE_PENDING_READER_URL),
        sharedText = getString(STATE_PENDING_READER_TEXT),
        fromAnotherApp = getBoolean(STATE_PENDING_READER_FROM_ANOTHER_APP, true),
    )

    companion object {
        /** The link ShareIntentActivity found in a share, to open in reader mode. */
        const val EXTRA_READER_URL = "app.marmalade.tts.extra.READER_URL"

        /** The full share payload the link came from; the reader's read-as-is fallback. */
        const val EXTRA_READER_SHARED_TEXT = "app.marmalade.tts.extra.READER_SHARED_TEXT"

        /**
         * Our own way into the reader: a non-exported `<activity-alias>` of this
         * activity (manifest), so no other app can start it. The share
         * trampoline and the playback notification come through it; a reader
         * request arriving any other way is from another app, which gets
         * "Read this page?" first (#128, SEC-6). Every reader fetch reaches
         * public hosts only (#144).
         */
        const val READER_ENTRY = "app.marmalade.tts.ReaderEntry"

        /** An intent for [READER_ENTRY], for our own reader starts. */
        fun readerIntent(context: Context): Intent = Intent().setClassName(context, READER_ENTRY)

        /** Started through [READER_ENTRY]: Android only lets this app do that. */
        internal fun isOwnReaderStart(context: Context, intent: Intent?): Boolean =
            intent?.component == ComponentName(context, READER_ENTRY)

        /** Saved-state keys for a reader request not yet handled when we were recreated. */
        private const val STATE_PENDING_READER_URL = "pending_reader_url"
        private const val STATE_PENDING_READER_TEXT = "pending_reader_text"
        private const val STATE_PENDING_READER_FROM_ANOTHER_APP = "pending_reader_from_another_app"
    }
}
