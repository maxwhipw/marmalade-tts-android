package app.marmalade.tts.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.dp

/**
 * [start] at the left and [end] at the right edge of one line, centred on each
 * other; when the two don't fit side by side unwrapped, [end] goes below, at
 * [wrappedEnd]. A Row can't do this: it squeezes a long name, or a large font,
 * into whatever the chip leaves. Each slot holds one element; [end] may be empty.
 */
@Composable
fun SplitLine(
    modifier: Modifier = Modifier,
    wrappedEnd: Alignment.Horizontal = Alignment.Start,
    start: @Composable () -> Unit,
    end: @Composable () -> Unit,
) {
    Layout(contents = listOf(start, end), modifier = modifier) { (starts, ends), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val endPart = ends.firstOrNull()?.measure(loose)
        val taken = if (endPart == null) 0 else endPart.width + 12.dp.roundToPx()
        val oneLine = starts.first().maxIntrinsicWidth(loose.maxHeight) + taken <= constraints.maxWidth
        val startPart = starts.first().measure(if (oneLine) loose.copy(maxWidth = constraints.maxWidth - taken) else loose)
        val width = constraints.maxWidth
        if (endPart == null || oneLine) {
            val height = maxOf(startPart.height, endPart?.height ?: 0)
            layout(width, height) {
                startPart.placeRelative(0, (height - startPart.height) / 2)
                endPart?.placeRelative(width - endPart.width, (height - endPart.height) / 2)
            }
        } else {
            val gap = 4.dp.roundToPx()
            val below = startPart.height + gap
            // The gap below too, or a wrapped chip sits on the next line of text.
            layout(width, below + endPart.height + gap) {
                startPart.placeRelative(0, 0)
                endPart.place(wrappedEnd.align(endPart.width, width, layoutDirection), below)
            }
        }
    }
}
