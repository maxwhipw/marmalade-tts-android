package app.marmalade.tts.audio.watermark

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every on-device path goes through the watermark (#163). Audio leaves the
 * app at exactly two places: the Narrator's AudioTrack (AudioTrackOutput's
 * writer, whose stage marks it) and system TTS's `callback.audioAvailable`
 * (MarmaladeTtsService.streamPcm, called only with marked audio; for a cloud
 * alias through StartAtFirstAudio, and #327's line through NeverAnError,
 * wrappers that add no audio). A new
 * AudioTrack or audioAvailable call elsewhere would skip the mark: this test
 * fails until it is routed through a [WatermarkStage] and listed here.
 */
class WatermarkSinksTest {

    private val main = File("src/main/java")
    private val sources = main.walk().filter { it.extension == "kt" }.toList()

    private fun filesUsing(regex: Regex) =
        sources.filter { f -> f.readLines().any { line -> !line.trimStart().startsWith("//") && !line.trimStart().startsWith("*") && regex.containsMatchIn(line) } }
            .map { it.relativeTo(main).path }.sorted()

    @Test
    fun `audio leaves the app only through the two marked sinks`() {
        assertTrue(sources.size > 100)
        assertEquals(
            listOf("app/marmalade/tts/service/AudioTrackOutput.kt"),
            filesUsing(Regex("""AudioTrack\.Builder\(|AudioTrack\(""")),
        )
        assertEquals(
            // StartAtFirstAudio (#319) and NeverAnError (#327) only pass on what streamPcm hands them;
            // LineAudio (#327) plays again what passed through them.
            listOf(
                "app/marmalade/tts/service/LineAudio.kt",
                "app/marmalade/tts/service/MarmaladeTtsService.kt",
                "app/marmalade/tts/service/NeverAnError.kt",
                "app/marmalade/tts/service/StartAtFirstAudio.kt",
            ),
            filesUsing(Regex("""\.audioAvailable\(""")),
        )
    }

    @Test
    fun `the writer's tracks get the watermark stage`() {
        val output = File(main, "app/marmalade/tts/service/AudioTrackOutput.kt").readText()
        assertTrue(output.contains("markStage = { rate -> watermark.stage("))
        assertTrue(output.contains("markStage = markStage,"))
    }

    @Test
    fun `system TTS hands the callback only marked audio`() {
        val service = File(main, "app/marmalade/tts/service/MarmaladeTtsService.kt").readText()
        val calls = Regex("""streamPcm\(callback, """).findAll(service).toList()
        assertEquals(2, calls.size) // streaming and batched
        for (c in calls) {
            val before = service.substring(maxOf(0, c.range.first - 400), c.range.first)
            assertTrue("streamPcm outside markedInOrder's consume", before.contains("consume = {"))
        }
    }
}
