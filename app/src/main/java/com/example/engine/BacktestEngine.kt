package com.example.engine

/** Walk-forward style signal replay over locally captured token snapshots. */
object BacktestEngine {
  fun run(
    historyByMint: Map<String, List<MarketTick>>,
    roundTripCostPct: Double
  ): List<StrategyResult> {
    require(roundTripCostPct.isFinite() && roundTripCostPct >= 0.0)
    val strategies = linkedMapOf(
      "A_EARLY_ENTRY" to mutableListOf<Double>(),
      "B_MOMENTUM" to mutableListOf<Double>(),
      "C_LIQUIDITY" to mutableListOf<Double>(),
      "D_ORDER_FLOW" to mutableListOf<Double>(),
      "E_ENSEMBLE" to mutableListOf<Double>()
    )
    historyByMint.values.forEach { raw ->
      val ticks = raw.filter {
        it.timestampMillis > 0 && it.price.isFinite() && it.price > 0.0 &&
          it.liquidityUsd.isFinite() && it.liquidityUsd >= 0.0
      }.sortedBy { it.timestampMillis }
      if (ticks.size < 3) return@forEach
      val last = ticks.last()
      val hasFlow = ticks.any { it.buyVolumeUsd + it.sellVolumeUsd > 0.0 }
      fun momentumAt(index: Int): Double {
        val from = ticks[(index - 2).coerceAtLeast(0)].price
        return if (from > 0.0) (ticks[index].price / from - 1.0) * 100.0 else 0.0
      }
      fun liquidityChangeAt(index: Int): Double {
        val first = ticks.first().liquidityUsd
        return if (first > 0.0) (ticks[index].liquidityUsd / first - 1.0) * 100.0 else 0.0
      }
      fun record(strategy: String, entryIndex: Int?) {
        if (entryIndex == null || entryIndex >= ticks.lastIndex) return
        val entry = ticks[entryIndex].price
        if (entry <= 0.0) return
        val netReturn = (last.price / entry - 1.0) * 100.0 - roundTripCostPct
        if (netReturn.isFinite()) strategies.getValue(strategy).add(netReturn)
      }

      record("A_EARLY_ENTRY", 0)
      record("B_MOMENTUM", (2..ticks.lastIndex).firstOrNull { momentumAt(it) >= 1.5 })
      record("C_LIQUIDITY", (1..ticks.lastIndex).firstOrNull { liquidityChangeAt(it) >= 1.0 })
      if (hasFlow) {
        record("D_ORDER_FLOW", (2..ticks.lastIndex).firstOrNull { index ->
          val tick = ticks[index]
          val total = tick.buyVolumeUsd + tick.sellVolumeUsd
          total > 0.0 && tick.buyVolumeUsd / total >= 0.55 && momentumAt(index) > 0.0
        })
      }
      record("E_ENSEMBLE", (2..ticks.lastIndex).firstOrNull { index ->
        momentumAt(index) >= 1.0 && liquidityChangeAt(index) >= 0.0 &&
          (!hasFlow || ticks[index].buyVolumeUsd + ticks[index].sellVolumeUsd <= 0.0 ||
            ticks[index].buyVolumeUsd / (ticks[index].buyVolumeUsd + ticks[index].sellVolumeUsd) >= 0.50)
      })
    }
    return strategies.map { (id, returns) -> StrategyResult(id, returns.toList()) }
      .filter { it.netReturnsPct.isNotEmpty() }
  }
}
