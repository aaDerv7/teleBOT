package com.example.engine

import java.util.Locale

sealed interface ReentryValidationResult {
  data object Allowed : ReentryValidationResult
  data class Rejected(val reason: String) : ReentryValidationResult
}

/**
 * Guards sequential post-TP re-entries against stale/mismatched quotes,
 * post-TP dumps, runaway chasing, and exceeding Max Market Cap without
 * adding an artificial cooldown delay.
 */
object ReentryPolicy {
  const val REENTRY_COOLDOWN_MS = 0L
  const val MIN_MC_RATIO_VS_SELL = 0.70
  const val MAX_MC_RATIO_VS_SELL = 1.15
  const val MIN_LIQUIDITY_RATIO_VS_SELL = 0.70

  fun remainingCooldownMillis(closedAtMillis: Long?, nowMillis: Long): Long = 0L

  fun validateFreshQuote(
    freshMarketCapUsd: Double,
    freshLiquidityUsd: Double,
    anchorMarketCapUsd: Double?,
    anchorLiquidityUsd: Double?,
    maxMarketCapUsd: Double
  ): ReentryValidationResult {
    if (!freshMarketCapUsd.isFinite() || freshMarketCapUsd <= 0.0 ||
      !freshLiquidityUsd.isFinite() || freshLiquidityUsd <= 0.0
    ) {
      return ReentryValidationResult.Rejected("fresh PublicNode quote lacks valid MC/liquidity")
    }
    if (maxMarketCapUsd.isFinite() && maxMarketCapUsd > 0.0 && freshMarketCapUsd > maxMarketCapUsd) {
      return ReentryValidationResult.Rejected(
        "fresh MC exceeds Max Market Cap (${formatShortUsd(freshMarketCapUsd)} > ${formatShortUsd(maxMarketCapUsd)})"
      )
    }
    if (anchorMarketCapUsd != null && anchorMarketCapUsd.isFinite() && anchorMarketCapUsd > 0.0) {
      val mcRatio = freshMarketCapUsd / anchorMarketCapUsd
      val deltaPct = (mcRatio - 1.0) * 100.0
      if (mcRatio < MIN_MC_RATIO_VS_SELL) {
        return ReentryValidationResult.Rejected(
          "MC dropped too sharply vs SELL anchor (${formatSigned(deltaPct)}, floor ${formatSigned((MIN_MC_RATIO_VS_SELL - 1.0) * 100.0)})"
        )
      }
      if (mcRatio > MAX_MC_RATIO_VS_SELL) {
        return ReentryValidationResult.Rejected(
          "MC ran too far above SELL anchor (${formatSigned(deltaPct)}, cap ${formatSigned((MAX_MC_RATIO_VS_SELL - 1.0) * 100.0)})"
        )
      }
    }
    if (anchorLiquidityUsd != null && anchorLiquidityUsd.isFinite() && anchorLiquidityUsd > 0.0) {
      val liqRatio = freshLiquidityUsd / anchorLiquidityUsd
      if (liqRatio < MIN_LIQUIDITY_RATIO_VS_SELL) {
        val dropPct = (1.0 - liqRatio) * 100.0
        return ReentryValidationResult.Rejected(
          "liquidity dropped ${String.format(Locale.US, "%.1f", dropPct)}% vs SELL anchor"
        )
      }
    }
    return ReentryValidationResult.Allowed
  }

  private fun formatSigned(pct: Double): String =
    String.format(Locale.US, "%+.1f%%", pct)

  private fun formatShortUsd(value: Double): String = when {
    value >= 1_000_000.0 -> String.format(Locale.US, "$%.1fM", value / 1_000_000.0)
    value >= 1_000.0 -> String.format(Locale.US, "$%.1fK", value / 1_000.0)
    else -> String.format(Locale.US, "$%.0f", value)
  }
}
