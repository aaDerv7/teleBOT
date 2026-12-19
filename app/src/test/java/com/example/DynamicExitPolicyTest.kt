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

  @Test fun adaptiveTimeStopReviewsAtFortyFiveSecondsAndExitsStaleCoinsInSixtyToNinetySeconds() {
    assertTrue(DynamicExitPolicy.isTimeStopReviewDue(45_000L))
    assertEquals(90_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(4.0, -2.0, 0.2, 0.0))
    assertEquals(60_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(4.0, -2.0, -0.5, 0.0))

    val atFortyFiveSeconds = DynamicExitPolicy.evaluate(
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
      holdDurationMillis = 46_000L
    )
    assertNull(atFortyFiveSeconds)

    val staleAtNinetySeconds = DynamicExitPolicy.evaluate(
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
      holdDurationMillis = 90_000L
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, staleAtNinetySeconds?.trigger)
    assertEquals(100, staleAtNinetySeconds?.sellPercent)
  }

  @Test fun adaptiveTimeStopExtendsPositionsThatShowedProgress() {
    assertEquals(3L * 60_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(18.0, 1.0, 0.2, 0.0))
    assertEquals(5L * 60_000L, DynamicExitPolicy.adaptiveTimeStopThresholdMillis(18.0, 1.0, 12.0, 5.0))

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
      holdDurationMillis = 2L * 60_000L + 30_000L
    )
    assertNull(activeMoonbag)

    val staleRemainderAtThreeMinutes = DynamicExitPolicy.evaluate(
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
      holdDurationMillis = 3L * 60_000L
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, staleRemainderAtThreeMinutes?.trigger)
  }

  @Test fun fastScalpExitsStalePositionsAtSixtySecondsAndRespectsFortyFiveSecondReview() {
    val heldAtFortyFiveSeconds = DynamicExitPolicy.evaluate(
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
      holdDurationMillis = 46_000L,
      fastScalp = true
    )
    assertNull(heldAtFortyFiveSeconds)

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
      holdDurationMillis = 61_000L,
      fastScalp = true
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, staleFastScalp?.trigger)
  }

  @Test fun fastScalpKeepsBreakevenProtectionWithoutEarlyTimeStop() {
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

    val beforeSixtySeconds = DynamicExitPolicy.evaluate(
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
      holdDurationMillis = 50_000L,
      fastScalp = true
    )
    assertNull(beforeSixtySeconds)
  }

  @Test fun nearTpLowActivityStallTriggersTakeProfitBeforeWaitingFullTimeStop() {
    // Actively climbing coin at +96% (TP = 100%, not stalled) keeps running toward +100%
    val stillClimbing = DynamicExitPolicy.evaluate(
      pnlPct = 96.0,
      drawdownFromPeakPct = 1.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 100.0,
      momentumPct = 6.0,
      volatilityPct = 12.0,
      liquidityDropPct = 0.0,
      holdDurationMillis = 40_000L,
      stagnantDurationMillis = 4_000L,
      autoHarvestEnabled = false
    )
    assertNull(stillClimbing)

    // Quiet tape (+96% with 100% TP, < 0.5% move for 20s, momentum <= 2%) locks TP immediately
    val stalledNearTp = DynamicExitPolicy.evaluate(
      pnlPct = 96.0,
      drawdownFromPeakPct = 1.0,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 100.0,
      momentumPct = 0.4,
      volatilityPct = 3.0,
      liquidityDropPct = 0.0,
      holdDurationMillis = 40_000L,
      stagnantDurationMillis = 20_500L,
      autoHarvestEnabled = false
    )
    assertEquals(DynamicExitTrigger.TAKE_PROFIT, stalledNearTp?.trigger)
    assertEquals(100, stalledNearTp?.sellPercent)
  }

  @Test fun stalledMidProfitTightensTrailingProtection() {
    val locked = DynamicExitPolicy.evaluate(
      pnlPct = 42.0,
      drawdownFromPeakPct = 5.5,
      peakAboveEntry = true,
      liquidityCollapsed = false,
      stopLossPct = 30.0,
      maxDrawdownPct = 50.0,
      trailingStopPct = 25.0,
      takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false,
      configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.2,
      volatilityPct = 5.0,
      liquidityDropPct = 0.0,
      holdDurationMillis = 35_000L,
      stagnantDurationMillis = 26_000L
    )
    assertEquals(DynamicExitTrigger.TRAILING_STOP, locked?.trigger)
  }

  @Test fun deadTapeExitMatchesProfileWindowsAndLocksTimeStop() {
    assertEquals(10_000L, DynamicExitPolicy.deadTapeThresholdMillis(HarvestProfile.FAST_SCALP))
    assertEquals(12_000L, DynamicExitPolicy.deadTapeThresholdMillis(HarvestProfile.ADAPTIVE))
    assertEquals(15_000L, DynamicExitPolicy.deadTapeThresholdMillis(HarvestProfile.MOMENTUM))
    assertEquals(15_000L, DynamicExitPolicy.deadTapeThresholdMillis(HarvestProfile.TREND_RIDE))

    val beforeAdaptive = DynamicExitPolicy.evaluate(
      pnlPct = 0.0, drawdownFromPeakPct = 0.0, peakAboveEntry = true, liquidityCollapsed = false,
      stopLossPct = 30.0, maxDrawdownPct = 50.0, trailingStopPct = 25.0, takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false, configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.0, volatilityPct = 1.0, liquidityDropPct = 0.0,
      holdDurationMillis = 11_000L, stagnantDurationMillis = 11_000L, exitProfile = HarvestProfile.ADAPTIVE
    )
    assertNull(beforeAdaptive)

    val fastDeadTape = DynamicExitPolicy.evaluate(
      pnlPct = 0.5, drawdownFromPeakPct = 0.5, peakAboveEntry = true, liquidityCollapsed = false,
      stopLossPct = 30.0, maxDrawdownPct = 50.0, trailingStopPct = 25.0, takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false, configuredTakeProfitSellPct = 50.0,
      momentumPct = -0.2, volatilityPct = 0.5, liquidityDropPct = 0.0,
      holdDurationMillis = 10_000L, stagnantDurationMillis = 10_000L, exitProfile = HarvestProfile.FAST_SCALP
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, fastDeadTape?.trigger)
    assertEquals(100, fastDeadTape?.sellPercent)
    assertEquals("DEAD_TAPE", fastDeadTape?.detailReason)

    // Small positive noise (+0.5%) must still exit stagnant coins at 12s under ADAPTIVE
    val adaptiveDeadTape = DynamicExitPolicy.evaluate(
      pnlPct = 1.5, drawdownFromPeakPct = 0.2, peakAboveEntry = true, liquidityCollapsed = false,
      stopLossPct = 30.0, maxDrawdownPct = 50.0, trailingStopPct = 25.0, takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false, configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.5, volatilityPct = 0.5, liquidityDropPct = 0.0,
      holdDurationMillis = 12_000L, stagnantDurationMillis = 12_000L, exitProfile = HarvestProfile.ADAPTIVE
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, adaptiveDeadTape?.trigger)
    assertEquals("DEAD_TAPE", adaptiveDeadTape?.detailReason)

    val momentumBefore15s = DynamicExitPolicy.evaluate(
      pnlPct = 0.0, drawdownFromPeakPct = 0.0, peakAboveEntry = true, liquidityCollapsed = false,
      stopLossPct = 30.0, maxDrawdownPct = 50.0, trailingStopPct = 25.0, takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false, configuredTakeProfitSellPct = 50.0,
      momentumPct = 0.0, volatilityPct = 0.5, liquidityDropPct = 0.0,
      holdDurationMillis = 14_000L, stagnantDurationMillis = 14_000L, exitProfile = HarvestProfile.MOMENTUM
    )
    assertNull(momentumBefore15s)

    val trendDeadTape = DynamicExitPolicy.evaluate(
      pnlPct = -1.0, drawdownFromPeakPct = 1.0, peakAboveEntry = true, liquidityCollapsed = false,
      stopLossPct = 30.0, maxDrawdownPct = 50.0, trailingStopPct = 25.0, takeProfitPct = 100.0,
      takeProfitAlreadyTaken = false, configuredTakeProfitSellPct = 50.0,
      momentumPct = -1.0, volatilityPct = 0.5, liquidityDropPct = 0.0,
      holdDurationMillis = 15_000L, stagnantDurationMillis = 15_000L, exitProfile = HarvestProfile.TREND_RIDE
    )
    assertEquals(DynamicExitTrigger.TIME_STOP, trendDeadTape?.trigger)
    assertEquals("DEAD_TAPE", trendDeadTape?.detailReason)
  }

  @Test fun extremeDumpStopLossAndMaxDrawdownConfirmImmediatelyInOneTick() {
    val tracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)

    val normalSl = evaluate(pnl = -31.0)!!
    assertFalse(normalSl.requireImmediateExecution)
    assertNull(normalSl.detailReason)
    assertTrue(tracker.recordEvaluation(101L, normalSl) is ExitConfirmationDecision.AwaitingConfirmation)

    // 30% SL * 1.35 = 40.5% -> immediate 1-tick confirmation
    val extremeSl = evaluate(pnl = -41.0)!!
    assertEquals(DynamicExitTrigger.STOP_LOSS, extremeSl.trigger)
    assertTrue(extremeSl.requireImmediateExecution)
    assertEquals("EXTREME_SL", extremeSl.detailReason)
    val slDecision = tracker.recordEvaluation(102L, extremeSl)
    assertTrue(slDecision is ExitConfirmationDecision.Confirmed)
    assertEquals(1, (slDecision as ExitConfirmationDecision.Confirmed).confirmationTicks)

    // ceiling 25%, neutral dynamic DD = 22.5%; 22.5 * 1.35 = 30.375%
    val extremeDd = evaluate(drawdown = 31.0, ceiling = 25.0)!!
    assertEquals(DynamicExitTrigger.MAX_DRAWDOWN, extremeDd.trigger)
    assertTrue(extremeDd.requireImmediateExecution)
    assertEquals("EXTREME_DD", extremeDd.detailReason)
    val ddDecision = tracker.recordEvaluation(103L, extremeDd)
    assertTrue(ddDecision is ExitConfirmationDecision.Confirmed)
    assertEquals(1, (ddDecision as ExitConfirmationDecision.Confirmed).confirmationTicks)
  }

  @Test fun liquidityEngineConfirmsExtremeSingleDropAndEarlyPostBuyRugs() {
    // 70%+ drop in 1 valid sample vs 3-sample baseline confirms immediately
    val extremeEstablished = LiquidityAwareExitEngine.assess(
      recentLiquidityUsd = listOf(100.0, 100.0, 100.0, 29.0),
      currentLiquidityUsd = 29.0
    )
    assertTrue(extremeEstablished.collapsed)
    assertEquals(71.0, extremeEstablished.dropPct, 0.0001)
    assertEquals(1, extremeEstablished.confirmationSamples)

    // Early post-BUY (< 3 baseline samples) without fallback stays unconfirmed
    val earlyNoFallback = LiquidityAwareExitEngine.assess(
      recentLiquidityUsd = listOf(30.0),
      currentLiquidityUsd = 30.0
    )
    assertFalse(earlyNoFallback.collapsed)

    // Early post-BUY with entry fallback: 65%+ drop in 1 sample confirms immediately
    val earlyExtreme = LiquidityAwareExitEngine.assess(
      recentLiquidityUsd = listOf(30.0),
      currentLiquidityUsd = 30.0,
      fallbackBaselineUsd = 100.0
    )
    assertTrue(earlyExtreme.collapsed)
    assertEquals(70.0, earlyExtreme.dropPct, 0.0001)

    // Early post-BUY with entry fallback: 1 normal 50% drop awaits confirmation; 2 consecutive confirm
    val earlySuspected = LiquidityAwareExitEngine.assess(
      recentLiquidityUsd = listOf(50.0),
      currentLiquidityUsd = 50.0,
      fallbackBaselineUsd = 100.0
    )
    assertFalse(earlySuspected.collapsed)
    assertEquals(1, earlySuspected.confirmationSamples)

    val earlyConfirmed = LiquidityAwareExitEngine.assess(
      recentLiquidityUsd = listOf(50.0, 48.0),
      currentLiquidityUsd = 48.0,
      fallbackBaselineUsd = 100.0
    )
    assertTrue(earlyConfirmed.collapsed)
    assertEquals(2, earlyConfirmed.confirmationSamples)
  }

  @Test fun adaptiveProfileTightensBreakevenAndTrailingUnderStress() {
    // Healthy ADAPTIVE trade at 15% MFE does not trigger breakeven yet (threshold 20%)
    val healthy = evaluate(
      pnl = 0.4, drawdown = 12.0, momentum = 2.0, liquidityDrop = 0.0,
      exitProfile = HarvestProfile.ADAPTIVE, mfe = 15.0
    )
    assertNull(healthy)

    // Stressed momentum (<= -5%) lowers ADAPTIVE breakeven activation to 15% MFE
    val weakMomentum = evaluate(
      pnl = 0.4, drawdown = 12.0, momentum = -5.0, liquidityDrop = 0.0,
      exitProfile = HarvestProfile.ADAPTIVE, mfe = 15.0
    )
    assertEquals(DynamicExitTrigger.BREAKEVEN_STOP, weakMomentum?.trigger)

    // Stressed liquidity (>= 15% drop) also lowers ADAPTIVE breakeven activation to 15% MFE
    val liqStress = evaluate(
      pnl = 0.4, drawdown = 12.0, momentum = 0.0, liquidityDrop = 15.0,
      exitProfile = HarvestProfile.ADAPTIVE, mfe = 15.0
    )
    assertEquals(DynamicExitTrigger.BREAKEVEN_STOP, liqStress?.trigger)

    // Trailing stop tightens across 10/20/35% liquidity drop bands
    val base = DynamicExitPolicy.dynamicTrailingThreshold(25.0, 50.0, 0.0, 0.0, 0.0)
    val drop10 = DynamicExitPolicy.dynamicTrailingThreshold(25.0, 50.0, 0.0, 0.0, 10.0)
    val drop20 = DynamicExitPolicy.dynamicTrailingThreshold(25.0, 50.0, 0.0, 0.0, 20.0)
    val drop35 = DynamicExitPolicy.dynamicTrailingThreshold(25.0, 50.0, 0.0, 0.0, 35.0)
    assertEquals(25.0, base, 0.0001)
    assertEquals(22.5, drop10, 0.0001)
    assertEquals(20.0, drop20, 0.0001)
    assertEquals(17.5, drop35, 0.0001)
  }
}
