package com.example.engine

import com.example.data.local.TradePredictionEntity
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** A normalized market observation. Flow fields must come from actual trade events, not inferred volume. */
data class MarketTick(
  val timestampMillis: Long,
  val price: Double,
  val liquidityUsd: Double,
  val buyVolumeUsd: Double,
  val sellVolumeUsd: Double,
  val buyCount: Int = 0,
  val sellCount: Int = 0,
  val source: String? = null
)

enum class MarketRegime {
  BULLISH_MOMENTUM, BEARISH_MOMENTUM, HIGH_VOLATILITY, SIDEWAYS, INSUFFICIENT_DATA
}

data class MarketFeatures(
  val sampleCount: Int,
  val ageMillis: Long,
  val momentumPct: Double,
  val buyPressurePct: Double?,
  val liquidityChangePct: Double,
  val volatilityPct: Double,
  val tradeCount: Int,
  val regime: MarketRegime,
  val windowMillis: Long = MarketIntelligenceEngine.DEFAULT_WINDOW_MILLIS,
  val dataQualityPct: Double = 0.0,
  val liquidityDataAvailable: Boolean = false,
  val orderFlowAvailable: Boolean = false
)

/**
 * Features use a trailing fixed-duration window. Momentum/liquidity change are scaled to the
 * configured window; volatility is realized log-return volatility scaled to the same horizon.
 * This makes observations less dependent on how frequently a provider emits snapshots.
 */
object MarketIntelligenceEngine {
  const val DEFAULT_WINDOW_MILLIS = 15_000L
  const val MIN_WINDOW_MILLIS = 5_000L
  private const val MIN_SAMPLES = 4
  private const val HIGH_VOLATILITY_THRESHOLD_PCT = 8.0
  private const val MOMENTUM_THRESHOLD_PCT = 1.5

  fun analyze(
    ticks: List<MarketTick>,
    windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    minWindowMillis: Long = MIN_WINDOW_MILLIS
  ): MarketFeatures {
    require(windowMillis > 0L)
    require(minWindowMillis in 1L..windowMillis)

    val valid = ticks.asSequence().filter {
      it.timestampMillis > 0L && it.price.isFinite() && it.price > 0.0 &&
        it.liquidityUsd.isFinite() && it.liquidityUsd >= 0.0 &&
        it.buyVolumeUsd.isFinite() && it.buyVolumeUsd >= 0.0 &&
        it.sellVolumeUsd.isFinite() && it.sellVolumeUsd >= 0.0 &&
        it.buyCount >= 0 && it.sellCount >= 0
    }.sortedBy { it.timestampMillis }
      .groupBy { it.timestampMillis }
      .values.map { it.last() }

    if (valid.isEmpty()) return emptyFeatures(windowMillis)

    val last = valid.last()
    val windowStart = last.timestampMillis - windowMillis
    val window = valid.filter { it.timestampMillis >= windowStart }
    if (window.isEmpty()) return emptyFeatures(windowMillis)

    val first = window.first()
    val elapsed = (last.timestampMillis - first.timestampMillis).coerceAtLeast(0L)
    val enoughHistory = window.size >= MIN_SAMPLES && elapsed >= minWindowMillis
    val scale = if (elapsed > 0L) windowMillis.toDouble() / elapsed.toDouble() else 0.0

    val logReturnsPct = window.zipWithNext { a, b -> ln(b.price / a.price) * 100.0 }
      .filter { it.isFinite() }
    val momentum = if (elapsed > 0L) ln(last.price / first.price) * 100.0 * scale else 0.0
    val realizedVariance = logReturnsPct.sumOf { it * it }
    val volatility = if (elapsed > 0L) sqrt(realizedVariance * scale) else 0.0

    val liquidityPair = if (last.source != null) {
      val sameSource = window.filter { it.source == last.source && it.liquidityUsd > 0.0 }
      if (sameSource.size >= 2) sameSource.first() to sameSource.last() else null
    } else if (first.liquidityUsd > 0.0 && last.liquidityUsd > 0.0) {
      first to last
    } else null
    val liqElapsed = liquidityPair?.let { (a, b) -> (b.timestampMillis - a.timestampMillis).coerceAtLeast(0L) } ?: 0L
    val liquidityAvailable = liquidityPair != null && liqElapsed > 0L
    val liquidityChange = if (liquidityAvailable && liquidityPair != null) {
      ln(liquidityPair.second.liquidityUsd / liquidityPair.first.liquidityUsd) * 100.0 *
        (windowMillis.toDouble() / liqElapsed.toDouble())
    } else 0.0

    val totalBuy = window.sumOf { it.buyVolumeUsd }
    val totalSell = window.sumOf { it.sellVolumeUsd }
    val totalFlow = totalBuy + totalSell
    val orderFlowAvailable = totalFlow.isFinite() && totalFlow > 0.0
    val buyPressure = if (orderFlowAvailable) totalBuy / totalFlow * 100.0 else null
    val tradeCount = window.sumOf { it.buyCount + it.sellCount }

    val regime = when {
      !enoughHistory -> MarketRegime.INSUFFICIENT_DATA
      volatility >= HIGH_VOLATILITY_THRESHOLD_PCT -> MarketRegime.HIGH_VOLATILITY
      momentum >= MOMENTUM_THRESHOLD_PCT &&
        (buyPressure == null || buyPressure >= 55.0) -> MarketRegime.BULLISH_MOMENTUM
      momentum <= -MOMENTUM_THRESHOLD_PCT &&
        (buyPressure == null || buyPressure <= 45.0) -> MarketRegime.BEARISH_MOMENTUM
      else -> MarketRegime.SIDEWAYS
    }

    val coverage = (elapsed.toDouble() / windowMillis).coerceIn(0.0, 1.0)
    val sampleQuality = (window.size.toDouble() / 8.0).coerceIn(0.0, 1.0)
    val quality = if (enoughHistory) coverage * sampleQuality * 100.0 else 0.0

    return MarketFeatures(
      sampleCount = window.size,
      ageMillis = elapsed,
      momentumPct = momentum.takeIf { it.isFinite() } ?: 0.0,
      buyPressurePct = buyPressure?.takeIf { it.isFinite() },
      liquidityChangePct = liquidityChange.takeIf { it.isFinite() } ?: 0.0,
      volatilityPct = volatility.takeIf { it.isFinite() } ?: 0.0,
      tradeCount = tradeCount,
      regime = regime,
      windowMillis = windowMillis,
      dataQualityPct = quality,
      liquidityDataAvailable = liquidityAvailable,
      orderFlowAvailable = orderFlowAvailable
    )
  }

