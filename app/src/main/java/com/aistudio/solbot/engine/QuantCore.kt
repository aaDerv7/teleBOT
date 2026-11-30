package com.aistudio.solbot.engine

import com.aistudio.solbot.model.TradePredictionEntity
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class MarketTick(
    val timestampMillis: Long,
    val price: Double,
    val liquidityUsd: Double,
    val buyVolumeUsd: Double,
    val sellVolumeUsd: Double,
    val buyCount: Int,
    val sellCount: Int
)

enum class MarketRegime {
    BULLISH_MOMENTUM,
    BEARISH_MOMENTUM,
    HIGH_VOLATILITY,
    SIDEWAYS,
    INSUFFICIENT_DATA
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
    val windowMillis: Long,
    val dataQualityPct: Double,
    val liquidityDataAvailable: Boolean,
    val orderFlowAvailable: Boolean
)

data class ProbabilityEstimate(
    val probabilityProfit: Double,
    val probabilityLoss: Double,
    val probabilityOther: Double,
    val confidence: Double,
    val expectedNetReturnPct: Double,
    val averageWinPct: Double,
    val averageLossPct: Double,
    val roundTripCostPct: Double,
    val modelApplied: Boolean,
    val trainingSampleCount: Int,
    val calibrationBrierScore: Double?,
    val baselineBrierScore: Double?,
    val evidenceSufficient: Boolean
)

data class KellyAllocation(
    val fullKellyFraction: Double,
    val fractionalKellyFraction: Double,
    val recommendedSizeSol: Double,
    val edgeAvailable: Boolean
)

data class ExitQualitySummary(
    val sampleCount: Int,
    val averageCapturePct: Double,
    val averageGivebackPct: Double,
    val averageAdverseExcursionPct: Double
)

object MarketIntelligenceEngine {
    private const val MIN_SAMPLES = 4
    private const val HIGH_VOLATILITY_THRESHOLD_PCT = 8.0
    private const val MOMENTUM_THRESHOLD_PCT = 1.5

    fun analyze(
        ticks: List<MarketTick>,
        windowMillis: Long = 15_000L,
        minWindowMillis: Long = 5_000L
    ): MarketFeatures {
        val byTs = linkedMapOf<Long, MarketTick>()
        for (it in ticks) {
            if (it.timestampMillis > 0 &&
                it.price.isFinite() && it.price > 0.0 &&
                it.liquidityUsd.isFinite() && it.liquidityUsd >= 0.0 &&
                it.buyVolumeUsd.isFinite() && it.buyVolumeUsd >= 0.0 &&
                it.sellVolumeUsd.isFinite() && it.sellVolumeUsd >= 0.0 &&
                it.buyCount >= 0 && it.sellCount >= 0
            ) {
                byTs[it.timestampMillis] = it
            }
        }
        val valid = byTs.values.sortedBy { it.timestampMillis }
        if (valid.isEmpty()) return emptyFeatures(windowMillis)

        val last = valid.last()
        val windowStart = last.timestampMillis - windowMillis
        val window = valid.filter { it.timestampMillis >= windowStart }
        if (window.isEmpty()) return emptyFeatures(windowMillis)

        val first = window.first()
        val elapsed = max(0L, last.timestampMillis - first.timestampMillis)
        val enoughHistory = window.size >= MIN_SAMPLES && elapsed >= minWindowMillis
        val scale = if (elapsed > 0L) windowMillis.toDouble() / elapsed.toDouble() else 0.0

        var realizedVariance = 0.0
        for (i in 0 until window.size - 1) {
            val r = ln(window[i + 1].price / window[i].price) * 100.0
            if (r.isFinite()) realizedVariance += r * r
        }

        val momentum = if (elapsed > 0L) ln(last.price / first.price) * 100.0 * scale else 0.0
        val volatility = if (elapsed > 0L) sqrt(realizedVariance * scale) else 0.0
        val liquidityAvailable = first.liquidityUsd > 0.0 && last.liquidityUsd > 0.0
        val liquidityChange = if (liquidityAvailable && elapsed > 0L) {
            ln(last.liquidityUsd / first.liquidityUsd) * 100.0 * scale
        } else 0.0

        var totalBuy = 0.0
        var totalSell = 0.0
        var tradeCount = 0
        for (w in window) {
            totalBuy += w.buyVolumeUsd
            totalSell += w.sellVolumeUsd
            tradeCount += w.buyCount + w.sellCount
        }
        val totalFlow = totalBuy + totalSell
        val orderFlowAvailable = totalFlow.isFinite() && totalFlow > 0.0
        val buyPressure = if (orderFlowAvailable) (totalBuy / totalFlow) * 100.0 else null

        val regime = when {
            !enoughHistory -> MarketRegime.INSUFFICIENT_DATA
            volatility >= HIGH_VOLATILITY_THRESHOLD_PCT -> MarketRegime.HIGH_VOLATILITY
            momentum >= MOMENTUM_THRESHOLD_PCT && (buyPressure == null || buyPressure >= 55.0) -> MarketRegime.BULLISH_MOMENTUM
            momentum <= -MOMENTUM_THRESHOLD_PCT && (buyPressure == null || buyPressure <= 45.0) -> MarketRegime.BEARISH_MOMENTUM
            else -> MarketRegime.SIDEWAYS
        }

        val coverage = (elapsed.toDouble() / windowMillis.toDouble()).coerceIn(0.0, 1.0)
        val sampleQuality = (window.size.toDouble() / 8.0).coerceIn(0.0, 1.0)
        val quality = if (enoughHistory) coverage * sampleQuality * 100.0 else 0.0

        return MarketFeatures(
            sampleCount = window.size,
            ageMillis = elapsed,
            momentumPct = if (momentum.isFinite()) momentum else 0.0,
            buyPressurePct = buyPressure?.takeIf { it.isFinite() },
            liquidityChangePct = if (liquidityChange.isFinite()) liquidityChange else 0.0,
            volatilityPct = if (volatility.isFinite()) volatility else 0.0,
            tradeCount = tradeCount,
            regime = regime,
            windowMillis = windowMillis,
            dataQualityPct = quality,
            liquidityDataAvailable = liquidityAvailable,
            orderFlowAvailable = orderFlowAvailable
        )
    }

