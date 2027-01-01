package com.teledock.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

private val DarkScheme = darkColorScheme(
    primary = TdColors.Accent,
    onPrimary = Color.White,
    background = TdColors.DarkBackground,
    onBackground = TdColors.DarkText,
    surface = TdColors.DarkCard,
    onSurface = TdColors.DarkText,
    surfaceVariant = TdColors.DarkCardAlt,
    onSurfaceVariant = TdColors.DarkSecondary,
    outline = TdColors.DarkBorder,
    outlineVariant = TdColors.DarkBorder
)

private val LightScheme = lightColorScheme(
    primary = TdColors.Accent,
    onPrimary = Color.White,
    background = TdColors.LightBackground,
    onBackground = TdColors.LightText,
    surface = TdColors.LightCard,
    onSurface = TdColors.LightText,
    surfaceVariant = TdColors.LightCardAlt,
    onSurfaceVariant = TdColors.LightSecondary,
    outline = TdColors.LightBorder,
    outlineVariant = TdColors.LightBorder
)

private val TdTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 20.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 16.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 14.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 13.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 11.sp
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
    MaterialTheme(
        colorScheme = if (dark) DarkScheme else LightScheme,
        typography = TdTypography,
        content = content
    )
}
