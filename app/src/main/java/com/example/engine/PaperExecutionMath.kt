package com.example.engine

/**
 * Single source of truth for simulated PAPER sell settlement.
 *
 * Cost basis already includes the estimated BUY-side fee. The SELL-side fee
 * is deducted once from gross proceeds; net PnL is net proceeds minus the
 * allocated cost basis.
 */
data class PaperSellSettlement(
  val sellFraction: Double,
  val costBasisSoldSol: Double,
  val grossProceedsSol: Double,
  val estimatedFeeSol: Double,
  val netProceedsSol: Double,
  val netPnlSol: Double,
  val netPnlPct: Double,
  val estimatedPriceImpactPct: Double = 0.0
)

object PaperExecutionMath {
  fun settleSell(
    currentValueSol: Double,
    investedCostBasisSol: Double,
    sellFraction: Double,
    estimatedFeeSol: Double,
    estimatedPriceImpactPct: Double = 0.0
  ): PaperSellSettlement {
    val fraction = sellFraction.coerceIn(0.000001, 1.0)
    val costBasis = investedCostBasisSol.coerceAtLeast(0.0) * fraction
    val clampedImpactPct = estimatedPriceImpactPct.takeIf { it.isFinite() }?.coerceIn(0.0, 50.0) ?: 0.0
    val impactFactor = 1.0 - (clampedImpactPct / 100.0)
    val grossProceeds = (currentValueSol.coerceAtLeast(0.0) * fraction * impactFactor).coerceAtLeast(0.0)
    val fee = estimatedFeeSol.coerceAtLeast(0.0)
    val netProceeds = (grossProceeds - fee).coerceAtLeast(0.0)
    val netPnl = netProceeds - costBasis
    val netPnlPct = if (costBasis > 0.0) netPnl / costBasis * 100.0 else -100.0

    return PaperSellSettlement(
      sellFraction = fraction,
      costBasisSoldSol = costBasis,
      grossProceedsSol = grossProceeds,
      estimatedFeeSol = fee,
      netProceedsSol = netProceeds,
      netPnlSol = netPnl,
      netPnlPct = netPnlPct,
      estimatedPriceImpactPct = clampedImpactPct
    )
  }
}