  fun analyzeWith1mChange(
    ticks: List<MarketTick>,
    currentPrice: Double,
    liquidityUsd: Double,
    buysCount: Int,
    sellsCount: Int,
    priceChange1mPct: Double?,
    windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    minWindowMillis: Long = MIN_WINDOW_MILLIS
  ): MarketFeatures {
    val tickFeatures = analyze(ticks, windowMillis, minWindowMillis)
    if (tickFeatures.regime != MarketRegime.INSUFFICIENT_DATA) {
      return tickFeatures
    }
    val validChange1m = priceChange1mPct?.takeIf { it.isFinite() }
    if (validChange1m == null || !currentPrice.isFinite() || currentPrice <= 0.0) {
      return tickFeatures
    }
    val safeBuys = buysCount.coerceAtLeast(0)
    val safeSells = sellsCount.coerceAtLeast(0)
    val totalOrders = safeBuys + safeSells
    val orderFlowAvailable = totalOrders > 0
    val buyPressure = if (orderFlowAvailable) {
      (safeBuys.toDouble() / totalOrders.toDouble()) * 100.0
    } else null
    val regime = when {
      validChange1m >= MOMENTUM_THRESHOLD_PCT &&
        (buyPressure == null || buyPressure >= 55.0) -> MarketRegime.BULLISH_MOMENTUM
      validChange1m <= -MOMENTUM_THRESHOLD_PCT &&
        (buyPressure == null || buyPressure <= 45.0) -> MarketRegime.BEARISH_MOMENTUM
      else -> MarketRegime.SIDEWAYS
    }
    return MarketFeatures(
      sampleCount = maxOf(tickFeatures.sampleCount, 1),
      ageMillis = 60_000L,
      momentumPct = validChange1m,
      buyPressurePct = buyPressure,
      liquidityChangePct = tickFeatures.liquidityChangePct,
      volatilityPct = kotlin.math.abs(validChange1m) * 0.5,
      tradeCount = totalOrders,
      regime = regime,
      windowMillis = windowMillis,
      dataQualityPct = if (orderFlowAvailable) 60.0 else 40.0,
      liquidityDataAvailable = liquidityUsd.isFinite() && liquidityUsd > 0.0,
      orderFlowAvailable = orderFlowAvailable
    )
  }

