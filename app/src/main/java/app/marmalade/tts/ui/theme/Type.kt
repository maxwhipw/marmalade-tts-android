@file:OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)

package app.marmalade.tts.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.sp
import app.marmalade.tts.R

// =============================================================================
// Marmalade typography — Manrope (body/headings), Momo Trust Display (the
// "marmalade" wordmark). Manrope is variable (weights derived from the `wght`
// axis); Momo Trust Display ships a single Regular master, so the wordmark's
// 600 is synthesised. Both are OFL-1.1 and bundled in the APK. Tokens locked in
// marmalade-design-scheme-v0 (2026-06-21); mirrors marmalade-android's Type.kt
// minus Space Mono (this app has no code/mono surfaces).
// =============================================================================

private fun manrope(weight: FontWeight) = Font(
    R.font.manrope_variable,
    weight = weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
)

/** Body + headings. */
val Manrope = FontFamily(
    manrope(FontWeight.Normal),   // 400
    manrope(FontWeight.Medium),   // 500
    manrope(FontWeight.SemiBold), // 600
    manrope(FontWeight.Bold),     // 700
)

/**
 * Wordmark "marmalade" — Momo Trust Display, the brand's final wordmark face,
 * as in the Marmalade Android app. Always rendered lowercase, tracking 0.
 *
 * The font is a single static 400 master. The Speak screen draws it at 600,
 * which Compose synthesises into a heavier wordmark. #83 P dropped that to the
 * font's own 400; Max preferred the heavier look and had it restored
 * (2026-10-18).
 */
val Wordmark = FontFamily(Font(R.font.momo_trust_display, FontWeight.Normal))

/**
 * Material 3 typography with Manrope as the family across the board. Sizes
 * follow the scheme: body 14sp/400, H1 (headlineSmall) 26sp/600, H2
 * (titleLarge) 17sp/600, all headings tracking −0.3sp, normal case.
 *
 * Every style takes its paragraph direction from its text (#161). Compose
 * otherwise forces the layout's direction on all text, so on a phone set to
 * an RTL language the app isn't translated into (Hebrew, Arabic), the English
 * fallback strings were laid out right to left and their final period landed
 * at the start of the line. Content falls back to the layout direction for
 * text with no strong letter (numbers, "44.1 MB").
 */
val MarmaladeTypography: Typography = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontFamily = Manrope),
        displayMedium = displayMedium.copy(fontFamily = Manrope),
        displaySmall = displaySmall.copy(fontFamily = Manrope),
        headlineLarge = headlineLarge.copy(fontFamily = Manrope, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        headlineMedium = headlineMedium.copy(fontFamily = Manrope, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        headlineSmall = headlineSmall.copy(
            fontFamily = Manrope, fontWeight = FontWeight.SemiBold,
            fontSize = 26.sp, letterSpacing = (-0.3).sp,
        ),
        titleLarge = titleLarge.copy(
            fontFamily = Manrope, fontWeight = FontWeight.SemiBold,
            fontSize = 17.sp, letterSpacing = (-0.3).sp,
        ),
        titleMedium = titleMedium.copy(fontFamily = Manrope, fontWeight = FontWeight.SemiBold),
        titleSmall = titleSmall.copy(fontFamily = Manrope, fontWeight = FontWeight.Medium),
        bodyLarge = bodyLarge.copy(fontFamily = Manrope),
        bodyMedium = bodyMedium.copy(fontFamily = Manrope, fontSize = 14.sp),
        bodySmall = bodySmall.copy(fontFamily = Manrope),
        labelLarge = labelLarge.copy(fontFamily = Manrope, fontWeight = FontWeight.Medium),
        labelMedium = labelMedium.copy(fontFamily = Manrope, fontWeight = FontWeight.Medium),
        labelSmall = labelSmall.copy(fontFamily = Manrope, fontWeight = FontWeight.Medium),
    )
}.withContentDirection()

private fun Typography.withContentDirection(): Typography {
    fun TextStyle.c() = copy(textDirection = TextDirection.Content)
    return copy(
        displayLarge = displayLarge.c(),
        displayMedium = displayMedium.c(),
        displaySmall = displaySmall.c(),
        headlineLarge = headlineLarge.c(),
        headlineMedium = headlineMedium.c(),
        headlineSmall = headlineSmall.c(),
        titleLarge = titleLarge.c(),
        titleMedium = titleMedium.c(),
        titleSmall = titleSmall.c(),
        bodyLarge = bodyLarge.c(),
        bodyMedium = bodyMedium.c(),
        bodySmall = bodySmall.c(),
        labelLarge = labelLarge.c(),
        labelMedium = labelMedium.c(),
        labelSmall = labelSmall.c(),
    )
}
