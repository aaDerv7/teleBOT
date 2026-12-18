package com.example.engine

import java.util.Locale
import kotlin.math.min

data class AdaptiveRiskDecision(
  val multiplier: Double,
  val riskBudgetSol: Double,
  val riskSizedSol: Double,
  val legacyShadowSizeSol: Double,
  val effectiveStopLossPct: Double = 0.0,
  val cappedByPositionCeiling: Boolean = false,
  val rejectedReason: String? = null
)

/** Risk allocation adapts downward while configured risk, fees, and exposure remain hard ceilings. */
object UnifiedRiskExecutionEngine {
  fun adaptiveRisk(
    spendableSol: Double,
    walletBalanceSol: Double,
    riskPerTradePct: Double,
    stopLossPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double,
    probabilityProfit: Double?,
    roundTripCostPct: Double = 2.0,
    fixedRoundTripFeeSol: Double = 0.0,
    maxPositionShareOfSpendable: Double = 0.25,
    remainingPortfolioRiskBudgetSol: Double? = null
  ): AdaptiveRiskDecision {
    if (!spendableSol.isFinite() || spendableSol <= 0.0 ||
      !walletBalanceSol.isFinite() || walletBalanceSol <= 0.0 ||
      !riskPerTradePct.isFinite() || riskPerTradePct <= 0.0 ||
      !stopLossPct.isFinite() || stopLossPct <= 0.0
    ) {
      return AdaptiveRiskDecision(0.0, 0.0, 0.0, 0.0, rejectedReason = "invalid sizing inputs")
    }
    val safeCostPct = if (roundTripCostPct.isFinite() && roundTripCostPct >= 0.0) roundTripCostPct else 0.0
    val safeFixedFee = if (fixedRoundTripFeeSol.isFinite() && fixedRoundTripFeeSol >= 0.0) fixedRoundTripFeeSol else 0.0
    val spendable = spendableSol.coerceAtLeast(0.0)
    val riskPct = riskPerTradePct.coerceIn(0.1, 10.0) / 100.0
    val stopFraction = (stopLossPct / 100.0).coerceIn(0.01, 1.0)
    val costFraction = (safeCostPct / 100.0).coerceIn(0.0, 0.50)
    val effectiveStopFraction = (stopFraction + costFraction).coerceIn(0.01, 1.50)
    val safeVol = volatilityPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val safeLiqChange = liquidityChangePct.takeIf { it.isFinite() } ?: 0.0
    val safeProb = probabilityProfit?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)

    val volatilityPenalty = (safeVol / 100.0 * 1.5).coerceIn(0.0, 0.35)
    val liquidityPenalty = ((-safeLiqChange).coerceAtLeast(0.0) / 100.0 * 0.75).coerceIn(0.0, 0.45)
    val probabilityPenalty = safeProb?.let { ((0.55 - it).coerceAtLeast(0.0) * 0.8).coerceIn(0.0, 0.20) } ?: 0.0
    val multiplier = (1.0 - volatilityPenalty - liquidityPenalty - probabilityPenalty).coerceIn(0.35, 1.0)

    // Risk budget is measured on total equity (capped by spendable) and bounded by portfolio risk remaining.
    val riskBaseSol = min(walletBalanceSol, spendable)
    val baseAdaptiveBudget = riskBaseSol * riskPct * multiplier
    val portfolioRemaining = remainingPortfolioRiskBudgetSol?.takeIf { it.isFinite() }?.coerceAtLeast(0.0)
    val adaptiveBudget = if (portfolioRemaining != null) min(baseAdaptiveBudget, portfolioRemaining) else baseAdaptiveBudget

    val netRiskBudgetForLoss = (adaptiveBudget - safeFixedFee).coerceAtLeast(0.0)
    if (netRiskBudgetForLoss <= 0.0) {
      return AdaptiveRiskDecision(
        multiplier = multiplier,
        riskBudgetSol = adaptiveBudget,
        riskSizedSol = 0.0,
        legacyShadowSizeSol = walletBalanceSol * riskPct / stopFraction,
        effectiveStopLossPct = effectiveStopFraction * 100.0,
        rejectedReason = "fee exceeds risk budget"
      )
    }

