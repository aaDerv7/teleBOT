package com.example

import com.example.data.local.PositionEntity
import com.example.engine.PeakCaptureLearning
import org.junit.Assert.assertEquals
import org.junit.Test

class PeakCaptureLearningTest {
  private fun closedPosition(
    givebackPct: Double,
    efficiencyPct: Double = 20.0
  ): PositionEntity {
    val entry = 10_000.0
    val peak = 20_000.0
    val lastSell = peak * (1.0 - givebackPct / 100.0)
    val originalInvested = 1.0
    val realized = originalInvested * (peak / entry - 1.0) * efficiencyPct / 100.0
    return PositionEntity(
      contractAddress = "mint",
      symbol = "TEST",
      entryMarketCapUsd = entry,
      currentMarketCapUsd = lastSell,
      peakMarketCapUsd = peak,
      investedSol = originalInvested,
      originalInvestedSol = originalInvested,
      principalSol = originalInvested,
      currentValueSol = originalInvested + realized,
      pnlPct = realized * 100.0,
      pnlSol = realized,
      realizedPnlSol = realized,
      lastSellMarketCapUsd = lastSell,
      isPaper = true,
      status = "CLOSED",
      closeReason = "MAX_DRAWDOWN"
    )
  }

  @Test fun doesNotAdjustUntilFiveCompletedSamples() {
    val profile = PeakCaptureLearning.calibrate(List(4) { closedPosition(50.0) })
    assertEquals(4, profile.sampleCount)
    assertEquals(0.0, profile.harvestBiasPct, 0.0001)
  }

  @Test fun materialPeakGivebackAndLowCaptureIncreaseHarvestBias() {
    val profile = PeakCaptureLearning.calibrate(List(6) { closedPosition(50.0, 20.0) })
    assertEquals(6, profile.sampleCount)
    assertEquals(50.0, profile.medianGivebackPct, 0.0001)
    assertEquals(20.0, profile.medianCaptureEfficiencyPct, 0.0001)
    assertEquals(11.25, profile.harvestBiasPct, 0.0001)
  }

  @Test fun learnedBiasNeverExceedsConfiguredSafetyBound() {
    val profile = PeakCaptureLearning.calibrate(List(8) { closedPosition(100.0, 0.0) })
    assertEquals(PeakCaptureLearning.MAX_HARVEST_BIAS_PCT, profile.harvestBiasPct, 0.0001)
  }
}
