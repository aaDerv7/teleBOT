package com.example.engine

import java.util.Locale
import kotlin.math.min

data class AdaptiveRiskDecision(
  val multiplier: Double,
  val riskBudgetSol: Double,
  val riskSizedSol: Double,
  val legacyShadowSizeSol: Double
)

/** Risk allocation adapts downward while configured risk and exposure remain hard ceilings. */
object UnifiedRiskExecutionEngine {
  fun adaptiveRisk(
    spendableSol: Double,
    walletBalanceSol: Double,
    riskPerTradePct: Double,
    stopLossPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double,
    probabilityProfit: Double?
  ): AdaptiveRiskDecision {
    val spendable = spendableSol.coerceAtLeast(0.0)
    val riskPct = riskPerTradePct.coerceIn(0.1, 10.0) / 100.0
    val stopFraction = (stopLossPct / 100.0).coerceIn(0.01, 1.0)
    val volatilityPenalty = (volatilityPct.coerceAtLeast(0.0) / 100.0 * 1.5).coerceIn(0.0, 0.35)
    val liquidityPenalty = ((-liquidityChangePct).coerceAtLeast(0.0) / 100.0 * 0.75).coerceIn(0.0, 0.45)
    val probabilityPenalty = probabilityProfit?.let { ((0.55 - it).coerceAtLeast(0.0) * 0.8).coerceIn(0.0, 0.20) } ?: 0.0
    val multiplier = (1.0 - volatilityPenalty - liquidityPenalty - probabilityPenalty).coerceIn(0.35, 1.0)
    val adaptiveBudget = spendable * riskPct * multiplier
    val adaptiveSize = adaptiveBudget / stopFraction
    val legacySize = walletBalanceSol.coerceAtLeast(0.0) * riskPct / stopFraction
    return AdaptiveRiskDecision(multiplier, adaptiveBudget, adaptiveSize, legacySize)
  }

  fun dynamicExposureCap(
    hardCeilingSol: Double,
    liquidityUsd: Double,
    solPriceUsd: Double,
    maxPriceImpactPct: Double
  ): Double {
    if (hardCeilingSol <= 0.0 || liquidityUsd <= 0.0 || solPriceUsd <= 0.0) return 0.0
    val oneSideReserveUsd = liquidityUsd / 2.0
    val impact = maxPriceImpactPct.coerceIn(0.5, 20.0) / 100.0
    val liquidityCapacitySol = (oneSideReserveUsd * impact / (1.0 - impact)) / solPriceUsd
    return min(hardCeilingSol, liquidityCapacitySol).coerceAtLeast(0.0)
  }
}

data class LiquidityCollapseAssessment(
  val collapsed: Boolean,
  val dropPct: Double,
  val currentLiquidityUsd: Double,
  val reason: String,
  val baselineLiquidityUsd: Double = 0.0,
  val confirmationSamples: Int = 0
)

/**
 * Requires two consecutive valid RISK samples to confirm a 45%+ liquidity drop.
 * A single outlier is only suspected, never an exit trigger. This is a liquidity
 * signal only; it does not prove that an on-chain sell is executable.
 */
object LiquidityAwareExitEngine {
  private const val COLLAPSE_DROP_PCT = 45.0
  private const val REQUIRED_CONFIRMATIONS = 2

  fun assess(recentLiquidityUsd: List<Double>, currentLiquidityUsd: Double): LiquidityCollapseAssessment {
    val valid = recentLiquidityUsd.filter { it.isFinite() && it > 0.0 }
    if (!currentLiquidityUsd.isFinite() || currentLiquidityUsd <= 0.0 || valid.isEmpty()) {
      return LiquidityCollapseAssessment(false, 0.0, currentLiquidityUsd, "liquidity unavailable; not treated as collapse")
    }

    // Invalid/missing samples remain gaps: filtering them must not make two
    // non-adjacent observations appear to be consecutive confirmations.
    val latestTwoAreValid = recentLiquidityUsd.size >= 2 &&
      recentLiquidityUsd.takeLast(2).all { it.isFinite() && it > 0.0 }
    val hasConfirmationWindow = latestTwoAreValid && recentLiquidityUsd.size >= 5
    val baselineSamples = if (hasConfirmationWindow) {
      recentLiquidityUsd.dropLast(REQUIRED_CONFIRMATIONS)
        .filter { it.isFinite() && it > 0.0 }.takeLast(3)
    } else {
      recentLiquidityUsd.dropLast(1)
        .filter { it.isFinite() && it > 0.0 }.takeLast(3)
    }
    if (baselineSamples.size < 3) {
      return LiquidityCollapseAssessment(false, 0.0, currentLiquidityUsd, "insufficient baseline history")
    }

    val baseline = baselineSamples.average()
    if (!baseline.isFinite() || baseline <= 0.0) {
      return LiquidityCollapseAssessment(false, 0.0, currentLiquidityUsd, "invalid liquidity baseline")
    }
    val dropPct = ((baseline - currentLiquidityUsd) / baseline * 100.0).coerceAtLeast(0.0)
    val confirmationSamples = if (hasConfirmationWindow) {
      recentLiquidityUsd.takeLast(REQUIRED_CONFIRMATIONS).asReversed().takeWhile { sample ->
        ((baseline - sample) / baseline * 100.0) >= COLLAPSE_DROP_PCT
      }.size
    } else {
      if (dropPct >= COLLAPSE_DROP_PCT) 1 else 0
    }
    val collapsed = confirmationSamples >= REQUIRED_CONFIRMATIONS
    val reason = when {
      collapsed -> "confirmed liquidity drop " + String.format(Locale.US, "%.1f", dropPct) +
        "%; $confirmationSamples/$REQUIRED_CONFIRMATIONS consecutive samples"
      confirmationSamples == 1 -> "suspected liquidity drop " + String.format(Locale.US, "%.1f", dropPct) +
        "%; waiting for confirmation"
      else -> "liquidity within normal band"
    }
    return LiquidityCollapseAssessment(
      collapsed = collapsed,
      dropPct = dropPct,
      currentLiquidityUsd = currentLiquidityUsd,
      reason = reason,
      baselineLiquidityUsd = baseline,
      confirmationSamples = confirmationSamples
    )
  }
}
