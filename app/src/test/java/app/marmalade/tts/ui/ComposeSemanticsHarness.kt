package app.marmalade.tts.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog

/**
 * A [ComposeView] in a fresh Robolectric activity, on a dispatcher and frames
 * of this test's own, without Compose's test library. [settle] runs frames.
 */
internal class ComposeHost(
    val view: ComposeView,
    private val frames: BroadcastFrameClock,
    private val controller: ActivityController<ComponentActivity>,
) {

    /** Leave the activity for another screen, run [away] there, and come back. */
    fun leaveAndReturn(away: () -> Unit) {
        controller.pause()
        away()
        controller.resume()
        settle()
    }

    /** [count] frames of 16 ms: snapshot writes applied, the main looper run, the frame sent. */
    fun settle(count: Int = 8) = repeat(count) {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(FRAME)
        frames.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
        shadowOf(Looper.getMainLooper()).idle()
    }

    val root: ViewRootForTest get() = checkNotNull(view.composeRoot())

    fun semantics(merged: Boolean = false): List<SemanticsNode> = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged)

    private companion object {
        val FRAME: Duration = Duration.ofMillis(16)
    }
}

/**
 * Composes [content] in a new activity, settles it, and runs [use] while it
 * is still composed (live semantics nodes answer empty once it is gone).
 *
 * Two traps of Robolectric's shared process made these tests flaky (#363):
 * - The default display is built from whatever display configuration exists
 *   the first time something asks for it. Between tests that configuration
 *   is empty, and a background thread a previous test left running (the real
 *   Application's start-up collectors, say) can ask then: the next test's
 *   display, and so its activity's window, is 0 × 0. Re-applying the test's
 *   own qualifiers rebuilds the display before the activity takes its size.
 * - Compose's `AndroidUiDispatcher.Main` is one per process and keeps the
 *   first test's Choreographer and posted work, which Robolectric drops
 *   between tests: from the second test on it never runs anything, so a
 *   Recomposer on it never recomposed and its queue grew without end. Each
 *   host has its own main-looper dispatcher and frame clock instead.
 */
internal fun <T> composeInActivity(content: @Composable () -> Unit, use: ComposeHost.() -> T): T {
    RuntimeEnvironment.setQualifiers(RuntimeEnvironment.getQualifiers())
    val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    val frames = BroadcastFrameClock()
    val scope = CoroutineScope(Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frames + NoInfiniteAnimations)
    val recomposer = Recomposer(scope.coroutineContext)
    scope.launch { recomposer.runRecomposeAndApplyChanges() }
    try {
        val view = ComposeView(controller.get()).apply {
            setParentCompositionContext(recomposer)
            setContent(content)
        }
        controller.get().setContentView(view)
        return ComposeHost(view, frames, controller).apply { settle() }.use()
    } finally {
        recomposer.cancel()
        scope.cancel()
        controller.pause().stop().destroy()
    }
}

/**
 * Composes [content] in the app's theme and hands [check] its semantics
 * nodes, merged as TalkBack sees them ([merged]) or not. With [inDialog], the
 * nodes are the latest dialog window's (an AlertDialog composes in a window
 * of its own).
 */
internal fun <T> withSemantics(
    merged: Boolean = false,
    inDialog: Boolean = false,
    content: @Composable () -> Unit,
    check: (List<SemanticsNode>) -> T,
): T = composeInActivity({ MarmaladeTtsTheme { content() } }) {
    val root = if (inDialog) ShadowDialog.getLatestDialog()!!.window!!.decorView else view
    check(checkNotNull(root.composeRoot()).semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged))
}

/** What TalkBack reads of a node: its label, then its text. */
internal val SemanticsNode.spoken: List<String>
    get() = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

/** Keeps infinite animations (the mascot's clock) from running the heap out, as Compose's test rule does. */
private object NoInfiniteAnimations : InfiniteAnimationPolicy {
    override suspend fun <R> onInfiniteOperation(block: suspend () -> R): R = awaitCancellation()
}

/** The Compose root in this view's tree. */
internal fun View.composeRoot(): ViewRootForTest? = when (this) {
    is ViewRootForTest -> this
    is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).composeRoot() }
    else -> null
}
