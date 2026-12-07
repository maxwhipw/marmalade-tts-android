package app.marmalade.tts.ui.screen

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.ui.components.RecommendedLabel
import app.marmalade.tts.ui.components.SplitLine
import app.marmalade.tts.ui.onboarding.EngineCardState
import app.marmalade.tts.ui.onboarding.EnginePickStep
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The engine cards of the Engines tab and of setup (#315, Max's pick R2 /
 * Plain / Icons): the language is the title, the Recommended chip ends the
 * first line when it fits, the buttons are icons that TalkBack hears as
 * "Install Italian", and there is no Speed or Quality.
 */
@RunWith(RobolectricTestRunner::class)
// A plain application: the cards need none of MarmaladeTtsApplication's start-up work, which every test would repeat.
@Config(application = Application::class)
class EngineCardTest {

    private val italian = EngineCatalog.byName(PocketLanguages.ITALIAN.engine)!!
    private val english = EngineCatalog.byName(PocketVoiceCatalog.ENGINE)!!
    private val small = EngineCatalog.byName(SmallPocket.ENGINE)!!

    // -- what the card says --------------------------------------------------

    @Test
    fun `the title is the language and the engine name is under it`() {
        assertEquals(listOf("Italian", "Pocket TTS"), texts { Card(italian) }.take(2))
        assertEquals(listOf("English", "Pocket TTS"), texts { Card(english) }.take(2))
    }

    @Test
    @Config(qualifiers = "fr")
    fun `the title is in the phone's language`() {
        assertEquals(listOf("Italien", "Pocket TTS"), texts { Card(italian) }.take(2))
        assertEquals(listOf("Italien", "Pocket TTS"), texts { Setup(italian) }.dropWhile { it != "Italien" }.take(2))
    }

    @Test
    fun `a developer engine and a multi-language engine keep their name, with the languages under it`() {
        assertEquals(listOf(small.displayName, "English"), texts { Card(small) }.filter { it != "Developer" }.take(2))
        val multi = italian.copy(displayName = "Polyglot", languageCodes = listOf("de-DE", "it-IT", "nl-NL"))
        assertEquals(listOf("Polyglot", "German, Italian, Dutch"), texts { Card(multi) }.take(2))
        assertEquals(listOf("Polyglot", "German, Italian, Dutch"), texts { Setup(multi) }.dropWhile { it != "Polyglot" }.take(2))
    }

    @Test
    fun `no card has Speed, Quality or a Languages heading`() {
        for (nodes in listOf(semanticsOf { Card(italian) }, semanticsOf { Setup(italian) })) {
            val said = nodes.flatMap { it.spoken }
            assertTrue("the card is there: $said", "Italian" in said)
            assertEquals(emptyList<String>(), said.filter { Regex("(audio )?(speed|quality).*|languages", RegexOption.IGNORE_CASE).matches(it) })
        }
    }

    // -- the buttons ----------------------------------------------------------

    @Test
    fun `each state's buttons, as TalkBack hears them`() {
        val failed = InstallState.Failed("no network")
        val expected = mapOf(
            InstallState.NotInstalled to listOf("Install Italian"),
            InstallState.Downloading(1L, 2L, "x") to listOf("Cancel download"),
            InstallState.Extracting(1L, 2L) to listOf("Cancel download"),
            InstallState.Installed to listOf("Uninstall Italian", "Configure Italian"),
            InstallState.Outdated("a", "b") to listOf("Configure Italian", "Update Italian"),
            InstallState.Corrupt to listOf("Reinstall Italian"),
            failed to listOf("Dismiss error", "Retry"),
            failed.copy(partialDownloadBytes = 5L) to listOf("Remove download", "Retry"),
        )
        for ((state, labels) in expected) {
            assertEquals("$state", listOf("Show more") + labels, buttons { Card(italian, state) })
        }
    }

    @Test
    fun `a developer engine's buttons name the engine`() {
        assertEquals(listOf("Show more", "Install ${small.displayName}"), buttons { Card(small) })
    }

    @Test
    @Config(qualifiers = "ja")
    fun `the buttons are translated`() {
        assertEquals(listOf("もっと見る", "イタリア語をインストール"), buttons { Card(italian) })
    }

    @Test
    fun `the buttons sit on the Show more line, at the right`() {
        val nodes = semanticsOf { Card(italian, InstallState.Installed) }
        val more = nodes.boundsOf("Show more")
        val cog = nodes.boundsOf("Configure Italian")
        assertTrue("on one line: $more, $cog", cog.center.y in more.top..more.bottom)
        assertTrue("to the right of Show more", cog.left >= more.right)
        assertTrue("48 dp: $cog", cog.width >= 48f && cog.height >= 48f)
    }

    @Test
    fun `Cancel is a full-size touch target`() {
        val cancel = semanticsOf(merged = true) { Card(italian, InstallState.Downloading(1L, 2L, "x")) }.boundsOf("Cancel download")
        assertTrue("48 dp: $cancel", cancel.width >= 48f && cancel.height >= 48f)
    }

    @Test
    fun `setup's Wi-Fi switch says the short label`() {
        val words = texts { Setup(italian) }
        assertTrue(words.toString(), "Update automatically on Wi-Fi" in words)
        assertTrue(words.toString(), "Update voice engines automatically on Wi-Fi" !in words)
    }

