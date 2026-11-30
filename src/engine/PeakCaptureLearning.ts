import { PositionEntity, PositionStatus } from '../types/agent';

export interface PeakCaptureLearningProfile {
  sampleCount: number;
  medianGivebackPct: number;
  medianCaptureEfficiencyPct: number;
  harvestBiasPct: number;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

function median(values: number[]): number {
  const sorted = values.filter((v) => Number.isFinite(v)).sort((a, b) => a - b);
  if (sorted.length === 0) return 0.0;
  const middle = Math.floor(sorted.length / 2);
  if (sorted.length % 2 === 0) {
    return (sorted[middle - 1] + sorted[middle]) / 2.0;
  }
  return sorted[middle];
}

export const PeakCaptureLearning = {
  MIN_SAMPLES: 5,
  MAX_HARVEST_BIAS_PCT: 15.0,

  calibrate(closedPositions: PositionEntity[]): PeakCaptureLearningProfile {
    const samples: Array<{ givebackPct: number; captureEfficiencyPct: number }> = [];

    for (const position of closedPositions) {
      if (
        position.status !== PositionStatus.CLOSED ||
        !Number.isFinite(position.entryMarketCapUsd) ||
        position.entryMarketCapUsd <= 0 ||
        !Number.isFinite(position.peakMarketCapUsd) ||
        position.peakMarketCapUsd <= position.entryMarketCapUsd ||
        position.lastSellMarketCapUsd == null ||
        !Number.isFinite(position.lastSellMarketCapUsd) ||
        position.lastSellMarketCapUsd <= 0
      ) {
        continue;
      }

      const basis =
        Number.isFinite(position.originalInvestedSol) && position.originalInvestedSol > 0
          ? position.originalInvestedSol
          : Number.isFinite(position.investedSol) && position.investedSol > 0
          ? position.investedSol
          : null;
      if (basis == null) continue;

      const realized = Number.isFinite(position.realizedPnlSol) ? position.realizedPnlSol : position.pnlSol;
      if (!Number.isFinite(realized)) continue;

      const peakPotential = basis * (position.peakMarketCapUsd / position.entryMarketCapUsd - 1.0);
      if (!Number.isFinite(peakPotential) || peakPotential <= 0) continue;

      const efficiency = clamp((realized / peakPotential) * 100.0, 0.0, 100.0);
      const giveback = clamp(
        ((position.peakMarketCapUsd - position.lastSellMarketCapUsd) / position.peakMarketCapUsd) * 100.0,
        0.0,
        100.0
      );
      samples.push({ givebackPct: giveback, captureEfficiencyPct: efficiency });
    }

    if (samples.length < this.MIN_SAMPLES) {
      return {
        sampleCount: samples.length,
        medianGivebackPct: 0.0,
        medianCaptureEfficiencyPct: 0.0,
        harvestBiasPct: 0.0,
      };
    }

    const medianGiveback = median(samples.map((s) => s.givebackPct));
    const medianEfficiency = median(samples.map((s) => s.captureEfficiencyPct));
    const givebackPenalty = Math.min(10.0, Math.max(0.0, medianGiveback - 15.0) * 0.25);
    const capturePenalty = Math.min(5.0, Math.max(0.0, 40.0 - medianEfficiency) * 0.125);
    const bias = clamp(givebackPenalty + capturePenalty, 0.0, this.MAX_HARVEST_BIAS_PCT);

    return {
      sampleCount: samples.length,
      medianGivebackPct: medianGiveback,
      medianCaptureEfficiencyPct: medianEfficiency,
      harvestBiasPct: bias,
    };
  },
};
