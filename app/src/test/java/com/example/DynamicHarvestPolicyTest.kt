package com.example

import com.example.engine.DynamicHarvestPolicy
import com.example.engine.ProfitCaptureAnalytics
import org.junit.Assert.*
import org.junit.Test

class DynamicHarvestPolicyTest {
  @Test fun targetAlwaysUsesInitialAmountAndNeverMovesBackward() {
    val first = DynamicHarvestPolicy.evaluate(100.0, 50.0, -7.0, 30.0, 0.0, 100.0, 0.0, 100.0, 0.0, 0.0)!!
    assertEquals(73.0, first.targetCumulativePct, 0.0001)
    assertEquals(0.73, first.sellFractionOfRemaining, 0.0001)

    val lowerMarketTarget = DynamicHarvestPolicy.evaluate(100.0, 50.0, 25.0, 10.0, 0.0, 100.0, 75.0, 25.0, 75.0, 75.0)
    assertNull(lowerMarketTarget)

    val higher = DynamicHarvestPolicy.evaluate(100.0, 50.0, -20.0, 30.0, 0.0, 100.0, 75.0, 25.0, 75.0, 75.0)!!
    assertEquals(85.0, higher.targetCumulativePct, 0.0001)
    assertEquals(0.40, higher.sellFractionOfRemaining, 0.0001)
  }

  @Test fun learnedPeakCaptureBiasRaisesCumulativeHarvestTarget() {
    val baseline = DynamicHarvestPolicy.evaluate(100.0, 100.0, 0.0, 0.0, 0.0, 100.0, 0.0, 100.0, 0.0, 0.0)!!
    val learned = DynamicHarvestPolicy.evaluate(100.0, 100.0, 0.0, 0.0, 0.0, 100.0, 0.0, 100.0, 0.0, 0.0, 10.0)!!
    assertEquals(45.0, baseline.targetCumulativePct, 0.0001)
    assertEquals(55.0, learned.targetCumulativePct, 0.0001)
  }

  @Test fun missingInitialTokenAmountBlocksDynamicHarvest() {
    assertNull(DynamicHarvestPolicy.evaluate(100.0, 50.0, 10.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
  }

  @Test fun inconsistentPositionRemainderBlocksHarvest() {
    assertNull(DynamicHarvestPolicy.evaluate(
      100.0, 50.0, -5.0, 20.0, 0.0,
      100.0, 75.0, 30.0, 75.0, 75.0
    ))
  }

  @Test fun reconciliationUsesConfirmedTokenDeltaAndRejectsOversell() {
    val first = DynamicHarvestPolicy.reconcile(100.0, 0.0, 75.0)!!
    assertEquals(75.0, first.first, 0.0001)
    assertEquals(25.0, first.second, 0.0001)
    assertNull(DynamicHarvestPolicy.reconcile(100.0, 75.0, 30.0))
  }

  @Test fun profitCaptureUsesPeakMarketCapAsAnExplicitEstimate() {
    val metrics = ProfitCaptureAnalytics.calculate(
      originalInvestedSol = 1.0,
      cumulativeRealizedPnlSol = 0.5,
      entryMarketCapUsd = 100_000.0,
      peakMarketCapUsd = 200_000.0
    )!!
    assertEquals(50.0, metrics.efficiencyPct, 0.0001)
    assertEquals(0.5, metrics.missedUpsideSol, 0.0001)
  }

  @Test fun invalidPeakCaptureInputsAreRejected() {
    assertNull(ProfitCaptureAnalytics.calculate(1.0, 0.5, 0.0, 2.0))
  }
}
