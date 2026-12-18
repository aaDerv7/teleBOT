package com.example

import com.example.engine.DynamicHarvestPolicy
import com.example.domain.model.HarvestProfile
import com.example.engine.ProfitCaptureAnalytics
import org.junit.Assert.*
import org.junit.Test

class DynamicHarvestPolicyTest {
  @Test fun targetAlwaysUsesInitialAmountAndNeverMovesBackward() {
    val first = DynamicHarvestPolicy.evaluate(100.0, -7.0, 30.0, 0.0, 100.0, 0.0, 100.0, 0.0, 0.0)!!
    assertEquals(73.0, first.targetCumulativePct, 0.0001)
    assertEquals(0.73, first.sellFractionOfRemaining, 0.0001)

    val lowerMarketTarget = DynamicHarvestPolicy.evaluate(100.0, 25.0, 10.0, 0.0, 100.0, 75.0, 25.0, 75.0, 75.0)
    assertNull(lowerMarketTarget)

    val higher = DynamicHarvestPolicy.evaluate(100.0, -20.0, 30.0, 0.0, 100.0, 75.0, 25.0, 75.0, 75.0)!!
    assertEquals(85.0, higher.targetCumulativePct, 0.0001)
    assertEquals(0.40, higher.sellFractionOfRemaining, 0.0001)
  }

  @Test fun harvestCanActivateAtSmallPositiveNetProfitWithoutWaitingForTakeProfitSetting() {
    val decision = DynamicHarvestPolicy.evaluate(
      pnlPct = 2.5,
      momentumPct = 0.0,
      volatilityPct = 0.0,
      liquidityDropPct = 0.0,
      initialTokenAmount = 100.0,
      confirmedSoldTokenAmount = 0.0,
      remainingTokenAmount = 100.0,
      cumulativeSoldPct = 0.0,
      lastQuantSellTargetPct = 0.0
    )
    assertNotNull(decision)
    assertEquals(45.0, decision!!.targetCumulativePct, 0.0001)
  }

  @Test fun estimatedExitFeesCanTurnGrossProfitIntoNetLossAndBlockHarvest() {
    val positiveNetPct = DynamicHarvestPolicy.netProfitPctAfterExitFee(
      grossPnlSol = 0.01,
      estimatedExitFeeSol = 0.002,
      originalInvestedSol = 0.1
    )!!
    assertEquals(8.0, positiveNetPct, 0.0001)

    val negativeNetPct = DynamicHarvestPolicy.netProfitPctAfterExitFee(
      grossPnlSol = 0.001,
      estimatedExitFeeSol = 0.002,
      originalInvestedSol = 0.1
    )!!
    assertEquals(-1.0, negativeNetPct, 0.0001)
    assertNull(DynamicHarvestPolicy.evaluate(
      negativeNetPct, 0.0, 0.0, 0.0,
      100.0, 0.0, 100.0, 0.0, 0.0
    ))
  }

  @Test fun learnedPeakCaptureBiasRaisesCumulativeHarvestTarget() {
    val baseline = DynamicHarvestPolicy.evaluate(100.0, 0.0, 0.0, 0.0, 100.0, 0.0, 100.0, 0.0, 0.0)!!
    val learned = DynamicHarvestPolicy.evaluate(100.0, 0.0, 0.0, 0.0, 100.0, 0.0, 100.0, 0.0, 0.0, 10.0)!!
    assertEquals(53.0, baseline.targetCumulativePct, 0.0001)
    assertEquals(63.0, learned.targetCumulativePct, 0.0001)
  }

  @Test fun harvestProfilesChangeAggressivenessWithoutChangingCumulativeAccounting() {
    val common = mapOf(
      "pnlPct" to 12.0,
      "momentumPct" to 10.0,
      "volatilityPct" to 20.0,
      "liquidityDropPct" to 0.0,
      "initialTokenAmount" to 100.0,
      "confirmedSoldTokenAmount" to 0.0,
      "remainingTokenAmount" to 100.0,
      "cumulativeSoldPct" to 0.0,
      "lastQuantSellTargetPct" to 0.0
    )
    fun evaluate(profile: HarvestProfile) = DynamicHarvestPolicy.evaluate(
      pnlPct = common.getValue("pnlPct"),
      momentumPct = common.getValue("momentumPct"),
      volatilityPct = common.getValue("volatilityPct"),
      liquidityDropPct = common.getValue("liquidityDropPct"),
      initialTokenAmount = common.getValue("initialTokenAmount"),
      confirmedSoldTokenAmount = common.getValue("confirmedSoldTokenAmount"),
      remainingTokenAmount = common.getValue("remainingTokenAmount"),
      cumulativeSoldPct = common.getValue("cumulativeSoldPct"),
      lastQuantSellTargetPct = common.getValue("lastQuantSellTargetPct"),
      profile = profile
    )!!
    val fast = evaluate(HarvestProfile.FAST_SCALP)
    val momentum = evaluate(HarvestProfile.MOMENTUM)
    val trend = evaluate(HarvestProfile.TREND_RIDE)
    val adaptive = evaluate(HarvestProfile.ADAPTIVE)
    assertTrue(fast.targetCumulativePct > momentum.targetCumulativePct)
    assertTrue(trend.targetCumulativePct < momentum.targetCumulativePct)
    assertTrue(adaptive.targetCumulativePct in trend.targetCumulativePct..fast.targetCumulativePct)
    assertEquals(100.0, fast.alreadySoldPct + fast.remainingPctBeforeSell, 0.0001)
  }

