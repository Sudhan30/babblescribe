@file:OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)

package dev.sudharsana.babbleflow.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.R

// Inter is a variable font (SIL OFL 1.1, see licenses/).
private fun variable(res: Int, weight: Int, opticalSize: TextUnit) = Font(
    res, FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.opticalSizing(opticalSize)),
)

// Inter has an optical size axis (14 to 32); large headings use the display cut, everything else the text cut.
internal val InterDisplay = FontFamily(
    variable(R.font.inter, 400, 32.sp), variable(R.font.inter, 500, 32.sp), variable(R.font.inter, 600, 32.sp),
)
internal val Inter = FontFamily(
    variable(R.font.inter, 400, 14.sp), variable(R.font.inter, 500, 14.sp), variable(R.font.inter, 600, 14.sp),
)

/** Tabular figures so counts and timers do not jitter. */
internal const val TABULAR = "tnum"
internal fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = TABULAR)

/** Tracking for ALL CAPS labels only (section labels). Mixed case labels use labelSmall as is, untracked. */
val CapsTracking = 0.96.sp

private val medium = FontWeight.Medium

/** One scale, all Inter. Display and headline are SemiBold with slight negative tracking on large sizes; titles are Medium. */
internal val BabbleFlowTypography = Typography(
    displayLarge = TextStyle(fontFamily = InterDisplay, fontWeight = FontWeight.SemiBold, fontSize = 48.sp, lineHeight = 54.sp, letterSpacing = (-0.48).sp),
    displayMedium = TextStyle(fontFamily = InterDisplay, fontWeight = FontWeight.SemiBold, fontSize = 42.sp, lineHeight = 48.sp, letterSpacing = (-0.42).sp),
    displaySmall = TextStyle(fontFamily = InterDisplay, fontWeight = FontWeight.SemiBold, fontSize = 36.sp, lineHeight = 42.sp, letterSpacing = (-0.36).sp),
    headlineLarge = TextStyle(fontFamily = InterDisplay, fontWeight = FontWeight.SemiBold, fontSize = 32.sp, lineHeight = 38.sp, letterSpacing = (-0.24).sp),
    headlineMedium = TextStyle(fontFamily = InterDisplay, fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 34.sp, letterSpacing = (-0.2).sp),
    headlineSmall = TextStyle(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-0.12).sp),
    titleLarge = TextStyle(fontFamily = Inter, fontWeight = medium, fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = 0.sp),
    titleMedium = TextStyle(fontFamily = Inter, fontWeight = medium, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
    titleSmall = TextStyle(fontFamily = Inter, fontWeight = medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
    bodyLarge = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp),
    bodyMedium = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
    bodySmall = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
    labelLarge = TextStyle(fontFamily = Inter, fontWeight = medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
    labelMedium = TextStyle(fontFamily = Inter, fontWeight = medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
    labelSmall = TextStyle(fontFamily = Inter, fontWeight = medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
)
