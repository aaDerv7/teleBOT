package com.example

import com.example.data.local.TradePredictionEntity
import com.example.engine.*
import org.junit.Assert.*
import org.junit.Test

class QuantCoreTest {
  private fun trendTicks(start: Long = 1_000L, spanMillis: Long = 15_000L) = listOf(
    MarketTick(start, 1.00, 10_000.0, 80.0, 20.0, 8, 2),
    MarketTick(start + spanMillis / 3, 1.02, 10_500.0, 90.0, 10.0, 9, 1),
    MarketTick(start + spanMillis * 2 / 3, 1.04, 11_000.0, 100.0, 10.0, 10, 1),
    MarketTick(start + spanMillis, 1.06, 12_000.0, 120.0, 10.0, 12, 1)
  )

  @Test fun marketFeaturesUseFixedTimeWindowAndDetectMomentum() {
    val result = MarketIntelligenceEngine.analyze(trendTicks())
    assertEquals(MarketRegime.BULLISH_MOMENTUM, result.regime)
    assertTrue(result.momentumPct > 5.0)
    assertTrue((result.buyPressurePct ?: 0.0) > 80.0)
    assertTrue(result.liquidityChangePct > 0.0)
    assertEquals(15_000L, result.windowMillis)
    assertTrue(result.dataQualityPct > 0.0)
  }

  @Test fun momentumIsNormalizedAcrossDifferentObservationSpans() {
    val fifteenSecond = MarketIntelligenceEngine.analyze(trendTicks(spanMillis = 15_000L))
    val fiveSecond = MarketIntelligenceEngine.analyze(trendTicks(start = 20_000L, spanMillis = 5_000L))
    assertEquals(fifteenSecond.momentumPct * 3.0, fiveSecond.momentumPct, 1e-5)
  }

  @Test fun missingOrderFlowStaysUnknownRatherThanBecomingZeroPressure() {
    val ticks = trendTicks().map { it.copy(buyVolumeUsd = 0.0, sellVolumeUsd = 0.0, buyCount = 0, sellCount = 0) }
    val result = MarketIntelligenceEngine.analyze(ticks)
    assertNull(result.buyPressurePct)
    assertFalse(result.orderFlowAvailable)
    assertEquals(MarketRegime.BULLISH_MOMENTUM, result.regime)
  }

  @Test fun insufficientMarketHistoryDoesNotInventRegime() {
    val result = MarketIntelligenceEngine.analyze(listOf(MarketTick(1, 1.0, 100.0, 1.0, 1.0)))
    assertEquals(MarketRegime.INSUFFICIENT_DATA, result.regime)
    assertEquals(0.0, result.dataQualityPct, 0.0)
  }

  @Test fun probabilityUsesBayesianPriorAndThreeClassesSumExactlyToOne() {
    val result = ProbabilityEngine.estimate(7, 2, 1, 12.0, 8.0, 2.0)
    assertTrue(result.probabilityProfit > result.probabilityLoss)
    assertTrue(result.confidence < 1.0)
    assertEquals(1.0,
      result.probabilityProfit + result.probabilityLoss + result.probabilityOther, 1e-9)
    assertTrue(result.expectedNetReturnPct > 0.0)
    assertFalse(result.evidenceSufficient)
  }

