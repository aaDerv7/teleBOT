package com.aistudio.solbot.engine

import com.aistudio.solbot.model.PositionEntity
import com.aistudio.solbot.model.PositionStatus
import kotlin.math.max
import kotlin.math.min

data class PaperSellSettlement(
    val sellFraction: Double,
    val costBasisSoldSol: Double,
    val grossProceedsSol: Double,
    val estimatedFeeSol: Double,
    val netProceedsSol: Double,
    val netPnlSol: Double,
    val netPnlPct: Double
)

object PaperExecutionMath {
    fun settleSell(
        currentValueSol: Double,
        investedCostBasisSol: Double,
        sellFraction: Double,
        estimatedFeeSol: Double
    ): PaperSellSettlement {
        val fraction = sellFraction.coerceIn(0.05, 1.0)
        val costBasis = max(0.0, investedCostBasisSol) * fraction
        val grossProceeds = max(0.0, currentValueSol) * fraction
        val fee = max(0.0, estimatedFeeSol)
        val netProceeds = max(0.0, grossProceeds - fee)
        val netPnl = netProceeds - costBasis
        val netPnlPct = if (costBasis > 0.0) (netPnl / costBasis) * 100.0 else -100.0
        return PaperSellSettlement(fraction, costBasis, grossProceeds, fee, netProceeds, netPnl, netPnlPct)
    }
}

object PositionPnlMath {
    fun percent(totalPnlSol: Double, originalInvestedSol: Double): Double {
        if (!totalPnlSol.isFinite() || !originalInvestedSol.isFinite() || originalInvestedSol <= 0.0) {
            return 0.0
        }
        return (totalPnlSol / originalInvestedSol) * 100.0
    }
}

data class PeakCaptureLearningProfile(
    val sampleCount: Int,
    val medianGivebackPct: Double,
    val medianCaptureEfficiencyPct: Double,
    val harvestBiasPct: Double
)

object PeakCaptureLearning {
    private const val MIN_SAMPLES = 5
    private const val MAX_HARVEST_BIAS_PCT = 15.0

    private fun median(values: List<Double>): Double {
        val sorted = values.filter { it.isFinite() }.sorted()
        if (sorted.isEmpty()) return 0.0
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0 else sorted[middle]
    }

    fun calibrate(closedPositions: List<PositionEntity>): PeakCaptureLearningProfile {
        val givebacks = mutableListOf<Double>()
        val efficiencies = mutableListOf<Double>()

        for (position in closedPositions) {
            if (position.status != PositionStatus.CLOSED ||
                !position.entryMarketCapUsd.isFinite() || position.entryMarketCapUsd <= 0.0 ||
                !position.peakMarketCapUsd.isFinite() || position.peakMarketCapUsd <= position.entryMarketCapUsd ||
                position.lastSellMarketCapUsd == null || !position.lastSellMarketCapUsd.isFinite() ||
                position.lastSellMarketCapUsd <= 0.0
            ) {
                continue
            }

            val basis = when {
                position.originalInvestedSol.isFinite() && position.originalInvestedSol > 0.0 -> position.originalInvestedSol
                position.investedSol.isFinite() && position.investedSol > 0.0 -> position.investedSol
                else -> null
            } ?: continue

            val realized = if (position.realizedPnlSol.isFinite()) position.realizedPnlSol else position.pnlSol
            if (!realized.isFinite()) continue

            val peakPotential = basis * (position.peakMarketCapUsd / position.entryMarketCapUsd - 1.0)
            if (!peakPotential.isFinite() || peakPotential <= 0.0) continue

            efficiencies.add(((realized / peakPotential) * 100.0).coerceIn(0.0, 100.0))
            givebacks.add((((position.peakMarketCapUsd - position.lastSellMarketCapUsd) / position.peakMarketCapUsd) * 100.0).coerceIn(0.0, 100.0))
        }

        if (givebacks.size < MIN_SAMPLES) {
            return PeakCaptureLearningProfile(givebacks.size, 0.0, 0.0, 0.0)
        }

        val medianGiveback = median(givebacks)
        val medianEfficiency = median(efficiencies)
        val givebackPenalty = min(10.0, max(0.0, medianGiveback - 15.0) * 0.25)
        val capturePenalty = min(5.0, max(0.0, 40.0 - medianEfficiency) * 0.125)
        val bias = (givebackPenalty + capturePenalty).coerceIn(0.0, MAX_HARVEST_BIAS_PCT)

        return PeakCaptureLearningProfile(givebacks.size, medianGiveback, medianEfficiency, bias)
    }
}
