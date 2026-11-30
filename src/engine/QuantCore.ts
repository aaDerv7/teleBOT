import { TradePredictionEntity } from '../types/agent';

export interface MarketTick {
  timestampMillis: number;
  price: number;
  liquidityUsd: number;
  buyVolumeUsd: number;
  sellVolumeUsd: number;
  buyCount: number;
  sellCount: number;
}

export enum MarketRegime {
  BULLISH_MOMENTUM = 'BULLISH_MOMENTUM',
  BEARISH_MOMENTUM = 'BEARISH_MOMENTUM',
  HIGH_VOLATILITY = 'HIGH_VOLATILITY',
  SIDEWAYS = 'SIDEWAYS',
  INSUFFICIENT_DATA = 'INSUFFICIENT_DATA',
}

export interface MarketFeatures {
  sampleCount: number;
  ageMillis: number;
  momentumPct: number;
  buyPressurePct: number | null;
  liquidityChangePct: number;
  volatilityPct: number;
  tradeCount: number;
  regime: MarketRegime;
  windowMillis: number;
  dataQualityPct: number;
  liquidityDataAvailable: boolean;
  orderFlowAvailable: boolean;
}

export interface ProbabilityEstimate {
  probabilityProfit: number;
  probabilityLoss: number;
  probabilityOther: number;
  confidence: number;
  expectedNetReturnPct: number;
  averageWinPct: number;
  averageLossPct: number;
  roundTripCostPct: number;
  modelApplied: boolean;
  trainingSampleCount: number;
  calibrationBrierScore: number | null;
  baselineBrierScore: number | null;
  evidenceSufficient: boolean;
}

export interface ProbabilityCalibration {
  sampleCount: number;
  brierScore: number;
  calibrationBias: number;
}

export interface KellyAllocation {
  fullKellyFraction: number;
  fractionalKellyFraction: number;
  recommendedSizeSol: number;
  edgeAvailable: boolean;
}

export interface ExitQualitySummary {
  sampleCount: number;
  averageCapturePct: number;
  averageGivebackPct: number;
  averageAdverseExcursionPct: number;
}

export interface StrategyResult {
  strategyId: string;
  netReturnsPct: number[];
}

