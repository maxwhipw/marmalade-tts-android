package app.marmalade.tts.engine.pocket

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.engine.PocketEngine
import org.junit.Assert.assertEquals
import org.junit.Test

/** #195: a 1–2 word sentence that would start a Pocket chunk is a chunk of its own. */
class PocketShortOpeningTest {

    private fun chunks(text: String, pauseMs: Int = 0) = PocketEngine.pocketOuterChunks(text, pauseMs, shortOpeningsApart = true)

    private val bonjour = "Bonjour. Aujourd'hui, il fait beau et le vent est léger."

    @Test
    fun `without the rule the short opening merges into the next sentence, as on main`() {
        assertEquals(listOf(bonjour), PocketEngine.pocketOuterChunks(bonjour, 0, shortOpeningsApart = false))
    }

    @Test
    fun `a one or two word opening is its own chunk`() {
        assertEquals(listOf("Bonjour.", "Aujourd'hui, il fait beau et le vent est léger."), chunks(bonjour))
        assertEquals(
            listOf("Bom dia.", "Hoje está fazendo sol e soprando uma brisa leve."),
            chunks("Bom dia. Hoje está fazendo sol e soprando uma brisa leve."),
        )
        assertEquals(listOf("Cuidado!", "O chão está molhado."), chunks("Cuidado! O chão está molhado."))
        assertEquals(listOf("Tudo bem?", "Faz muito tempo."), chunks("Tudo bem? Faz muito tempo."))
        // French spacing before "!": the mark is no word.
        assertEquals(listOf("Salut !", "Comment vas-tu aujourd'hui ?"), chunks("Salut ! Comment vas-tu aujourd'hui ?"))
        assertEquals(listOf("¡Cuidado!", "El suelo está mojado."), chunks("¡Cuidado! El suelo está mojado."))
    }

    @Test
    fun `a longer opening merges as before`() {
        assertEquals(listOf("He opened the door. Outside, it was dark."), chunks("He opened the door. Outside, it was dark."))
        assertEquals(listOf("Thank you all. We start now."), chunks("Thank you all. We start now."))
    }

    @Test
    fun `an abbreviation, a clause mark or a lower-case continuation is no opening sentence`() {
        assertEquals(listOf("Dr. Smith came home late."), chunks("Dr. Smith came home late."))
        assertEquals(listOf("Note: this; that. Next one here."), chunks("Note: this; that. Next one here."))
        assertEquals(listOf("Wait... and then it rained."), chunks("Wait... and then it rained."))
    }

    @Test
    fun `a short sentence inside a chunk stays there`() {
        assertEquals(listOf("It was late. Yes. The storm came in."), chunks("It was late. Yes. The storm came in."))
    }

    @Test
    fun `a short sentence that would start a later chunk is kept apart too`() {
        // Every mini-chunk starts from the voice prompt, so the model sees the same input as for an opening.
        assertEquals(
            listOf("The storm reached the harbour just after midnight.", "Bonjour.", "Aujourd'hui, il fait beau et le vent est léger."),
            chunks("The storm reached the harbour just after midnight. $bonjour"),
        )
        assertEquals(
            listOf("Yes.", "No.", "Maybe.", "The storm reached the harbour just after midnight."),
            chunks("Yes. No. Maybe. The storm reached the harbour just after midnight."),
        )
    }

    @Test
    fun `with a pause both rules apply`() {
        assertEquals(listOf("Bonjour.", "Aujourd'hui, il fait beau et le vent est léger."), chunks(bonjour, 500))
        assertEquals(listOf("See Fig. 3 for the data.", "It is clear."), chunks("See Fig. 3 for the data. It is clear.", 500))
    }

    @Test
    fun `only the languages where it was measured to help keep short openings apart`() {
        // #195's desktop renders: French and Portuguese gain; English, Spanish, German, Italian and Dutch
        // don't (a lone "Achtung!" garbles), Hindi and Japanese weren't measured.
        assertEquals(setOf("fr", "pt"), PocketLanguages.all.filter { it.shortOpeningsApart }.map { it.code }.toSet())
    }
}
