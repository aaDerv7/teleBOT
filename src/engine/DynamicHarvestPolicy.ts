export interface DynamicHarvestDecision {
  targetCumulativePct: number;
  alreadySoldPct: number;
  additionalInitialPct: number;
  sellFractionOfRemaining: number;
  remainingPctBeforeSell: number;
}

export interface ProfitCaptureMetrics {
  efficiencyPct: number;
  missedUpsideSol: number;
  peakPotentialPnlSol: number;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

export const DynamicHarvestPolicy = {
  evaluate(params: {
    pnlPct: number;
    momentumPct: number;
    volatilityPct: number;
    liquidityDropPct: number;
    initialTokenAmount: number;
    confirmedSoldTokenAmount: number;
    remainingTokenAmount: number;
    cumulativeSoldPct: number;
    lastQuantSellTargetPct: number;
    learnedHarvestBiasPct?: number;
  }): DynamicHarvestDecision | null {
    const {
      pnlPct,
      momentumPct,
      volatilityPct,
      liquidityDropPct,
      initialTokenAmount,
      confirmedSoldTokenAmount,
      remainingTokenAmount,
      cumulativeSoldPct,
      lastQuantSellTargetPct,
      learnedHarvestBiasPct = 0.0,
    } = params;

    if (!Number.isFinite(pnlPct) || pnlPct <= 0.0) return null;
    if (!Number.isFinite(initialTokenAmount) || initialTokenAmount <= 0.0) return null;
    if (!Number.isFinite(confirmedSoldTokenAmount) || confirmedSoldTokenAmount < 0.0) return null;
    if (!Number.isFinite(remainingTokenAmount) || remainingTokenAmount <= 0.0) return null;
    if (
      !Number.isFinite(momentumPct) ||
      !Number.isFinite(volatilityPct) ||
      !Number.isFinite(liquidityDropPct) ||
      !Number.isFinite(learnedHarvestBiasPct)
    ) {
      return null;
    }

    const tolerance = Math.max(initialTokenAmount * 0.001, 1e-9);
    const remainingFromAmounts = Math.max(0.0, initialTokenAmount - confirmedSoldTokenAmount);
    if (Math.abs(remainingFromAmounts - remainingTokenAmount) > tolerance) return null;

    const soldFromAmounts = clamp((confirmedSoldTokenAmount / initialTokenAmount) * 100.0, 0.0, 100.0);
    if (Math.abs(soldFromAmounts - clamp(cumulativeSoldPct, 0.0, 100.0)) > 0.1) return null;
    const soldPct = soldFromAmounts;

    const profitProgress = clamp(pnlPct * 0.08, 0.0, 24.0);
    const momentumRisk = clamp(-momentumPct * 0.9, -25.0, 35.0);
    const volatilityRisk = clamp(volatilityPct * 0.45, 0.0, 25.0);
    const liquidityRisk = clamp(liquidityDropPct * 0.5, 0.0, 30.0);
    const marketTarget = clamp(
      Math.round(45.0 + momentumRisk + volatilityRisk + liquidityRisk + profitProgress + clamp(learnedHarvestBiasPct, 0.0, 15.0)),
      10.0,
      100.0
    );
    const target = clamp(Math.max(marketTarget, soldPct, clamp(lastQuantSellTargetPct, 0.0, 100.0)), 0.0, 100.0);

    const finalTargetNeedsDustCleanup =
      lastQuantSellTargetPct >= 100.0 - 1e-9 && remainingTokenAmount > Math.max(initialTokenAmount * 1e-8, 1e-12);
    if ((!finalTargetNeedsDustCleanup && target <= lastQuantSellTargetPct + 1e-9) || target <= soldPct + 1e-9) {
      return null;
    }

    const additionalInitialPct = Math.max(0.0, target - soldPct);
    const remainingPct = Math.max(0.0, 100.0 - soldPct);
    if (remainingPct <= 1e-9) return null;
    const fraction = clamp(additionalInitialPct / remainingPct, 0.0, 1.0);
    if (fraction <= 0.0) return null;

    return {
      targetCumulativePct: target,
      alreadySoldPct: soldPct,
      additionalInitialPct,
      sellFractionOfRemaining: fraction,
      remainingPctBeforeSell: remainingPct,
    };
  },

  netProfitPctAfterExitFee(
    grossPnlSol: number,
    estimatedExitFeeSol: number,
    originalInvestedSol: number
  ): number | null {
    if (
      !Number.isFinite(grossPnlSol) ||
      !Number.isFinite(estimatedExitFeeSol) ||
      estimatedExitFeeSol < 0.0 ||
      !Number.isFinite(originalInvestedSol) ||
      originalInvestedSol <= 0.0
    ) {
      return null;
    }
    return ((grossPnlSol - estimatedExitFeeSol) / originalInvestedSol) * 100.0;
  },

  reconcile(
    initialTokenAmount: number,
    previouslySoldTokenAmount: number,
    newlySoldTokenAmount: number
  ): { sold: number; remaining: number } | null {
    if (
      !Number.isFinite(initialTokenAmount) ||
      initialTokenAmount <= 0.0 ||
      !Number.isFinite(previouslySoldTokenAmount) ||
      previouslySoldTokenAmount < 0.0 ||
      !Number.isFinite(newlySoldTokenAmount) ||
      newlySoldTokenAmount <= 0.0
    ) {
      return null;
    }
    const tolerance = Math.max(initialTokenAmount * 1e-8, 1e-12);
    if (newlySoldTokenAmount > initialTokenAmount - previouslySoldTokenAmount + tolerance) return null;
    const sold = Math.min(initialTokenAmount, previouslySoldTokenAmount + newlySoldTokenAmount);
    const remaining = Math.max(0.0, initialTokenAmount - sold);
    return { sold, remaining };
  },
};

export const ProfitCaptureAnalytics = {
  calculate(
    originalInvestedSol: number,
    cumulativeRealizedPnlSol: number,
    entryMarketCapUsd: number,
    peakMarketCapUsd: number
  ): ProfitCaptureMetrics | null {
    if (
      !Number.isFinite(originalInvestedSol) ||
      originalInvestedSol <= 0.0 ||
      !Number.isFinite(cumulativeRealizedPnlSol) ||
      !Number.isFinite(entryMarketCapUsd) ||
      entryMarketCapUsd <= 0.0 ||
      !Number.isFinite(peakMarketCapUsd) ||
      peakMarketCapUsd <= 0.0
    ) {
      return null;
    }
    const peakUpsidePct = Math.max(0.0, peakMarketCapUsd / entryMarketCapUsd - 1.0);
    const peakPotential = originalInvestedSol * peakUpsidePct;
    if (peakPotential <= 0.0) {
      return { efficiencyPct: 0.0, missedUpsideSol: 0.0, peakPotentialPnlSol: 0.0 };
    }
    return {
      efficiencyPct: (cumulativeRealizedPnlSol / peakPotential) * 100.0,
      missedUpsideSol: Math.max(0.0, peakPotential - cumulativeRealizedPnlSol),
      peakPotentialPnlSol: peakPotential,
    };
  },
};
