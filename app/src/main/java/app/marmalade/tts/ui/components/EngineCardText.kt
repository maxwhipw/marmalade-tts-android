package app.marmalade.tts.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.marmalade.tts.install.EngineDescriptor

/**
 * The language an engine's card is titled with (#315), or null for a card
 * titled with the engine's name: a developer engine (it would be a second
 * "English"), a pack-based one (its languages are its packs') and one that
 * speaks several.
 */
val EngineDescriptor.titleLanguage: String?
    get() = languageCodes.singleOrNull()?.takeUnless { developerOnly || isPackBased }

/** An engine card's title, "Italian" or the engine's name; its buttons name it too. */
@Composable
fun engineCardTitle(engine: EngineDescriptor): String =
    engine.titleLanguage?.let { languageDisplayName(it) } ?: engine.displayName

/** The line under an engine card's title: the engine's name, or the languages of a card titled with that name. */
@Composable
fun engineCardSubtitle(engine: EngineDescriptor): String =
    if (engine.titleLanguage != null) {
        engine.familyName
    } else {
        engine.languageCodes.map { languageDisplayName(it) }.joinToString(", ")
    }

/**
 * What an engine's card says, on the Engines tab and in setup alike (#315,
 * Max's pick R2): the title with the Recommended pill at the end of its line
 * (below it when the two don't fit), the engine's name, or the languages of
 * an engine titled with its name, then the tagline (a Pocket engine's credit
 * and voice count, #301) and [size], all at the
 * card's full width. [badge] joins the pill.
 */
@Composable
fun EngineCardText(
    engine: EngineDescriptor,
    recommendedLabel: RecommendedLabel?,
    mayBeSlow: Boolean,
    size: String,
    modifier: Modifier = Modifier,
    badge: (@Composable () -> Unit)? = null,
) {
    Column(modifier) {
        SplitLine(
            start = {
                Text(
                    text = engineCardTitle(engine),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            end = {
                if (recommendedLabel != null || badge != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        recommendedLabel?.let { RecommendedPill(it) }
                        badge?.invoke()
                    }
                }
            },
        )
        Text(
            text = engineCardSubtitle(engine),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // A recommended engine can be slow too: the only one that speaks one
        // of the user's languages.
        if (mayBeSlow) {
            Spacer(Modifier.height(4.dp))
            MayBeSlowPill()
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = engineTagline(engine),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = size,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
