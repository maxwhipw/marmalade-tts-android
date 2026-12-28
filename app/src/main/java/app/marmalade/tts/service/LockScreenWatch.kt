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
internal class LockScreenWatch(
    private val context: Context,
    private val onScreenOn: () -> Unit = {},
    private val onChange: () -> Unit,
) {

    /** Set by the broadcasts once one arrives ([afterBroadcast]). */
    @Volatile
    private var unlocked: Boolean? = null

    /** May the notification quote the text right now? */
    val mayQuote: Boolean get() = unlocked ?: mayQuoteNow(context)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) onScreenOn()
            val next = afterBroadcast(intent.action, unlocked) { isKeyguardLocked(context) }
            if (next == unlocked) return
            unlocked = next
            onChange()
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_DREAMING_STARTED)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        }
        // Exported: SystemUI (its own uid, not the system's) sends USER_PRESENT,
        // and a not-exported receiver never gets it (Android 16 emulator). All
        // of them are protected broadcasts, so no ordinary app can send them.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop() {
        runCatching { context.unregisterReceiver(receiver) }
    }

    internal companion object {
        /**
         * The unlocked state after a broadcast: off at SCREEN_OFF, on at
         * USER_PRESENT. A screensaver starting counts as the screen going off
         * and its end as the screen coming on: the phone locks behind it with
         * no SCREEN_OFF (Android 15 emulator, #477). SCREEN_ON only ever turns it on, when the keyguard
         * isn't locked: a screen woken inside the lock delay never locked,
         * so no USER_PRESENT follows (#308 L5). It never turns it off: the
         * keyguard can still read "locked" while USER_PRESENT is delivered
         * (seen on the emulator), so a late SCREEN_ON must not undo it.
         */
        fun afterBroadcast(action: String?, current: Boolean?, keyguardLocked: () -> Boolean): Boolean? = when (action) {
            Intent.ACTION_SCREEN_OFF, Intent.ACTION_DREAMING_STARTED -> false
            Intent.ACTION_USER_PRESENT -> true
            Intent.ACTION_SCREEN_ON, Intent.ACTION_DREAMING_STOPPED -> if (keyguardLocked()) current else true
            else -> current
        }

        private fun isKeyguardLocked(context: Context): Boolean =
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: true

        private fun mayQuoteNow(context: Context): Boolean {
            val screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive ?: false
            return screenOn && !isKeyguardLocked(context)
        }
    }
}
