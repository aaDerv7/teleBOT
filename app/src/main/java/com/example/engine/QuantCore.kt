package com.example.engine

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt
import com.example.data.local.TradePredictionEntity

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
  val expectedNetReturnPct: Double,
  val averageWinPct: Double = 0.0,
  val averageLossPct: Double = 0.0,
  val roundTripCostPct: Double = 0.0
)

data class ProbabilityCalibration(
  val sampleCount: Int,
  val brierScore: Double,
  val calibrationBias: Double
)

object ProbabilityEngine {
  /**
   * Feature-conditioned probability using only resolved forecasts available before this prediction.
   * A regularized logistic model is trained on normalized market features. Mint-specific evidence
   * is blended with the global model only after a minimum sample count, preventing tiny samples
   * from overpowering the global baseline.
   */
  fun estimateConditioned(
    base: ProbabilityEstimate,
    resolved: List<TradePredictionEntity>,
    mint: String,
    regime: MarketRegime,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double
  ): ProbabilityEstimate {
    val valid = resolved.filter {
      it.outcomeNetReturnPct != null && it.outcomeNetReturnPct!!.isFinite() &&
        it.probabilityProfit.isFinite() && it.momentumPct.isFinite() &&
        it.volatilityPct.isFinite() && it.liquidityChangePct.isFinite()
    }
    val global = fitProbability(valid, regime, momentumPct, volatilityPct, liquidityChangePct)
    val ownRows = valid.filter { it.mint == mint }
    val own = if (ownRows.size >= 12) fitProbability(ownRows, regime, momentumPct, volatilityPct, liquidityChangePct) else null
    val globalWeight = if (global == null) 0.0 else (valid.size.toDouble() / (valid.size + 12.0)).coerceIn(0.0, 0.85)
    val mintWeight = if (own == null) 0.0 else (ownRows.size.toDouble() / (ownRows.size + 12.0)).coerceIn(0.0, 0.65)
    val conditioned = when {
      own != null && global != null -> (global * (1.0 - mintWeight) + own * mintWeight)
      own != null -> own
      global != null -> global
      else -> base.probabilityProfit
    }
    val conditionedWeight = maxOf(globalWeight, mintWeight)
    val blended = (base.probabilityProfit * (1.0 - conditionedWeight) + conditioned * conditionedWeight)
      .coerceIn(0.01, 0.99)
    val remaining = (1.0 - blended).coerceAtLeast(0.0)
    val lossShare = if (base.probabilityLoss + base.probabilityOther > 0.0)
      base.probabilityLoss / (base.probabilityLoss + base.probabilityOther) else 1.0
    return base.copy(
      probabilityProfit = blended,
      probabilityLoss = remaining * lossShare,
      probabilityOther = remaining * (1.0 - lossShare),
      confidence = maxOf(base.confidence, (valid.size.toDouble() / (valid.size + 30.0)).coerceIn(0.0, 1.0)),
      expectedNetReturnPct = blended * base.averageWinPct -
        (remaining * lossShare) * base.averageLossPct - base.roundTripCostPct
    )
  }

