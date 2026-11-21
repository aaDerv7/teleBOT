package com.example

import com.example.engine.*
import org.junit.Assert.*
import org.junit.Test

class QuantCoreTest {
  @Test fun marketFeaturesDetectPositiveMomentumAndBuyPressure() {
    val ticks = listOf(
      MarketTick(1_000, 1.0, 10_000.0, 80.0, 20.0, 8, 2),
      MarketTick(2_000, 1.02, 10_500.0, 90.0, 10.0, 9, 1),
      MarketTick(3_000, 1.04, 11_000.0, 100.0, 10.0, 10, 1),
      MarketTick(4_000, 1.06, 12_000.0, 120.0, 10.0, 12, 1)
    )
    val result = MarketIntelligenceEngine.analyze(ticks)
    assertEquals(MarketRegime.BULLISH_MOMENTUM, result.regime)
    assertTrue(result.momentumPct > 5.0)
    assertTrue((result.buyPressurePct ?: 0.0) > 80.0)
    assertTrue(result.liquidityChangePct > 0.0)
  }

  @Test fun missingOrderFlowStaysUnknownWithoutBlockingMomentumRegime() {
    val ticks = listOf(
      MarketTick(1_000, 1.0, 10_000.0, 0.0, 0.0),
      MarketTick(2_000, 1.02, 10_100.0, 0.0, 0.0),
      MarketTick(3_000, 1.04, 10_200.0, 0.0, 0.0),
      MarketTick(4_000, 1.06, 10_300.0, 0.0, 0.0)
    )
    val result = MarketIntelligenceEngine.analyze(ticks)
    assertNull(result.buyPressurePct)
    assertEquals(MarketRegime.BULLISH_MOMENTUM, result.regime)
  }

  @Test fun insufficientMarketHistoryDoesNotInventRegime() {
    val result = MarketIntelligenceEngine.analyze(listOf(MarketTick(1, 1.0, 100.0, 1.0, 1.0)))
    assertEquals(MarketRegime.INSUFFICIENT_DATA, result.regime)
  }

  @Test fun probabilityUsesBayesianPriorAndSeparatesConfidence() {
    val result = ProbabilityEngine.estimate(7, 2, 1, 12.0, 8.0, 2.0)
    assertTrue(result.probabilityProfit > result.probabilityLoss)
    assertTrue(result.confidence < 1.0)
    assertEquals(0.0, result.probabilityProfit + result.probabilityLoss + result.probabilityOther, 1.0)
    assertTrue(result.expectedNetReturnPct > 0.0)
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
    assertTrue(ranking.first().trades == 30)
    assertTrue(ranking.first().eligibleForPromotion)
    assertFalse(ranking.last().eligibleForPromotion)
  }

  @Test fun fractionalKellyIsQuarterSizedAndBoundedByRiskAndWallet() {
    val result = FractionalKellyEngine.calculate(
      probabilityProfit = 0.65,
      averageWinPct = 20.0,
      averageLossPct = 10.0,
      walletBalanceSol = 10.0,
      riskPerTradePct = 1.0,
      stopLossPct = 20.0,
      maxTradeSizeSol = 5.0,
      spendableSol = 8.0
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

  @Test fun fractionalKellyReturnsZeroWhenThereIsNoPositiveEdge() {
    val result = FractionalKellyEngine.calculate(
      probabilityProfit = 0.20,
      averageWinPct = 10.0,
      averageLossPct = 20.0,
      walletBalanceSol = 10.0,
      riskPerTradePct = 1.0,
      stopLossPct = 20.0,
      maxTradeSizeSol = 5.0,
      spendableSol = 8.0
    )
    assertEquals(0.0, result.fractionalKellyFraction, 0.0)
    assertEquals(0.0, result.recommendedSizeSol, 0.0)
  }

  @Test fun exitQualityMeasuresProfitCaptureAndGiveback() {
    val result = ExitQualityEngine.summarize(listOf(
      Triple(20.0, 40.0, -5.0),
      Triple(10.0, 20.0, -8.0)
    ))
    assertEquals(2, result.sampleCount)
    assertEquals(50.0, result.averageCapturePct, 0.001)
    assertEquals(15.0, result.averageGivebackPct, 0.001)
    assertEquals(-6.5, result.averageAdverseExcursionPct, 0.001)
  }
}
