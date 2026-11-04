package app.marmalade.tts.service

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat

/**
 * Whether the playback notification may quote the text being read (#128,
 * SEC-3): only while the phone is unlocked and its screen is on.
 *
 * The notification is private with a quote-free public version, which covers
 * the lock screen's notification list. It does not cover the media player:
 * Android 13+ draws the lock screen's player from the full notification and
 * ignores both (Android 16 emulator, 2026-11-03: "hide sensitive content" on,
 * PIN set, the player showed the quoted text). So the quote leaves the
 * notification whenever the phone locks, and comes back on unlock.
 *
 * Power-menu Lockdown is out of reach: it locks with the screen on and
 * sends apps no broadcast (CLOSE_SYSTEM_DIALOGS reaches only the system and
 * SystemUI), and the lock screen's player then stays frozen on what it
 * showed at that moment. Neither a notification update nor new media-session
 * metadata changed it (Android 16 emulator, 2026-11-04).
 */
internal class LockScreenWatch(private val context: Context, private val onChange: () -> Unit) {

    /**
     * Set by the broadcasts once one arrives: off at screen-off, on at
     * USER_PRESENT. Not read from KeyguardManager then, which can still say
     * "locked" while USER_PRESENT is delivered (seen on the emulator).
     */
    @Volatile
    private var unlocked: Boolean? = null

    /** May the notification quote the text right now? */
    val mayQuote: Boolean get() = unlocked ?: mayQuoteNow(context)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            unlocked = intent.action == Intent.ACTION_USER_PRESENT
            onChange()
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // Exported: SystemUI (its own uid, not the system's) sends USER_PRESENT,
        // and a not-exported receiver never gets it (Android 16 emulator). Both
        // are protected broadcasts, so no ordinary app can send them.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop() {
        runCatching { context.unregisterReceiver(receiver) }
    }

    private companion object {
        fun mayQuoteNow(context: Context): Boolean {
            val locked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: true
            val screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive ?: false
            return screenOn && !locked
        }
    }
}
