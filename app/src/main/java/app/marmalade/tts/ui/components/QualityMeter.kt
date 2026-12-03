package app.marmalade.tts.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.install.QualityGrade

/**
 * A voice pack's quality grade as a four-segment meter, on the engine detail
 * screen's pack rows: [QualityGrade.meterFill] segments lit, coloured by
 * [meterFillColor], the rest in the neutral outline. [QualityGrade] is a
 * rank, which is what makes a meter honest here. TalkBack reads the grade
 * word ("Audio quality: Excellent"). The engine cards had this and a speed
 * meter until #315.
 */
@Composable
fun QualityMeter(
    quality: QualityGrade,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.pack_quality_cd, stringResource(qualityGradeLabelRes(quality)))
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val on = meterFillColor(quality.meterFill, isDark)
    val off = MaterialTheme.colorScheme.outlineVariant
    Row(
        modifier = modifier.semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        repeat(QualityGrade.entries.size) { i ->
            Box(
                modifier = Modifier
                    .size(width = 6.dp, height = 12.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (i < quality.meterFill) on else off),
            )
        }
    }
}

/**
 * Traffic-light fill colour keyed to how many meter segments are lit: a fuller
 * bar is cooler (green), a shorter one hotter (red). Both greens and the amber
 * shift a step between the two tiers so 4 vs 3 stays readable. Shades are
 * picked per mode so the meter is legible on both the cream light surface and
 * the stone dark one, and are independent of the accent preset (a semantic
 * green/amber/red should not shift when the user picks Berry or Forest). The
 * red matches the scheme's error red.
 */
private fun meterFillColor(fill: Int, isDark: Boolean): Color = when (fill) {
    4 -> if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)     // green      400 / 600
    3 -> if (isDark) Color(0xFFA3E635) else Color(0xFF65A30D)     // light green (lime) 400 / 600
    2 -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)     // amber      400 / 600
    else -> if (isDark) Color(0xFFEF4444) else Color(0xFFDC2626)  // red        500 / 600
}

/** Short user-facing word for a voice pack's quality grade. */
@StringRes
fun qualityGradeLabelRes(quality: QualityGrade): Int = when (quality) {
    QualityGrade.EXCELLENT -> R.string.pack_quality_excellent
    QualityGrade.GOOD -> R.string.pack_quality_good
    QualityGrade.BASIC -> R.string.pack_quality_basic
    QualityGrade.ROUGH -> R.string.pack_quality_rough
}
