package app.marmalade.tts.ui.components

import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.EngineIntro
import app.marmalade.tts.install.EngineVoiceCount

/**
 * The engine card's line under its family line: the tagline, or the credit
 * with its voice count, without the family name (#301, q21: "Text to speech
 * engine by Kyutai with 10 voices").
 */
@Composable
fun engineTagline(engine: EngineDescriptor): String = when (val intro = engine.intro) {
    is EngineIntro.Pitch -> stringResource(intro.taglineRes)
    is EngineIntro.Credit -> creditLine(engine, intro.cardRes)
}

/**
 * The install and details dialogs' and the engine page's text: the
 * description, or the full credit line ("Pocket TTS, a text to speech engine by
 * Kyutai with 10 voices").
 */
@Composable
fun engineDescription(engine: EngineDescriptor): String = when (val intro = engine.intro) {
    is EngineIntro.Pitch -> stringResource(intro.descriptionRes)
    is EngineIntro.Credit -> creditLine(engine, intro.fullRes)
}

@Composable
private fun creditLine(engine: EngineDescriptor, @PluralsRes res: Int): String {
    val count = EngineVoiceCount.of(engine)
    return pluralStringResource(res, count, count)
}

/** [creditLine] outside composition, the same resources and arguments (tests). */
internal fun creditLine(resources: Resources, @PluralsRes res: Int, count: Int): String =
    resources.getQuantityString(res, count, count)
