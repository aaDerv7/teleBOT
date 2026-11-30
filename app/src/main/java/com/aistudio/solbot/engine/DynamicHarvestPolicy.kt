package com.aistudio.solbot.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class DynamicHarvestDecision(
    val targetCumulativePct: Double,
    val alreadySoldPct: Double,
    val additionalInitialPct: Double,
    val sellFractionOfRemaining: Double,
    val remainingPctBeforeSell: Double
)

data class ProfitCaptureMetrics(
    val efficiencyPct: Double,
    val missedUpsideSol: Double,
    val peakPotentialPnlSol: Double
)

object DynamicHarvestPolicy {
    fun evaluate(
        pnlPct: Double,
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
        if (!pnlPct.isFinite() || pnlPct <= 0.0) return null
        if (!initialTokenAmount.isFinite() || initialTokenAmount <= 0.0) return null
        if (!confirmedSoldTokenAmount.isFinite() || confirmedSoldTokenAmount < 0.0) return null
        if (!remainingTokenAmount.isFinite() || remainingTokenAmount <= 0.0) return null
        if (!momentumPct.isFinite() || !volatilityPct.isFinite() || !liquidityDropPct.isFinite() || !learnedHarvestBiasPct.isFinite()) {
            return null
        }

        val tolerance = max(initialTokenAmount * 0.001, 1e-9)
        val remainingFromAmounts = max(0.0, initialTokenAmount - confirmedSoldTokenAmount)
        if (abs(remainingFromAmounts - remainingTokenAmount) > tolerance) return null

        val soldFromAmounts = ((confirmedSoldTokenAmount / initialTokenAmount) * 100.0).coerceIn(0.0, 100.0)
        if (abs(soldFromAmounts - cumulativeSoldPct.coerceIn(0.0, 100.0)) > 0.1) return null
        val soldPct = soldFromAmounts

        val profitProgress = (pnlPct * 0.08).coerceIn(0.0, 24.0)
        val momentumRisk = (-momentumPct * 0.9).coerceIn(-25.0, 35.0)
        val volatilityRisk = (volatilityPct * 0.45).coerceIn(0.0, 25.0)
        val liquidityRisk = (liquidityDropPct * 0.5).coerceIn(0.0, 30.0)
        val marketTarget = (45.0 + momentumRisk + volatilityRisk + liquidityRisk + profitProgress + learnedHarvestBiasPct.coerceIn(0.0, 15.0))
            .roundToLong()
            .toDouble()
            .coerceIn(10.0, 100.0)
        val target = max(marketTarget, max(soldPct, lastQuantSellTargetPct.coerceIn(0.0, 100.0))).coerceIn(0.0, 100.0)

        val finalTargetNeedsDustCleanup =
            lastQuantSellTargetPct >= 100.0 - 1e-9 && remainingTokenAmount > max(initialTokenAmount * 1e-8, 1e-12)
        if ((!finalTargetNeedsDustCleanup && target <= lastQuantSellTargetPct + 1e-9) || target <= soldPct + 1e-9) {
            return null
        }

        val additionalInitialPct = max(0.0, target - soldPct)
        val remainingPct = max(0.0, 100.0 - soldPct)
        if (remainingPct <= 1e-9) return null
        val fraction = (additionalInitialPct / remainingPct).coerceIn(0.0, 1.0)
        if (fraction <= 0.0) return null

        return DynamicHarvestDecision(
            targetCumulativePct = target,
            alreadySoldPct = soldPct,
            additionalInitialPct = additionalInitialPct,
            sellFractionOfRemaining = fraction,
            remainingPctBeforeSell = remainingPct
        )
    }

    fun netProfitPctAfterExitFee(
        grossPnlSol: Double,
        estimatedExitFeeSol: Double,
        originalInvestedSol: Double
    ): Double? {
        if (!grossPnlSol.isFinite() || !estimatedExitFeeSol.isFinite() || estimatedExitFeeSol < 0.0 ||
            !originalInvestedSol.isFinite() || originalInvestedSol <= 0.0
        ) {
            return null
        }
        return ((grossPnlSol - estimatedExitFeeSol) / originalInvestedSol) * 100.0
    }

    fun reconcile(
        initialTokenAmount: Double,
        previouslySoldTokenAmount: Double,
        newlySoldTokenAmount: Double
    ): Pair<Double, Double>? {
        if (!initialTokenAmount.isFinite() || initialTokenAmount <= 0.0 ||
            !previouslySoldTokenAmount.isFinite() || previouslySoldTokenAmount < 0.0 ||
            !newlySoldTokenAmount.isFinite() || newlySoldTokenAmount <= 0.0
        ) {
            return null
        }
        val tolerance = max(initialTokenAmount * 1e-8, 1e-12)
        if (newlySoldTokenAmount > initialTokenAmount - previouslySoldTokenAmount + tolerance) return null
        val sold = min(initialTokenAmount, previouslySoldTokenAmount + newlySoldTokenAmount)
        val remaining = max(0.0, initialTokenAmount - sold)
        return sold to remaining
    }
}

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
            !peakMarketCapUsd.isFinite() || peakMarketCapUsd <= 0.0
        ) {
            return null
        }
        val peakUpsidePct = max(0.0, peakMarketCapUsd / entryMarketCapUsd - 1.0)
        val peakPotential = originalInvestedSol * peakUpsidePct
        if (peakPotential <= 0.0) {
            return ProfitCaptureMetrics(0.0, 0.0, 0.0)
        }
        return ProfitCaptureMetrics(
            efficiencyPct = (cumulativeRealizedPnlSol / peakPotential) * 100.0,
            missedUpsideSol = max(0.0, peakPotential - cumulativeRealizedPnlSol),
            peakPotentialPnlSol = peakPotential
        )
    }
}