    val riskSizedBeforeCap = netRiskBudgetForLoss / effectiveStopFraction
    val shareCap = maxPositionShareOfSpendable.takeIf { it.isFinite() }?.coerceIn(0.05, 1.0) ?: 0.25
    val maxSinglePositionSol = spendable * shareCap
    val cappedByPositionCeiling = riskSizedBeforeCap > maxSinglePositionSol
    val adaptiveSize = min(riskSizedBeforeCap, maxSinglePositionSol).coerceAtLeast(0.0)
    val legacySize = walletBalanceSol * riskPct / stopFraction
    return AdaptiveRiskDecision(
      multiplier = multiplier,
      riskBudgetSol = adaptiveBudget,
      riskSizedSol = adaptiveSize,
      legacyShadowSizeSol = legacySize,
      effectiveStopLossPct = effectiveStopFraction * 100.0,
      cappedByPositionCeiling = cappedByPositionCeiling
    )
  }

  fun dynamicExposureCap(
    hardCeilingSol: Double,
    liquidityUsd: Double,
    solPriceUsd: Double,
    maxPriceImpactPct: Double
  ): Double {
    if (!hardCeilingSol.isFinite() || !liquidityUsd.isFinite() || !solPriceUsd.isFinite() || !maxPriceImpactPct.isFinite()) {
      return 0.0
    }
    if (hardCeilingSol <= 0.0 || liquidityUsd <= 0.0 || solPriceUsd <= 0.0) return 0.0
    val oneSideReserveUsd = liquidityUsd / 2.0
    val impact = maxPriceImpactPct.coerceIn(0.5, 20.0) / 100.0
    val liquidityCapacitySol = (oneSideReserveUsd * impact / (1.0 - impact)) / solPriceUsd
    return min(hardCeilingSol, liquidityCapacitySol).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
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
 * Detects liquidity collapses while filtering single-sample noise on normal moves.
 * - Normal collapse: 45%+ drop across 2 consecutive valid RISK samples vs 3-sample baseline.
 * - Extreme collapse: 70%+ drop in 1 valid sample vs established baseline confirms immediately.
 * - Early post-BUY guard: before 3 RISK baseline samples accumulate, uses optional entry liquidity
 *   as a fallback baseline (65%+ drop in 1 sample or 45%+ drop across 2 consecutive valid samples).
 */
object LiquidityAwareExitEngine {
  private const val COLLAPSE_DROP_PCT = 45.0
  private const val EXTREME_COLLAPSE_DROP_PCT = 70.0
  private const val EARLY_EXTREME_COLLAPSE_DROP_PCT = 65.0
  private const val REQUIRED_CONFIRMATIONS = 2

  fun assess(
    recentLiquidityUsd: List<Double>,
    currentLiquidityUsd: Double,
    fallbackBaselineUsd: Double = 0.0
  ): LiquidityCollapseAssessment {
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
      val entryBaseline = fallbackBaselineUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
      if (entryBaseline <= 0.0) {
        return LiquidityCollapseAssessment(false, 0.0, currentLiquidityUsd, "insufficient baseline history")
      }
      val earlyDropPct = ((entryBaseline - currentLiquidityUsd) / entryBaseline * 100.0).coerceAtLeast(0.0)
      val earlyConfirmations = if (latestTwoAreValid) {
        recentLiquidityUsd.takeLast(REQUIRED_CONFIRMATIONS).asReversed().takeWhile { sample ->
          ((entryBaseline - sample) / entryBaseline * 100.0) >= COLLAPSE_DROP_PCT
        }.size
      } else {
        if (earlyDropPct >= COLLAPSE_DROP_PCT) 1 else 0
      }
      val earlyCollapsed = earlyDropPct >= EARLY_EXTREME_COLLAPSE_DROP_PCT || earlyConfirmations >= REQUIRED_CONFIRMATIONS
      val earlyReason = when {
        earlyDropPct >= EARLY_EXTREME_COLLAPSE_DROP_PCT ->
          "extreme early liquidity drop " + String.format(Locale.US, "%.1f", earlyDropPct) + "% vs entry baseline"
        earlyCollapsed ->
          "confirmed early liquidity drop " + String.format(Locale.US, "%.1f", earlyDropPct) +
            "%; $earlyConfirmations/$REQUIRED_CONFIRMATIONS consecutive samples vs entry baseline"
        earlyConfirmations == 1 ->
          "suspected early liquidity drop " + String.format(Locale.US, "%.1f", earlyDropPct) +
            "%; waiting for confirmation"
        else -> "insufficient baseline history"
      }
      return LiquidityCollapseAssessment(
        collapsed = earlyCollapsed,
        dropPct = earlyDropPct,
        currentLiquidityUsd = currentLiquidityUsd,
        reason = earlyReason,
        baselineLiquidityUsd = entryBaseline,
        confirmationSamples = earlyConfirmations
      )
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
    val extremeSingleSample = dropPct >= EXTREME_COLLAPSE_DROP_PCT
    val collapsed = extremeSingleSample || confirmationSamples >= REQUIRED_CONFIRMATIONS
    val reason = when {
      extremeSingleSample -> "extreme liquidity drop " + String.format(Locale.US, "%.1f", dropPct) +
        "%; immediate 1-sample emergency exit"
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
      confirmationSamples = if (extremeSingleSample) maxOf(confirmationSamples, 1) else confirmationSamples
    )
  }
}
