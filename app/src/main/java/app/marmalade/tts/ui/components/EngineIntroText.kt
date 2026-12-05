package app.marmalade.tts.ui.components

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.EngineIntro
import app.marmalade.tts.install.EngineVoiceCount

/** The engine card's line under its name: the tagline, or the credit with its voice count (#301). */
@Composable
fun engineTagline(engine: EngineDescriptor): String = when (val intro = engine.intro) {
    is EngineIntro.Pitch -> stringResource(intro.taglineRes)
    is EngineIntro.Credit -> creditLine(engine, intro)
}

/** The install and details dialogs' and the engine page's text: the description, or the same credit line as the card. */
@Composable
fun engineDescription(engine: EngineDescriptor): String = when (val intro = engine.intro) {
    is EngineIntro.Pitch -> stringResource(intro.descriptionRes)
    is EngineIntro.Credit -> creditLine(engine, intro)
}

@Composable
private fun creditLine(engine: EngineDescriptor, intro: EngineIntro.Credit): String {
    val count = EngineVoiceCount.of(engine)
    return pluralStringResource(R.plurals.engine_credit_voice_count, count, stringResource(intro.creditRes), count)
}

/** [creditLine] outside composition, the same resources and arguments (tests). */
internal fun creditLine(resources: Resources, @StringRes creditRes: Int, count: Int): String =
    resources.getQuantityString(R.plurals.engine_credit_voice_count, count, resources.getString(creditRes), count)
