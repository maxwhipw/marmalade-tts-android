package app.marmalade.tts.ui.components

import android.icu.text.ListFormatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.perf.LocaleRecommendation
import java.util.Locale

/**
 * The Recommended pill's words, and whether they name the user's languages
 * ("Recommended for German") or are the plain "Recommended" of a
 * one-language user.
 */
data class RecommendedLabel(val text: String, val namesLanguages: Boolean = false)

/**
 * Small "Recommended" pill. Toast-family container (never the precious accent
 * orange) so it stays warm without flooding the card. A label naming the
 * user's languages (#99) can take two lines, so it gets smaller corners and
 * more room at the sides: in the round pill the second line hugged the
 * curved ends (Max picked this "squarer" pill from the lab, 2026-10-30).
 */
@Composable
fun RecommendedPill(label: RecommendedLabel = RecommendedLabel(stringResource(R.string.onboarding_recommended))) {
    Text(
        text = label.text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier
            .clip(if (label.namesLanguages) RoundedCornerShape(6.dp) else RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.tertiaryContainer)
            .padding(
                horizontal = if (label.namesLanguages) 12.dp else 8.dp,
                vertical = if (label.namesLanguages) 4.dp else 2.dp,
            ),
    )
}

/**
 * Warning counterpart to [RecommendedPill], shown when the device probe
 * predicts this engine will synthesize slower than real time. Error-container
 * tinted rather than error-solid: it's a caveat on an install the user may
 * still legitimately want, not a blocked action.
 */
@Composable
fun MayBeSlowPill() {
    Text(
        text = stringResource(R.string.onboarding_may_be_slow),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/**
 * The pill's words for [engine], or null when it isn't recommended: plain
 * "Recommended" for a one-language user, else "Recommended for German"
 * ("… for Japanese and Chinese" when one engine serves several).
 */
@Composable
fun recommendedLabel(recommendation: LocaleRecommendation, engine: String): RecommendedLabel? {
    if (engine !in recommendation.engines) return null
    val languages = recommendation.languagesOf(engine)
    if (!recommendation.namesLanguages || languages.isEmpty()) return RecommendedLabel(stringResource(R.string.onboarding_recommended))
    val ui = LocalConfiguration.current.locales[0]
    return RecommendedLabel(
        stringResource(R.string.engines_recommended_for, languageNames(languages, ui).uppercase(ui)),
        namesLanguages = true,
    )
}

/** "Bulgarian", "Japanese and Chinese": [languages] named in the UI's language [ui]. */
fun languageNames(languages: List<Locale>, ui: Locale): String =
    ListFormatter.getInstance(ui).format(languages.map { it.getDisplayLanguage(ui) })

/**
 * The row between the recommended engines and the rest (#99, Max's #30
 * design): "Show 7 more engines", then "Show fewer engines".
 */
@Composable
fun ShowMoreEnginesButton(expanded: Boolean, hidden: Int, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(onClick = onToggle, modifier = modifier) {
        Text(
            if (expanded) {
                stringResource(R.string.engines_show_fewer)
            } else {
                pluralStringResource(R.plurals.engines_show_more_count, hidden, hidden)
            },
        )
    }
}

/**
 * "No engine speaks Bulgarian yet …", above the list when one of the user's
 * languages has no engine (#99); nothing otherwise. It says the list is
 * English only in the fallback, when no engine speaks any of them (#155).
 */
@Composable
fun UnspokenLanguagesNote(recommendation: LocaleRecommendation?, modifier: Modifier = Modifier) {
    val unspoken = recommendation?.unspoken.orEmpty()
    if (unspoken.isEmpty()) return
    val ui = LocalConfiguration.current.locales[0]
    val note = if (recommendation?.fallback == true) R.string.engines_unspoken_languages else R.string.engines_unspoken_languages_some
    Text(
        text = stringResource(note, languageNames(unspoken, ui)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