  private fun emptyFeatures(windowMillis: Long) = MarketFeatures(
    sampleCount = 0, ageMillis = 0L, momentumPct = 0.0, buyPressurePct = null,
    liquidityChangePct = 0.0, volatilityPct = 0.0, tradeCount = 0,
    regime = MarketRegime.INSUFFICIENT_DATA, windowMillis = windowMillis
  )
}

/** Probability estimate. confidence is sample support, not a claim of predictive accuracy. */
data class ProbabilityEstimate(
  val probabilityProfit: Double,
  val probabilityLoss: Double,
  val probabilityOther: Double,
  val confidence: Double,
  val expectedNetReturnPct: Double,
  val averageWinPct: Double = 0.0,
  val averageLossPct: Double = 0.0,
  val roundTripCostPct: Double = 0.0,
  val modelApplied: Boolean = false,
  val trainingSampleCount: Int = 0,
  val calibrationBrierScore: Double? = null,
  val baselineBrierScore: Double? = null,
  val evidenceSufficient: Boolean = false
)

data class ProbabilityCalibration(
  val sampleCount: Int,
  val brierScore: Double,
  val calibrationBias: Double
)

/**
 * Three-class, regularized softmax model. Outcomes are classified as profit, loss or near
 * break-even. The model is only used after adequate class coverage; otherwise the Bayesian
 * empirical baseline is retained and explicitly marked as insufficient evidence.
 */
object ProbabilityEngine {
  private const val MIN_TRAINING_SAMPLES = 30
  private const val MIN_CLASS_SAMPLES = 3
  private const val BREAK_EVEN_BAND_PCT = 0.05
  private const val FEATURE_COUNT = 8
  private const val CLASS_COUNT = 3
  private const val TRAINING_STEPS = 250
  private const val LEARNING_RATE = 0.03
  private const val L2 = 0.03

  private data class LabeledRow(val row: TradePredictionEntity, val label: Int)
  private data class HoldoutBrier(val modelScore: Double, val baselineScore: Double)

  fun estimateConditioned(
    base: ProbabilityEstimate,
    resolved: List<TradePredictionEntity>,
    mint: String,
    regime: MarketRegime,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double,
    predictionAtMillis: Long = System.currentTimeMillis()
  ): ProbabilityEstimate {
    if (regime == MarketRegime.INSUFFICIENT_DATA ||
      !momentumPct.isFinite() || !volatilityPct.isFinite() || !liquidityChangePct.isFinite()) {
      return base.copy(modelApplied = false, trainingSampleCount = 0, evidenceSufficient = false)
    }

    val rows = resolved.asSequence()
      .filter { it.createdAtMillis < predictionAtMillis }
      .filter { it.resolvedAtMillis == null || it.resolvedAtMillis < predictionAtMillis }
      .filter { it.outcomeNetReturnPct?.isFinite() == true }
      .filter {
        it.momentumPct.isFinite() && it.volatilityPct.isFinite() &&
          it.liquidityChangePct.isFinite()
      }
      .sortedBy { it.createdAtMillis }
      .map { LabeledRow(it, classify(it.outcomeNetReturnPct ?: 0.0)) }
      .toList()

    val globalModel = fitModel(rows)
    if (globalModel == null) {
      return base.copy(
        modelApplied = false,
        trainingSampleCount = rows.size,
        calibrationBrierScore = null,
        baselineBrierScore = null,
        evidenceSufficient = false
      )
    }

    // A model may influence probabilities only after beating a simple chronological baseline.
    val holdoutBrier = chronologicalHoldoutBrier(rows)
    val validated = rows.size >= 60 && holdoutBrier != null &&
      holdoutBrier.modelScore < holdoutBrier.baselineScore
    if (!validated) {
      return base.copy(
        modelApplied = false,
        trainingSampleCount = rows.size,
        calibrationBrierScore = holdoutBrier?.modelScore,
        baselineBrierScore = holdoutBrier?.baselineScore,
        evidenceSufficient = false
      )
    }

    val globalPrediction = predict(globalModel, regime, momentumPct, volatilityPct, liquidityChangePct)
    val ownRows = rows.filter { it.row.mint == mint }
    val ownValidation = chronologicalHoldoutBrier(ownRows)
    val ownModel = if (ownValidation != null &&
      ownValidation.modelScore < ownValidation.baselineScore) fitModel(ownRows) else null
    val ownPrediction = ownModel?.let {
      predict(it, regime, momentumPct, volatilityPct, liquidityChangePct)
    }

    val conditioned = if (ownPrediction != null) {
      val ownWeight = (ownRows.size.toDouble() / (ownRows.size + 60.0)).coerceIn(0.0, 0.35)
      blend(globalPrediction, ownPrediction, ownWeight)
    } else globalPrediction

    val globalWeight = (rows.size.toDouble() / (rows.size + 60.0)).coerceIn(0.0, 0.65)
    val finalProbabilities = normalize(blend(
      doubleArrayOf(base.probabilityProfit, base.probabilityLoss, base.probabilityOther),
      conditioned,
      globalWeight
    ))

    val pWin = finalProbabilities[0]
    val pLoss = finalProbabilities[1]
    val pOther = finalProbabilities[2]
    val expected = pWin * base.averageWinPct - pLoss * base.averageLossPct - base.roundTripCostPct

    return base.copy(
      probabilityProfit = pWin,
      probabilityLoss = pLoss,
      probabilityOther = pOther,
      confidence = maxOf(base.confidence, rows.size.toDouble() / (rows.size + 30.0)),
      expectedNetReturnPct = expected,
      modelApplied = true,
      trainingSampleCount = rows.size,
      calibrationBrierScore = holdoutBrier.modelScore,
      baselineBrierScore = holdoutBrier.baselineScore,
      evidenceSufficient = true
    )
  }

