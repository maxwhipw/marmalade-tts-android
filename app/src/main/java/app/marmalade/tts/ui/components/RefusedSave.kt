package app.marmalade.tts.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource

/**
 * After each refused Save of an editor ([refusals] goes up by one), say
 * [error], the text already shown on the form, to a screen reader and scroll
 * the form ([scroll]) to its top, where both editors show it: under the name
 * (#318). Call it inside the editor's own window (a sheet's content).
 *
 * An announcement, not a live region: a live region speaks only when its text
 * changes, and a second Save with the same mistake, or the name's help line
 * that only turns red, changes none.
 */
@Composable
internal fun RefusedSaveEffect(refusals: Int, scroll: ScrollState, @StringRes error: Int?) {
    val view = LocalView.current
    val message by rememberUpdatedState(error?.let { stringResource(it) })
    LaunchedEffect(refusals) {
        if (refusals == 0) return@LaunchedEffect
        // The refused save's error is in the state by the next frame.
        withFrameNanos {}
        @Suppress("DEPRECATION") // API 36 prefers live regions; see above.
        message?.let(view::announceForAccessibility)
        scroll.animateScrollTo(0)
    }
}
