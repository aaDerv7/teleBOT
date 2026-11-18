package com.example.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
sealed interface AppRoute {
  @Serializable data object Dashboard : AppRoute
  @Serializable data object Analyst : AppRoute
  @Serializable data object Settings : AppRoute
  @Serializable data object Positions : AppRoute
  @Serializable data object Telegram : AppRoute
}
