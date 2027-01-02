package com.teledock.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.teledock.app.R
import com.teledock.app.data.ThemeMode

/**
 * Tele Dock design system. Dark is true black with soft off-white text; light
 * mirrors it.
 */
object TdColors {
    val Accent = Color(0xFFF23A1D)

    // Dark
    val DarkBackground = Color(0xFF0A0A0A)
    val DarkCard = Color(0xFF171717)
    val DarkCardAlt = Color(0xFF1E1E1E)
    val DarkBorder = Color(0xFF2A2A2A)
    val DarkText = Color(0xFFF2EFE9)
    val DarkSecondary = Color(0xFF8A8580)

    // Light
    val LightBackground = Color(0xFFF4F2EE)
    val LightCard = Color(0xFFFFFFFF)
    val LightCardAlt = Color(0xFFEAE6E0)
    val LightBorder = Color(0xFFDDD8D0)
    val LightText = Color(0xFF171615)
    val LightSecondary = Color(0xFF6E6964)
}

object TdShape {
    val CardRadius = 24.dp
    val IconSquareRadius = 12.dp
}

/*
 * Every role is set from the design tokens (design/main-redesign): leaving
 * roles unset lets Material's default purple-grey scheme leak into dialogs,
 * menus and text fields, which is exactly what broke light mode.
 * onPrimary is near-black in both themes, as in the reference pills.
 */
private val DarkScheme = darkColorScheme(
    primary = TdColors.Accent,
    onPrimary = Color(0xFF0A0A0A),
    primaryContainer = Color(0xFF2B1410),
    onPrimaryContainer = Color(0xFFFF6A2B),
    secondary = TdColors.DarkSecondary,
    onSecondary = Color(0xFF0A0A0A),
    secondaryContainer = TdColors.DarkCardAlt,
    onSecondaryContainer = TdColors.DarkText,
    tertiary = TdColors.Accent,
    onTertiary = Color(0xFF0A0A0A),
    tertiaryContainer = Color(0xFF2B1410),
    onTertiaryContainer = Color(0xFFFF6A2B),
    error = Color(0xFFFF6A2B),
    onError = Color(0xFF0A0A0A),
    errorContainer = Color(0xFF2B1410),
    onErrorContainer = Color(0xFFFF6A2B),
    background = TdColors.DarkBackground,
    onBackground = TdColors.DarkText,
    surface = TdColors.DarkCard,
    onSurface = TdColors.DarkText,
    surfaceVariant = TdColors.DarkCardAlt,
    onSurfaceVariant = TdColors.DarkSecondary,
    surfaceTint = TdColors.DarkCard,
    inverseSurface = TdColors.DarkText,
    inverseOnSurface = TdColors.DarkBackground,
    inversePrimary = TdColors.Accent,
    outline = TdColors.DarkBorder,
    outlineVariant = Color(0xFF222222),
    scrim = Color.Black,
    surfaceBright = TdColors.DarkCardAlt,
    surfaceDim = TdColors.DarkBackground,
    surfaceContainerLowest = TdColors.DarkBackground,
    surfaceContainerLow = TdColors.DarkCard,
    surfaceContainer = TdColors.DarkCard,
    surfaceContainerHigh = TdColors.DarkCardAlt,
    surfaceContainerHighest = TdColors.DarkCardAlt
)

private val LightScheme = lightColorScheme(
    primary = TdColors.Accent,
    onPrimary = Color(0xFF0A0A0A),
    primaryContainer = Color(0xFFFDECE9),
    onPrimaryContainer = Color(0xFFB91C1C),
    secondary = TdColors.LightSecondary,
    onSecondary = Color.White,
    secondaryContainer = TdColors.LightCardAlt,
    onSecondaryContainer = TdColors.LightText,
    tertiary = TdColors.Accent,
    onTertiary = Color(0xFF0A0A0A),
    tertiaryContainer = Color(0xFFFDECE9),
    onTertiaryContainer = Color(0xFFB91C1C),
    error = Color(0xFFB91C1C),
    onError = Color.White,
    errorContainer = Color(0xFFFDECE9),
    onErrorContainer = Color(0xFFB91C1C),
    background = TdColors.LightBackground,
    onBackground = TdColors.LightText,
    surface = TdColors.LightCard,
    onSurface = TdColors.LightText,
    surfaceVariant = TdColors.LightCardAlt,
    onSurfaceVariant = TdColors.LightSecondary,
    surfaceTint = TdColors.LightCard,
    inverseSurface = TdColors.LightText,
    inverseOnSurface = TdColors.LightBackground,
    inversePrimary = TdColors.Accent,
    outline = TdColors.LightBorder,
    outlineVariant = TdColors.LightCardAlt,
    scrim = Color.Black,
    surfaceBright = TdColors.LightCard,
    surfaceDim = TdColors.LightCardAlt,
    surfaceContainerLowest = TdColors.LightCard,
    surfaceContainerLow = TdColors.LightCard,
    surfaceContainer = TdColors.LightCard,
    surfaceContainerHigh = TdColors.LightCard,
    surfaceContainerHighest = TdColors.LightCardAlt
)

/*
 * Inter is bundled (Latin subset, OFL — res/raw/inter_license.txt), the
 * same face as the reference sheets and the desktop app. SansSerif meant
 * Roboto on the phone, so the two apps never actually matched. Scripts
 * Inter does not cover (Bengali, Arabic, ...) fall back to the system
 * font for those glyphs, as before.
 */
private val InterFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold)
)

private val TdTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Bold, fontSize = 20.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Bold, fontSize = 16.sp,
        letterSpacing = (-0.16).sp
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp
    ),
    bodySmall = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp
    ),
    // Eyebrow labels in the reference are tracked out (~0.08em).
    labelSmall = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 11.sp,
        letterSpacing = 0.9.sp
    )
)

@Composable
fun TeleDockTheme(themeMode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }
    // Keep the system check referenced so a future "system" option is one
    // line.
    @Suppress("UNUSED_EXPRESSION") isSystemInDarkTheme()
    // System bar icons must follow the in-app theme, not the system night
    // mode enableEdgeToEdge() keys off: a light app theme needs dark icons
    // (and a dark app theme light ones), whatever the phone's system theme
    // is. Without this the status bar and navigation bar icons are
    // invisible on the matching background.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialTheme(
        colorScheme = if (dark) DarkScheme else LightScheme,
        typography = TdTypography,
        content = content
    )
}
