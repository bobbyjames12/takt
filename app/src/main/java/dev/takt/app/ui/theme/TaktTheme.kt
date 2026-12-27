package dev.takt.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.takt.app.R

/**
 * Bundled real Cyrillic typography (zero system Roboto fallback):
 *  - OswaldDisplay: condensed athletic numerals for gauges, Strain heroes, KPI rails
 *  - GolosUi: refined Russian grotesque for headings, controls, journal, and coach
 *  - IbmMono: tabular monospace for MAC addresses and hex auth keys
 */
@OptIn(ExperimentalTextApi::class)
object TaktFonts {
    val OswaldDisplay: FontFamily = FontFamily(
        Font(
            resId = R.font.oswald,
            weight = FontWeight.Normal,
            variationSettings = FontVariation.Settings(FontVariation.weight(400))
        ),
        Font(
            resId = R.font.oswald,
            weight = FontWeight.Medium,
            variationSettings = FontVariation.Settings(FontVariation.weight(500))
        ),
        Font(
            resId = R.font.oswald,
            weight = FontWeight.SemiBold,
            variationSettings = FontVariation.Settings(FontVariation.weight(600))
        ),
        Font(
            resId = R.font.oswald,
            weight = FontWeight.Bold,
            variationSettings = FontVariation.Settings(FontVariation.weight(700))
        )
    )

    val GolosUi: FontFamily = FontFamily(
        Font(
            resId = R.font.golos_text,
            weight = FontWeight.Normal,
            variationSettings = FontVariation.Settings(FontVariation.weight(400))
        ),
        Font(
            resId = R.font.golos_text,
            weight = FontWeight.Medium,
            variationSettings = FontVariation.Settings(FontVariation.weight(500))
        ),
        Font(
            resId = R.font.golos_text,
            weight = FontWeight.SemiBold,
            variationSettings = FontVariation.Settings(FontVariation.weight(600))
        ),
        Font(
            resId = R.font.golos_text,
            weight = FontWeight.Bold,
            variationSettings = FontVariation.Settings(FontVariation.weight(700))
        )
    )

    val IbmMono: FontFamily = FontFamily(
        Font(resId = R.font.ibm_plex_mono_medium, weight = FontWeight.Medium)
    )
}

/**
 * Pure OLED WHOOP 5.0 Color Tokens (WCAG AA >= 4.5:1 verified across every ink role):
 *  - TextPrimary   #F4F7FA on #101317 = 17.5:1
 *  - TextSecondary #98A4B2 on #101317 = 7.3:1
 *  - TextTertiary  #83909F on #101317 = 5.5:1 (6.2:1 on #000000)
 */
object TaktColors {
    val Background = Color(0xFF000000)
    val Surface = Color(0xFF101317)
    val SurfaceElevated = Color(0xFF1A2028)
    val SurfacePill = Color(0xFF14181E)
    val TrackBackground = Color(0xFF1B212A)
    val Hairline = Color(0xFF1E252E)
    val NavHairline = Color(0xFF181D24)
    val ChartGrid = Color(0xFF232B35)

    val PureWhite = Color(0xFFFFFFFF)
    val TextPrimary = Color(0xFFF4F7FA)
    val TextSecondary = Color(0xFF98A4B2)
    val TextTertiary = Color(0xFF83909F)

    // Authentic WHOOP 5.0 Biometric Signal Hues
    val RecoveryGreen = Color(0xFF1CD760)
    val RecoveryYellow = Color(0xFFF5C518)
    val RecoveryRed = Color(0xFFFF4567)

    val StrainBlue = Color(0xFF15A0F0)
    val StrainOrange = Color(0xFFFF9F0A)

    val SleepBlue = Color(0xFF8DB0CA)
    val SleepDeep = Color(0xFF5A7BFF)
    val SleepLight = Color(0xFF8DB0CA)
    val SleepRem = Color(0xFFBE96F5)
    val SleepAwake = Color(0xFFFF8E6B)
    val Zone1Neutral = Color(0xFF83909F)

    val AlarmYellow = Color(0xFFF5C518)
    val AlertRed = Color(0xFFFF4567)
    val StressTeal = Color(0xFF1CD760)

