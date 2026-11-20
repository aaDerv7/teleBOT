package com.example

import com.example.engine.BacktestEngine
import com.example.engine.MarketTick
import org.junit.Assert.*
import org.junit.Test

class BacktestEngineTest {
  @Test fun replaysEarlyMomentumLiquidityAndEnsembleStrategies() {
    val history = listOf(
      MarketTick(1_000, 1.00, 10_000.0, 0.0, 0.0),
      MarketTick(2_000, 1.01, 10_200.0, 0.0, 0.0),
      MarketTick(3_000, 1.03, 10_500.0, 0.0, 0.0),
      MarketTick(4_000, 1.06, 10_900.0, 0.0, 0.0),
      MarketTick(5_000, 1.08, 11_200.0, 0.0, 0.0)
    )
    val results = BacktestEngine.run(mapOf("mint-a" to history), roundTripCostPct = 2.0)
    assertTrue(results.any { it.strategyId == "A_EARLY_ENTRY" })
    assertTrue(results.any { it.strategyId == "B_MOMENTUM" })
    assertTrue(results.any { it.strategyId == "C_LIQUIDITY" })
    assertTrue(results.any { it.strategyId == "E_ENSEMBLE" })
    assertFalse(results.any { it.strategyId == "D_ORDER_FLOW" })
    assertTrue(results.first { it.strategyId == "A_EARLY_ENTRY" }.netReturnsPct.single() > 0.0)
  }

  @Test fun orderFlowStrategyAppearsOnlyWhenTradeFlowExists() {
    val history = listOf(
      MarketTick(1_000, 1.00, 10_000.0, 0.0, 0.0),
      MarketTick(2_000, 1.01, 10_200.0, 60.0, 40.0),
      MarketTick(3_000, 1.03, 10_500.0, 80.0, 20.0),
      MarketTick(4_000, 1.06, 10_900.0, 90.0, 10.0)
    )
    val results = BacktestEngine.run(mapOf("mint-a" to history), roundTripCostPct = 2.0)
    assertTrue(results.any { it.strategyId == "D_ORDER_FLOW" })
  }
}
