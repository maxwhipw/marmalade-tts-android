package app.marmalade.tts.ui.components

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import java.io.File
import java.time.Duration
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * A list row measured at width 0 doesn't crash (#298). Settings crashed once
 * on the 6a as dark mode came on: Material 3 1.3.1's ListItem, measured that
 * narrow, gives its supporting text a negative width ("maxWidth(-189) must be
 * >= than minWidth(0)"). [MarmaladeListItem] keeps it from being measured
 * narrower than its fixed parts.
 */
@RunWith(RobolectricTestRunner::class)
class ListItemWidthGuardTest {

    @Test
    fun aBareMaterialListItemAtWidthZeroCrashesAsOnThe6a() {
        // Material 3 1.4 stops at zero. When this fails, the app has moved to
        // it and MarmaladeListItem's guard can go.
        val e = assertThrows(IllegalArgumentException::class.java) {
            render(0.dp) {
                ListItem(
                    headlineContent = { Text("Set as system default") },
                    supportingContent = { Text("Opens Android's settings") },
                    trailingContent = { Chevron() },
                )
            }
        }
        assertTrue(e.message, e.message!!.startsWith("maxWidth(-"))
    }

    @Test
    fun settingsRowsAtWidthZeroOrJustTooNarrowLayOut() {
        for (width in listOf(0.dp, 1.dp, 71.dp, 99.dp)) {
            render(width) {
                MarmaladeListItem(
                    headlineContent = { Text("Set as system default") },
                    supportingContent = { Text("Opens Android's settings") },
                    trailingContent = { Chevron() },
                )
                MarmaladeListItem(
                    headlineContent = { Text("Show developer engines") },
                    supportingContent = { Text("Lists the engines still in testing") },
                    trailingContent = { Switch(checked = true, onCheckedChange = null) },
                )
                MarmaladeListItem(
                    headlineContent = { Text("Pick a voice directly") },
                    supportingContent = { Text("Pocket TTS · Alba") },
                    leadingContent = { Chevron() },
                    trailingContent = { Chevron() },
                )
            }
        }
    }

    @Test
    fun everyListRowInTheAppGoesThroughTheGuard() {
        val sources = File("src/main/java")
        assertTrue("run from the app module", sources.isDirectory)
        // Material's, written bare or in full; the reader's ArticleBlock.ListItem is another thing.
        val bare = Regex("""(?<![A-Za-z])ListItem\(""")
        val offenders = sources.walkTopDown()
            .filter { it.extension == "kt" && it.name != "MarmaladeListItem.kt" }
            .filter { file ->
                file.readLines().any { line ->
                    bare.containsMatchIn(line.replace("ArticleBlock.ListItem(", "").replace("class ListItem(", ""))
                }
            }
            .map { it.name }
            .toList()
        assertEquals("use MarmaladeListItem, not Material's ListItem (#298)", emptyList<String>(), offenders)
    }

    @Composable
    private fun Chevron() = Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)

    /**
     * Lay [rows] out in a box [width] wide, as the frame that crashed did,
     * measuring the view by hand so the layout happens here and now, and
     * check the rows really were measured at that width.
     */
    private fun render(width: Dp, rows: @Composable () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val scope = CoroutineScope(AndroidUiDispatcher.Main)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        var measuredAt: Int? = null
        try {
            val view = ComposeView(controller.get()).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MarmaladeTtsTheme {
                        Box(Modifier.requiredWidth(width)) {
                            Column(
                                Modifier.layout { measurable, constraints ->
                                    measuredAt = constraints.maxWidth
                                    val placeable = measurable.measure(constraints)
                                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                                },
                            ) { rows() }
                        }
                    }
                }
            }
            controller.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            view.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST),
            )
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            assertEquals("rows measured at the box's width", with(view.resources.displayMetrics) { (width.value * density).roundToInt() }, measuredAt)
        } finally {
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }
}
