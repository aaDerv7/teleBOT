export interface AdaptiveRiskDecision {
  multiplier: number;
  riskBudgetSol: number;
  riskSizedSol: number;
  legacyShadowSizeSol: number;
}

export interface LiquidityCollapseAssessment {
  collapsed: boolean;
  dropPct: number;
  currentLiquidityUsd: number;
  reason: string;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

export const UnifiedRiskExecutionEngine = {
  adaptiveRisk(params: {
    spendableSol: number;
    walletBalanceSol: number;
    riskPerTradePct: number;
    stopLossPct: number;
    volatilityPct: number;
    liquidityChangePct: number;
    probabilityProfit: number | null;
  }): AdaptiveRiskDecision {
    const spendable = Math.max(0.0, params.spendableSol);
    const riskPct = clamp(params.riskPerTradePct, 0.1, 10.0) / 100.0;
    const stopFraction = clamp(params.stopLossPct / 100.0, 0.01, 1.0);
    const volatilityPenalty = clamp((Math.max(0.0, params.volatilityPct) / 100.0) * 1.5, 0.0, 0.35);
    const liquidityPenalty = clamp((Math.max(0.0, -params.liquidityChangePct) / 100.0) * 0.75, 0.0, 0.45);
    const probabilityPenalty =
      params.probabilityProfit != null ? clamp(Math.max(0.0, 0.55 - params.probabilityProfit) * 0.8, 0.0, 0.20) : 0.0;

    const multiplier = clamp(1.0 - volatilityPenalty - liquidityPenalty - probabilityPenalty, 0.35, 1.0);
    const adaptiveBudget = spendable * riskPct * multiplier;
    const adaptiveSize = adaptiveBudget / stopFraction;
    const legacySize = (Math.max(0.0, params.walletBalanceSol) * riskPct) / stopFraction;

    return {
      multiplier,
      riskBudgetSol: adaptiveBudget,
      riskSizedSol: adaptiveSize,
      legacyShadowSizeSol: legacySize,
    };
  },

  dynamicExposureCap(
    hardCeilingSol: number,
    liquidityUsd: number,
    solPriceUsd: number,
    maxPriceImpactPct: number
  ): number {
    if (hardCeilingSol <= 0.0 || liquidityUsd <= 0.0 || solPriceUsd <= 0.0) return 0.0;
    const oneSideReserveUsd = liquidityUsd / 2.0;
    const impact = clamp(maxPriceImpactPct, 0.5, 20.0) / 100.0;
    const liquidityCapacitySol = ((oneSideReserveUsd * impact) / (1.0 - impact)) / solPriceUsd;
    return Math.max(0.0, Math.min(hardCeilingSol, liquidityCapacitySol));
  },
};

export const LiquidityAwareExitEngine = {
  assess(recentLiquidityUsd: number[], currentLiquidityUsd: number): LiquidityCollapseAssessment {
    const valid = recentLiquidityUsd.filter((v) => Number.isFinite(v) && v > 0.0);
    if (currentLiquidityUsd <= 0.0 || valid.length < 3) {
      return {
        collapsed: false,
        dropPct: 0.0,
        currentLiquidityUsd,
        reason: 'insufficient liquidity history',
      };
    }
    const prior = valid.slice(0, -1).slice(-3);
    const priorAvg = prior.length > 0 ? prior.reduce((a, b) => a + b, 0) / prior.length : 0.0;
    const baseline = priorAvg > 0.0 ? priorAvg : valid.reduce((a, b) => a + b, 0) / valid.length;
    const dropPct = Math.max(0.0, ((baseline - currentLiquidityUsd) / baseline) * 100.0);
    const collapsed = dropPct >= 45.0;
    return {
      collapsed,
      dropPct,
      currentLiquidityUsd,
      reason: collapsed ? `liquidity dropped ${dropPct.toFixed(1)}% from recent baseline` : 'liquidity within normal band',
    };
  },
};