    fun emptyFeatures(windowMillis: Long): MarketFeatures = MarketFeatures(
        sampleCount = 0,
        ageMillis = 0L,
        momentumPct = 0.0,
        buyPressurePct = null,
        liquidityChangePct = 0.0,
        volatilityPct = 0.0,
        tradeCount = 0,
        regime = MarketRegime.INSUFFICIENT_DATA,
        windowMillis = windowMillis,
        dataQualityPct = 0.0,
        liquidityDataAvailable = false,
        orderFlowAvailable = false
    )
}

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

    private fun classifyReturn(returnPct: Double): Int = when {
        returnPct > BREAK_EVEN_BAND_PCT -> 0
        returnPct < -BREAK_EVEN_BAND_PCT -> 1
        else -> 2
    }

    private fun parseRegime(value: String): MarketRegime =
        MarketRegime.entries.firstOrNull { it.name == value } ?: MarketRegime.INSUFFICIENT_DATA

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

    private fun softmax(weights: Array<DoubleArray>, x: DoubleArray): DoubleArray {
        val logits = DoubleArray(CLASS_COUNT)
        var maxLogit = Double.NEGATIVE_INFINITY
        for (c in 0 until CLASS_COUNT) {
            var sum = 0.0
            for (f in 0 until FEATURE_COUNT) sum += weights[c][f] * x[f]
            val clamped = sum.coerceIn(-30.0, 30.0)
            logits[c] = clamped
            if (clamped > maxLogit) maxLogit = clamped
        }
        val exps = DoubleArray(CLASS_COUNT) { exp((logits[it] - maxLogit).coerceIn(-60.0, 0.0)) }
        val total = exps.sum()
        if (!total.isFinite() || total <= 0.0) return doubleArrayOf(1.0 / 3.0, 1.0 / 3.0, 1.0 / 3.0)
        return DoubleArray(CLASS_COUNT) { exps[it] / total }
    }

    private fun fitModel(rows: List<LabeledRow>): Array<DoubleArray>? {
        if (rows.size < MIN_TRAINING_SAMPLES) return null
        val counts = IntArray(CLASS_COUNT)
        for (r in rows) counts[r.label]++
        if (counts.any { it < MIN_CLASS_SAMPLES }) return null

        val weights = Array(CLASS_COUNT) { DoubleArray(FEATURE_COUNT) }
        repeat(TRAINING_STEPS) {
            val gradients = Array(CLASS_COUNT) { DoubleArray(FEATURE_COUNT) }
            for (item in rows) {
                val x = featureVector(
                    item.row.momentumPct,
                    item.row.volatilityPct,
                    item.row.liquidityChangePct,
                    parseRegime(item.row.marketRegime)
                )
                val probs = softmax(weights, x)
                for (c in 0 until CLASS_COUNT) {
                    val err = probs[c] - (if (item.label == c) 1.0 else 0.0)
                    for (f in 0 until FEATURE_COUNT) gradients[c][f] += err * x[f]
                }
            }
            for (c in 0 until CLASS_COUNT) {
                for (f in 0 until FEATURE_COUNT) {
                    val penalty = if (f == 0) 0.0 else L2 * weights[c][f]
                    weights[c][f] -= LEARNING_RATE * (gradients[c][f] / rows.size + penalty)
                }
            }
        }
        return weights
    }

    private fun predictModel(
        weights: Array<DoubleArray>,
        regime: MarketRegime,
        momentumPct: Double,
        volatilityPct: Double,
        liquidityChangePct: Double
    ): DoubleArray = softmax(weights, featureVector(momentumPct, volatilityPct, liquidityChangePct, regime))

    private fun chronologicalHoldoutBrier(rows: List<LabeledRow>): Pair<Double, Double>? {
        if (rows.size < 60) return null
        val split = floor(rows.size * 0.8).toInt().coerceIn(30, rows.size - 1)
        val train = rows.subList(0, split)
        val test = rows.subList(split, rows.size)
        val model = fitModel(train) ?: return null

        val counts = IntArray(CLASS_COUNT)
        for (t in train) counts[t.label]++
        val baseline = DoubleArray(CLASS_COUNT) { counts[it].toDouble() / train.size }

        var modelError = 0.0
        var baselineError = 0.0
        for (item in test) {
            val probs = predictModel(
                model,
                parseRegime(item.row.marketRegime),
                item.row.momentumPct,
                item.row.volatilityPct,
                item.row.liquidityChangePct
            )
            for (c in 0 until CLASS_COUNT) {
                val actual = if (item.label == c) 1.0 else 0.0
                modelError += (probs[c] - actual) * (probs[c] - actual)
                baselineError += (baseline[c] - actual) * (baseline[c] - actual)
            }
        }
        val denom = (test.size * CLASS_COUNT).toDouble()
        return (modelError / denom) to (baselineError / denom)
    }

    private fun blend(a: DoubleArray, b: DoubleArray, weight: Double): DoubleArray =
        DoubleArray(a.size) { idx -> a[idx] * (1.0 - weight) + b[idx] * weight }

    private fun normalizeProbs(values: DoubleArray): DoubleArray {
        val safe = DoubleArray(values.size) { i -> if (values[i].isFinite() && values[i] >= 0.0) values[i] else 0.0 }
        val sum = safe.sum()
        return if (sum > 0.0) DoubleArray(safe.size) { safe[it] / sum } else doubleArrayOf(1.0 / 3.0, 1.0 / 3.0, 1.0 / 3.0)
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
        val n = wins + losses + other
        val priorStrength = 2.0
        val denom = n + priorStrength
        val pWin = (wins + priorWinRate * priorStrength) / denom
        val pLoss = (losses + (1.0 - priorWinRate) * priorStrength) / denom
        val pOther = other / denom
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
            modelApplied = false,
            trainingSampleCount = n,
            calibrationBrierScore = null,
            baselineBrierScore = null,
            evidenceSufficient = n >= MIN_TRAINING_SAMPLES
        )
    }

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
            !momentumPct.isFinite() || !volatilityPct.isFinite() || !liquidityChangePct.isFinite()
        ) {
            return base.copy(modelApplied = false, trainingSampleCount = 0, evidenceSufficient = false)
        }

        val rows = resolved.filter {
            it.createdAtMillis < predictionAtMillis &&
                (it.resolvedAtMillis == null || it.resolvedAtMillis!! < predictionAtMillis) &&
                it.outcomeNetReturnPct != null && it.outcomeNetReturnPct!!.isFinite() &&
                it.momentumPct.isFinite() && it.volatilityPct.isFinite() && it.liquidityChangePct.isFinite()
        }.sortedBy { it.createdAtMillis }
            .map { LabeledRow(it, classifyReturn(it.outcomeNetReturnPct ?: 0.0)) }

        val globalModel = fitModel(rows) ?: return base.copy(
            modelApplied = false,
            trainingSampleCount = rows.size,
            calibrationBrierScore = null,
            baselineBrierScore = null,
            evidenceSufficient = false
        )

        val holdout = chronologicalHoldoutBrier(rows)
        val validated = rows.size >= 60 && holdout != null && holdout.first < holdout.second
        if (!validated || holdout == null) {
            return base.copy(
                modelApplied = false,
                trainingSampleCount = rows.size,
                calibrationBrierScore = holdout?.first,
                baselineBrierScore = holdout?.second,
                evidenceSufficient = false
            )
        }

        val globalPrediction = predictModel(globalModel, regime, momentumPct, volatilityPct, liquidityChangePct)
        val ownRows = rows.filter { it.row.mint == mint }
        val ownVal = chronologicalHoldoutBrier(ownRows)
        val ownModel = if (ownVal != null && ownVal.first < ownVal.second) fitModel(ownRows) else null
        val ownPred = ownModel?.let { predictModel(it, regime, momentumPct, volatilityPct, liquidityChangePct) }

        val conditioned = if (ownPred != null) {
            blend(globalPrediction, ownPred, (ownRows.size.toDouble() / (ownRows.size + 60.0)).coerceIn(0.0, 0.35))
        } else globalPrediction

        val globalWeight = (rows.size.toDouble() / (rows.size + 60.0)).coerceIn(0.0, 0.65)
        val finalProbs = normalizeProbs(
            blend(doubleArrayOf(base.probabilityProfit, base.probabilityLoss, base.probabilityOther), conditioned, globalWeight)
        )
        val pWin = finalProbs[0]
        val pLoss = finalProbs[1]
        val pOther = finalProbs[2]
        val expected = pWin * base.averageWinPct - pLoss * base.averageLossPct - base.roundTripCostPct

        return base.copy(
            probabilityProfit = pWin,
            probabilityLoss = pLoss,
            probabilityOther = pOther,
            confidence = max(base.confidence, rows.size.toDouble() / (rows.size + 30.0)),
            expectedNetReturnPct = expected,
            modelApplied = true,
            trainingSampleCount = rows.size,
            calibrationBrierScore = holdout.first,
            baselineBrierScore = holdout.second,
            evidenceSufficient = true
        )
    }
}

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
        probabilityLoss: Double? = null
    ): KellyAllocation {
        val inputs = listOf(
            probabilityProfit, averageWinPct, averageLossPct, walletBalanceSol,
            riskPerTradePct, stopLossPct, maxTradeSizeSol, spendableSol, fraction
        )
        if (inputs.any { !it.isFinite() } || walletBalanceSol <= 0.0 || averageWinPct <= 0.0 ||
            averageLossPct <= 0.0 || stopLossPct <= 0.0 || riskPerTradePct <= 0.0 ||
            maxTradeSizeSol <= 0.0 || spendableSol <= 0.0
        ) {
            return KellyAllocation(0.0, 0.0, 0.0, false)
        }

        val p = probabilityProfit.coerceIn(0.0, 1.0)
        val q = if (probabilityLoss != null && probabilityLoss.isFinite()) {
            probabilityLoss.coerceIn(0.0, 1.0 - p)
        } else 1.0 - p
        val b = averageWinPct / averageLossPct
        val decisive = p + q
        val full = if (decisive > 0.0) ((p * b - q) / (b * decisive)).coerceIn(0.0, 1.0) else 0.0
        val fractional = (full * fraction.coerceIn(0.0, 1.0)).coerceIn(0.0, 1.0)
        val riskBudget = walletBalanceSol * (riskPerTradePct.coerceIn(0.0, 100.0) / 100.0)
        val stopFraction = (stopLossPct / 100.0).coerceIn(0.0001, 1.0)
        val riskCap = riskBudget / stopFraction
        val kellyCap = walletBalanceSol * fractional
        val rawRec = min(kellyCap, min(riskCap, min(maxTradeSizeSol, spendableSol)))
        val recommended = if (rawRec.isFinite() && rawRec > 0.0) rawRec else 0.0
        return KellyAllocation(full, fractional, recommended, full > 0.0 && recommended >= 0.001)
    }
}

object ExitQualityEngine {
    fun summarize(samples: List<Triple<Double, Double, Double>>): ExitQualitySummary {
        val valid = samples.filter { (r, mfe, mae) -> r.isFinite() && mfe.isFinite() && mae.isFinite() && mfe > 0.0 }
        if (valid.isEmpty()) return ExitQualitySummary(0, 0.0, 0.0, 0.0)
        val avgCapture = valid.map { (r, mfe, _) -> ((r / mfe) * 100.0).coerceIn(-100.0, 150.0) }.average()
        val avgGiveback = valid.map { (r, mfe, _) -> max(0.0, mfe - r) }.average()
        val avgMae = valid.map { (_, _, mae) -> mae }.average()
        return ExitQualitySummary(valid.size, avgCapture, avgGiveback, avgMae)
    }
}