  private fun fitProbability(
    rows: List<TradePredictionEntity>,
    regime: MarketRegime,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double
  ): Double? {
    if (rows.size < 12) return null
    fun vector(r: TradePredictionEntity): DoubleArray = doubleArrayOf(
      1.0,
      (r.momentumPct / 20.0).coerceIn(-5.0, 5.0),
      (r.volatilityPct / 10.0).coerceIn(0.0, 10.0),
      (r.liquidityChangePct / 20.0).coerceIn(-5.0, 5.0),
      if (r.marketRegime == MarketRegime.BULLISH_MOMENTUM.name) 1.0 else 0.0,
      if (r.marketRegime == MarketRegime.BEARISH_MOMENTUM.name) 1.0 else 0.0,
      if (r.marketRegime == MarketRegime.HIGH_VOLATILITY.name) 1.0 else 0.0,
      if (r.marketRegime == MarketRegime.SIDEWAYS.name) 1.0 else 0.0
    )
    val weights = DoubleArray(8)
    val rate = 0.04
    repeat(300) {
      val gradient = DoubleArray(weights.size)
      rows.forEach { row ->
        val x = vector(row)
        val z = weights.indices.sumOf { weights[it] * x[it] }.coerceIn(-20.0, 20.0)
        val prediction = 1.0 / (1.0 + kotlin.math.exp(-z))
        val label = if ((row.outcomeNetReturnPct ?: 0.0) > 0.0) 1.0 else 0.0
        for (i in weights.indices) gradient[i] += (prediction - label) * x[i]
      }
      for (i in weights.indices) {
        val regularization = if (i == 0) 0.0 else 0.02 * weights[i]
        weights[i] -= rate * (gradient[i] / rows.size + regularization)
      }
    }
    val x = doubleArrayOf(
      1.0,
      (momentumPct / 20.0).coerceIn(-5.0, 5.0),
      (volatilityPct / 10.0).coerceIn(0.0, 10.0),
      (liquidityChangePct / 20.0).coerceIn(-5.0, 5.0),
      if (regime == MarketRegime.BULLISH_MOMENTUM) 1.0 else 0.0,
      if (regime == MarketRegime.BEARISH_MOMENTUM) 1.0 else 0.0,
      if (regime == MarketRegime.HIGH_VOLATILITY) 1.0 else 0.0,
      if (regime == MarketRegime.SIDEWAYS) 1.0 else 0.0
    )
    val z = weights.indices.sumOf { weights[it] * x[it] }.coerceIn(-20.0, 20.0)
    return (1.0 / (1.0 + kotlin.math.exp(-z))).takeIf { it.isFinite() }
  }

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
      pOther.coerceIn(0.0, 1.0), (n.toDouble() / (n + 30.0)).coerceIn(0.0, 1.0), expected,
      averageWinPct, averageLossPct, roundTripCostPct
    )
  }
}

data class KellyAllocation(
  val fullKellyFraction: Double,
  val fractionalKellyFraction: Double,
  val recommendedSizeSol: Double,
  val edgeAvailable: Boolean
)

/** Conservative quarter-Kelly sizing. This is a ceiling, never an instruction to exceed configured limits. */
object FractionalKellyEngine {
  fun calculate(
    probabilityProfit: Double,
    averageWinPct: Double,
    averageLossPct: Double,
    walletBalanceSol: Double,
    riskPerTradePct: Double,
    stopLossPct: Double,
    maxTradeSizeSol: Double,
    spendableSol: Double,
    fraction: Double = 0.25
  ): KellyAllocation {
    val p = probabilityProfit.coerceIn(0.0, 1.0)
    val win = averageWinPct.coerceAtLeast(0.0)
    val loss = averageLossPct.coerceAtLeast(0.0)
    val b = if (loss > 0.0) win / loss else 0.0
    val full = if (b > 0.0) (p - (1.0 - p) / b).coerceAtLeast(0.0) else 0.0
    val fractional = (full * fraction.coerceIn(0.0, 1.0)).coerceIn(0.0, 1.0)
    val riskBudget = walletBalanceSol.coerceAtLeast(0.0) *
      (riskPerTradePct.coerceIn(0.0, 100.0) / 100.0)
    val stopFraction = (stopLossPct / 100.0).coerceIn(0.01, 1.0)
    val riskCap = riskBudget / stopFraction
    val kellyCap = walletBalanceSol.coerceAtLeast(0.0) * fractional
    val recommended = minOf(kellyCap, riskCap, maxTradeSizeSol.coerceAtLeast(0.0),
      spendableSol.coerceAtLeast(0.0))
    return KellyAllocation(full, fractional, recommended, full > 0.0 && recommended >= 0.001)
  }
}

data class ExitQualitySummary(
  val sampleCount: Int,
  val averageCapturePct: Double,
  val averageGivebackPct: Double,
  val averageAdverseExcursionPct: Double
)

object ExitQualityEngine {
  fun summarize(samples: List<Triple<Double, Double, Double>>): ExitQualitySummary {
    val valid = samples.filter { (realized, mfe, mae) ->
      realized.isFinite() && mfe.isFinite() && mae.isFinite() && mfe > 0.0
    }
    if (valid.isEmpty()) return ExitQualitySummary(0, 0.0, 0.0, 0.0)
    return ExitQualitySummary(
      sampleCount = valid.size,
      averageCapturePct = valid.map { (realized, mfe, _) ->
        (realized / mfe * 100.0).coerceIn(-100.0, 150.0)
      }.average(),
      averageGivebackPct = valid.map { (realized, mfe, _) ->
        (mfe - realized).coerceAtLeast(0.0)
      }.average(),
      averageAdverseExcursionPct = valid.map { it.third }.average()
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
