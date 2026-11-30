package com.aistudio.solbot.engine

import kotlin.math.max
import kotlin.math.min

data class AdaptiveExecutionQuote(
    val slippagePct: Double,
    val priorityFeeSol: Double,
    val feeBudgetSol: Double,
    val executionRiskScorePct: Double
)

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
        val safeOrder = if (orderSizeSol.isFinite() && orderSizeSol >= 0.0) orderSizeSol else 0.0
        val baseSlip = if (configuredSlippagePct.isFinite()) configuredSlippagePct.coerceIn(1.0, 25.0) else 15.0

        val liquidityAdjustment = when {
            liquidityUsd == null || !liquidityUsd.isFinite() || liquidityUsd <= 0.0 -> 3.0
            liquidityUsd < 10_000.0 -> 4.0
            liquidityUsd < 50_000.0 -> 2.0
            liquidityUsd < 250_000.0 -> 0.0
            else -> -2.0
        }

        val safeVol = if (volatilityPct.isFinite() && volatilityPct > 0.0) volatilityPct else 0.0
        val volatilityAdjustment = (safeVol * 0.35).coerceIn(0.0, 5.0)
        val urgencyValue = (if (urgency.isFinite()) urgency else 0.0).coerceIn(0.0, 1.0)
        val congestionValue = (if (networkCongestion.isFinite()) networkCongestion else 0.0).coerceIn(0.0, 1.0)
        val urgencyAdjustment = urgencyValue * 2.0
        val slippage = (baseSlip + liquidityAdjustment + volatilityAdjustment + urgencyAdjustment).coerceIn(1.0, 25.0)

        val basePriority = if (configuredPriorityFeeSol.isFinite()) max(0.000001, configuredPriorityFeeSol) else 0.000001
        val multiplier = 1.0 + urgencyValue * 1.5 + congestionValue * 1.5 + min(10.0, safeVol) * 0.05
        val orderCap = safeOrder * maxPriorityFeeSharePct.coerceIn(0.01, 1.0) / 100.0
        val priorityFee = min(basePriority * multiplier, max(0.000001, orderCap))

        val liquidityRisk = when {
            liquidityUsd == null || !liquidityUsd.isFinite() || liquidityUsd <= 0.0 -> 0.45
            liquidityUsd < 1_000.0 -> 0.40
            liquidityUsd < 10_000.0 -> 0.25
            liquidityUsd < 50_000.0 -> 0.14
            liquidityUsd < 250_000.0 -> 0.07
            else -> 0.03
        }
        val volatilityRisk = (safeVol / 100.0).coerceIn(0.0, 0.25)
        val congestionRisk = congestionValue * 0.20
        val urgencyRisk = urgencyValue * 0.08
        val executionRiskScorePct = ((liquidityRisk + volatilityRisk + congestionRisk + urgencyRisk) * 100.0).coerceIn(0.0, 95.0)

        return AdaptiveExecutionQuote(
            slippagePct = slippage,
            priorityFeeSol = priorityFee,
            feeBudgetSol = priorityFee + 0.00001,
            executionRiskScorePct = executionRiskScorePct
        )
    }
}
