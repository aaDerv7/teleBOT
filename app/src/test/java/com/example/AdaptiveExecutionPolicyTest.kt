package com.example

import com.example.engine.AdaptiveExecutionPolicy
import org.junit.Assert.*
import org.junit.Test

class AdaptiveExecutionPolicyTest {
  @Test fun slippageAdaptsToLiquidityAndVolatilityWithinHardCap() {
    val deep = AdaptiveExecutionPolicy.quote(15.0, 0.00005, 0.5, 500_000.0, 1.0, 0.0)
    val thin = AdaptiveExecutionPolicy.quote(15.0, 0.00005, 0.5, 5_000.0, 20.0, 1.0)
    assertTrue(thin.slippagePct > deep.slippagePct)
    assertTrue(thin.slippagePct <= 25.0)
  }

  @Test fun priorityFeeScalesWithUrgencyAndCongestionButRespectsOrderBudget() {
    val normal = AdaptiveExecutionPolicy.quote(15.0, 0.00005, 0.1, 50_000.0, 1.0, 0.0)
    val urgent = AdaptiveExecutionPolicy.quote(15.0, 0.00005, 0.1, 50_000.0, 1.0, 1.0)
    val congested = AdaptiveExecutionPolicy.quote(15.0, 0.00005, 0.1, 50_000.0, 1.0, 1.0, networkCongestion = 1.0)
    assertTrue(urgent.priorityFeeSol >= normal.priorityFeeSol)
    assertTrue(congested.priorityFeeSol >= urgent.priorityFeeSol)
    assertTrue(urgent.priorityFeeSol <= 0.1 * 0.002 + 1e-9)
    assertTrue(congested.priorityFeeSol <= 0.1 * 0.002 + 1e-9)
  }

  @Test fun smallWalletBalanceCapsDynamicPriorityFeeAndReportsRoundTripCost() {
    val smallWalletQuote = AdaptiveExecutionPolicy.quote(
      configuredSlippagePct = 15.0,
      configuredPriorityFeeSol = 0.001,
      orderSizeSol = 0.5,
      liquidityUsd = 8_000.0,
      volatilityPct = 5.0,
      urgency = 1.0,
      networkCongestion = 1.0,
      walletBalanceSol = 0.04
    )
    assertTrue(smallWalletQuote.priorityFeeSol <= 0.04 * 0.005 + 1e-9)
    assertTrue(smallWalletQuote.slippagePct <= AdaptiveExecutionPolicy.HARD_MAX_SLIPPAGE_PCT)
    assertTrue(smallWalletQuote.estimatedRoundTripCostPct > 2.0)
    assertTrue(smallWalletQuote.estimatedRoundTripCostSol > 0.0)
  }
}