    // Restrained low-saturation fills
    val GreenTint = Color(0xFF0D1F15)
    val BlueTint = Color(0xFF0B1C29)
    val OrangeTint = Color(0xFF24190B)
    val RedTint = Color(0xFF261118)
    val YellowTint = Color(0xFF221D0C)
}

/**
 * Dedicated tabular Oswald numeric roles (keeps Material 3 labelLarge pure GolosUi for buttons/dialogs).
 */
object TaktNumericStyles {
    val HeroStrain = TextStyle(
        fontFamily = TaktFonts.OswaldDisplay,
        fontWeight = FontWeight.Medium,
        fontSize = 44.sp,
        lineHeight = 44.sp,
        letterSpacing = (-0.4).sp,
        fontFeatureSettings = "tnum"
    )
    val DialPrimary = TextStyle(
        fontFamily = TaktFonts.OswaldDisplay,
        fontWeight = FontWeight.Medium,
        fontSize = 32.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.2).sp,
        fontFeatureSettings = "tnum"
    )
    val DialSecondary = TextStyle(
        fontFamily = TaktFonts.OswaldDisplay,
        fontWeight = FontWeight.Medium,
        fontSize = 24.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
        fontFeatureSettings = "tnum"
    )
    val RowMetric = TextStyle(
        fontFamily = TaktFonts.OswaldDisplay,
        fontWeight = FontWeight.Medium,
        fontSize = 22.sp,
        lineHeight = 26.sp,
        fontFeatureSettings = "tnum"
    )
    val RailMetric = TextStyle(
        fontFamily = TaktFonts.OswaldDisplay,
        fontWeight = FontWeight.Medium,
        fontSize = 19.sp,
        lineHeight = 22.sp,
        fontFeatureSettings = "tnum"
    )
    val CompactMetric = TextStyle(
        fontFamily = TaktFonts.OswaldDisplay,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum"
    )
}

private val WhoopDarkScheme = darkColorScheme(
    primary = TaktColors.StrainBlue,
    onPrimary = Color.Black,
    primaryContainer = TaktColors.BlueTint,
    onPrimaryContainer = TaktColors.TextPrimary,
    secondary = TaktColors.RecoveryGreen,
    onSecondary = Color.Black,
    secondaryContainer = TaktColors.GreenTint,
    onSecondaryContainer = TaktColors.RecoveryGreen,
    tertiary = TaktColors.SleepBlue,
    background = TaktColors.Background,
    onBackground = TaktColors.TextPrimary,
    surface = TaktColors.Surface,
    onSurface = TaktColors.TextPrimary,
    surfaceVariant = TaktColors.SurfaceElevated,
    onSurfaceVariant = TaktColors.TextSecondary,
    outline = TaktColors.Hairline,
    outlineVariant = TaktColors.Hairline,
    error = TaktColors.AlertRed,
    onError = Color.White
)

private val WhoopTypography = Typography(
    displayLarge = TaktNumericStyles.HeroStrain,
    displayMedium = TaktNumericStyles.DialPrimary,
    displaySmall = TaktNumericStyles.DialSecondary,
    headlineMedium = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.3).sp,
        fontFeatureSettings = "tnum"
    ),
    headlineSmall = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.2).sp,
        fontFeatureSettings = "tnum"
    ),
    titleMedium = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        fontFeatureSettings = "tnum"
    ),
    titleSmall = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum"
    ),
    bodyMedium = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum"
    ),
    bodySmall = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontFeatureSettings = "tnum"
    ),
    // Restored to clean GolosUi for Material 3 Button / TextButton / AlertDialog consistency
    labelLarge = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum"
    ),
    labelMedium = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 1.1.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = TaktFonts.GolosUi,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.4.sp,
        fontFeatureSettings = "tnum"
    )
)

@Composable
fun TaktTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val reducedMotion = remember(context) { TaktMotion.isSystemReducedMotion(context) }
    CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
        MaterialTheme(
            colorScheme = WhoopDarkScheme,
            typography = WhoopTypography,
            content = content
        )
    }
}
