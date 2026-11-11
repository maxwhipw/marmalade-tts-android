package app.marmalade.tts.ui.screen

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import app.marmalade.tts.R
import app.marmalade.tts.data.VoiceAccents
import app.marmalade.tts.data.VoiceCredits
import app.marmalade.tts.data.db.VoiceMeta
import java.util.Locale

/**
 * A voice row's credit line (#37), e.g. "Voice donor · CC0", or nothing for
 * a voice that deliberately has none ([VoiceCredits]). A shared Pocket voice
 * on another language's engine leads with its speaker's accent (#175,
 * [VoiceAccents]): "Spanish accent · Voice donor · CC0". Placed after the
 * name and subtitle, so TalkBack reads it after the voice name.
 */
@Composable
internal fun VoiceCreditLine(voice: VoiceMeta) {
    val uiLocale = LocalConfiguration.current.locales[0]
    val accent = VoiceAccents.languageOf(voice)?.let {
        stringResource(R.string.voice_accent, Locale.forLanguageTag(it).getDisplayLanguage(uiLocale))
    }
    val donor = stringResource(R.string.voice_credit_donor)
    val credit = VoiceCredits.forVoice(voice)?.let { c ->
        c.render(donor, c.modelBy?.let { stringResource(R.string.voice_credit_model_by, it) })
    }
    val text = listOfNotNull(accent, credit?.ifEmpty { null }).joinToString(" · ")
    if (text.isEmpty()) return
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
