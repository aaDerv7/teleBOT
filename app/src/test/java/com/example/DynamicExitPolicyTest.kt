package com.example

import com.example.engine.DynamicExitPolicy
import com.example.engine.DynamicExitTrigger
import com.example.engine.LiquidityAwareExitEngine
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
    liquidityDrop: Double = 0.0,
    harvested: Double = 0.0,
    ceiling: Double = 25.0
  ) = DynamicExitPolicy.evaluate(
    pnlPct = pnl,
    drawdownFromPeakPct = drawdown,
    peakAboveEntry = true,
    liquidityCollapsed = collapsed,
    stopLossPct = 30.0,
    maxDrawdownPct = ceiling,
    trailingStopPct = 25.0,
    takeProfitPct = 100.0,
    takeProfitAlreadyTaken = tpTaken,
    configuredTakeProfitSellPct = 50.0,
    momentumPct = momentum,
    volatilityPct = volatility,
    liquidityDropPct = liquidityDrop,
    cumulativeSoldPct = harvested
  )

  @Test fun emergencyExitAlwaysSellsAllRemainingTokens() {
    assertEquals(100, evaluate(collapsed = true)?.sellPercent)
    assertEquals(DynamicExitTrigger.LIQUIDITY_COLLAPSE, evaluate(collapsed = true)?.trigger)
  }

  @Test fun maxDrawdownIsAdaptiveButNeverExceedsHardCeiling() {
    val neutral = DynamicExitPolicy.dynamicMaximumDrawdownThreshold(50.0, 0.0, 0.0, 0.0, 0.0)
    val runner = DynamicExitPolicy.dynamicMaximumDrawdownThreshold(50.0, 80.0, 25.0, 0.0, 50.0)
    val weak = DynamicExitPolicy.dynamicMaximumDrawdownThreshold(50.0, 0.0, -30.0, 0.0, 0.0)
    val liquidityStress = DynamicExitPolicy.dynamicMaximumDrawdownThreshold(50.0, 0.0, -30.0, 40.0, 0.0)
    assertEquals(45.0, neutral, 0.0001)
    assertEquals(50.0, runner, 0.0001)
    assertEquals(35.0, weak, 0.0001)
    assertEquals(17.5, liquidityStress, 0.0001)
    assertEquals(50.0, runner.coerceAtMost(50.0), 0.0001)
  }

  @Test fun maxDrawdownUsesDynamicThresholdAndClosesRemainingPosition() {
    val plan = evaluate(drawdown = 22.5, ceiling = 25.0)
    assertEquals(DynamicExitTrigger.MAX_DRAWDOWN, plan?.trigger)
    assertEquals(100, plan?.sellPercent)
    assertEquals(22.5, plan?.effectiveMaxDrawdownPct ?: 0.0, 0.0001)
  }

  @Test fun strongRunnerCanUseFullConfiguredCeilingButNeverPassIt() {
    val threshold = DynamicExitPolicy.dynamicMaximumDrawdownThreshold(50.0, 80.0, 25.0, 0.0, 50.0)
    assertEquals(50.0, threshold, 0.0001)
    val capped = evaluate(drawdown = 50.0, momentum = 25.0, volatility = 80.0, harvested = 50.0, ceiling = 50.0)
    assertEquals(DynamicExitTrigger.MAX_DRAWDOWN, capped?.trigger)
    assertEquals(50.0, capped?.effectiveMaxDrawdownPct ?: 0.0, 0.0001)
  }

  @Test fun emergencyLiquidityCollapseOverridesAdaptiveDrawdown() {
    val plan = evaluate(drawdown = 1.0, collapsed = true)
    assertEquals(DynamicExitTrigger.LIQUIDITY_COLLAPSE, plan?.trigger)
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
  @Test fun singleLiquiditySpikeIsSuspectedButDoesNotTriggerCollapse() {
    val assessment = LiquidityAwareExitEngine.assess(listOf(100.0, 100.0, 100.0, 50.0), 50.0)
    assertEquals(false, assessment.collapsed)
    assertEquals(50.0, assessment.dropPct, 0.0001)
    assertEquals(1, assessment.confirmationSamples)
  }

  @Test fun twoConsecutiveLiquidityDropsConfirmCollapse() {
    val assessment = LiquidityAwareExitEngine.assess(listOf(100.0, 100.0, 100.0, 50.0, 48.0), 48.0)
    assertEquals(true, assessment.collapsed)
    assertEquals(52.0, assessment.dropPct, 0.0001)
    assertEquals(2, assessment.confirmationSamples)
    assertEquals(100.0, assessment.baselineLiquidityUsd, 0.0001)
  }

  @Test fun recoveryBetweenDropsResetsCollapseConfirmation() {
    val assessment = LiquidityAwareExitEngine.assess(listOf(100.0, 100.0, 100.0, 50.0, 90.0), 90.0)
    assertEquals(false, assessment.collapsed)
    assertEquals(0, assessment.confirmationSamples)
  }

  @Test fun missingLiquiditySampleBreaksConsecutiveConfirmation() {
    val assessment = LiquidityAwareExitEngine.assess(
      listOf(100.0, 100.0, 100.0, 50.0, 0.0, 48.0),
      48.0
    )
    assertEquals(false, assessment.collapsed)
    assertEquals(1, assessment.confirmationSamples)
  }

  @Test fun unavailableLiquidityNeverCountsAsCollapse() {
    val assessment = LiquidityAwareExitEngine.assess(listOf(100.0, 100.0, 100.0, 50.0), 0.0)
    assertEquals(false, assessment.collapsed)
    assertEquals(0, assessment.confirmationSamples)
  }

}
