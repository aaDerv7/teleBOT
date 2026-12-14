package com.example

import com.example.engine.SequentialEntryRecoveryPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SequentialEntryRecoveryPolicyTest {
  private fun evaluate(
    closeReason: String? = "ORDINARY_LOSS",
    regime: String? = "BULLISH_MOMENTUM",
    momentum: Double? = 2.0,
    volatility: Double? = 3.0,
    liquidity: Double? = 1.0,
    pWin: Double? = 0.65,
    pLoss: Double? = 0.20,
    ev: Double? = 1.25
  ) = SequentialEntryRecoveryPolicy.evaluate(
    closeReason, regime, momentum, volatility, liquidity, pWin, pLoss, ev
  )

  @Test fun bullishHealthyMarketWithPositiveNetEvCanRecover() {
    assertTrue(evaluate().allowed)
  }

  @Test fun sidewaysOrBearishMarketCannotRecover() {
    assertFalse(evaluate(regime = "SIDEWAYS").allowed)
    assertFalse(evaluate(regime = "BEARISH_MOMENTUM").allowed)
  }

  @Test fun momentumMustReachExistingBullishThreshold() {
    assertFalse(evaluate(momentum = 1.49).allowed)
  }

  @Test fun highVolatilityBlocksRecovery() {
    assertFalse(evaluate(volatility = 8.0).allowed)
  }

  @Test fun decliningLiquidityBlocksRecovery() {
    assertFalse(evaluate(liquidity = -0.01).allowed)
  }

  @Test fun profitProbabilityMustExceedLossProbability() {
    assertFalse(evaluate(pWin = 0.40, pLoss = 0.45).allowed)
  }

  @Test fun zeroOrNegativeNetEvCannotRecover() {
    assertFalse(evaluate(ev = 0.0).allowed)
    assertFalse(evaluate(ev = -0.1).allowed)
  }

  @Test fun terminalRiskExitCannotRecoverEvenWithStrongSignals() {
    assertFalse(evaluate(closeReason = "LIQUIDITY_COLLAPSE").allowed)
    assertFalse(evaluate(closeReason = "BOT_STOP").allowed)
  }

  @Test fun missingOrInvalidMarketEvidenceFailsClosed() {
    assertFalse(evaluate(regime = null).allowed)
    assertFalse(evaluate(momentum = null).allowed)
    assertFalse(evaluate(volatility = Double.NaN).allowed)
    assertFalse(evaluate(liquidity = null).allowed)
    assertFalse(evaluate(pWin = null).allowed)
    assertFalse(evaluate(ev = null).allowed)
  }
}
