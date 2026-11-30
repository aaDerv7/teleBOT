package com.aistudio.solbot.engine

import kotlin.math.max
import kotlin.math.min

data class AdaptiveRiskDecision(
    val multiplier: Double,
    val riskBudgetSol: Double,
    val riskSizedSol: Double,
    val legacyShadowSizeSol: Double
)

data class LiquidityCollapseAssessment(
    val collapsed: Boolean,
    val dropPct: Double,
    val currentLiquidityUsd: Double,
    val reason: String
)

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
        val spendable = max(0.0, spendableSol)
        val riskPct = riskPerTradePct.coerceIn(0.1, 10.0) / 100.0
        val stopFraction = (stopLossPct / 100.0).coerceIn(0.01, 1.0)
        val volatilityPenalty = ((max(0.0, volatilityPct) / 100.0) * 1.5).coerceIn(0.0, 0.35)
        val liquidityPenalty = ((max(0.0, -liquidityChangePct) / 100.0) * 0.75).coerceIn(0.0, 0.45)
        val probabilityPenalty = if (probabilityProfit != null) {
            (max(0.0, 0.55 - probabilityProfit) * 0.8).coerceIn(0.0, 0.20)
        } else 0.0

        val multiplier = (1.0 - volatilityPenalty - liquidityPenalty - probabilityPenalty).coerceIn(0.35, 1.0)
        val adaptiveBudget = spendable * riskPct * multiplier
        val adaptiveSize = adaptiveBudget / stopFraction
        val legacySize = (max(0.0, walletBalanceSol) * riskPct) / stopFraction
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
        val liquidityCapacitySol = ((oneSideReserveUsd * impact) / (1.0 - impact)) / solPriceUsd
        return max(0.0, min(hardCeilingSol, liquidityCapacitySol))
    }
}

object LiquidityAwareExitEngine {
    fun assess(recentLiquidityUsd: List<Double>, currentLiquidityUsd: Double): LiquidityCollapseAssessment {
        val valid = recentLiquidityUsd.filter { it.isFinite() && it > 0.0 }
        if (currentLiquidityUsd <= 0.0 || valid.size < 3) {
            return LiquidityCollapseAssessment(false, 0.0, currentLiquidityUsd, "insufficient liquidity history")
        }
        val withoutLast = valid.dropLast(1)
        val prior = if (withoutLast.size > 3) withoutLast.takeLast(3) else withoutLast
        val priorAvg = if (prior.isNotEmpty()) prior.average() else 0.0
        val baseline = if (priorAvg > 0.0) priorAvg else valid.average()
        val dropPct = max(0.0, ((baseline - currentLiquidityUsd) / baseline) * 100.0)
        val collapsed = dropPct >= 45.0
        val reason = if (collapsed) {
            "liquidity dropped ${"%.1f".format(dropPct)}% from recent baseline"
        } else {
            "liquidity within normal band"
        }
        return LiquidityCollapseAssessment(collapsed, dropPct, currentLiquidityUsd, reason)
    }
}
