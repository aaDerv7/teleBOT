package com.example

import com.example.data.repository.PositionPnlMath
import org.junit.Assert.assertEquals
import org.junit.Test

class PositionPnlMathTest {
  @Test fun entryLossAndRecoveryUseSameOriginalBasis() {
    assertEquals(-100.0, PositionPnlMath.percent(-1.0, 1.0), 0.0001)
    assertEquals(-50.0, PositionPnlMath.percent(-0.5, 1.0), 0.0001)
    assertEquals(0.0, PositionPnlMath.percent(0.0, 1.0), 0.0001)
    assertEquals(100.0, PositionPnlMath.percent(1.0, 1.0), 0.0001)
  }

  @Test fun partialSellDoesNotShrinkPnlPercentageDenominator() {
    val realizedProfit = 0.5
    val remainingUnrealizedProfit = 0.5
    val originalEntryCost = 1.0
    assertEquals(100.0,
      PositionPnlMath.percent(realizedProfit + remainingUnrealizedProfit, originalEntryCost),
      0.0001
    )
    // The incorrect remaining-basis denominator would show +200%.
  }

  @Test fun invalidBasisDoesNotProduceInfinityOrNan() {
    assertEquals(0.0, PositionPnlMath.percent(1.0, 0.0), 0.0)
    assertEquals(0.0, PositionPnlMath.percent(Double.NaN, 1.0), 0.0)
  }
}
