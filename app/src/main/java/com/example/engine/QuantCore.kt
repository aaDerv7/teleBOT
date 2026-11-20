package com.example.engine

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/** Lightweight on-device quant primitives. No network calls and no model-training dependency. */
data class MarketTick(
  val timestampMillis: Long,
  val price: Double,
  val liquidityUsd: Double,
  val buyVolumeUsd: Double,
  val sellVolumeUsd: Double,
  val buyCount: Int = 0,
  val sellCount: Int = 0
)

enum class MarketRegime { BULLISH_MOMENTUM, BEARISH_MOMENTUM, HIGH_VOLATILITY, SIDEWAYS, INSUFFICIENT_DATA }

data class MarketFeatures(
  val sampleCount: Int,
  val ageMillis: Long,
  val momentumPct: Double,
  val buyPressurePct: Double?,
  val liquidityChangePct: Double,
  val volatilityPct: Double,
  val tradeCount: Int,
  val regime: MarketRegime
)

object MarketIntelligenceEngine {
  fun analyze(ticks: List<MarketTick>): MarketFeatures {
    val valid = ticks.filter {
      it.timestampMillis > 0 && it.price.isFinite() && it.price > 0.0 &&
        it.liquidityUsd.isFinite() && it.liquidityUsd >= 0.0 &&
        it.buyVolumeUsd.isFinite() && it.buyVolumeUsd >= 0.0 &&
        it.sellVolumeUsd.isFinite() && it.sellVolumeUsd >= 0.0
    }.sortedBy { it.timestampMillis }
    if (valid.size < 2) return MarketFeatures(
      valid.size, 0L, 0.0, null, 0.0, 0.0, valid.sumOf { it.buyCount + it.sellCount },
      MarketRegime.INSUFFICIENT_DATA
    )
    val first = valid.first()
    val last = valid.last()
    val totalBuy = valid.sumOf { it.buyVolumeUsd }
    val totalSell = valid.sumOf { it.sellVolumeUsd }
    val totalFlow = totalBuy + totalSell
    val buyPressure = if (totalFlow > 0.0) totalBuy / totalFlow * 100.0 else null
    val returns = valid.zipWithNext { a, b -> ln(b.price / a.price) * 100.0 }
    val mean = returns.average()
    val volatility = if (returns.size > 1) {
      sqrt(returns.sumOf { (it - mean) * (it - mean) } / (returns.size - 1))
    } else abs(returns.firstOrNull() ?: 0.0)
    val momentum = (last.price / first.price - 1.0) * 100.0
    val liquidityChange = if (first.liquidityUsd > 0.0) {
      (last.liquidityUsd / first.liquidityUsd - 1.0) * 100.0
    } else 0.0
    val regime = when {
      valid.size < 4 -> MarketRegime.INSUFFICIENT_DATA
      volatility >= 8.0 -> MarketRegime.HIGH_VOLATILITY
      momentum >= 1.5 && (buyPressure == null || buyPressure >= 55.0) -> MarketRegime.BULLISH_MOMENTUM
      momentum <= -1.5 && (buyPressure == null || buyPressure <= 45.0) -> MarketRegime.BEARISH_MOMENTUM
      else -> MarketRegime.SIDEWAYS
    }
    return MarketFeatures(
      valid.size, (last.timestampMillis - first.timestampMillis).coerceAtLeast(0L),
      momentum, buyPressure, liquidityChange, volatility,
      valid.sumOf { it.buyCount + it.sellCount }, regime
    )
  }
}

/** Empirical probability from resolved outcomes; confidence is sample support, not win probability. */
data class ProbabilityEstimate(
  val probabilityProfit: Double,
  val probabilityLoss: Double,
  val probabilityOther: Double,
  val confidence: Double,
  val expectedNetReturnPct: Double
)

data class ProbabilityCalibration(
  val sampleCount: Int,
  val brierScore: Double,
  val calibrationBias: Double
)

