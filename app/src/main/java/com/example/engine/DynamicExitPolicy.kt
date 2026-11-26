package com.example.engine

enum class DynamicExitTrigger {
  LIQUIDITY_COLLAPSE,
  MAX_DRAWDOWN,
  STOP_LOSS,
  TRAILING_STOP,
  TAKE_PROFIT
}

data class DynamicExitPlan(
  val trigger: DynamicExitTrigger,
  val sellPercent: Int
)

/**
 * Deterministic exit arbitration. Emergency and capital-protection exits always
 * close the remaining position; only a first take-profit event may be partial.
 */
object DynamicExitPolicy {
  fun evaluate(
    pnlPct: Double,
    drawdownFromPeakPct: Double,
    peakAboveEntry: Boolean,
    liquidityCollapsed: Boolean,
    stopLossPct: Double,
    maxDrawdownPct: Double,
    trailingStopPct: Double,
    takeProfitPct: Double,
    takeProfitAlreadyTaken: Boolean,
    configuredTakeProfitSellPct: Double,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityDropPct: Double
  ): DynamicExitPlan? {
    if (liquidityCollapsed) return DynamicExitPlan(DynamicExitTrigger.LIQUIDITY_COLLAPSE, 100)
    if (maxDrawdownPct > 0.0 && drawdownFromPeakPct >= maxDrawdownPct) {
      return DynamicExitPlan(DynamicExitTrigger.MAX_DRAWDOWN, 100)
    }
    if (pnlPct <= -stopLossPct) return DynamicExitPlan(DynamicExitTrigger.STOP_LOSS, 100)

    val trailingThreshold = dynamicTrailingThreshold(
      trailingStopPct, maxDrawdownPct, volatilityPct, momentumPct
    )
    if (peakAboveEntry && drawdownFromPeakPct >= trailingThreshold) {
      return DynamicExitPlan(DynamicExitTrigger.TRAILING_STOP, 100)
    }
    if (!takeProfitAlreadyTaken && pnlPct >= takeProfitPct) {
      return DynamicExitPlan(
        DynamicExitTrigger.TAKE_PROFIT,
        dynamicTakeProfitSellPercent(
          configuredTakeProfitSellPct, momentumPct, volatilityPct, liquidityDropPct
        )
      )
    }
    return null
  }

  fun dynamicTrailingThreshold(
    basePct: Double,
    maxDrawdownPct: Double,
    volatilityPct: Double,
    momentumPct: Double
  ): Double {
    val volatilityAdjustment = (volatilityPct.coerceIn(0.0, 100.0) / 100.0) * 0.35
    val momentumAdjustment = when {
      momentumPct >= 20.0 -> 0.15
      momentumPct <= -10.0 -> -0.20
      else -> 0.0
    }
    val hardCeiling = maxDrawdownPct.takeIf { it.isFinite() && it > 0.0 } ?: basePct
    return (basePct.coerceAtLeast(3.0) * (1.0 + volatilityAdjustment + momentumAdjustment))
      .coerceIn(3.0, hardCeiling.coerceAtLeast(3.0))
  }

  fun dynamicTakeProfitSellPercent(
    configuredPct: Double,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityDropPct: Double
  ): Int {
    val base = configuredPct.coerceIn(10.0, 100.0)
    val momentumFactor = when {
      momentumPct >= 20.0 -> 0.65
      momentumPct >= 5.0 -> 0.80
      momentumPct <= -10.0 -> 1.25
      else -> 1.0
    }
    val volatilityFactor = when {
      volatilityPct >= 50.0 -> 1.15
      volatilityPct >= 25.0 -> 1.05
      else -> 1.0
    }
    val liquidityFactor = if (liquidityDropPct >= 20.0) 1.25 else 1.0
    return (base * momentumFactor * volatilityFactor * liquidityFactor)
      .toInt().coerceIn(10, 100)
  }
}
