package com.example.engine

import kotlin.math.max
import kotlin.math.min

data class AdaptiveExecutionQuote(
  val slippagePct: Double,
  val priorityFeeSol: Double,
  val feeBudgetSol: Double,
  val estimatedFailureRiskPct: Double = 0.0
)

/** Independent BUY/SELL execution policy. Slippage never exceeds 25%; fee budget scales with order size. */
object AdaptiveExecutionPolicy {
  fun quote(
    configuredSlippagePct: Double,
    configuredPriorityFeeSol: Double,
    orderSizeSol: Double,
    liquidityUsd: Double?,
    volatilityPct: Double = 0.0,
    urgency: Double = 0.0,
    networkCongestion: Double = 0.0,
    maxPriorityFeeSharePct: Double = 0.20
  ): AdaptiveExecutionQuote {
    require(orderSizeSol.isFinite() && orderSizeSol >= 0.0)
    val baseSlip = configuredSlippagePct.takeIf { it.isFinite() }?.coerceIn(1.0, 25.0) ?: 15.0
    val liquidityAdjustment = when {
      liquidityUsd == null || !liquidityUsd.isFinite() || liquidityUsd <= 0.0 -> 3.0
      liquidityUsd < 10_000.0 -> 4.0
      liquidityUsd < 50_000.0 -> 2.0
      liquidityUsd < 250_000.0 -> 0.0
      else -> -2.0
    }
    val volatilityAdjustment = (volatilityPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0)
      .times(0.35).coerceIn(0.0, 5.0)
    val urgencyValue = (urgency.takeIf { it.isFinite() } ?: 0.0).coerceIn(0.0, 1.0)
    val congestionValue = (networkCongestion.takeIf { it.isFinite() } ?: 0.0).coerceIn(0.0, 1.0)
    val urgencyAdjustment = urgencyValue * 2.0
    val slippage = (baseSlip + liquidityAdjustment + volatilityAdjustment + urgencyAdjustment).coerceIn(1.0, 25.0)

    val basePriority = configuredPriorityFeeSol.takeIf { it.isFinite() }?.coerceAtLeast(0.000001) ?: 0.000001
    val multiplier = 1.0 + urgencyValue * 1.5 + congestionValue * 1.5 +
      (volatilityPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0).coerceAtMost(10.0) * 0.05
    val orderCap = orderSizeSol * maxPriorityFeeSharePct.coerceIn(0.01, 1.0) / 100.0
    val priorityFee = min(basePriority * multiplier, max(0.000001, orderCap))
    val liquidityRisk = when {
      liquidityUsd == null || !liquidityUsd.isFinite() || liquidityUsd <= 0.0 -> 0.45
      liquidityUsd < 1_000.0 -> 0.40
      liquidityUsd < 10_000.0 -> 0.25
      liquidityUsd < 50_000.0 -> 0.14
      liquidityUsd < 250_000.0 -> 0.07
      else -> 0.03
    }
    val volatilityRisk = ((volatilityPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0) / 100.0).coerceIn(0.0, 0.25)
    val congestionRisk = congestionValue * 0.20
    val urgencyRisk = urgencyValue * 0.08
    val estimatedFailureRiskPct = ((liquidityRisk + volatilityRisk + congestionRisk + urgencyRisk) * 100.0).coerceIn(0.0, 95.0)
    return AdaptiveExecutionQuote(slippage, priorityFee, priorityFee + 0.00001, estimatedFailureRiskPct)
  }
}