object ProbabilityEngine {
  fun calibrate(outcomes: List<Pair<Double, Boolean>>): ProbabilityCalibration {
    val valid = outcomes.filter { it.first.isFinite() && it.first in 0.0..1.0 }
    if (valid.isEmpty()) return ProbabilityCalibration(0, 0.0, 0.0)
    val brier = valid.map { (probability, profitable) ->
      val actual = if (profitable) 1.0 else 0.0
      (probability - actual) * (probability - actual)
    }.average()
    val bias = valid.map { (probability, profitable) ->
      probability - if (profitable) 1.0 else 0.0
    }.average()
    return ProbabilityCalibration(valid.size, brier, bias)
  }

  fun estimate(
    wins: Int,
    losses: Int,
    other: Int,
    averageWinPct: Double,
    averageLossPct: Double,
    roundTripCostPct: Double,
    priorWinRate: Double = 0.5
  ): ProbabilityEstimate {
    require(wins >= 0 && losses >= 0 && other >= 0)
    require(averageWinPct.isFinite() && averageWinPct >= 0.0)
    require(averageLossPct.isFinite() && averageLossPct >= 0.0)
    require(roundTripCostPct.isFinite() && roundTripCostPct >= 0.0)
    require(priorWinRate in 0.0..1.0)
    val n = wins + losses + other
    val priorStrength = 2.0
    val pWin = (wins + priorWinRate * priorStrength) / (n + priorStrength)
    val pLoss = (losses + (1.0 - priorWinRate) * priorStrength) / (n + priorStrength)
    val pOther = other.toDouble() / (n + priorStrength)
    val expected = pWin * averageWinPct - pLoss * averageLossPct - roundTripCostPct
    return ProbabilityEstimate(
      pWin.coerceIn(0.0, 1.0), pLoss.coerceIn(0.0, 1.0),
      pOther.coerceIn(0.0, 1.0), (n.toDouble() / (n + 30.0)).coerceIn(0.0, 1.0), expected
    )
  }
}

data class StrategyResult(
  val strategyId: String,
  val netReturnsPct: List<Double>
)

data class StrategyScore(
  val strategyId: String,
  val trades: Int,
  val winRatePct: Double,
  val expectancyPct: Double,
  val profitFactor: Double,
  val maxDrawdownPct: Double,
  val tournamentScore: Double,
  val eligibleForPromotion: Boolean
)

object StrategyTournament {
  const val MIN_PROMOTION_SAMPLES = 30
  fun rank(results: List<StrategyResult>, drawdownPenalty: Double = 0.35): List<StrategyScore> {
    require(drawdownPenalty >= 0.0 && drawdownPenalty.isFinite())
    return results.mapNotNull { result ->
      val samples = result.netReturnsPct.filter { it.isFinite() }
      if (samples.isEmpty()) return@mapNotNull null
      var equity = 1.0
      var peak = 1.0
      var maxDrawdown = 0.0
      samples.forEach { pct ->
        equity *= (1.0 + pct / 100.0).coerceAtLeast(0.0)
        peak = maxOf(peak, equity)
        if (peak > 0.0) maxDrawdown = maxOf(maxDrawdown, (peak - equity) / peak * 100.0)
      }
      val wins = samples.count { it > 0.0 }
      val gains = samples.filter { it > 0.0 }.sum()
      val losses = -samples.filter { it < 0.0 }.sum()
      val expectancy = samples.average()
      val profitFactor = when {
        losses > 0.0 -> gains / losses
        gains > 0.0 -> Double.POSITIVE_INFINITY
        else -> 0.0
      }
      // Shrink small-sample results toward zero so a few lucky trades do not dominate.
      val support = samples.size.toDouble() / (samples.size + 20.0)
      val score = (expectancy - maxDrawdown * drawdownPenalty) * support
      StrategyScore(result.strategyId, samples.size, wins.toDouble() / samples.size * 100.0,
        expectancy, profitFactor, maxDrawdown, score, samples.size >= MIN_PROMOTION_SAMPLES)
    }.sortedWith(compareByDescending<StrategyScore> { it.eligibleForPromotion }.thenByDescending { it.tournamentScore })
  }
}
