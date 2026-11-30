import { MarketTick, StrategyResult } from './QuantCore';

interface TimedReturn {
  exitTimestampMillis: number;
  mint: string;
  netReturnPct: number;
}

export const BacktestEngine = {
  run(
    historyByMint: Map<string, MarketTick[]>,
    roundTripCostPct: number,
    holdingPeriodMillis = 15_000,
    signalWindowMillis = 5_000
  ): StrategyResult[] {
    const strategies: Record<string, TimedReturn[]> = {
      A_EARLY_ENTRY: [],
      B_MOMENTUM: [],
      C_LIQUIDITY: [],
      D_ORDER_FLOW: [],
      E_ENSEMBLE: [],
    };

    for (const [mint, raw] of historyByMint.entries()) {
      const byTs = new Map<number, MarketTick>();
      for (const it of raw) {
        if (
          it.timestampMillis > 0 &&
          Number.isFinite(it.price) &&
          it.price > 0 &&
          Number.isFinite(it.liquidityUsd) &&
          it.liquidityUsd >= 0 &&
          Number.isFinite(it.buyVolumeUsd) &&
          it.buyVolumeUsd >= 0 &&
          Number.isFinite(it.sellVolumeUsd) &&
          it.sellVolumeUsd >= 0 &&
          it.buyCount >= 0 &&
          it.sellCount >= 0
        ) {
          byTs.set(it.timestampMillis, it);
        }
      }
      const ticks = Array.from(byTs.values()).sort((a, b) => a.timestampMillis - b.timestampMillis);
      if (ticks.length < 4) continue;

      const windowStart = (index: number): number => {
        const cutoff = ticks[index].timestampMillis - signalWindowMillis;
        let start = index;
        while (start > 0 && ticks[start - 1].timestampMillis >= cutoff) start--;
        return start;
      };

      const momentumAt = (index: number): number | null => {
        const start = windowStart(index);
        const elapsed = ticks[index].timestampMillis - ticks[start].timestampMillis;
        if (elapsed <= 0 || elapsed < signalWindowMillis / 2) return null;
        return Math.log(ticks[index].price / ticks[start].price) * 100.0 * (signalWindowMillis / elapsed);
      };

      const liquidityChangeAt = (index: number): number | null => {
        const start = windowStart(index);
        const first = ticks[start].liquidityUsd;
        const last = ticks[index].liquidityUsd;
        const elapsed = ticks[index].timestampMillis - ticks[start].timestampMillis;
        if (first <= 0 || last <= 0 || elapsed < signalWindowMillis / 2) return null;
        return Math.log(last / first) * 100.0 * (signalWindowMillis / elapsed);
      };

      const buyPressureAt = (index: number): number | null => {
        const start = windowStart(index);
        let buy = 0;
        let sell = 0;
        for (let i = start; i <= index; i++) {
          buy += ticks[i].buyVolumeUsd;
          sell += ticks[i].sellVolumeUsd;
        }
        const total = buy + sell;
        return total > 0 && Number.isFinite(total) ? (buy / total) * 100.0 : null;
      };

      const record = (strategy: string, entryIndex: number | null) => {
        if (entryIndex == null) return;
        const entry = ticks[entryIndex];
        const exitAt = entry.timestampMillis + holdingPeriodMillis;
        const exit = ticks.find((t) => t.timestampMillis >= exitAt);
        if (!exit) return;
        const grossReturn = (exit.price / entry.price - 1.0) * 100.0;
        const netReturn = grossReturn - roundTripCostPct;
        if (Number.isFinite(netReturn)) {
          strategies[strategy].push({ exitTimestampMillis: exit.timestampMillis, mint, netReturnPct: netReturn });
        }
      };

      record('A_EARLY_ENTRY', 0);

      let momentumEntry: number | null = null;
      for (let i = 1; i < ticks.length; i++) {
        const m = momentumAt(i);
        if (m != null && m >= 1.5) {
          momentumEntry = i;
          break;
        }
      }
      record('B_MOMENTUM', momentumEntry);

      let liquidityEntry: number | null = null;
      for (let i = 1; i < ticks.length; i++) {
        const l = liquidityChangeAt(i);
        if (l != null && l >= 1.0) {
          liquidityEntry = i;
          break;
        }
      }
      record('C_LIQUIDITY', liquidityEntry);

      let orderFlowEntry: number | null = null;
      for (let i = 1; i < ticks.length; i++) {
        const p = buyPressureAt(i);
        const m = momentumAt(i);
        if (p != null && p >= 55.0 && m != null && m > 0.0) {
          orderFlowEntry = i;
          break;
        }
      }
      record('D_ORDER_FLOW', orderFlowEntry);

      let ensembleEntry: number | null = null;
      for (let i = 1; i < ticks.length; i++) {
        const m = momentumAt(i);
        const l = liquidityChangeAt(i);
        const p = buyPressureAt(i);
        if (m != null && l != null && m >= 1.0 && l >= 0.0 && (p == null || p >= 50.0)) {
          ensembleEntry = i;
          break;
        }
      }
      record('E_ENSEMBLE', ensembleEntry);
    }

    return Object.entries(strategies)
      .map(([id, returns]) => ({
        strategyId: id,
        netReturnsPct: returns
          .sort((a, b) => a.exitTimestampMillis - b.exitTimestampMillis || a.mint.localeCompare(b.mint))
          .map((r) => r.netReturnPct),
      }))
      .filter((r) => r.netReturnsPct.length > 0);
  },
};
