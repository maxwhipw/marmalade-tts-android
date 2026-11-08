package app.marmalade.tts.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.lang.UserLanguages
import app.marmalade.tts.ui.MarmaladeIcons
import java.util.Locale

/**
 * "LANGUAGES YOU SPEAK / English, German · Change" above the engine list in
 * setup and on the Engines tab (#155, the lab's option (a)). Change opens
 * "Languages you speak".
 */
@Composable
fun LanguagesLine(languages: List<Locale>, onChange: () -> Unit, modifier: Modifier = Modifier) {
    val ui = LocalConfiguration.current.locales[0]
    MarmaladeCard(modifier = modifier) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(MarmaladeIcons.Languages, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.languages_title).uppercase(ui),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = languages.joinToString(", ") { languageName(UserLanguages.code(it), ui) },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            TextButton(onClick = onChange) {
                Text(stringResource(R.string.languages_change), fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** A language code's name in [ui]'s language, capitalised: "German", "Cantonese". */
fun languageName(code: String, ui: Locale): String =
    Locale.forLanguageTag(code).getDisplayLanguage(ui).replaceFirstChar { it.titlecase(ui) }

/** A language code's name in its own language: "Deutsch", "日本語". */
fun nativeLanguageName(code: String): String {
    val locale = Locale.forLanguageTag(code)
    return locale.getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }
}
