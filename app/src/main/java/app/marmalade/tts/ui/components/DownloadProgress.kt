package app.marmalade.tts.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.ui.theme.MarmaladeToast
import app.marmalade.tts.ui.theme.MarmaladeToastInk
import app.marmalade.tts.ui.theme.depth

/**
 * A download's bar (#367, Max's pick A): 8 dp, the indicator in the accent on a
 * faint ink track (12% light, 16% dark). Material's default track is
 * secondaryContainer, which in light mode is the page colour, so only the
 * orange part showed. [fraction] is 0..1; null while the size is unknown
 * (an indeterminate bar).
 */
@Composable
fun DownloadProgressBar(fraction: (() -> Float)?, modifier: Modifier = Modifier) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = if (MaterialTheme.depth.isDark) 0.16f else 0.12f)
    val bar = modifier
        .fillMaxWidth()
        .height(8.dp)
    if (fraction != null) {
        LinearProgressIndicator(progress = fraction, modifier = bar, trackColor = track, strokeCap = StrokeCap.Round)
    } else {
        LinearProgressIndicator(modifier = bar, trackColor = track, strokeCap = StrokeCap.Round)
    }
}

/**
 * A download's Cancel, on the Engines tab's cards and setup's alike (#367):
 * the ✕ on a small toast disc, inside the full 48 dp touch target. TalkBack
 * hears "Cancel download".
 */
@Composable
fun CancelDownloadButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MarmaladeToast),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.engines_cancel_download),
                tint = MarmaladeToastInk,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** A finished download's badge (#367): a tick and "Installed" on toast, in both themes. */
@Composable
fun InstalledBadge(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MarmaladeToast)
            .padding(start = 6.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Check, contentDescription = null, tint = MarmaladeToastInk, modifier = Modifier.size(18.dp))
        Text(
            text = stringResource(R.string.onboarding_status_installed),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MarmaladeToastInk,
        )
    }
}
