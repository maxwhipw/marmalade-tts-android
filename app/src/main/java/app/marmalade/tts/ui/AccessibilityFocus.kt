package app.marmalade.tts.ui

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull

/**
 * Puts the screen reader's focus on the node tagged [tag] (`Modifier.testTag`)
 * in this Compose view, as if the user had swiped to it. Compose doesn't move
 * TalkBack's focus by itself, and TalkBack didn't follow input focus there
 * (#352, on the 6a), so this asks Compose's own accessibility provider, which
 * sends the focus event TalkBack acts on. False when no such node is showing
 * or no screen reader runs. [this] is `LocalView.current`.
 */
internal fun View.moveAccessibilityFocusTo(tag: String): Boolean {
    val owner = (this as? RootForTest)?.semanticsOwner ?: return false
    val node = owner.getAllSemanticsNodes(mergingEnabled = true)
        .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag } ?: return false
    return accessibilityNodeProvider?.performAction(node.id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) == true
}