  private fun classify(returnPct: Double): Int = when {
    returnPct > BREAK_EVEN_BAND_PCT -> 0
    returnPct < -BREAK_EVEN_BAND_PCT -> 1
    else -> 2
  }

  private fun fitModel(rows: List<LabeledRow>): Array<DoubleArray>? {
    val rowCount = rows.size
    if (rowCount < MIN_TRAINING_SAMPLES) return null
    val classCounts = IntArray(CLASS_COUNT)
    val featureMatrix = Array(rowCount) { index ->
      val item = rows[index]
      classCounts[item.label]++
      featureVector(
        item.row.momentumPct,
        item.row.volatilityPct,
        item.row.liquidityChangePct,
        parseRegime(item.row.marketRegime)
      )
    }
    if (classCounts.any { it < MIN_CLASS_SAMPLES }) return null

    val weights = Array(CLASS_COUNT) { DoubleArray(FEATURE_COUNT) }
    val gradients = Array(CLASS_COUNT) { DoubleArray(FEATURE_COUNT) }
    val logitsScratch = DoubleArray(CLASS_COUNT)
    val probScratch = DoubleArray(CLASS_COUNT)
    val invRowCount = 1.0 / rowCount

    repeat(TRAINING_STEPS) {
      for (clazz in 0 until CLASS_COUNT) {
        gradients[clazz].fill(0.0)
      }
      for (rowIdx in 0 until rowCount) {
        val x = featureMatrix[rowIdx]
        val label = rows[rowIdx].label
        softmaxInto(weights, x, logitsScratch, probScratch)
        for (clazz in 0 until CLASS_COUNT) {
          val error = probScratch[clazz] - if (label == clazz) 1.0 else 0.0
          val gradRow = gradients[clazz]
          for (feature in 0 until FEATURE_COUNT) {
            gradRow[feature] += error * x[feature]
          }
        }
      }
      for (clazz in 0 until CLASS_COUNT) {
        val weightRow = weights[clazz]
        val gradRow = gradients[clazz]
        for (feature in 0 until FEATURE_COUNT) {
          val penalty = if (feature == 0) 0.0 else L2 * weightRow[feature]
          weightRow[feature] -= LEARNING_RATE * (gradRow[feature] * invRowCount + penalty)
        }
      }
    }
    return weights
  }

  private fun chronologicalHoldoutBrier(rows: List<LabeledRow>): HoldoutBrier? {
    if (rows.size < 60) return null
    val split = (rows.size * 0.8).toInt().coerceIn(30, rows.lastIndex)
    val train = rows.take(split)
    val test = rows.drop(split)
    val model = fitModel(train) ?: return null
    val trainClassCounts = IntArray(CLASS_COUNT)
    train.forEach { trainClassCounts[it.label]++ }
    val baseline = DoubleArray(CLASS_COUNT) { trainClassCounts[it].toDouble() / train.size }

    var modelError = 0.0
    var baselineError = 0.0
    test.forEach { item ->
      val probabilities = predict(model, parseRegime(item.row.marketRegime),
        item.row.momentumPct, item.row.volatilityPct, item.row.liquidityChangePct)
      for (clazz in 0 until CLASS_COUNT) {
        val actual = if (item.label == clazz) 1.0 else 0.0
        modelError += (probabilities[clazz] - actual) * (probabilities[clazz] - actual)
        baselineError += (baseline[clazz] - actual) * (baseline[clazz] - actual)
      }
    }
    val denominator = test.size * CLASS_COUNT.toDouble()
    return HoldoutBrier(modelError / denominator, baselineError / denominator)
  }

