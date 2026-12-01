package app.marmalade.tts.ui.components

import androidx.compose.foundation.layout.requiredWidthIn
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Material 3's [ListItem], safe to lay out at any width (#298). Use it for
 * every list row: `ListItemWidthGuardTest` fails on a bare `ListItem(`.
 * The guard covers measuring, not intrinsic queries: a parent asking a row's
 * intrinsic height at a narrow width (`Modifier.height(IntrinsicSize.Min)`)
 * still reaches Material's subtraction. Nothing in the app asks that.
 *
 * Material 3 1.3.1's ListItem takes its padding and its leading and trailing
 * widths off the width it gets without stopping at zero. Measured narrower
 * than those, it hands its supporting text a negative width, and the text
 * throws "maxWidth(-189) must be >= than minWidth(0)". That crashed Settings
 * once on the 6a when dark mode was switched on: -189 px is exactly a chevron
 * row's 72 dp (16 + 16 padding, 16 + 24 trailing) at the 6a's density, so the
 * row was measured at width 0 for a frame. Material 3 1.4 stops at zero; the
 * app's Compose versions are frozen with the reproducible-build inputs, so
 * until they move this keeps the row from being measured narrower than
 * [MinMeasureWidth]. Below that it lays out at that width and overflows,
 * which nobody sees in a frame that narrow.
 */
@Composable
fun MarmaladeListItem(
    headlineContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    overlineContent: @Composable (() -> Unit)? = null,
    supportingContent: @Composable (() -> Unit)? = null,
    leadingContent: @Composable (() -> Unit)? = null,
    trailingContent: @Composable (() -> Unit)? = null,
    colors: ListItemColors = ListItemDefaults.colors(),
) {
    ListItem(
        headlineContent = headlineContent,
        modifier = Modifier.requiredWidthIn(min = MinMeasureWidth).then(modifier),
        overlineContent = overlineContent,
        supportingContent = supportingContent,
        leadingContent = leadingContent,
        trailingContent = trailingContent,
        colors = colors,
    )
}

/**
 * More than any of the app's rows needs for its fixed parts: the widest is a
 * Switch row, 16 + 16 padding and 16 + 52 for the Switch, 100 dp.
 */
internal val MinMeasureWidth: Dp = 120.dp
