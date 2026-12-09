package com.example.engine

import kotlin.math.max
import kotlin.math.min

data class AdaptiveExecutionQuote(
  val slippagePct: Double,
  val priorityFeeSol: Double,
  val feeBudgetSol: Double,
  val executionRiskScorePct: Double = 0.0,
  val estimatedRoundTripCostSol: Double = 0.0,
  val estimatedRoundTripCostPct: Double = 0.0
)

/**
 * Dynamic execution policy replacing fixed capital tiers. Priority fee and slippage scale with
 * transaction conditions, liquidity depth, order size, and wallet balance within strict hard caps.
 */
object AdaptiveExecutionPolicy {
  const val HARD_MAX_SLIPPAGE_PCT = 25.0
  const val HARD_MAX_PRIORITY_FEE_SOL = 0.002
  const val BASE_TX_FEE_PER_SIDE_SOL = 0.00001

  fun quote(
    configuredSlippagePct: Double,
    configuredPriorityFeeSol: Double,
    orderSizeSol: Double,
    liquidityUsd: Double?,
    volatilityPct: Double = 0.0,
    urgency: Double = 0.0,
    networkCongestion: Double = 0.0,
    maxPriorityFeeSharePct: Double = 0.20,
    walletBalanceSol: Double? = null,
    maxSlippagePct: Double = HARD_MAX_SLIPPAGE_PCT,
    maxPriorityFeeSol: Double = HARD_MAX_PRIORITY_FEE_SOL
  ): AdaptiveExecutionQuote {
    require(orderSizeSol.isFinite() && orderSizeSol >= 0.0)
    val hardMaxSlip = maxSlippagePct.takeIf { it.isFinite() }?.coerceIn(1.0, HARD_MAX_SLIPPAGE_PCT) ?: HARD_MAX_SLIPPAGE_PCT
    val baseSlip = configuredSlippagePct.takeIf { it.isFinite() }?.coerceIn(1.0, hardMaxSlip) ?: min(15.0, hardMaxSlip)
    val safeLiq = liquidityUsd?.takeIf { it.isFinite() && it > 0.0 }
    val liquidityAdjustment = when {
      safeLiq == null -> 3.0
      safeLiq < 10_000.0 -> 4.0
      safeLiq < 50_000.0 -> 2.0
      safeLiq < 250_000.0 -> 0.0
      else -> -2.0
    }
    val safeVol = volatilityPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val volatilityAdjustment = (safeVol * 0.35).coerceIn(0.0, 5.0)
    val urgencyValue = (urgency.takeIf { it.isFinite() } ?: 0.0).coerceIn(0.0, 1.0)
    val congestionValue = (networkCongestion.takeIf { it.isFinite() } ?: 0.0).coerceIn(0.0, 1.0)
    val urgencyAdjustment = urgencyValue * 2.0 + congestionValue * 1.5
    val slippage = (baseSlip + liquidityAdjustment + volatilityAdjustment + urgencyAdjustment).coerceIn(1.0, hardMaxSlip)

    val basePriority = configuredPriorityFeeSol.takeIf { it.isFinite() }?.coerceAtLeast(0.000001) ?: 0.000001
    val liqPriorityScale = when {
      safeLiq == null || safeLiq < 10_000.0 -> 0.85
      safeLiq < 50_000.0 -> 1.0
      else -> 1.1
    }
    val multiplier = (1.0 + urgencyValue * 1.5 + congestionValue * 1.5 + safeVol.coerceAtMost(10.0) * 0.05) * liqPriorityScale
    val orderCap = orderSizeSol * maxPriorityFeeSharePct.coerceIn(0.01, 1.0) / 100.0
    val balanceCap = walletBalanceSol?.takeIf { it.isFinite() && it > 0.0 }?.let { it * 0.005 } ?: Double.POSITIVE_INFINITY
    val hardFeeCap = min(maxPriorityFeeSol.takeIf { it.isFinite() && it > 0.0 } ?: HARD_MAX_PRIORITY_FEE_SOL, balanceCap)
    val priorityFee = min(min(basePriority * multiplier, max(0.000001, orderCap)), max(0.000001, hardFeeCap))

    val liquidityRisk = when {
      safeLiq == null -> 0.45
      safeLiq < 1_000.0 -> 0.40
      safeLiq < 10_000.0 -> 0.25
      safeLiq < 50_000.0 -> 0.14
      safeLiq < 250_000.0 -> 0.07
      else -> 0.03
    }
    val volatilityRisk = (safeVol / 100.0).coerceIn(0.0, 0.25)
    val congestionRisk = congestionValue * 0.20
    val urgencyRisk = urgencyValue * 0.08
    val executionRiskScorePct = ((liquidityRisk + volatilityRisk + congestionRisk + urgencyRisk) * 100.0).coerceIn(0.0, 95.0)

    val feePerSideSol = priorityFee + BASE_TX_FEE_PER_SIDE_SOL
    // Round-trip network/priority + 2x 1% PumpPortal DEX protocol fee + conservative realized slippage drag
    val slippageDragFraction = (slippage / 100.0) * 0.15
    val roundTripProtocolAndImpactSol = orderSizeSol * (0.02 + slippageDragFraction)
    val roundTripCostSol = roundTripProtocolAndImpactSol + (feePerSideSol * 2.0)
    val roundTripCostPct = if (orderSizeSol > 0.0) (roundTripCostSol / orderSizeSol * 100.0).coerceIn(0.0, 99.0) else 0.0

    return AdaptiveExecutionQuote(
      slippagePct = slippage,
      priorityFeeSol = priorityFee,
      feeBudgetSol = feePerSideSol,
      executionRiskScorePct = executionRiskScorePct,
      estimatedRoundTripCostSol = roundTripCostSol,
      estimatedRoundTripCostPct = roundTripCostPct
    )
  }
}

