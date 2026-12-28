package app.marmalade.tts.ui.intent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import app.marmalade.tts.MainActivity
import app.marmalade.tts.R
import app.marmalade.tts.service.ArticleLoadHold
import app.marmalade.tts.service.SpeakDispatcher
import app.marmalade.tts.ui.intent.OutsideIntent.readOrNull
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//
//   User shares text from any app  ─►  Android share sheet
//     │        (or taps "Open web reader" on Speak, the box holding just a
//     │         link: shareOf sends it here as ACTION_SEND, #400)
//     │  Intent { ACTION_SEND, EXTRA_TEXT = "…" }
//     │  ── or ──
//     │  Intent { ACTION_PROCESS_TEXT, EXTRA_PROCESS_TEXT = "…" }
//     │  (text-selection floating menu on Android 6+)
//     ▼
//   ShareIntentActivity.onCreate(savedInstanceState)
//     │
//     ├── extractSpeakableText(intent)
//     │     ├── ACTION_SEND          ──► EXTRA_TEXT (CharSequence)
//     │     ├── ACTION_PROCESS_TEXT  ──► EXTRA_PROCESS_TEXT (CharSequence)
//     │     └── anything else        ──► null
//     │
//     ├── ShareRouting.routeFor(action, text)
//     │
//     ├── ShareRoute.Reader ──► ArticleLoadHold.begin (host up now, while we
//     │                          │   are in front: "Loading article…")
//     │                          ──► MainActivity + EXTRA_READER_URL
//     │                          │
//     │                          ▼
//     │                        Routes.Reader — fetch, extract, render
//     │
//     └── ShareRoute.Speak  ──► SpeakDispatcher.dispatch(this, text)
//           │                    │
//           │                    ▼
//           │                  MarmaladeSynthService is started (foreground),
//           │                  validation and clamping live inside the
//           │                  dispatcher so every entry point applies the
//           │                  same rules.
//           │
//           └── if text is blank:  Toast "Nothing to speak"
//
//   finish() is called unconditionally so this transparent trampoline
//   never sticks around in the task stack.
// -----------------------------------------------------------------------------

/**
 * Transparent trampoline that lets Marmalade appear as a share-sheet
 * target and as a "Process text" item in the system text-selection menu.
 *
 * Themed translucent + no title bar (set in the manifest) so the user never
 * sees a flash of UI — we read the intent and either dispatch to
 * [app.marmalade.tts.service.MarmaladeSynthService] or hand a shared link to
 * MainActivity's reader screen, then finish.
 */
@AndroidEntryPoint
class ShareIntentActivity : ComponentActivity() {

    @Inject lateinit var loadHold: ArticleLoadHold

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val text = extractSpeakableText(intent)
        when (val route = ShareRouting.routeFor(intent?.action, text)) {
            is ShareRoute.Reader -> openReader(route)
            is ShareRoute.Speak -> speak(route.text)
        }
        finish()
    }

    /**
     * Hand the shared link to the reader screen in MainActivity. The playback
     * host comes up first, while this activity is in front and Android still
     * allows it: if the user switches apps before the article loads, the
     * reader's autoplay finds the host up and reads anyway.
     */
    private fun openReader(route: ShareRoute.Reader) {
        loadHold.begin(route.url)
        startActivity(
            // Through our own entry, so the reader knows this is the user's share (#128).
            MainActivity.readerIntent(this).apply {
                putExtra(MainActivity.EXTRA_READER_URL, route.url)
                putExtra(MainActivity.EXTRA_READER_SHARED_TEXT, route.sharedText)
                // CLEAR_TOP + SINGLE_TOP so a second share reuses the running
                // MainActivity (arriving at its onNewIntent) instead of
                // stacking reader screens.
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            },
        )
    }

    /** Original trampoline behaviour: speak the shared text immediately. */
    private fun speak(text: String?) {
        when (val result = SpeakDispatcher.dispatch(this, text)) {
            SpeakDispatcher.DispatchResult.Blank -> {
                Toast.makeText(
                    this,
                    R.string.speak_share_nothing_to_speak,
                    Toast.LENGTH_SHORT,
                ).show()
                Log.d(TAG, "Share intent had no usable text; action=${intent?.action}")
            }
            is SpeakDispatcher.DispatchResult.Dispatched -> {
                if (result.clamped) {
                    Log.i(
                        TAG,
                        "Share text clamped to ${result.length} chars before dispatch.",
                    )
                }
            }
            is SpeakDispatcher.DispatchResult.Failed -> {
                Toast.makeText(
                    this,
                    R.string.speak_error_synthesis_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /**
     * Pull the text payload out of the incoming intent. Returns null if
     * the intent shape isn't one we understand (we don't crash — the
     * caller will treat null the same as blank).
     */
    private fun extractSpeakableText(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            // CharSequence, not String: senders that share styled text put a
            // Spanned here, which getStringExtra would read back as null.
            Intent.ACTION_SEND -> intent.readOrNull { getCharSequenceExtra(Intent.EXTRA_TEXT) }?.toString()
            Intent.ACTION_PROCESS_TEXT ->
                intent.readOrNull { getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) }?.toString()
            else -> null
        }
    }

    companion object {
        private const val TAG = "ShareIntentActivity"

        /**
         * A share of [link] to ourselves: the Speak screen's "Open web reader"
         * (#400), so a pasted link opens exactly as a shared one does.
         */
        fun shareOf(context: Context, link: String): Intent =
            Intent(context, ShareIntentActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, link)
    }
}
