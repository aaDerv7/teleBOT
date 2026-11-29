package com.example.engine

import kotlin.math.ln

/**
 * Causal signal replay over captured ticks.
 *
 * Signals only inspect observations at or before their entry timestamp. Every strategy is marked
 * at the first observation at/after a common holding horizon; histories without that future
 * observation are excluded instead of silently using a shorter, incomparable holding period.
 * This is an event-study backtest, not a full order-book or execution simulator.
 */
object BacktestEngine {
  private data class TimedReturn(
    val exitTimestampMillis: Long,
    val mint: String,
    val netReturnPct: Double
  )

  fun run(
    historyByMint: Map<String, List<MarketTick>>,
    roundTripCostPct: Double,
    holdingPeriodMillis: Long = 15_000L,
    signalWindowMillis: Long = 5_000L
  ): List<StrategyResult> {
    require(roundTripCostPct.isFinite() && roundTripCostPct >= 0.0)
    require(holdingPeriodMillis > 0L && signalWindowMillis > 0L)

    val strategies = linkedMapOf(
      "A_EARLY_ENTRY" to mutableListOf<TimedReturn>(),
      "B_MOMENTUM" to mutableListOf<TimedReturn>(),
      "C_LIQUIDITY" to mutableListOf<TimedReturn>(),
      "D_ORDER_FLOW" to mutableListOf<TimedReturn>(),
      "E_ENSEMBLE" to mutableListOf<TimedReturn>()
    )

    historyByMint.entries.forEach { (mint, raw) ->
      val ticks = raw.asSequence().filter {
        it.timestampMillis > 0L && it.price.isFinite() && it.price > 0.0 &&
          it.liquidityUsd.isFinite() && it.liquidityUsd >= 0.0 &&
          it.buyVolumeUsd.isFinite() && it.buyVolumeUsd >= 0.0 &&
          it.sellVolumeUsd.isFinite() && it.sellVolumeUsd >= 0.0 &&
          it.buyCount >= 0 && it.sellCount >= 0
      }.sortedBy { it.timestampMillis }
        .groupBy { it.timestampMillis }
        .values.map { it.last() }
        .sortedBy { it.timestampMillis }

      if (ticks.size < 4) return@forEach

      fun windowStart(index: Int): Int {
        val cutoff = ticks[index].timestampMillis - signalWindowMillis
        var start = index
        while (start > 0 && ticks[start - 1].timestampMillis >= cutoff) start--
        return start
      }

      fun momentumAt(index: Int): Double? {
        val start = windowStart(index)
        val elapsed = ticks[index].timestampMillis - ticks[start].timestampMillis
        if (elapsed <= 0L || elapsed < signalWindowMillis / 2) return null
        return ln(ticks[index].price / ticks[start].price) * 100.0 *
          signalWindowMillis.toDouble() / elapsed.toDouble()
      }

      fun liquidityChangeAt(index: Int): Double? {
        val start = windowStart(index)
        val first = ticks[start].liquidityUsd
        val last = ticks[index].liquidityUsd
        val elapsed = ticks[index].timestampMillis - ticks[start].timestampMillis
        if (first <= 0.0 || last <= 0.0 || elapsed < signalWindowMillis / 2) return null
        return ln(last / first) * 100.0 * signalWindowMillis.toDouble() / elapsed.toDouble()
      }

      fun buyPressureAt(index: Int): Double? {
        val start = windowStart(index)
        val buy = ticks.subList(start, index + 1).sumOf { it.buyVolumeUsd }
        val sell = ticks.subList(start, index + 1).sumOf { it.sellVolumeUsd }
        val total = buy + sell
        return if (total > 0.0 && total.isFinite()) buy / total * 100.0 else null
      }

      fun record(strategy: String, entryIndex: Int?) {
        if (entryIndex == null) return
        val entry = ticks[entryIndex]
        val exitAt = entry.timestampMillis + holdingPeriodMillis
        val exit = ticks.firstOrNull { it.timestampMillis >= exitAt } ?: return
        val grossReturn = (exit.price / entry.price - 1.0) * 100.0
        val netReturn = grossReturn - roundTripCostPct
        if (netReturn.isFinite()) {
          strategies.getValue(strategy).add(TimedReturn(exit.timestampMillis, mint, netReturn))
        }
      }

      record("A_EARLY_ENTRY", 0)

      val momentumEntry = (1 until ticks.size).firstOrNull { index ->
        (momentumAt(index) ?: Double.NEGATIVE_INFINITY) >= 1.5
      }
      record("B_MOMENTUM", momentumEntry)

      val liquidityEntry = (1 until ticks.size).firstOrNull { index ->
        (liquidityChangeAt(index) ?: Double.NEGATIVE_INFINITY) >= 1.0
      }
      record("C_LIQUIDITY", liquidityEntry)

      val orderFlowEntry = (1 until ticks.size).firstOrNull { index ->
        val pressure = buyPressureAt(index)
        pressure != null && pressure >= 55.0 &&
          (momentumAt(index) ?: Double.NEGATIVE_INFINITY) > 0.0
      }
      record("D_ORDER_FLOW", orderFlowEntry)

      val ensembleEntry = (1 until ticks.size).firstOrNull { index ->
        val momentum = momentumAt(index)
        val liquidity = liquidityChangeAt(index)
        val pressure = buyPressureAt(index)
        momentum != null && liquidity != null && momentum >= 1.0 &&
          liquidity >= 0.0 && (pressure == null || pressure >= 50.0)
      }
      record("E_ENSEMBLE", ensembleEntry)
    }

    return strategies.map { (id, returns) ->
      StrategyResult(id, returns.sortedWith(
        compareBy<TimedReturn> { it.exitTimestampMillis }.thenBy { it.mint }
      ).map { it.netReturnPct })
    }.filter { it.netReturnsPct.isNotEmpty() }
  }
}
