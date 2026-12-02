package dev.sudharsana.babbleflow.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Warm studio palette: cream paper, teal actions, lavender writing and peach reflection.
 * Saturated red is reserved for active recording and errors. See docs/UI-THEME.md for placement rules.
 * The same values live in res/values/colors.xml and res/values-night/colors.xml for the XML themes
 * and the floating overlay. PaletteParityTest keeps the two in step.
 */
internal object Palette {
    // Light
    val Paper = Color(0xFFFAF8F3)
    val Surface = Color(0xFFFFFEFB)
    val Ink = Color(0xFF243832)
    val Muted = Color(0xFF586C64)
    val Hairline = Color(0xFFDCE2D9)
    val Outline = Color(0xFF899C92)
    val Accent = Color(0xFF156B60)
    val AccentContainer = Color(0xFFDCEFE8)
    val Recording = Color(0xFFB3362B)

    // Dark
    val DarkPaper = Color(0xFF121C19)
    val DarkSurface = Color(0xFF1B2823)
    val DarkInk = Color(0xFFF3F1E9)
    val DarkMuted = Color(0xFFB2C4B9)
    val DarkHairline = Color(0xFF34463C)
    val DarkOutline = Color(0xFF768E80)
    val DarkAccent = Color(0xFF92D5C4)
    val DarkAccentContainer = Color(0xFF234B40)
    val DarkRecording = Color(0xFFE5786D)
}

/** Tokens Material3's ColorScheme has no slot for. */
@Immutable
class BabbleFlowColors(val recording: Color, val onRecording: Color, val hairline: Color)

internal val LightExtras = BabbleFlowColors(Palette.Recording, Palette.Surface, Palette.Hairline)
internal val DarkExtras = BabbleFlowColors(Palette.DarkRecording, Palette.DarkPaper, Palette.DarkHairline)

internal val LightColorScheme: ColorScheme = lightColorScheme(
    primary = Palette.Accent,
    onPrimary = Palette.Surface,
    primaryContainer = Palette.AccentContainer,
    onPrimaryContainer = Color(0xFF154D43),
    inversePrimary = Palette.DarkAccent,
    secondary = Color(0xFF695780),
    onSecondary = Palette.Surface,
    secondaryContainer = Color(0xFFEEE7F7),
    onSecondaryContainer = Color(0xFF49375F),
    tertiary = Color(0xFF925138),
    onTertiary = Palette.Surface,
    tertiaryContainer = Color(0xFFFAE6D9),
    onTertiaryContainer = Color(0xFF663921),
    background = Palette.Paper,
    onBackground = Palette.Ink,
    surface = Palette.Surface,
    onSurface = Palette.Ink,
    surfaceVariant = Color(0xFFEEEFE7),
    onSurfaceVariant = Palette.Muted,
    surfaceTint = Palette.Surface,
    inverseSurface = Palette.Ink,
    inverseOnSurface = Palette.Paper,
    error = Palette.Recording,
    onError = Palette.Surface,
    errorContainer = Color(0xFFF3DEDA),
    onErrorContainer = Color(0xFF5C1A14),
    outline = Palette.Outline,
    outlineVariant = Palette.Hairline,
    scrim = Color(0xFF000000),
    surfaceBright = Palette.Surface,
    surfaceDim = Color(0xFFE3E7DC),
    surfaceContainerLowest = Palette.Surface,
    surfaceContainerLow = Palette.Surface,
    surfaceContainer = Color(0xFFF2F3EB),
    surfaceContainerHigh = Color(0xFFECEFE5),
    surfaceContainerHighest = Color(0xFFE6EBDF),
)

internal val DarkColorScheme: ColorScheme = darkColorScheme(
    primary = Palette.DarkAccent,
    onPrimary = Palette.DarkPaper,
    primaryContainer = Palette.DarkAccentContainer,
    onPrimaryContainer = Color(0xFFC8F2E3),
    inversePrimary = Palette.Accent,
    secondary = Color(0xFFD1BAEC),
    onSecondary = Palette.DarkPaper,
    secondaryContainer = Color(0xFF393047),
    onSecondaryContainer = Color(0xFFEEDCFF),
    tertiary = Color(0xFFF1B899),
    onTertiary = Palette.DarkPaper,
    tertiaryContainer = Color(0xFF493429),
    onTertiaryContainer = Color(0xFFFFDCC5),
    background = Palette.DarkPaper,
    onBackground = Palette.DarkInk,
    surface = Palette.DarkSurface,
    onSurface = Palette.DarkInk,
    surfaceVariant = Color(0xFF27362E),
    onSurfaceVariant = Palette.DarkMuted,
    surfaceTint = Palette.DarkSurface,
    inverseSurface = Palette.DarkInk,
    inverseOnSurface = Palette.DarkPaper,
    error = Palette.DarkRecording,
    onError = Palette.DarkPaper,
    errorContainer = Color(0xFF4A211C),
    onErrorContainer = Color(0xFFF2C9C4),
    outline = Palette.DarkOutline,
    outlineVariant = Palette.DarkHairline,
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF35483C),
    surfaceDim = Palette.DarkPaper,
    surfaceContainerLowest = Palette.DarkPaper,
    surfaceContainerLow = Palette.DarkSurface,
    surfaceContainer = Color(0xFF213027),
    surfaceContainerHigh = Color(0xFF2A3A30),
    surfaceContainerHighest = Color(0xFF35483C),
)
