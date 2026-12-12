package com.example

import com.example.engine.DynamicExitPlan
import com.example.engine.DynamicExitPolicy
import com.example.engine.DynamicExitTrigger
import com.example.engine.ExitConfirmationDecision
import com.example.engine.ExitConfirmationTracker
import com.example.engine.LiquidityAwareExitEngine
import com.example.domain.model.HarvestProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    ceiling: Double = 25.0,
    sellPct: Double = 50.0,
    autoHarvestEnabled: Boolean = true,
    exitProfile: HarvestProfile? = null,
    mfe: Double = 0.0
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
    configuredTakeProfitSellPct = sellPct,
    momentumPct = momentum,
    volatilityPct = volatility,
    liquidityDropPct = liquidityDrop,
    cumulativeSoldPct = harvested,
    maxFavorableExcursionPct = mfe,
    autoHarvestEnabled = autoHarvestEnabled,
    exitProfile = exitProfile
  )

  @Test fun confirmedImmediateExitRemainsPendingUntilSettlementClearsIt() {
    val tracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)
    val confirmed = tracker.recordEvaluation(
      42L, DynamicExitPlan(DynamicExitTrigger.LIQUIDITY_COLLAPSE, 100)
    )
    assertTrue(confirmed is ExitConfirmationDecision.Confirmed)
    assertTrue(tracker.hasPendingDestructiveExit(42L))
    tracker.clear(42L)
    assertFalse(tracker.hasPendingDestructiveExit(42L))
  }

  @Test fun awaitingDestructiveExitBlocksRotationUntilRiskSignalResolves() {
    val tracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)
    val awaiting = tracker.recordEvaluation(
      43L, DynamicExitPlan(DynamicExitTrigger.MAX_DRAWDOWN, 100)
    )
    assertTrue(awaiting is ExitConfirmationDecision.AwaitingConfirmation)
    assertTrue(tracker.hasPendingDestructiveExit(43L))
    tracker.recordEvaluation(43L, null)
    assertFalse(tracker.hasPendingDestructiveExit(43L))
  }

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


  @Test fun manualTakeProfitHonorsConfiguredSellPercentWhenAutoHarvestIsOff() {
    val manual = evaluate(pnl = 100.0, momentum = 25.0, sellPct = 65.0, autoHarvestEnabled = false)
    assertEquals(DynamicExitTrigger.TAKE_PROFIT, manual?.trigger)
    assertEquals(65, manual?.sellPercent)
  }

  @Test fun fastScalpExitProfileRemainsActiveWhenAutoHarvestIsOff() {
    val fast = evaluate(
      pnl = 0.9, drawdown = 10.0, momentum = -2.0,
      autoHarvestEnabled = false, exitProfile = HarvestProfile.FAST_SCALP, mfe = 12.5
    )
    assertEquals(DynamicExitTrigger.BREAKEVEN_STOP, fast?.trigger)
  }

  @Test fun trendRideAllowsMoreTrailingRoomThanFastScalp() {
    val fast = evaluate(
      pnl = 8.0, drawdown = 22.0, momentum = 0.0,
      autoHarvestEnabled = false, exitProfile = HarvestProfile.FAST_SCALP
    )
    val trend = evaluate(
      pnl = 8.0, drawdown = 22.0, momentum = 0.0,
      autoHarvestEnabled = false, exitProfile = HarvestProfile.TREND_RIDE
    )
    assertEquals(DynamicExitTrigger.TRAILING_STOP, fast?.trigger)
    assertNull(trend)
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
    assertEquals(0, assessment.confirmationSamples)
  }

  @Test fun unavailableLiquidityNeverCountsAsCollapse() {
    val assessment = LiquidityAwareExitEngine.assess(listOf(100.0, 100.0, 100.0, 50.0), 0.0)
    assertEquals(false, assessment.collapsed)
    assertEquals(0, assessment.confirmationSamples)
  }

  @Test fun singleTickDrawdownDoesNotCloseUntilConfirmedOnSecondConsecutiveTick() {
    val tracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)
    val ddPlan = DynamicExitPlan(DynamicExitTrigger.MAX_DRAWDOWN, 100, 22.5)

    val first = tracker.recordEvaluation(1L, ddPlan)
    assertTrue(first is ExitConfirmationDecision.AwaitingConfirmation)
    assertEquals(1, (first as ExitConfirmationDecision.AwaitingConfirmation).currentTicks)

    // Recovery resets streak
    val hold = tracker.recordEvaluation(1L, null)
    assertTrue(hold is ExitConfirmationDecision.Hold)

    // Two consecutive ticks confirm the exit
    assertTrue(tracker.recordEvaluation(1L, ddPlan) is ExitConfirmationDecision.AwaitingConfirmation)
    val second = tracker.recordEvaluation(1L, ddPlan)
    assertTrue(second is ExitConfirmationDecision.Confirmed)
    assertEquals(2, (second as ExitConfirmationDecision.Confirmed).confirmationTicks)
  }

  @Test fun invalidQuoteResetsDestructiveExitConfirmationStreak() {
    val tracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)
    val slPlan = DynamicExitPlan(DynamicExitTrigger.STOP_LOSS, 100)

    assertTrue(tracker.recordEvaluation(7L, slPlan) is ExitConfirmationDecision.AwaitingConfirmation)
    tracker.resetOnInvalidQuote(7L)
    assertTrue(tracker.recordEvaluation(7L, slPlan) is ExitConfirmationDecision.AwaitingConfirmation)
  }

  @Test fun takeProfitAndLiquidityCollapseConfirmImmediately() {
    val tracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)
    val tp = tracker.recordEvaluation(9L, DynamicExitPlan(DynamicExitTrigger.TAKE_PROFIT, 50))
    val liq = tracker.recordEvaluation(10L, DynamicExitPlan(DynamicExitTrigger.LIQUIDITY_COLLAPSE, 100))
    assertTrue(tp is ExitConfirmationDecision.Confirmed)
    assertTrue(liq is ExitConfirmationDecision.Confirmed)
  }

  @Test fun breakevenLockProtectsTradeAfterTwentyPercentPeakGain() {
    val locked = DynamicExitPolicy.evaluate(
      pnlPct = 0.4,
      drawdownFromPeakPct = 18.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = -5.0,
      volatilityPct = 10.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 22.0,
      holdDurationMillis = 45_000L
    )
    assertEquals(DynamicExitTrigger.BREAKEVEN_STOP, locked?.trigger)
    assertEquals(100, locked?.sellPercent)

    val stillHolding = DynamicExitPolicy.evaluate(
      pnlPct = 8.0,
      drawdownFromPeakPct = 12.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.0,
      volatilityPct = 10.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 22.0,
      holdDurationMillis = 45_000L
    )
    assertNull(stillHolding)
  }

  @Test fun adaptiveTimeStopReviewsAtTwoMinutesButNeverKillsByTimeAlone() {
    assertTrue(DynamicExitPolicy.isTimeStopReviewDue(2L * 60_000L))
    assertEquals(4L * 60_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(4.0, -2.0, 0.2, 0.0))

    val atTwoMinutes = DynamicExitPolicy.evaluate(
      pnlPct = -2.0,
      drawdownFromPeakPct = 4.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.2,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 4.0,
      holdDurationMillis = 2L * 60_000L + 1_000L
    )
    assertNull(atTwoMinutes)

    val staleAtFourMinutes = DynamicExitPolicy.evaluate(
      pnlPct = -2.0,
      drawdownFromPeakPct = 4.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.2,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 4.0,
      holdDurationMillis = 4L * 60_000L + 5_000L
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, staleAtFourMinutes?.trigger)
    assertEquals(100, staleAtFourMinutes?.sellPercent)
  }

  @Test fun adaptiveTimeStopExtendsPositionsThatShowedProgress() {
    assertEquals(6L * 60_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(18.0, 1.0, 0.2, 0.0))
    assertEquals(8L * 60_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(18.0, 1.0, 12.0, 5.0))

    val activeMoonbag = DynamicExitPolicy.evaluate(
      pnlPct = 1.0,
      drawdownFromPeakPct = 5.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.2,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 25.0,
      maxFavorableExcursionPct = 18.0,
      holdDurationMillis = 5L * 60_000L
    )
    assertNull(activeMoonbag)

    val staleRemainderAtSixMinutes = DynamicExitPolicy.evaluate(
      pnlPct = 1.0,
      drawdownFromPeakPct = 5.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.2,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 25.0,
      maxFavorableExcursionPct = 18.0,
      holdDurationMillis = 6L * 60_000L
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, staleRemainderAtSixMinutes?.trigger)
  }

  @Test fun fastScalpHasNoTwoMinuteKillButStillGetsAdaptiveStaleProtection() {
    val heldBeyondTwoMinutes = DynamicExitPolicy.evaluate(
      pnlPct = 0.8,
      drawdownFromPeakPct = 2.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.5,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 4.0,
      holdDurationMillis = 2L * 60_000L + 1_000L,
      fastScalp = true
    )
    assertNull(heldBeyondTwoMinutes)

    val staleFastScalp = DynamicExitPolicy.evaluate(
      pnlPct = 0.8,
      drawdownFromPeakPct = 2.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.5,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 4.0,
      holdDurationMillis = 4L * 60_000L + 1_000L,
      fastScalp = true
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, staleFastScalp?.trigger)
  }

  @Test fun fastScalpKeepsBreakevenProtectionWithoutTimeStop() {
    val locked = DynamicExitPolicy.evaluate(
      pnlPct = 0.9,
      drawdownFromPeakPct = 10.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = -2.0,
      volatilityPct = 8.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 12.5,
      holdDurationMillis = 30_000L,
      fastScalp = true
    )
    assertEquals(DynamicExitTrigger.BREAKEVEN_STOP, locked?.trigger)
    assertEquals(100, locked?.sellPercent)

    val heldBeyondTwoMinutes = DynamicExitPolicy.evaluate(
      pnlPct = 0.8,
      drawdownFromPeakPct = 2.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.5,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      cumulativeSoldPct = 0.0,
      maxFavorableExcursionPct = 4.0,
      holdDurationMillis = 2L * 60_000L + 1_000L,
      fastScalp = true
    )
    assertNull(heldBeyondTwoMinutes)
  }
}
