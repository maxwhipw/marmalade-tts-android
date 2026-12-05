package app.marmalade.tts.ui.screen

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontStyle
import org.junit.Assert.assertEquals
import org.junit.Test

/** The in-app privacy policy's inline Markdown (Fa L29): PRIVACY.md's *italic* and its relative SECURITY.md link. */
class PrivacyInlineTest {

    @Test
    fun aStarPairIsItalicWithoutItsStars() {
        val text = renderInline("under *their* privacy policy", Color.Blue)
        assertEquals("under their privacy policy", text.text)
        val italic = text.spanStyles.single { it.item.fontStyle == FontStyle.Italic }
        assertEquals("their", text.text.substring(italic.start, italic.end))
    }

    @Test
    fun aLoneStarStaysAStar() {
        assertEquals("5 * 3 and a*", renderInline("5 * 3 and a*", Color.Blue).text)
    }

    @Test
    fun boldStillWins() {
        assertEquals("their", renderInline("**their**", Color.Blue).text)
    }

    @Test
    fun aRelativeLinkLeadsToTheFileInTheRepo() {
        val text = renderInline("see [SECURITY.md](SECURITY.md)", Color.Blue)
        val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Url
        assertEquals("https://github.com/maxwhipw/marmalade-tts-android/blob/main/SECURITY.md", link.url)
    }

    @Test
    fun anAbsoluteLinkIsLeftAlone() {
        val text = renderInline("[Venice](https://venice.ai/privacy)", Color.Blue)
        val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Url
        assertEquals("https://venice.ai/privacy", link.url)
    }
}
