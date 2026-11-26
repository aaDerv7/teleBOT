package com.example

import com.example.engine.DynamicExitPolicy
import com.example.engine.DynamicExitTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DynamicExitPolicyTest {
  private fun evaluate(
    pnl: Double = 0.0,
    drawdown: Double = 0.0,
    collapsed: Boolean = false,
    tpTaken: Boolean = false,
    momentum: Double = 0.0,
    volatility: Double = 0.0,
    liquidityDrop: Double = 0.0
  ) = DynamicExitPolicy.evaluate(
    pnlPct = pnl,
    drawdownFromPeakPct = drawdown,
    peakAboveEntry = true,
    liquidityCollapsed = collapsed,
    stopLossPct = 30.0,
    maxDrawdownPct = 25.0,
    trailingStopPct = 25.0,
    takeProfitPct = 100.0,
    takeProfitAlreadyTaken = tpTaken,
    configuredTakeProfitSellPct = 50.0,
    momentumPct = momentum,
    volatilityPct = volatility,
    liquidityDropPct = liquidityDrop
  )

  @Test fun emergencyExitAlwaysSellsAllRemainingTokens() {
    assertEquals(100, evaluate(collapsed = true)?.sellPercent)
    assertEquals(DynamicExitTrigger.LIQUIDITY_COLLAPSE, evaluate(collapsed = true)?.trigger)
  }

  @Test fun maximumDrawdownIsEnforcedAsFullExit() {
    val plan = evaluate(drawdown = 25.0)
    assertEquals(DynamicExitTrigger.MAX_DRAWDOWN, plan?.trigger)
    assertEquals(100, plan?.sellPercent)
  }

  @Test fun stopLossIsFullExitNotRepeatedHalfSells() {
    val plan = evaluate(pnl = -30.0)
    assertEquals(DynamicExitTrigger.STOP_LOSS, plan?.trigger)
    assertEquals(100, plan?.sellPercent)
  }

  @Test fun takeProfitIsPartialAndOneShot() {
    val first = evaluate(pnl = 100.0)
    assertEquals(DynamicExitTrigger.TAKE_PROFIT, first?.trigger)
    assertEquals(50, first?.sellPercent)
    assertNull(evaluate(pnl = 120.0, tpTaken = true))
  }

  @Test fun takeProfitAdaptsToMomentumAndLiquidity() {
    val strongTrend = evaluate(pnl = 100.0, momentum = 25.0)
    val weakTrend = evaluate(pnl = 100.0, momentum = -15.0, liquidityDrop = 25.0)
    assertEquals(32, strongTrend?.sellPercent)
    assertEquals(78, weakTrend?.sellPercent)
  }

  @Test fun weakMomentumTightensTrailingExitWhileNeutralMomentumWaits() {
    val tightened = evaluate(drawdown = 20.0, momentum = -15.0)
    val neutral = evaluate(drawdown = 20.0, momentum = 0.0)
    assertEquals(DynamicExitTrigger.TRAILING_STOP, tightened?.trigger)
    assertNull(neutral)
  }

  @Test fun trailingThresholdTightensOnWeakMomentumAndWidensWithVolatility() {
    val weak = DynamicExitPolicy.dynamicTrailingThreshold(25.0, 25.0, 0.0, -15.0)
    val volatile = DynamicExitPolicy.dynamicTrailingThreshold(25.0, 25.0, 80.0, 0.0)
    assertEquals(20.0, weak, 0.0001)
    assertEquals(25.0, volatile, 0.0001)
  }
}