  private fun predict(
    weights: Array<DoubleArray>,
    regime: MarketRegime,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double
  ): DoubleArray = softmax(weights,
    featureVector(momentumPct, volatilityPct, liquidityChangePct, regime))

  private fun featureVector(
    momentumPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double,
    regime: MarketRegime
  ): DoubleArray = doubleArrayOf(
    1.0,
    (momentumPct / 10.0).coerceIn(-5.0, 5.0),
    (volatilityPct / 8.0).coerceIn(0.0, 10.0),
    (liquidityChangePct / 10.0).coerceIn(-5.0, 5.0),
    if (regime == MarketRegime.BULLISH_MOMENTUM) 1.0 else 0.0,
    if (regime == MarketRegime.BEARISH_MOMENTUM) 1.0 else 0.0,
    if (regime == MarketRegime.HIGH_VOLATILITY) 1.0 else 0.0,
    if (regime == MarketRegime.SIDEWAYS) 1.0 else 0.0
  )

  private fun parseRegime(value: String): MarketRegime =
    runCatching { MarketRegime.valueOf(value) }.getOrDefault(MarketRegime.INSUFFICIENT_DATA)

  private fun softmaxInto(
    weights: Array<DoubleArray>,
    x: DoubleArray,
    logits: DoubleArray,
    outProbs: DoubleArray
  ) {
    var maxLogit = Double.NEGATIVE_INFINITY
    for (clazz in 0 until CLASS_COUNT) {
      val weightRow = weights[clazz]
      var dot = 0.0
      for (feature in 0 until FEATURE_COUNT) {
        dot += weightRow[feature] * x[feature]
      }
      val clamped = dot.coerceIn(-30.0, 30.0)
      logits[clazz] = clamped
      if (clamped > maxLogit) maxLogit = clamped
    }
    var total = 0.0
    for (clazz in 0 until CLASS_COUNT) {
      val e = exp((logits[clazz] - maxLogit).coerceIn(-60.0, 0.0))
      outProbs[clazz] = e
      total += e
    }
    if (!total.isFinite() || total <= 0.0) {
      for (clazz in 0 until CLASS_COUNT) outProbs[clazz] = 1.0 / CLASS_COUNT
    } else {
      val invTotal = 1.0 / total
      for (clazz in 0 until CLASS_COUNT) outProbs[clazz] *= invTotal
    }
  }

  private fun softmax(weights: Array<DoubleArray>, x: DoubleArray): DoubleArray {
    val logits = DoubleArray(CLASS_COUNT)
    val probs = DoubleArray(CLASS_COUNT)
    softmaxInto(weights, x, logits, probs)
    return probs
  }

  private fun blend(a: DoubleArray, b: DoubleArray, weight: Double): DoubleArray =
    DoubleArray(CLASS_COUNT) { a[it] * (1.0 - weight) + b[it] * weight }

  private fun normalize(values: DoubleArray): DoubleArray {
    val safe = DoubleArray(CLASS_COUNT) { values[it].takeIf { v -> v.isFinite() && v >= 0.0 } ?: 0.0 }
    val sum = safe.sum()
    return if (sum > 0.0) DoubleArray(CLASS_COUNT) { safe[it] / sum }
      else doubleArrayOf(1.0 / 3, 1.0 / 3, 1.0 / 3)
  }

  /** Binary Brier diagnostic retained for legacy forecast dashboards. */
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
    val denominator = n + priorStrength
    val pWin = (wins + priorWinRate * priorStrength) / denominator
    val pLoss = (losses + (1.0 - priorWinRate) * priorStrength) / denominator
    val pOther = other.toDouble() / denominator
    val expected = pWin * averageWinPct - pLoss * averageLossPct - roundTripCostPct

