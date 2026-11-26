package com.example.engine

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
    lastQuantSellTargetPct: Double
  ): DynamicHarvestDecision? {
    if (!pnlPct.isFinite() || !takeProfitPct.isFinite() || takeProfitPct <= 0.0 || pnlPct < takeProfitPct) return null
    if (!initialTokenAmount.isFinite() || initialTokenAmount <= 0.0) return null
    if (!confirmedSoldTokenAmount.isFinite() || confirmedSoldTokenAmount < 0.0) return null
    if (!remainingTokenAmount.isFinite() || remainingTokenAmount <= 0.0) return null
    if (!momentumPct.isFinite() || !volatilityPct.isFinite() || !liquidityDropPct.isFinite()) return null

    val soldFromAmounts = (confirmedSoldTokenAmount / initialTokenAmount * 100.0).coerceIn(0.0, 100.0)
    val soldPct = maxOf(soldFromAmounts, cumulativeSoldPct.coerceIn(0.0, 100.0))
    val targetFromMarket = when {
      liquidityDropPct >= 25.0 -> 100.0
      momentumPct <= -15.0 -> 90.0
      momentumPct <= -5.0 -> 75.0
      momentumPct >= 20.0 && volatilityPct < 25.0 -> 25.0
      momentumPct >= 8.0 && volatilityPct < 40.0 -> 40.0
      momentumPct >= 0.0 -> 55.0
      else -> 75.0
    }
    val profitMultiple = pnlPct / takeProfitPct
    val profitAdjustedTarget = when {
      profitMultiple >= 3.0 -> maxOf(targetFromMarket, 85.0)
      profitMultiple >= 2.0 -> maxOf(targetFromMarket, 70.0)
      else -> targetFromMarket
    }
    val target = maxOf(
      profitAdjustedTarget,
      soldPct,
      lastQuantSellTargetPct.coerceIn(0.0, 100.0)
    ).coerceIn(0.0, 100.0)

    // A previously selected target is immutable for this position unless QUANT raises it.
    if (target <= lastQuantSellTargetPct + 1e-9 || target <= soldPct + 1e-9) return null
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
