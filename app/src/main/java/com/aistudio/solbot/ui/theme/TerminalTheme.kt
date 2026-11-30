package com.aistudio.solbot.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object TerminalPalette {
    val Background = Color(0xFF0B0D0E)
    val Surface = Color(0xFF14171A)
    val SurfaceElevated = Color(0xFF1A1E22)
    val Border = Color(0xFF22262B)
    val BorderStrong = Color(0xFF2E343B)

    val ProfitGreen = Color(0xFF22C55E)
    val ProfitGreenSoft = Color(0x2622C55E)
    val DangerRed = Color(0xFFEF4444)
    val DangerRedSoft = Color(0x26EF4444)
    val WarnAmber = Color(0xFFF59E0B)
    val WarnAmberSoft = Color(0x26F59E0B)
    val LavenderAccent = Color(0xFFC4B5FD)
    val LavenderSoft = Color(0x26C4B5FD)
    val CyanAccent = Color(0xFF7DD3FC)
    val CyanSoft = Color(0x267DD3FC)

    val TextPrimary = Color(0xFFF3F5F7)
    val TextSecondary = Color(0xFF949CA6)
    val TextMuted = Color(0xFF636B75)
}

private val SolBotDarkColorScheme = darkColorScheme(
    primary = TerminalPalette.ProfitGreen,
    onPrimary = TerminalPalette.Background,
    secondary = TerminalPalette.CyanAccent,
    onSecondary = TerminalPalette.Background,
    tertiary = TerminalPalette.LavenderAccent,
    background = TerminalPalette.Background,
    onBackground = TerminalPalette.TextPrimary,
    surface = TerminalPalette.Surface,
    onSurface = TerminalPalette.TextPrimary,
    surfaceVariant = TerminalPalette.SurfaceElevated,
    onSurfaceVariant = TerminalPalette.TextSecondary,
    outline = TerminalPalette.Border,
    error = TerminalPalette.DangerRed,
    onError = TerminalPalette.TextPrimary
)

private val SolBotTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        color = TerminalPalette.TextPrimary
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        color = TerminalPalette.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        color = TerminalPalette.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = TerminalPalette.TextSecondary
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = TerminalPalette.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        color = TerminalPalette.TextMuted
    )
)

@Composable
fun SolBotTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SolBotDarkColorScheme,
        typography = SolBotTypography,
        content = content
    )
}