    return ProbabilityEstimate(
      probabilityProfit = pWin,
      probabilityLoss = pLoss,
      probabilityOther = pOther,
      confidence = (n.toDouble() / (n + 30.0)).coerceIn(0.0, 1.0),
      expectedNetReturnPct = expected,
      averageWinPct = averageWinPct,
      averageLossPct = averageLossPct,
      roundTripCostPct = roundTripCostPct,
      evidenceSufficient = n >= MIN_TRAINING_SAMPLES
    )
  }
}

data class KellyAllocation(
  val fullKellyFraction: Double,
  val fractionalKellyFraction: Double,
  val recommendedSizeSol: Double,
  val edgeAvailable: Boolean
)

/** Fractional Kelly is only a sizing ceiling; external wallet/exposure/risk caps remain authoritative. */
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
    fraction: Double = 0.25,
    probabilityLoss: Double? = null,
    roundTripCostPct: Double = 0.0
  ): KellyAllocation {
    val inputs = listOf(probabilityProfit, averageWinPct, averageLossPct, walletBalanceSol,
      riskPerTradePct, stopLossPct, maxTradeSizeSol, spendableSol, fraction, roundTripCostPct)
    if (inputs.any { !it.isFinite() } || walletBalanceSol <= 0.0 ||
      averageWinPct <= 0.0 || averageLossPct <= 0.0 || stopLossPct <= 0.0 ||
      riskPerTradePct <= 0.0 || maxTradeSizeSol <= 0.0 || spendableSol <= 0.0 || roundTripCostPct < 0.0) {
      return KellyAllocation(0.0, 0.0, 0.0, false)
    }

    val netWinPct = (averageWinPct - roundTripCostPct).coerceAtLeast(0.0)
    if (netWinPct <= 0.0) return KellyAllocation(0.0, 0.0, 0.0, false)
    val netLossPct = (averageLossPct + roundTripCostPct).coerceAtLeast(0.0001)

    val p = probabilityProfit.coerceIn(0.0, 1.0)
    val q = (probabilityLoss ?: (1.0 - p)).takeIf { it.isFinite() }
      ?.coerceIn(0.0, 1.0 - p) ?: (1.0 - p)
    val b = netWinPct / netLossPct
    val decisiveProbability = p + q
    val full = if (decisiveProbability > 0.0) {
      ((p * b - q) / (b * decisiveProbability)).coerceAtLeast(0.0).coerceAtMost(1.0)
    } else 0.0
    val fractional = (full * fraction.coerceIn(0.0, 1.0)).coerceIn(0.0, 1.0)
    val riskBudget = minOf(walletBalanceSol, spendableSol) * (riskPerTradePct.coerceIn(0.0, 100.0) / 100.0)
    val effectiveStopFraction = ((stopLossPct + roundTripCostPct) / 100.0).coerceIn(0.0001, 1.5)
    val riskCap = riskBudget / effectiveStopFraction
    val kellyCap = minOf(walletBalanceSol, spendableSol) * fractional
    val recommended = minOf(kellyCap, riskCap, maxTradeSizeSol, spendableSol)
      .takeIf { it.isFinite() && it > 0.0 } ?: 0.0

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
      averageGivebackPct = valid.map { (realized, mfe, _) -> (mfe - realized).coerceAtLeast(0.0) }.average(),
      averageAdverseExcursionPct = valid.map { it.third }.average()
    )
  }
}

data class StrategyResult(val strategyId: String, val netReturnsPct: List<Double>)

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

/** Ranks realized, chronologically ordered strategy returns; it does not infer future performance. */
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

      val gains = samples.filter { it > 0.0 }.sum()
      val losses = -samples.filter { it < 0.0 }.sum()
      val profitFactor = when {
        losses > 0.0 -> gains / losses
        gains > 0.0 -> Double.POSITIVE_INFINITY
        else -> 0.0
      }
      val expectancy = samples.average()
      val support = samples.size.toDouble() / (samples.size + 20.0)
      val score = (expectancy - maxDrawdown * drawdownPenalty) * support

      StrategyScore(
        strategyId = result.strategyId,
        trades = samples.size,
        winRatePct = samples.count { it > 0.0 }.toDouble() / samples.size * 100.0,
        expectancyPct = expectancy,
        profitFactor = profitFactor,
        maxDrawdownPct = maxDrawdown,
        tournamentScore = score,
        eligibleForPromotion = samples.size >= MIN_PROMOTION_SAMPLES
      )
    }.sortedWith(
      compareByDescending<StrategyScore> { it.eligibleForPromotion }
        .thenByDescending { it.tournamentScore }
    )
  }
}
