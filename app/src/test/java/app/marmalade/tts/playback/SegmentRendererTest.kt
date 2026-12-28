package app.marmalade.tts.playback

import app.marmalade.tts.engine.TtsEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SegmentRendererTest {

    /**
     * #443 2-7: on an engine with a model per voice pack, "loaded" and "load"
     * are about the voice that will speak. Asked of the engine, a render that
     * held a whole model load was filed as a warm one's speed.
     */
    @Test
    fun `the voice about to speak is the one loaded, and a render that loads it isn't filed as warm`() = runTest {
        for (warm in listOf(true, false)) {
            val asked = ArrayList<String>()
            val fake = FakeEngine("vits", clock = { testScheduler.currentTime })
            val engine = object : TtsEngine by fake {
                override fun isLoaded(voiceId: String): Boolean = warm
                override fun ensureModelLoaded(voiceId: String) {
                    asked += voiceId
                }
            }
            var filed = 0
            val renderer = SegmentRenderer(
                preparer = { text, _ -> PreparedSegment(text, null) },
                stats = object : SynthStatsPort {
                    override fun recordLatency(voiceId: String, engine: String, millis: Long, chars: Int) = Unit
                    override fun recordRtf(engine: String, rtf: Double, language: String?) {
                        filed++
                    }
                },
                clock = { testScheduler.currentTime },
            )
            val voice = ResolvedVoice("vits", "vits:second", emptyList(), null, 1f, cloud = false, rules = emptySet())
            renderer.render(engine, voice, "A sentence to read.", 1f, MutableStateFlow(true)) {}
            assertEquals(listOf("vits:second"), asked)
            assertEquals(if (warm) 1 else 0, filed)
        }
    }
}
