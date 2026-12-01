package app.marmalade.tts.ui

import android.content.Context
import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalContext

/**
 * A download or install size as Android writes it in the user's language
 * ([Formatter.formatShortFileSize]: "45 MB", "45 Mo" in French), not a
 * hard-coded "MB" beside translated text (#312 L20). "—" for an unknown
 * (negative) size.
 */
fun formatBytes(context: Context, bytes: Long): String =
    if (bytes < 0L) "—" else Formatter.formatShortFileSize(context, bytes)

/** [formatBytes] with the composition's context. */
@Composable
@ReadOnlyComposable
fun formatBytes(bytes: Long): String = formatBytes(LocalContext.current, bytes)