  @Test fun probabilityModelUsesThreeClassesAndChronologicalHoldout() {
    val rows = (0 until 90).map { i ->
      val outcome = when (i % 3) { 0 -> 12.0; 1 -> -9.0; else -> 0.0 }
      TradePredictionEntity(
        predictionId = "p-$i",
        mint = if (i % 2 == 0) "mint-a" else "mint-b",
        mode = "PAPER",
        createdAtMillis = (i + 1).toLong(),
        marketRegime = when (i % 3) {
          0 -> MarketRegime.BULLISH_MOMENTUM.name
          1 -> MarketRegime.BEARISH_MOMENTUM.name
          else -> MarketRegime.SIDEWAYS.name
        },
        momentumPct = when (i % 3) { 0 -> 5.0; 1 -> -5.0; else -> 0.0 },
        volatilityPct = 2.0,
        liquidityChangePct = when (i % 3) { 0 -> 2.0; 1 -> -2.0; else -> 0.0 },
        probabilityProfit = 0.5,
        probabilityLoss = 0.3,
        probabilityOther = 0.2,
        confidence = 0.2,
        expectedNetReturnPct = 0.0,
        outcomeNetReturnPct = outcome,
        resolvedAtMillis = 100L + i
      )
    }
    val base = ProbabilityEngine.estimate(30, 30, 30, 12.0, 9.0, 1.0)
    val result = ProbabilityEngine.estimateConditioned(
      base = base, resolved = rows, mint = "mint-a",
      regime = MarketRegime.SIDEWAYS, momentumPct = 1.0,
      volatilityPct = 3.0, liquidityChangePct = 0.5,
      predictionAtMillis = 1_000L
    )
    assertTrue(result.modelApplied)
    assertEquals(90, result.trainingSampleCount)
    assertNotNull(result.calibrationBrierScore)
    assertNotNull(result.baselineBrierScore)
    assertTrue(result.evidenceSufficient)
    assertEquals(1.0,
      result.probabilityProfit + result.probabilityLoss + result.probabilityOther, 1e-9)
  }

  @Test fun probabilityModelDoesNotTrainOnFutureForecasts() {
    val futureRows = (0 until 90).map { i ->
      TradePredictionEntity(
        predictionId = "future-$i", mint = "mint-a", mode = "PAPER",
        createdAtMillis = 10_000L + i,
        marketRegime = MarketRegime.SIDEWAYS.name,
        momentumPct = 1.0, volatilityPct = 2.0, liquidityChangePct = 1.0,
        probabilityProfit = 0.5, probabilityLoss = 0.3, probabilityOther = 0.2,
        confidence = 0.1, expectedNetReturnPct = 0.0,
        outcomeNetReturnPct = if (i % 2 == 0) 5.0 else -5.0
      )
    }
    val base = ProbabilityEngine.estimate(2, 2, 0, 5.0, 5.0, 1.0)
    val result = ProbabilityEngine.estimateConditioned(
      base, futureRows, "mint-a", MarketRegime.SIDEWAYS, 1.0, 2.0, 1.0,
      predictionAtMillis = 1_000L
    )
    assertFalse(result.modelApplied)
    assertEquals(0, result.trainingSampleCount)
  }

  @Test fun probabilityCalibrationMeasuresResolvedForecasts() {
    val result = ProbabilityEngine.calibrate(listOf(0.8 to true, 0.7 to false))
    assertEquals(2, result.sampleCount)
    assertTrue(result.brierScore > 0.0)
    assertTrue(result.calibrationBias > 0.0)
  }

  @Test fun tournamentPenalizesDrawdownAndSmallSamples() {
    val ranking = StrategyTournament.rank(listOf(
      StrategyResult("small-lucky", listOf(20.0, 15.0)),
      StrategyResult("steady", List(30) { if (it % 4 == 0) -1.0 else 1.0 })
    ))
    assertEquals("steady", ranking.first().strategyId)
    assertEquals(30, ranking.first().trades)
    assertTrue(ranking.first().eligibleForPromotion)
    assertFalse(ranking.last().eligibleForPromotion)
  }

  @Test fun fractionalKellyIsBoundedByRiskWalletAndConfiguredSize() {
    val result = FractionalKellyEngine.calculate(
      probabilityProfit = 0.65, averageWinPct = 20.0, averageLossPct = 10.0,
      walletBalanceSol = 10.0, riskPerTradePct = 1.0, stopLossPct = 20.0,
      maxTradeSizeSol = 5.0, spendableSol = 8.0
    )
    assertTrue(result.fullKellyFraction > 0.0)
    assertTrue(result.fractionalKellyFraction <= 0.25)
    assertTrue(result.recommendedSizeSol <= 0.5)
    assertTrue(result.recommendedSizeSol <= 5.0)
  }

