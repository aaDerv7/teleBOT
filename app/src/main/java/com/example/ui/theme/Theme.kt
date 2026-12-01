package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private val TerminalColorScheme = darkColorScheme(
  primary = ProfitGreen,
  onPrimary = TerminalBackground,
  primaryContainer = ProfitGreenMuted,
  onPrimaryContainer = ProfitGreen,
  secondary = TextSecondary,
  onSecondary = TerminalBackground,
  secondaryContainer = TerminalSurfaceElevated,
  onSecondaryContainer = TextPrimary,
  tertiary = ScoutTint,
  onTertiary = TerminalBackground,
  background = TerminalBackground,
  onBackground = TextPrimary,
  surface = TerminalSurface,
  onSurface = TextPrimary,
  surfaceVariant = TerminalSurfaceElevated,
  onSurfaceVariant = TextSecondary,
  outline = TerminalBorder,
  outlineVariant = TerminalDivider,
  error = LossRed,
  onError = TextPrimary,
  errorContainer = LossRedMuted,
  onErrorContainer = LossRed,
)

private val TerminalShapes = Shapes(
  extraSmall = RoundedCornerShape(6.dp),
  small = RoundedCornerShape(10.dp),
  medium = RoundedCornerShape(14.dp),
  large = RoundedCornerShape(18.dp),
  extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun SolBotTheme(content: @Composable () -> Unit) {
  val view = LocalView.current
  if (!view.isInEditMode) {
    SideEffect {
      val window = (view.context as? Activity)?.window
      if (window != null) {
        WindowCompat.getInsetsController(window, view).apply {
          isAppearanceLightStatusBars = false
          isAppearanceLightNavigationBars = false
        }
      }
    }
  }

  MaterialTheme(
    colorScheme = TerminalColorScheme,
    typography = TerminalTypography,
    shapes = TerminalShapes,
    content = content
  )
}