export interface StrategyScore {
  strategyId: string;
  trades: number;
  winRatePct: number;
  expectancyPct: number;
  profitFactor: number;
  maxDrawdownPct: number;
  tournamentScore: number;
  eligibleForPromotion: boolean;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

export const MarketIntelligenceEngine = {
  DEFAULT_WINDOW_MILLIS: 15_000,
  MIN_WINDOW_MILLIS: 5_000,
  MIN_SAMPLES: 4,
  HIGH_VOLATILITY_THRESHOLD_PCT: 8.0,
  MOMENTUM_THRESHOLD_PCT: 1.5,

  analyze(
    ticks: MarketTick[],
    windowMillis = 15_000,
    minWindowMillis = 5_000
  ): MarketFeatures {
    const byTs = new Map<number, MarketTick>();
    for (const it of ticks) {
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
    const valid = Array.from(byTs.values()).sort((a, b) => a.timestampMillis - b.timestampMillis);
    if (valid.length === 0) return this.emptyFeatures(windowMillis);

    const last = valid[valid.length - 1];
    const windowStart = last.timestampMillis - windowMillis;
    const window = valid.filter((t) => t.timestampMillis >= windowStart);
    if (window.length === 0) return this.emptyFeatures(windowMillis);

    const first = window[0];
    const elapsed = Math.max(0, last.timestampMillis - first.timestampMillis);
    const enoughHistory = window.length >= this.MIN_SAMPLES && elapsed >= minWindowMillis;
    const scale = elapsed > 0 ? windowMillis / elapsed : 0.0;

    let realizedVariance = 0;
    for (let i = 0; i < window.length - 1; i++) {
      const r = Math.log(window[i + 1].price / window[i].price) * 100.0;
      if (Number.isFinite(r)) realizedVariance += r * r;
    }

    const momentum = elapsed > 0 ? Math.log(last.price / first.price) * 100.0 * scale : 0.0;
    const volatility = elapsed > 0 ? Math.sqrt(realizedVariance * scale) : 0.0;

    const liquidityAvailable = first.liquidityUsd > 0 && last.liquidityUsd > 0;
    const liquidityChange =
      liquidityAvailable && elapsed > 0 ? Math.log(last.liquidityUsd / first.liquidityUsd) * 100.0 * scale : 0.0;

    let totalBuy = 0;
    let totalSell = 0;
    let tradeCount = 0;
    for (const w of window) {
      totalBuy += w.buyVolumeUsd;
      totalSell += w.sellVolumeUsd;
      tradeCount += w.buyCount + w.sellCount;
    }
    const totalFlow = totalBuy + totalSell;
    const orderFlowAvailable = Number.isFinite(totalFlow) && totalFlow > 0;
    const buyPressure = orderFlowAvailable ? (totalBuy / totalFlow) * 100.0 : null;

    let regime: MarketRegime = MarketRegime.SIDEWAYS;
    if (!enoughHistory) {
      regime = MarketRegime.INSUFFICIENT_DATA;
    } else if (volatility >= this.HIGH_VOLATILITY_THRESHOLD_PCT) {
      regime = MarketRegime.HIGH_VOLATILITY;
    } else if (momentum >= this.MOMENTUM_THRESHOLD_PCT && (buyPressure == null || buyPressure >= 55.0)) {
      regime = MarketRegime.BULLISH_MOMENTUM;
    } else if (momentum <= -this.MOMENTUM_THRESHOLD_PCT && (buyPressure == null || buyPressure <= 45.0)) {
      regime = MarketRegime.BEARISH_MOMENTUM;
    }

    const coverage = clamp(elapsed / windowMillis, 0.0, 1.0);
    const sampleQuality = clamp(window.length / 8.0, 0.0, 1.0);
    const quality = enoughHistory ? coverage * sampleQuality * 100.0 : 0.0;

    return {
      sampleCount: window.length,
      ageMillis: elapsed,
      momentumPct: Number.isFinite(momentum) ? momentum : 0.0,
      buyPressurePct: buyPressure != null && Number.isFinite(buyPressure) ? buyPressure : null,
      liquidityChangePct: Number.isFinite(liquidityChange) ? liquidityChange : 0.0,
      volatilityPct: Number.isFinite(volatility) ? volatility : 0.0,
      tradeCount,
      regime,
      windowMillis,
      dataQualityPct: quality,
      liquidityDataAvailable: liquidityAvailable,
      orderFlowAvailable,
    };
  },

  emptyFeatures(windowMillis: number): MarketFeatures {
    return {
      sampleCount: 0,
      ageMillis: 0,
      momentumPct: 0.0,
      buyPressurePct: null,
      liquidityChangePct: 0.0,
      volatilityPct: 0.0,
      tradeCount: 0,
      regime: MarketRegime.INSUFFICIENT_DATA,
      windowMillis,
      dataQualityPct: 0.0,
      liquidityDataAvailable: false,
      orderFlowAvailable: false,
    };
  },
};

const MIN_TRAINING_SAMPLES = 30;
const MIN_CLASS_SAMPLES = 3;
const BREAK_EVEN_BAND_PCT = 0.05;
const FEATURE_COUNT = 8;
const CLASS_COUNT = 3;
const TRAINING_STEPS = 250;
const LEARNING_RATE = 0.03;
const L2 = 0.03;

interface LabeledRow {
  row: TradePredictionEntity;
  label: number;
}

function classifyReturn(returnPct: number): number {
  if (returnPct > BREAK_EVEN_BAND_PCT) return 0;
  if (returnPct < -BREAK_EVEN_BAND_PCT) return 1;
  return 2;
}

function parseRegime(value: string): MarketRegime {
  if (value in MarketRegime) return value as MarketRegime;
  return MarketRegime.INSUFFICIENT_DATA;
}

function featureVector(
  momentumPct: number,
  volatilityPct: number,
  liquidityChangePct: number,
  regime: MarketRegime
): number[] {
  return [
    1.0,
    clamp(momentumPct / 10.0, -5.0, 5.0),
    clamp(volatilityPct / 8.0, 0.0, 10.0),
    clamp(liquidityChangePct / 10.0, -5.0, 5.0),
    regime === MarketRegime.BULLISH_MOMENTUM ? 1.0 : 0.0,
    regime === MarketRegime.BEARISH_MOMENTUM ? 1.0 : 0.0,
    regime === MarketRegime.HIGH_VOLATILITY ? 1.0 : 0.0,
    regime === MarketRegime.SIDEWAYS ? 1.0 : 0.0,
  ];
}

function softmax(weights: number[][], x: number[]): number[] {
  const logits = new Array<number>(CLASS_COUNT);
  let maxLogit = -Infinity;
  for (let c = 0; c < CLASS_COUNT; c++) {
    let sum = 0;
    for (let f = 0; f < FEATURE_COUNT; f++) {
      sum += weights[c][f] * x[f];
    }
    const clamped = clamp(sum, -30.0, 30.0);
    logits[c] = clamped;
    if (clamped > maxLogit) maxLogit = clamped;
  }
  const exps = logits.map((l) => Math.exp(clamp(l - maxLogit, -60.0, 0.0)));
  const total = exps.reduce((a, b) => a + b, 0);
  if (!Number.isFinite(total) || total <= 0) return [1 / 3, 1 / 3, 1 / 3];
  return exps.map((e) => e / total);
}

function fitModel(rows: LabeledRow[]): number[][] | null {
  if (rows.length < MIN_TRAINING_SAMPLES) return null;
  const classCounts = [0, 0, 0];
  for (const r of rows) classCounts[r.label]++;
  if (classCounts.some((c) => c < MIN_CLASS_SAMPLES)) return null;

  const weights = Array.from({ length: CLASS_COUNT }, () => new Array<number>(FEATURE_COUNT).fill(0));
  for (let step = 0; step < TRAINING_STEPS; step++) {
    const gradients = Array.from({ length: CLASS_COUNT }, () => new Array<number>(FEATURE_COUNT).fill(0));
    for (const item of rows) {
      const x = featureVector(
        item.row.momentumPct,
        item.row.volatilityPct,
        item.row.liquidityChangePct,
        parseRegime(item.row.marketRegime)
      );
      const probs = softmax(weights, x);
      for (let c = 0; c < CLASS_COUNT; c++) {
        const err = probs[c] - (item.label === c ? 1.0 : 0.0);
        for (let f = 0; f < FEATURE_COUNT; f++) {
          gradients[c][f] += err * x[f];
        }
      }
    }
    for (let c = 0; c < CLASS_COUNT; c++) {
      for (let f = 0; f < FEATURE_COUNT; f++) {
        const penalty = f === 0 ? 0.0 : L2 * weights[c][f];
        weights[c][f] -= LEARNING_RATE * (gradients[c][f] / rows.length + penalty);
      }
    }
  }
  return weights;
}

function predictModel(
  weights: number[][],
  regime: MarketRegime,
  momentumPct: number,
  volatilityPct: number,
  liquidityChangePct: number
): number[] {
  return softmax(weights, featureVector(momentumPct, volatilityPct, liquidityChangePct, regime));
}

function chronologicalHoldoutBrier(rows: LabeledRow[]): { modelScore: number; baselineScore: number } | null {
  if (rows.length < 60) return null;
  const split = clamp(Math.floor(rows.length * 0.8), 30, rows.length - 1);
  const train = rows.slice(0, split);
  const test = rows.slice(split);
  const model = fitModel(train);
  if (!model) return null;

  const trainClassCounts = [0, 0, 0];
  for (const t of train) trainClassCounts[t.label]++;
  const baseline = trainClassCounts.map((c) => c / train.length);

  let modelError = 0;
  let baselineError = 0;
  for (const item of test) {
    const probs = predictModel(
      model,
      parseRegime(item.row.marketRegime),
      item.row.momentumPct,
      item.row.volatilityPct,
      item.row.liquidityChangePct
    );
    for (let c = 0; c < CLASS_COUNT; c++) {
      const actual = item.label === c ? 1.0 : 0.0;
      modelError += (probs[c] - actual) * (probs[c] - actual);
      baselineError += (baseline[c] - actual) * (baseline[c] - actual);
    }
  }
  const denominator = test.length * CLASS_COUNT;
  return { modelScore: modelError / denominator, baselineScore: baselineError / denominator };
}

function blend(a: number[], b: number[], weight: number): number[] {
  return a.map((val, idx) => val * (1.0 - weight) + b[idx] * weight);
}

function normalizeProbs(values: number[]): number[] {
  const safe = values.map((v) => (Number.isFinite(v) && v >= 0 ? v : 0.0));
  const sum = safe.reduce((a, b) => a + b, 0);
  return sum > 0 ? safe.map((v) => v / sum) : [1 / 3, 1 / 3, 1 / 3];
}

export const ProbabilityEngine = {
  estimateConditioned(params: {
    base: ProbabilityEstimate;
    resolved: TradePredictionEntity[];
    mint: string;
    regime: MarketRegime;
    momentumPct: number;
    volatilityPct: number;
    liquidityChangePct: number;
    predictionAtMillis?: number;
  }): ProbabilityEstimate {
    const {
      base,
      resolved,
      mint,
      regime,
      momentumPct,
      volatilityPct,
      liquidityChangePct,
      predictionAtMillis = Date.now(),
    } = params;

    if (
      regime === MarketRegime.INSUFFICIENT_DATA ||
      !Number.isFinite(momentumPct) ||
      !Number.isFinite(volatilityPct) ||
      !Number.isFinite(liquidityChangePct)
    ) {
      return { ...base, modelApplied: false, trainingSampleCount: 0, evidenceSufficient: false };
    }

    const rows: LabeledRow[] = resolved
      .filter(
        (it) =>
          it.createdAtMillis < predictionAtMillis &&
          (it.resolvedAtMillis == null || it.resolvedAtMillis < predictionAtMillis) &&
          it.outcomeNetReturnPct != null &&
          Number.isFinite(it.outcomeNetReturnPct) &&
          Number.isFinite(it.momentumPct) &&
          Number.isFinite(it.volatilityPct) &&
          Number.isFinite(it.liquidityChangePct)
      )
      .sort((a, b) => a.createdAtMillis - b.createdAtMillis)
      .map((it) => ({ row: it, label: classifyReturn(it.outcomeNetReturnPct ?? 0.0) }));

    const globalModel = fitModel(rows);
    if (!globalModel) {
      return {
        ...base,
        modelApplied: false,
        trainingSampleCount: rows.length,
        calibrationBrierScore: null,
        baselineBrierScore: null,
        evidenceSufficient: false,
      };
    }

    const holdoutBrier = chronologicalHoldoutBrier(rows);
    const validated = rows.length >= 60 && holdoutBrier != null && holdoutBrier.modelScore < holdoutBrier.baselineScore;
    if (!validated || !holdoutBrier) {
      return {
        ...base,
        modelApplied: false,
        trainingSampleCount: rows.length,
        calibrationBrierScore: holdoutBrier?.modelScore ?? null,
        baselineBrierScore: holdoutBrier?.baselineScore ?? null,
        evidenceSufficient: false,
      };
    }

    const globalPrediction = predictModel(globalModel, regime, momentumPct, volatilityPct, liquidityChangePct);
    const ownRows = rows.filter((r) => r.row.mint === mint);
    const ownValidation = chronologicalHoldoutBrier(ownRows);
    const ownModel =
      ownValidation != null && ownValidation.modelScore < ownValidation.baselineScore ? fitModel(ownRows) : null;
    const ownPrediction = ownModel
      ? predictModel(ownModel, regime, momentumPct, volatilityPct, liquidityChangePct)
      : null;

    const conditioned = ownPrediction
      ? blend(globalPrediction, ownPrediction, clamp(ownRows.length / (ownRows.length + 60.0), 0.0, 0.35))
      : globalPrediction;

    const globalWeight = clamp(rows.length / (rows.length + 60.0), 0.0, 0.65);
    const finalProbabilities = normalizeProbs(
      blend([base.probabilityProfit, base.probabilityLoss, base.probabilityOther], conditioned, globalWeight)
    );

    const [pWin, pLoss, pOther] = finalProbabilities;
    const expected = pWin * base.averageWinPct - pLoss * base.averageLossPct - base.roundTripCostPct;

    return {
      ...base,
      probabilityProfit: pWin,
      probabilityLoss: pLoss,
      probabilityOther: pOther,
      confidence: Math.max(base.confidence, rows.length / (rows.length + 30.0)),
      expectedNetReturnPct: expected,
      modelApplied: true,
      trainingSampleCount: rows.length,
      calibrationBrierScore: holdoutBrier.modelScore,
      baselineBrierScore: holdoutBrier.baselineScore,
      evidenceSufficient: true,
    };
  },

  calibrate(outcomes: Array<[number, boolean]>): ProbabilityCalibration {
    const valid = outcomes.filter(([p]) => Number.isFinite(p) && p >= 0 && p <= 1);
    if (valid.length === 0) return { sampleCount: 0, brierScore: 0.0, calibrationBias: 0.0 };
    let brierSum = 0;
    let biasSum = 0;
    for (const [prob, profitable] of valid) {
      const actual = profitable ? 1.0 : 0.0;
      brierSum += (prob - actual) * (prob - actual);
      biasSum += prob - actual;
    }
    return {
      sampleCount: valid.length,
      brierScore: brierSum / valid.length,
      calibrationBias: biasSum / valid.length,
    };
  },

  estimate(params: {
    wins: number;
    losses: number;
    other: number;
    averageWinPct: number;
    averageLossPct: number;
    roundTripCostPct: number;
    priorWinRate?: number;
  }): ProbabilityEstimate {
    const { wins, losses, other, averageWinPct, averageLossPct, roundTripCostPct, priorWinRate = 0.5 } = params;
    const n = wins + losses + other;
    const priorStrength = 2.0;
    const denominator = n + priorStrength;
    const pWin = (wins + priorWinRate * priorStrength) / denominator;
    const pLoss = (losses + (1.0 - priorWinRate) * priorStrength) / denominator;
    const pOther = other / denominator;
    const expected = pWin * averageWinPct - pLoss * averageLossPct - roundTripCostPct;

    return {
      probabilityProfit: pWin,
      probabilityLoss: pLoss,
      probabilityOther: pOther,
      confidence: clamp(n / (n + 30.0), 0.0, 1.0),
      expectedNetReturnPct: expected,
      averageWinPct,
      averageLossPct,
      roundTripCostPct,
      modelApplied: false,
      trainingSampleCount: n,
      calibrationBrierScore: null,
      baselineBrierScore: null,
      evidenceSufficient: n >= MIN_TRAINING_SAMPLES,
    };
  },
};

export const FractionalKellyEngine = {
  calculate(params: {
    probabilityProfit: number;
    averageWinPct: number;
    averageLossPct: number;
    walletBalanceSol: number;
    riskPerTradePct: number;
    stopLossPct: number;
    maxTradeSizeSol: number;
    spendableSol: number;
    fraction?: number;
    probabilityLoss?: number | null;
  }): KellyAllocation {
    const {
      probabilityProfit,
      averageWinPct,
      averageLossPct,
      walletBalanceSol,
      riskPerTradePct,
      stopLossPct,
      maxTradeSizeSol,
      spendableSol,
      fraction = 0.25,
      probabilityLoss = null,
    } = params;

    const inputs = [
      probabilityProfit,
      averageWinPct,
      averageLossPct,
      walletBalanceSol,
      riskPerTradePct,
      stopLossPct,
      maxTradeSizeSol,
      spendableSol,
      fraction,
    ];
    if (
      inputs.some((v) => !Number.isFinite(v)) ||
      walletBalanceSol <= 0 ||
      averageWinPct <= 0 ||
      averageLossPct <= 0 ||
      stopLossPct <= 0 ||
      riskPerTradePct <= 0 ||
      maxTradeSizeSol <= 0 ||
      spendableSol <= 0
    ) {
      return { fullKellyFraction: 0, fractionalKellyFraction: 0, recommendedSizeSol: 0, edgeAvailable: false };
    }

    const p = clamp(probabilityProfit, 0.0, 1.0);
    const q = probabilityLoss != null && Number.isFinite(probabilityLoss) ? clamp(probabilityLoss, 0.0, 1.0 - p) : 1.0 - p;
    const b = averageWinPct / averageLossPct;
    const decisiveProbability = p + q;
    const full = decisiveProbability > 0 ? clamp((p * b - q) / (b * decisiveProbability), 0.0, 1.0) : 0.0;
    const fractional = clamp(full * clamp(fraction, 0.0, 1.0), 0.0, 1.0);
    const riskBudget = walletBalanceSol * (clamp(riskPerTradePct, 0.0, 100.0) / 100.0);
    const stopFraction = clamp(stopLossPct / 100.0, 0.0001, 1.0);
    const riskCap = riskBudget / stopFraction;
    const kellyCap = walletBalanceSol * fractional;
    const rawRec = Math.min(kellyCap, riskCap, maxTradeSizeSol, spendableSol);
    const recommended = Number.isFinite(rawRec) && rawRec > 0 ? rawRec : 0.0;

    return {
      fullKellyFraction: full,
      fractionalKellyFraction: fractional,
      recommendedSizeSol: recommended,
      edgeAvailable: full > 0 && recommended >= 0.001,
    };
  },
};

export const ExitQualityEngine = {
  summarize(samples: Array<[number, number, number]>): ExitQualitySummary {
    const valid = samples.filter(
      ([realized, mfe, mae]) =>
        Number.isFinite(realized) && Number.isFinite(mfe) && Number.isFinite(mae) && mfe > 0.0
    );
    if (valid.length === 0) {
      return { sampleCount: 0, averageCapturePct: 0, averageGivebackPct: 0, averageAdverseExcursionPct: 0 };
    }
    const avgCapture =
      valid.reduce((acc, [realized, mfe]) => acc + clamp((realized / mfe) * 100.0, -100.0, 150.0), 0) / valid.length;
    const avgGiveback =
      valid.reduce((acc, [realized, mfe]) => acc + Math.max(0.0, mfe - realized), 0) / valid.length;
    const avgMae = valid.reduce((acc, [, , mae]) => acc + mae, 0) / valid.length;
    return {
      sampleCount: valid.length,
      averageCapturePct: avgCapture,
      averageGivebackPct: avgGiveback,
      averageAdverseExcursionPct: avgMae,
    };
  },
};

export const StrategyTournament = {
  MIN_PROMOTION_SAMPLES: 30,

  rank(results: StrategyResult[], drawdownPenalty = 0.35): StrategyScore[] {
    const scores: StrategyScore[] = [];
    for (const result of results) {
      const samples = result.netReturnsPct.filter((v) => Number.isFinite(v));
      if (samples.length === 0) continue;

      let equity = 1.0;
      let peak = 1.0;
      let maxDrawdown = 0.0;
      for (const pct of samples) {
        equity *= Math.max(0.0, 1.0 + pct / 100.0);
        peak = Math.max(peak, equity);
        if (peak > 0.0) maxDrawdown = Math.max(maxDrawdown, ((peak - equity) / peak) * 100.0);
      }

      const gains = samples.filter((v) => v > 0).reduce((a, b) => a + b, 0);
      const losses = -samples.filter((v) => v < 0).reduce((a, b) => a + b, 0);
      const profitFactor = losses > 0 ? gains / losses : gains > 0 ? Number.POSITIVE_INFINITY : 0.0;
      const expectancy = samples.reduce((a, b) => a + b, 0) / samples.length;
      const support = samples.length / (samples.length + 20.0);
      const score = (expectancy - maxDrawdown * drawdownPenalty) * support;
      const winCount = samples.filter((v) => v > 0).length;

      scores.push({
        strategyId: result.strategyId,
        trades: samples.length,
        winRatePct: (winCount / samples.length) * 100.0,
        expectancyPct: expectancy,
        profitFactor,
        maxDrawdownPct: maxDrawdown,
        tournamentScore: score,
        eligibleForPromotion: samples.length >= this.MIN_PROMOTION_SAMPLES,
      });
    }

    return scores.sort((a, b) => {
      if (a.eligibleForPromotion !== b.eligibleForPromotion) return a.eligibleForPromotion ? -1 : 1;
      return b.tournamentScore - a.tournamentScore;
    });
  },
};
