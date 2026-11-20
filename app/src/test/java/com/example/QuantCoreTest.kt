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
}
