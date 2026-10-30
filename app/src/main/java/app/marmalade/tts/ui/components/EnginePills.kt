package app.marmalade.tts.ui.components

import android.icu.text.ListFormatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.perf.LocaleRecommendation
import java.util.Locale

/**
 * The Recommended pill's words: [full] as the pill reads today, and the
 * user's [languages] it serves ("German"; null for a one-language user,
 * whose pill just says "Recommended").
 */
data class RecommendedLabel(val full: String, val languages: String? = null)

/**
 * Which pill design the cards draw (#99): Max asked to see three on the
 * phone before choosing, because "Recommended for German" wraps against the
 * rounded ends. Only the debug build's DevStateService sets it; null is
 * today's pill. Remove once he picks, keeping only the chosen design.
 */
object RecommendedPillVariant {
    @Volatile var variant: String? = null
}

/**
 * Small "Recommended" pill. Toast-family container (never the precious accent
 * orange) so it stays warm without flooding the card. Its label names the
 * user's languages when the recommendations serve more than one (#99).
 */
@Composable
fun RecommendedPill(label: RecommendedLabel = RecommendedLabel(stringResource(R.string.onboarding_recommended))) {
    val languages = label.languages
    when (RecommendedPillVariant.variant.takeIf { languages != null }) {
        // P1: the plain one-line pill, the language as a small line under it.
        "P1" -> Column {
            Pill(stringResource(R.string.onboarding_recommended))
            Text(
                text = stringResource(R.string.engines_recommended_for_short, languages!!),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, top = 2.dp),
            )
        }
        // P2: today's words in a squarer pill with more room at the sides.
        "P2" -> Pill(label.full, shape = RoundedCornerShape(6.dp), horizontal = 12.dp, vertical = 4.dp)
        // P3: just the language, starred.
        "P3" -> Pill("\u2605 " + languages!!.uppercase(LocalConfiguration.current.locales[0]))
        else -> Pill(label.full)
    }
}

@Composable
private fun Pill(
    text: String,
    shape: RoundedCornerShape = RoundedCornerShape(50),
    horizontal: Dp = 8.dp,
    vertical: Dp = 2.dp,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.tertiaryContainer)
            .padding(horizontal = horizontal, vertical = vertical),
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
    val names = languageNames(languages, ui)
    return RecommendedLabel(stringResource(R.string.engines_recommended_for, names.uppercase(ui)), names)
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
 * languages has no engine (#99); nothing otherwise.
 */
@Composable
fun UnspokenLanguagesNote(recommendation: LocaleRecommendation?, modifier: Modifier = Modifier) {
    val unspoken = recommendation?.unspoken.orEmpty()
    if (unspoken.isEmpty()) return
    val ui = LocalConfiguration.current.locales[0]
    Text(
        text = stringResource(R.string.engines_unspoken_languages, languageNames(unspoken, ui)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
