package com.example.engine

import com.example.data.local.PositionEntity

data class PeakCaptureLearningProfile(
  val sampleCount: Int,
  val medianGivebackPct: Double,
  val medianCaptureEfficiencyPct: Double,
  val harvestBiasPct: Double
)

/**
 * Learns a conservative harvest adjustment from completed positions.
 *
 * This is empirical feedback, not peak prediction: it uses only completed trade
 * records and requires five samples before changing QUANT's harvest target.
 */
object PeakCaptureLearning {
  private data class Sample(
    val givebackPct: Double,
    val captureEfficiencyPct: Double
  )

  fun calibrate(closedPositions: List<PositionEntity>): PeakCaptureLearningProfile {
    val samples = closedPositions.mapNotNull { position ->
      if (position.status != "CLOSED" ||
        !position.entryMarketCapUsd.isFinite() || position.entryMarketCapUsd <= 0.0 ||
        !position.peakMarketCapUsd.isFinite() || position.peakMarketCapUsd <= position.entryMarketCapUsd ||
        position.lastSellMarketCapUsd == null || !position.lastSellMarketCapUsd.isFinite() ||
        position.lastSellMarketCapUsd <= 0.0) return@mapNotNull null

      val basis = position.originalInvestedSol.takeIf { it.isFinite() && it > 0.0 }
        ?: position.investedSol.takeIf { it.isFinite() && it > 0.0 }
        ?: return@mapNotNull null
      val realized = position.realizedPnlSol.takeIf { it.isFinite() } ?: position.pnlSol
      if (!realized.isFinite()) return@mapNotNull null
      val peakPotential = basis * (position.peakMarketCapUsd / position.entryMarketCapUsd - 1.0)
      if (!peakPotential.isFinite() || peakPotential <= 0.0) return@mapNotNull null

      val efficiency = (realized / peakPotential * 100.0).coerceIn(0.0, 100.0)
      val giveback = ((position.peakMarketCapUsd - position.lastSellMarketCapUsd) /
        position.peakMarketCapUsd * 100.0).coerceIn(0.0, 100.0)
      Sample(giveback, efficiency)
    }

    if (samples.size < MIN_SAMPLES) {
      return PeakCaptureLearningProfile(samples.size, 0.0, 0.0, 0.0)
    }

    val medianGiveback = median(samples.map { it.givebackPct })
    val medianEfficiency = median(samples.map { it.captureEfficiencyPct })
    // Only increase the cumulative harvest target when history shows material
    // giveback or poor peak capture. Bias is bounded to avoid overfitting.
    val givebackPenalty = ((medianGiveback - 15.0).coerceAtLeast(0.0) * 0.25).coerceAtMost(10.0)
    val capturePenalty = ((40.0 - medianEfficiency).coerceAtLeast(0.0) * 0.125).coerceAtMost(5.0)
    val bias = (givebackPenalty + capturePenalty).coerceIn(0.0, MAX_HARVEST_BIAS_PCT)
    return PeakCaptureLearningProfile(samples.size, medianGiveback, medianEfficiency, bias)
  }

  private fun median(values: List<Double>): Double {
    val sorted = values.filter { it.isFinite() }.sorted()
    if (sorted.isEmpty()) return 0.0
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
      (sorted[middle - 1] + sorted[middle]) / 2.0
    } else sorted[middle]
  }

  const val MIN_SAMPLES = 5
  const val MAX_HARVEST_BIAS_PCT = 15.0
}