    // -- the Recommended chip ---------------------------------------------------

    @Test
    fun `the chip ends the first line when it fits`() {
        val nodes = semanticsOf { Card(english, recommended = "RECOMMENDED") }
        val title = nodes.boundsOf("English")
        val chip = nodes.boundsOf("RECOMMENDED")
        assertTrue("first line: $title, $chip", chip.center.y in title.top..title.bottom)
        // The card's 16 dp padding, and the pill's own 8 dp around its text.
        assertEquals("at the right edge: $chip", CARD_WIDTH - 16f - 8f, chip.right, 1.5f)
    }

    /**
     * The chip's line, and the "Show more" line, with boxes for words: real
     * text widths need Robolectric's native graphics, a second sandbox the
     * suite's test JVM has no heap for.
     */
    @Test
    fun `what doesn't fit on the line goes below, and the start keeps the full width`() {
        val fits = semanticsOf { Line(start = 200, end = 108) }
        assertEquals(Rect(212f, 0f, 320f, 20f), fits.boundsOf("end"))
        val wraps = semanticsOf { Line(start = 200, end = 109) }
        assertEquals(Rect(0f, 0f, 200f, 20f), wraps.boundsOf("start"))
        assertEquals(Rect(0f, 24f, 109f, 44f), wraps.boundsOf("end"))
        assertEquals(Rect(211f, 24f, 320f, 44f), semanticsOf { Line(200, 109, Alignment.End) }.boundsOf("end"))
        assertEquals(Rect(0f, 0f, 320f, 20f), semanticsOf { Line(start = 320, end = null) }.boundsOf("start"))
    }

    // -- harness ------------------------------------------------------------------

    @Composable
    private fun Card(engine: EngineDescriptor, state: InstallState = InstallState.NotInstalled, recommended: String? = null) {
        EngineCard(
            engine = engine,
            recommendedLabel = recommended?.let { RecommendedLabel(it) },
            mayBeSlow = false,
            state = state,
            packSummary = null,
            onInstallRequested = {},
            onUninstallRequested = {},
            onRetry = {},
            onRemoveDownload = {},
            onCancel = {},
            onEngineSettings = {},
        )
    }

    @Composable
    private fun Line(start: Int, end: Int?, wrappedEnd: Alignment.Horizontal = Alignment.Start) {
        val box = @Composable { name: String, width: Int ->
            Box(Modifier.size(width.dp, 20.dp).semantics { contentDescription = name })
        }
        SplitLine(wrappedEnd = wrappedEnd, start = { box("start", start) }, end = { if (end != null) box("end", end) })
    }

    @Composable
    private fun Setup(engine: EngineDescriptor) {
        EnginePickStep(
            padding = PaddingValues(),
            cards = listOf(EngineCardState(engine, isSelected = false)),
            recommendation = null,
            userLanguages = emptyList(),
            onChangeLanguages = {},
            probePending = false,
            selectedIds = emptySet(),
            onToggle = {},
            autoUpdate = false,
            onAutoUpdateChange = {},
            onInstall = {},
            onSkip = null,
        )
    }

    /**
     * What a test needs of one semantics node, read while the card is still
     * composed: the live nodes answer empty once it is gone. [texts] is only
     * its text, [spoken] its label too. [touch] is the node's touch area, or
     * its button's when it is the icon or word inside one.
     */
    private class Node(val texts: List<String>, val label: List<String>, val enabledButton: Boolean, val touch: Rect) {
        val spoken get() = label + texts
    }

    private fun SemanticsNode.snapshot(): Node {
        val button = listOfNotNull(this, parent).firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null }
        return Node(
            texts = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text },
            label = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty(),
            enabledButton = button === this && config.getOrNull(SemanticsProperties.Disabled) == null,
            touch = (button ?: this).touchBoundsInRoot,
        )
    }

    private fun texts(content: @Composable () -> Unit): List<String> = semanticsOf(content = content).flatMap { it.texts }

    /** Every enabled button, by what TalkBack says, left to right. */
    private fun buttons(content: @Composable () -> Unit): List<String> =
        semanticsOf(content = content, merged = true)
            .filter { it.enabledButton }
            .sortedBy { it.touch.left }
            .map { node -> node.label.ifEmpty { node.texts }.joinToString() }

    private fun List<Node>.boundsOf(label: String): Rect {
        assertTrue("no '$label' in ${flatMap { it.spoken }}", any { label in it.spoken })
        return last { label in it.spoken }.touch
    }

    private fun semanticsOf(
        merged: Boolean = false,
        content: @Composable () -> Unit,
    ): List<Node> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val scope = CoroutineScope(AndroidUiDispatcher.Main)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            val view = ComposeView(controller.get()).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f)) {
                        MarmaladeTtsTheme { Box(Modifier.width(CARD_WIDTH.dp)) { content() } }
                    }
                }
            }
            controller.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            return composeRoot(view)!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged).map { it.snapshot() }
        } finally {
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private fun composeRoot(view: View): ViewRootForTest? = when {
        view is ViewRootForTest -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }

    private companion object {
        /** A 360 dp phone less the list's 16 dp margins. */
        const val CARD_WIDTH = 320f
    }
}
