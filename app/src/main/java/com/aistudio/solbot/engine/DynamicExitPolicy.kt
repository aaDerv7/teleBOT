package com.aistudio.solbot.engine

import kotlin.math.max
import kotlin.math.min

enum class DynamicExitTrigger {
    LIQUIDITY_COLLAPSE,
    MAX_DRAWDOWN,
    STOP_LOSS,
    TRAILING_STOP,
    TAKE_PROFIT
}

data class DynamicExitPlan(
    val trigger: DynamicExitTrigger,
    val sellPercent: Int,
    val effectiveMaxDrawdownPct: Double? = null
)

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
        liquidityDropPct: Double,
        cumulativeSoldPct: Double = 0.0
    ): DynamicExitPlan? {
        if (liquidityCollapsed) {
            return DynamicExitPlan(DynamicExitTrigger.LIQUIDITY_COLLAPSE, 100)
        }

        val dynamicMaxDrawdown = dynamicMaximumDrawdownThreshold(
            maxDrawdownPct,
            volatilityPct,
            momentumPct,
            liquidityDropPct,
            cumulativeSoldPct
        )
        if (dynamicMaxDrawdown > 0.0 && drawdownFromPeakPct >= dynamicMaxDrawdown) {
            return DynamicExitPlan(DynamicExitTrigger.MAX_DRAWDOWN, 100, dynamicMaxDrawdown)
        }

        if (pnlPct <= -stopLossPct) {
            return DynamicExitPlan(DynamicExitTrigger.STOP_LOSS, 100)
        }

        val trailingThreshold = dynamicTrailingThreshold(
            trailingStopPct,
            maxDrawdownPct,
            volatilityPct,
            momentumPct
        )
        if (peakAboveEntry && drawdownFromPeakPct >= trailingThreshold) {
            return DynamicExitPlan(DynamicExitTrigger.TRAILING_STOP, 100)
        }

        if (!takeProfitAlreadyTaken && pnlPct >= takeProfitPct) {
            return DynamicExitPlan(
                DynamicExitTrigger.TAKE_PROFIT,
                dynamicTakeProfitSellPercent(
                    configuredTakeProfitSellPct,
                    momentumPct,
                    volatilityPct,
                    liquidityDropPct
                )
            )
        }
        return null
    }

    fun dynamicMaximumDrawdownThreshold(
        hardCeilingPct: Double,
        volatilityPct: Double,
        momentumPct: Double,
        liquidityDropPct: Double,
        cumulativeSoldPct: Double
    ): Double {
        if (!hardCeilingPct.isFinite() || hardCeilingPct <= 0.0) return 0.0
        val ceiling = hardCeilingPct.coerceIn(1.0, 100.0)
        val volatility = if (volatilityPct.isFinite()) volatilityPct.coerceIn(0.0, 100.0) else 0.0
        val momentum = if (momentumPct.isFinite()) momentumPct else 0.0
        val liquidityDrop = if (liquidityDropPct.isFinite()) max(0.0, liquidityDropPct) else 0.0
        val harvested = if (cumulativeSoldPct.isFinite()) cumulativeSoldPct.coerceIn(0.0, 100.0) else 0.0

        val volatilityRoom = (volatility / 100.0) * 0.10
        val momentumRoom = when {
            momentum >= 20.0 -> 0.10
            momentum >= 5.0 -> 0.05
            momentum <= -25.0 -> -0.20
            momentum <= -10.0 -> -0.05
            else -> 0.0
        }
        val liquidityPenalty = when {
            liquidityDrop >= 35.0 -> 0.35
            liquidityDrop >= 20.0 -> 0.20
            liquidityDrop >= 10.0 -> 0.10
            else -> 0.0
        }
        val realizedHarvestRoom = (harvested / 100.0) * 0.10
        val multiplier = (0.90 + volatilityRoom + momentumRoom + realizedHarvestRoom - liquidityPenalty).coerceIn(0.35, 1.0)
        return (ceiling * multiplier).coerceIn(min(1.0, ceiling), ceiling)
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
        val hardCeiling = if (maxDrawdownPct.isFinite() && maxDrawdownPct > 0.0) maxDrawdownPct else basePct
        return (max(3.0, basePct) * (1.0 + volatilityAdjustment + momentumAdjustment)).coerceIn(3.0, max(3.0, hardCeiling))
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
        return (base * momentumFactor * volatilityFactor * liquidityFactor).toInt().coerceIn(10, 100)
    }
}
