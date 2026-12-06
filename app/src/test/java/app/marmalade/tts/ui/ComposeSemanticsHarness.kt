package app.marmalade.tts.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/**
 * Composes [content] in a Robolectric activity and hands [check] its semantics
 * nodes, merged as TalkBack sees them ([merged]) or not. [check] runs while
 * the content is still composed: the live nodes answer empty once it is gone.
 * With [inDialog], the nodes are the latest dialog window's (an AlertDialog
 * composes in a window of its own).
 */
internal fun <T> withSemantics(
    merged: Boolean = false,
    inDialog: Boolean = false,
    content: @Composable () -> Unit,
    check: (List<SemanticsNode>) -> T,
): T {
    val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    val scope = CoroutineScope(AndroidUiDispatcher.Main + NoInfiniteAnimations)
    val recomposer = Recomposer(scope.coroutineContext)
    scope.launch { recomposer.runRecomposeAndApplyChanges() }
    try {
        val view = ComposeView(controller.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { MarmaladeTtsTheme { content() } }
        }
        controller.get().setContentView(view)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        val root = if (inDialog) ShadowDialog.getLatestDialog()!!.window!!.decorView else view
        return check(composeRoot(root)!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged))
    } finally {
        recomposer.cancel()
        scope.cancel()
        controller.pause().stop().destroy()
    }
}

/** What TalkBack reads of a node: its label, then its text. */
internal val SemanticsNode.spoken: List<String>
    get() = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

/** Keeps infinite animations (the mascot's clock) from running the heap out, as Compose's test rule does. */
private object NoInfiniteAnimations : InfiniteAnimationPolicy {
    override suspend fun <R> onInfiniteOperation(block: suspend () -> R): R = awaitCancellation()
}

private fun composeRoot(view: View): ViewRootForTest? = when {
    view is ViewRootForTest -> view
    view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
    else -> null
}
