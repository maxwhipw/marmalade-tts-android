package app.marmalade.tts.install

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether the user can see the app, for a download the background may have
 * cut off (#313 M7b): once no activity of ours is on screen, Android may
 * freeze the process and its socket, and the read times out when it thaws.
 */
interface AppVisibility {
    /** A mark to hand [backgroundedSince] later. */
    fun mark(): Long

    /** True when none of our activities is on screen now, or the app left the screen at some point since [mark]. */
    fun backgroundedSince(mark: Long): Boolean

    companion object {
        /** Always on screen: nothing counts as cut off. Tests' default. */
        val ALWAYS_VISIBLE: AppVisibility = object : AppVisibility {
            override fun mark(): Long = 0L
            override fun backgroundedSince(mark: Long): Boolean = false
        }
    }
}

/**
 * [AppVisibility] from our activities' starts and stops, registered by
 * [app.marmalade.tts.MarmaladeTtsApplication]. The callbacks run on the main
 * thread; reads may come from any thread.
 */
@Singleton
class ActivityVisibility @Inject constructor() : AppVisibility, Application.ActivityLifecycleCallbacks {
    /** Started activities. Main thread only. */
    private var started = 0

    @Volatile
    private var visible = false

    /** How many times the app has left the screen. */
    private val leaves = AtomicLong()

    override fun mark(): Long = leaves.get()

    override fun backgroundedSince(mark: Long): Boolean = !visible || leaves.get() != mark

    override fun onActivityStarted(activity: Activity) {
        started++
        visible = true
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
        // A rotation stops the old activity before the new one starts: not leaving.
        if (started == 0 && !activity.isChangingConfigurations) {
            visible = false
            leaves.incrementAndGet()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
