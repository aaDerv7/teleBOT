package com.example

import com.example.engine.DynamicHarvestPolicy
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
    assertEquals(0.48, higher.sellFractionOfRemaining, 0.0001)
  }

  @Test fun missingInitialTokenAmountBlocksDynamicHarvest() {
    assertNull(DynamicHarvestPolicy.evaluate(100.0, 50.0, 10.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
  }

  @Test fun reconciliationUsesConfirmedTokenDeltaAndRejectsOversell() {
    val first = DynamicHarvestPolicy.reconcile(100.0, 0.0, 75.0)!!
    assertEquals(75.0, first.first, 0.0001)
    assertEquals(25.0, first.second, 0.0001)
    assertNull(DynamicHarvestPolicy.reconcile(100.0, 75.0, 30.0))
  }
}
