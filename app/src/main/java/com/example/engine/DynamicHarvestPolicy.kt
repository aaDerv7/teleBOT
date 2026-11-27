package com.example.engine

import kotlin.math.roundToInt

/**
 * Converts market conditions into a monotonic cumulative sell target.
 * Percentages always reference the original token quantity, never the remainder.
 */
data class DynamicHarvestDecision(
  val targetCumulativePct: Double,
  val alreadySoldPct: Double,
  val additionalInitialPct: Double,
  val sellFractionOfRemaining: Double,
  val remainingPctBeforeSell: Double
)

object DynamicHarvestPolicy {
  fun evaluate(
    pnlPct: Double,
    takeProfitPct: Double,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityDropPct: Double,
    initialTokenAmount: Double,
    confirmedSoldTokenAmount: Double,
    remainingTokenAmount: Double,
    cumulativeSoldPct: Double,
    lastQuantSellTargetPct: Double,
    learnedHarvestBiasPct: Double = 0.0
  ): DynamicHarvestDecision? {
    if (!pnlPct.isFinite() || !takeProfitPct.isFinite() || takeProfitPct <= 0.0 || pnlPct < takeProfitPct) return null
    if (!initialTokenAmount.isFinite() || initialTokenAmount <= 0.0) return null
    if (!confirmedSoldTokenAmount.isFinite() || confirmedSoldTokenAmount < 0.0) return null
    if (!remainingTokenAmount.isFinite() || remainingTokenAmount <= 0.0) return null
    if (!momentumPct.isFinite() || !volatilityPct.isFinite() || !liquidityDropPct.isFinite() ||
      !learnedHarvestBiasPct.isFinite()) return null

    val tolerance = maxOf(initialTokenAmount * 0.001, 1e-9)
    val remainingFromAmounts = (initialTokenAmount - confirmedSoldTokenAmount).coerceAtLeast(0.0)
    if (kotlin.math.abs(remainingFromAmounts - remainingTokenAmount) > tolerance) return null
    val soldFromAmounts = (confirmedSoldTokenAmount / initialTokenAmount * 100.0).coerceIn(0.0, 100.0)
    if (kotlin.math.abs(soldFromAmounts - cumulativeSoldPct.coerceIn(0.0, 100.0)) > 0.1) return null
    val soldPct = soldFromAmounts
    val profitMultiple = pnlPct / takeProfitPct
    // Continuous target: strong positive momentum lowers the harvest target;
    // weakening momentum, volatility, liquidity deterioration and extended profit raise it.
    val momentumRisk = (-momentumPct * 0.9).coerceIn(-25.0, 35.0)
    val volatilityRisk = (volatilityPct * 0.45).coerceIn(0.0, 25.0)
    val liquidityRisk = (liquidityDropPct * 0.5).coerceIn(0.0, 30.0)
    val profitProgress = ((profitMultiple - 1.0).coerceAtLeast(0.0) * 8.0).coerceAtMost(24.0)
    // Historical peak-capture feedback only increases protection; it never overrides
    // current market evidence or reduces the cumulative target already selected.
    val marketTarget = (45.0 + momentumRisk + volatilityRisk + liquidityRisk + profitProgress +
      learnedHarvestBiasPct.coerceIn(0.0, 15.0))
      .roundToInt().toDouble().coerceIn(10.0, 100.0)
    val target = maxOf(
      marketTarget,
      soldPct,
      lastQuantSellTargetPct.coerceIn(0.0, 100.0)
    ).coerceIn(0.0, 100.0)

    // A previously selected target is immutable for this position unless QUANT raises it.
    val finalTargetNeedsDustCleanup = lastQuantSellTargetPct >= 100.0 - 1e-9 &&
      remainingTokenAmount > maxOf(initialTokenAmount * 1e-8, 1e-12)
    if ((!finalTargetNeedsDustCleanup && target <= lastQuantSellTargetPct + 1e-9) || target <= soldPct + 1e-9) return null
    val additionalInitialPct = (target - soldPct).coerceAtLeast(0.0)
    val remainingPct = (100.0 - soldPct).coerceAtLeast(0.0)
    if (remainingPct <= 1e-9) return null
    val fraction = (additionalInitialPct / remainingPct).coerceIn(0.0, 1.0)
    if (fraction <= 0.0) return null
    return DynamicHarvestDecision(target, soldPct, additionalInitialPct, fraction, remainingPct)
  }

  fun reconcile(
    initialTokenAmount: Double,
    previouslySoldTokenAmount: Double,
    newlySoldTokenAmount: Double
  ): Pair<Double, Double>? {
    if (!initialTokenAmount.isFinite() || initialTokenAmount <= 0.0 ||
      !previouslySoldTokenAmount.isFinite() || previouslySoldTokenAmount < 0.0 ||
      !newlySoldTokenAmount.isFinite() || newlySoldTokenAmount <= 0.0) return null
    val tolerance = maxOf(initialTokenAmount * 1e-8, 1e-12)
    if (newlySoldTokenAmount > initialTokenAmount - previouslySoldTokenAmount + tolerance) return null
    val sold = (previouslySoldTokenAmount + newlySoldTokenAmount).coerceAtMost(initialTokenAmount)
    val remaining = (initialTokenAmount - sold).coerceAtLeast(0.0)
    return sold to remaining
  }
}


data class ProfitCaptureMetrics(
  val efficiencyPct: Double,
  val missedUpsideSol: Double,
  val peakPotentialPnlSol: Double
)

/**
 * MC-based upside estimate. This is a diagnostic proxy, not a guaranteed executable quote.
 * It assumes market-cap return approximates token-price return over the position lifecycle.
 */
object ProfitCaptureAnalytics {
  fun calculate(
    originalInvestedSol: Double,
    cumulativeRealizedPnlSol: Double,
    entryMarketCapUsd: Double,
    peakMarketCapUsd: Double
  ): ProfitCaptureMetrics? {
    if (!originalInvestedSol.isFinite() || originalInvestedSol <= 0.0 ||
      !cumulativeRealizedPnlSol.isFinite() ||
      !entryMarketCapUsd.isFinite() || entryMarketCapUsd <= 0.0 ||
      !peakMarketCapUsd.isFinite() || peakMarketCapUsd <= 0.0) return null
    val peakUpsidePct = (peakMarketCapUsd / entryMarketCapUsd - 1.0).coerceAtLeast(0.0)
    val peakPotential = originalInvestedSol * peakUpsidePct
    if (peakPotential <= 0.0) return ProfitCaptureMetrics(0.0, 0.0, 0.0)
    return ProfitCaptureMetrics(
      efficiencyPct = cumulativeRealizedPnlSol / peakPotential * 100.0,
      missedUpsideSol = (peakPotential - cumulativeRealizedPnlSol).coerceAtLeast(0.0),
      peakPotentialPnlSol = peakPotential
    )
  }
}
