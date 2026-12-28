package app.marmalade.tts.ui.intent

import android.content.Intent
import app.marmalade.tts.MainActivity
import app.marmalade.tts.service.FirstVoiceNotification
import app.marmalade.tts.service.SpeechNotices

/**
 * Intents any app can send us. An exported activity's intent is read by more
 * than our own code: Navigation follows its deep-link extras and data URI to
 * any screen of the graph, with the sender's own arguments (#467, #486), and
 * the lifecycle library hands every extra to the activity's ViewModels as
 * their saved state (#478). An extra of a class we don't have throws when
 * anything reads it (#470).
 */
internal object OutsideIntent {

    /** The text extras MainActivity acts on; each is checked where it is used. */
    private val TEXTS = listOf(
        MainActivity.EXTRA_READER_URL,
        MainActivity.EXTRA_READER_SHARED_TEXT,
        FirstVoiceNotification.EXTRA_ENGINE,
        SpeechNotices.EXTRA_ALIAS_ID,
    )

    /**
     * What MainActivity keeps of the [intent] that started it: who was
     * started, the action, the flags and the extras it acts on. Everything
     * else is dropped, the data URI included. Our own starts go through here
     * too, so a new extra needs a line here.
     */
    fun cleaned(intent: Intent): Intent = Intent(intent.action).apply {
        component = intent.component
        flags = intent.flags
        intent.categories?.forEach(::addCategory)
        for (key in TEXTS) intent.readOrNull { getStringExtra(key) }?.let { putExtra(key, it) }
        val intro = FirstVoiceNotification.EXTRA_OPEN_INTRO
        if (intent.readOrNull { getBooleanExtra(intro, false) } == true) putExtra(intro, true)
    }

    /**
     * [read] an extra, or null when Android can't unpack it. Up to Android 12
     * an unreadable extra makes the first read fail, whichever extra that asks for.
     */
    inline fun <T> Intent.readOrNull(read: Intent.() -> T?): T? = try {
        read()
    } catch (e: RuntimeException) { // BadParcelableException, and whatever else unpacking throws
        null
    }
}
