export interface AdaptiveExecutionQuote {
  slippagePct: number;
  priorityFeeSol: number;
  feeBudgetSol: number;
  executionRiskScorePct: number;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

export const AdaptiveExecutionPolicy = {
  quote(
    configuredSlippagePct: number,
    configuredPriorityFeeSol: number,
    orderSizeSol: number,
    liquidityUsd: number | null,
    volatilityPct = 0.0,
    urgency = 0.0,
    networkCongestion = 0.0,
    maxPriorityFeeSharePct = 0.20
  ): AdaptiveExecutionQuote {
    const safeOrder = Number.isFinite(orderSizeSol) && orderSizeSol >= 0 ? orderSizeSol : 0;
    const baseSlip = Number.isFinite(configuredSlippagePct) ? clamp(configuredSlippagePct, 1.0, 25.0) : 15.0;

    let liquidityAdjustment = 3.0;
    if (liquidityUsd != null && Number.isFinite(liquidityUsd) && liquidityUsd > 0) {
      if (liquidityUsd < 10_000) liquidityAdjustment = 4.0;
      else if (liquidityUsd < 50_000) liquidityAdjustment = 2.0;
      else if (liquidityUsd < 250_000) liquidityAdjustment = 0.0;
      else liquidityAdjustment = -2.0;
    }

    const safeVol = Number.isFinite(volatilityPct) && volatilityPct > 0 ? volatilityPct : 0;
    const volatilityAdjustment = clamp(safeVol * 0.35, 0.0, 5.0);
    const urgencyValue = clamp(Number.isFinite(urgency) ? urgency : 0, 0.0, 1.0);
    const congestionValue = clamp(Number.isFinite(networkCongestion) ? networkCongestion : 0, 0.0, 1.0);
    const urgencyAdjustment = urgencyValue * 2.0;
    const slippage = clamp(baseSlip + liquidityAdjustment + volatilityAdjustment + urgencyAdjustment, 1.0, 25.0);

    const basePriority = Number.isFinite(configuredPriorityFeeSol)
      ? Math.max(0.000001, configuredPriorityFeeSol)
      : 0.000001;
    const multiplier = 1.0 + urgencyValue * 1.5 + congestionValue * 1.5 + Math.min(10.0, safeVol) * 0.05;
    const orderCap = safeOrder * clamp(maxPriorityFeeSharePct, 0.01, 1.0) / 100.0;
    const priorityFee = Math.min(basePriority * multiplier, Math.max(0.000001, orderCap));

    let liquidityRisk = 0.45;
    if (liquidityUsd != null && Number.isFinite(liquidityUsd) && liquidityUsd > 0) {
      if (liquidityUsd < 1_000) liquidityRisk = 0.40;
      else if (liquidityUsd < 10_000) liquidityRisk = 0.25;
      else if (liquidityUsd < 50_000) liquidityRisk = 0.14;
      else if (liquidityUsd < 250_000) liquidityRisk = 0.07;
      else liquidityRisk = 0.03;
    }
    const volatilityRisk = clamp(safeVol / 100.0, 0.0, 0.25);
    const congestionRisk = congestionValue * 0.20;
    const urgencyRisk = urgencyValue * 0.08;
    const executionRiskScorePct = clamp((liquidityRisk + volatilityRisk + congestionRisk + urgencyRisk) * 100.0, 0.0, 95.0);

    return {
      slippagePct: slippage,
      priorityFeeSol: priorityFee,
      feeBudgetSol: priorityFee + 0.00001,
      executionRiskScorePct,
    };
  },
};
