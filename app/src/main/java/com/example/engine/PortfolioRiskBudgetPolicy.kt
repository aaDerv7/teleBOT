package com.example.engine

import com.example.data.local.PositionEntity

internal data class PortfolioRiskBudgetBreakdown(
  val totalCapSol: Double,
  val usedRiskSol: Double,
  val remainingRiskSol: Double
)

/**
 * Portfolio risk is based on each position's current remaining cost basis.
 *
 * TradingRepository reduces investedSol/principalSol only after a SELL is settled.
 * Therefore confirmed partial harvests free risk capacity, while OPEN and PENDING_SELL
 * positions continue to reserve risk against their still-unsettled exposure.
 */
internal object PortfolioRiskBudgetPolicy {
  fun calculate(
    activePositions: List<PositionEntity>,
    portfolioEquitySol: Double,
    effectiveMaxPositions: Int,
    riskPerTradePct: Double,
    stopLossPct: Double,
    estimatedSideFeeSol: (PositionEntity) -> Double
  ): PortfolioRiskBudgetBreakdown {
    if (!portfolioEquitySol.isFinite() || portfolioEquitySol <= 0.0) {
      return PortfolioRiskBudgetBreakdown(0.0, 0.0, 0.0)
    }

    val stopFraction = (stopLossPct / 100.0).coerceIn(0.01, 1.0)
    val totalPortfolioCapPct = minOf(
      riskPerTradePct.coerceIn(0.1, 10.0) * effectiveMaxPositions.coerceIn(1, 20),
      15.0
    )
    val totalCapSol = portfolioEquitySol * (totalPortfolioCapPct / 100.0)
    val usedRiskSol = activePositions.sumOf { position ->
      val remainingCostBasisSol = position.investedSol
        .takeIf { it.isFinite() && it >= 0.0 }
        ?: Double.POSITIVE_INFINITY
      val feeSol = estimatedSideFeeSol(position)
        .takeIf { it.isFinite() && it >= 0.0 }
        ?: Double.POSITIVE_INFINITY
      (remainingCostBasisSol * stopFraction + feeSol).coerceAtLeast(0.0)
    }
    val remainingRiskSol = (totalCapSol - usedRiskSol)
      .takeIf { it.isFinite() && it > 0.0 }
      ?: 0.0

    return PortfolioRiskBudgetBreakdown(
      totalCapSol = totalCapSol,
      usedRiskSol = usedRiskSol,
      remainingRiskSol = remainingRiskSol
    )
  }
}