  @Test fun halfAndFullKellyScaleFractionWithoutBypassingRiskCaps() {
    fun allocation(fraction: Double) = FractionalKellyEngine.calculate(
      probabilityProfit = 0.65, averageWinPct = 20.0, averageLossPct = 10.0,
      walletBalanceSol = 10.0, riskPerTradePct = 10.0, stopLossPct = 20.0,
      maxTradeSizeSol = 5.0, spendableSol = 8.0, fraction = fraction
    )
    val quarter = allocation(0.25)
    val half = allocation(0.50)
    val full = allocation(1.0)
    assertEquals(quarter.fractionalKellyFraction * 2.0, half.fractionalKellyFraction, 1e-9)
    assertEquals(quarter.fractionalKellyFraction * 4.0, full.fractionalKellyFraction, 1e-9)
    assertTrue(full.recommendedSizeSol <= 5.0)
    assertTrue(full.recommendedSizeSol <= 8.0)
  }

  @Test fun fractionalKellyReturnsZeroForInvalidRiskInputs() {
    val result = FractionalKellyEngine.calculate(
      probabilityProfit = 0.65, averageWinPct = 20.0, averageLossPct = 10.0,
      walletBalanceSol = 10.0, riskPerTradePct = 1.0, stopLossPct = 0.0,
      maxTradeSizeSol = 5.0, spendableSol = 8.0
    )
    assertEquals(0.0, result.recommendedSizeSol, 0.0)
    assertFalse(result.edgeAvailable)
  }

  @Test fun fractionalKellySeparatesBreakEvenProbabilityFromLossProbability() {
    fun allocation(lossProbability: Double?) = FractionalKellyEngine.calculate(
      probabilityProfit = 0.65, averageWinPct = 20.0, averageLossPct = 10.0,
      walletBalanceSol = 10.0, riskPerTradePct = 10.0, stopLossPct = 20.0,
      maxTradeSizeSol = 5.0, spendableSol = 8.0, fraction = 1.0,
      probabilityLoss = lossProbability
    )
    val conservativeBinary = allocation(null)
    val threeClass = allocation(0.20)
    assertTrue(threeClass.fullKellyFraction > conservativeBinary.fullKellyFraction)
  }

  @Test fun fractionalKellyReturnsZeroWhenThereIsNoPositiveEdge() {
    val result = FractionalKellyEngine.calculate(
      probabilityProfit = 0.20, averageWinPct = 10.0, averageLossPct = 20.0,
      walletBalanceSol = 10.0, riskPerTradePct = 1.0, stopLossPct = 20.0,
      maxTradeSizeSol = 5.0, spendableSol = 8.0
    )
    assertEquals(0.0, result.fractionalKellyFraction, 0.0)
    assertEquals(0.0, result.recommendedSizeSol, 0.0)
  }

  @Test fun fractionalKellyRejectsTradeWhenRoundTripCostsEliminateNetWin() {
    val result = FractionalKellyEngine.calculate(
      probabilityProfit = 0.70,
      averageWinPct = 2.0,
      averageLossPct = 10.0,
      walletBalanceSol = 10.0,
      riskPerTradePct = 1.0,
      stopLossPct = 20.0,
      maxTradeSizeSol = 5.0,
      spendableSol = 8.0,
      roundTripCostPct = 3.5
    )
    assertEquals(0.0, result.fullKellyFraction, 0.0)
    assertEquals(0.0, result.recommendedSizeSol, 0.0)
    assertFalse(result.edgeAvailable)
  }

  @Test fun exitQualityMeasuresProfitCaptureAndGiveback() {
    val result = ExitQualityEngine.summarize(listOf(
      Triple(20.0, 40.0, -5.0), Triple(10.0, 20.0, -8.0)
    ))
    assertEquals(2, result.sampleCount)
    assertEquals(50.0, result.averageCapturePct, 0.001)
    assertEquals(15.0, result.averageGivebackPct, 0.001)
    assertEquals(-6.5, result.averageAdverseExcursionPct, 0.001)
  }
}
