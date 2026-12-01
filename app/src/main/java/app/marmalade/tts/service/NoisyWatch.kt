package app.marmalade.tts.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat

/**
 * Pauses a read when its audio is about to move to the loudspeaker (#309 M3):
 * headphones unplugged, a Bluetooth headset gone. Android sends
 * [AudioManager.ACTION_AUDIO_BECOMING_NOISY] then, and leaves pausing to the
 * app; without it, a private message being read on earbuds carried on aloud
 * on the speaker.
 *
 * Registered only while something is being read ([listening], driven by the
 * service from the Narrator's state), as Android's media guide advises: an
 * idle app has nothing to pause.
 */
internal class NoisyWatch(private val context: Context, private val onNoisy: () -> Unit) {

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onNoisy()
        }
    }

    /** Whether the receiver is registered: set it while a session wants audio. */
    var listening = false
        set(value) {
            if (value == field) return
            field = value
            if (value) {
                // Exported, as LockScreenWatch's: a not-exported receiver misses a
                // broadcast sent by a system process under its own uid, and this one
                // is protected, so no ordinary app can send it.
                ContextCompat.registerReceiver(
                    context, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED,
                )
            } else {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }
}
