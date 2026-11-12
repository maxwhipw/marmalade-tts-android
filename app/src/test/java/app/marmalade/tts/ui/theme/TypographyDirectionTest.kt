package app.marmalade.tts.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #161: text takes its direction from its content, so English fallback strings
 * on an RTL phone (Hebrew, Arabic) keep their period at the end of the line.
 * Reflection finds every style, so one Material adds later can't slip past.
 */
class TypographyDirectionTest {

    @Test
    fun everyStyleTakesItsDirectionFromItsText() {
        val getters = Typography::class.java.methods
            .filter { it.returnType == TextStyle::class.java && it.parameterCount == 0 }
        assertTrue("found ${getters.size} styles", getters.size >= 15)
        for (getter in getters) {
            val style = getter.invoke(MarmaladeTypography) as TextStyle
            assertEquals(getter.name, TextDirection.Content, style.textDirection)
        }
    }
}