  @Test fun missingInitialTokenAmountBlocksDynamicHarvest() {
    assertNull(DynamicHarvestPolicy.evaluate(100.0, 10.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
  }

  @Test fun inconsistentPositionRemainderBlocksHarvest() {
    assertNull(DynamicHarvestPolicy.evaluate(
      100.0, -5.0, 20.0, 0.0,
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

  @Test fun losingTradeWithTinyPeakClampsCaptureEfficiencyToZero() {
    val metrics = ProfitCaptureAnalytics.calculate(
      originalInvestedSol = 0.001228,
      cumulativeRealizedPnlSol = -0.000379,
      entryMarketCapUsd = 22_000.0,
      peakMarketCapUsd = 22_800.0
    )!!
    assertEquals(0.0, metrics.efficiencyPct, 0.0001)
    assertTrue(metrics.missedUpsideSol > 0.0004)
  }

  @Test fun invalidPeakCaptureInputsAreRejected() {
    assertNull(ProfitCaptureAnalytics.calculate(1.0, 0.5, 0.0, 2.0))
  }

  @Test fun fastScalpRaisesInitialTargetAtTwelvePercentGain() {
    val standard = DynamicHarvestPolicy.evaluate(
      pnlPct = 12.0,
      momentumPct = 0.0,
      volatilityPct = 0.0,
      liquidityDropPct = 0.0,
      initialTokenAmount = 100.0,
      confirmedSoldTokenAmount = 0.0,
      remainingTokenAmount = 100.0,
      cumulativeSoldPct = 0.0,
      lastQuantSellTargetPct = 0.0,
      fastScalp = false
    )!!
    val fastScalp = DynamicHarvestPolicy.evaluate(
      pnlPct = 12.0,
      momentumPct = 0.0,
      volatilityPct = 0.0,
      liquidityDropPct = 0.0,
      initialTokenAmount = 100.0,
      confirmedSoldTokenAmount = 0.0,
      remainingTokenAmount = 100.0,
      cumulativeSoldPct = 0.0,
      lastQuantSellTargetPct = 0.0,
      fastScalp = true
    )!!
    assertEquals(46.0, standard.targetCumulativePct, 0.0001)
    assertEquals(61.0, fastScalp.targetCumulativePct, 0.0001)
  }

  @Test fun requiresAtLeastTwoPostEntryRiskTicksBeforeHarvesting() {
    assertNull(DynamicHarvestPolicy.evaluate(
      pnlPct = 150.0,
      momentumPct = 0.0,
      volatilityPct = 0.0,
      liquidityDropPct = 0.0,
      initialTokenAmount = 100.0,
      confirmedSoldTokenAmount = 0.0,
      remainingTokenAmount = 100.0,
      cumulativeSoldPct = 0.0,
      lastQuantSellTargetPct = 0.0,
      postEntryRiskTicks = 1
    ))
    val secondTick = DynamicHarvestPolicy.evaluate(
      pnlPct = 150.0,
      momentumPct = 0.0,
      volatilityPct = 0.0,
      liquidityDropPct = 0.0,
      initialTokenAmount = 100.0,
      confirmedSoldTokenAmount = 0.0,
      remainingTokenAmount = 100.0,
      cumulativeSoldPct = 0.0,
      lastQuantSellTargetPct = 0.0,
      postEntryRiskTicks = 2
    )
    assertNotNull(secondTick)
  }

  @Test fun nearTpLowActivityStallCompletesFullHarvest() {
    val decision = DynamicHarvestPolicy.evaluate(
      pnlPct = 96.0,
      momentumPct = 0.5,
      volatilityPct = 2.0,
      liquidityDropPct = 0.0,
      initialTokenAmount = 100.0,
      confirmedSoldTokenAmount = 55.0,
      remainingTokenAmount = 45.0,
      cumulativeSoldPct = 55.0,
      lastQuantSellTargetPct = 55.0,
      postEntryRiskTicks = 4,
      stagnantDurationMillis = 20_500L,
      configuredTakeProfitPct = 100.0
    )
    assertNotNull(decision)
    assertEquals(100.0, decision!!.targetCumulativePct, 0.0001)
    assertEquals(1.0, decision.sellFractionOfRemaining, 0.0001)
  }
}
