package com.example

import com.example.engine.BacktestEngine
import com.example.engine.MarketTick
import org.junit.Assert.*
import org.junit.Test

class BacktestEngineTest {
  private fun risingHistory(withFlow: Boolean = false): List<MarketTick> =
    (0..20).map { i ->
      val price = 1.0 + i * 0.005
      MarketTick(
        timestampMillis = 1_000L + i * 1_000L,
        price = price,
        liquidityUsd = 10_000.0 + i * 100.0,
        buyVolumeUsd = if (withFlow) 90.0 else 0.0,
        sellVolumeUsd = if (withFlow) 10.0 else 0.0,
        buyCount = if (withFlow) 9 else 0,
        sellCount = if (withFlow) 1 else 0
      )
    }

  @Test fun replaysSignalsUsingCausalWindowsAndCommonHoldingPeriod() {
    val results = BacktestEngine.run(
      mapOf("mint-a" to risingHistory()),
      roundTripCostPct = 2.0,
      holdingPeriodMillis = 10_000L,
      signalWindowMillis = 4_000L
    )
    assertTrue(results.any { it.strategyId == "A_EARLY_ENTRY" })
    assertTrue(results.any { it.strategyId == "B_MOMENTUM" })
    assertTrue(results.any { it.strategyId == "C_LIQUIDITY" })
    assertTrue(results.any { it.strategyId == "E_ENSEMBLE" })
    assertFalse(results.any { it.strategyId == "D_ORDER_FLOW" })
    assertTrue(results.first { it.strategyId == "A_EARLY_ENTRY" }.netReturnsPct.single() > 0.0)
  }

  @Test fun orderFlowStrategyAppearsOnlyWhenRealTradeFlowExists() {
    val results = BacktestEngine.run(
      mapOf("mint-a" to risingHistory(withFlow = true)),
      roundTripCostPct = 1.0,
      holdingPeriodMillis = 10_000L,
      signalWindowMillis = 4_000L
    )
    assertTrue(results.any { it.strategyId == "D_ORDER_FLOW" })
  }

  @Test fun strategyReturnsAreSortedByActualExitTimeNotMapIterationOrder() {
    val laterFalling = (0..20).map { i ->
      MarketTick(
        timestampMillis = 21_000L + i * 1_000L,
        price = 1.0 - i * 0.0025,
        liquidityUsd = 10_000.0,
        buyVolumeUsd = 0.0,
        sellVolumeUsd = 0.0
      )
    }
    val earlierRising = risingHistory()
    val results = BacktestEngine.run(
      linkedMapOf("later" to laterFalling, "earlier" to earlierRising),
      roundTripCostPct = 0.0,
      holdingPeriodMillis = 10_000L,
      signalWindowMillis = 4_000L
    )
    val earlyEntryReturns = results.first { it.strategyId == "A_EARLY_ENTRY" }.netReturnsPct
    assertTrue(earlyEntryReturns.first() > 0.0)
    assertTrue(earlyEntryReturns.last() < 0.0)
  }

  @Test fun historiesWithoutFullHoldingHorizonAreExcluded() {
    val short = risingHistory().take(5)
    val results = BacktestEngine.run(
      mapOf("short-mint" to short),
      roundTripCostPct = 0.5,
      holdingPeriodMillis = 10_000L,
      signalWindowMillis = 2_000L
    )
    assertTrue(results.isEmpty())
  }
}
