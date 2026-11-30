export enum DynamicExitTrigger {
  LIQUIDITY_COLLAPSE = 'LIQUIDITY_COLLAPSE',
  MAX_DRAWDOWN = 'MAX_DRAWDOWN',
  STOP_LOSS = 'STOP_LOSS',
  TRAILING_STOP = 'TRAILING_STOP',
  TAKE_PROFIT = 'TAKE_PROFIT',
}

export interface DynamicExitPlan {
  trigger: DynamicExitTrigger;
  sellPercent: number;
  effectiveMaxDrawdownPct?: number;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

export const DynamicExitPolicy = {
  evaluate(params: {
    pnlPct: number;
    drawdownFromPeakPct: number;
    peakAboveEntry: boolean;
    liquidityCollapsed: boolean;
    stopLossPct: number;
    maxDrawdownPct: number;
    trailingStopPct: number;
    takeProfitPct: number;
    takeProfitAlreadyTaken: boolean;
    configuredTakeProfitSellPct: number;
    momentumPct: number;
    volatilityPct: number;
    liquidityDropPct: number;
    cumulativeSoldPct?: number;
  }): DynamicExitPlan | null {
    if (params.liquidityCollapsed) {
      return { trigger: DynamicExitTrigger.LIQUIDITY_COLLAPSE, sellPercent: 100 };
    }

    const dynamicMaxDrawdown = this.dynamicMaximumDrawdownThreshold(
      params.maxDrawdownPct,
      params.volatilityPct,
      params.momentumPct,
      params.liquidityDropPct,
      params.cumulativeSoldPct ?? 0
    );
    if (dynamicMaxDrawdown > 0 && params.drawdownFromPeakPct >= dynamicMaxDrawdown) {
      return {
        trigger: DynamicExitTrigger.MAX_DRAWDOWN,
        sellPercent: 100,
        effectiveMaxDrawdownPct: dynamicMaxDrawdown,
      };
    }

    if (params.pnlPct <= -params.stopLossPct) {
      return { trigger: DynamicExitTrigger.STOP_LOSS, sellPercent: 100 };
    }

    const trailingThreshold = this.dynamicTrailingThreshold(
      params.trailingStopPct,
      params.maxDrawdownPct,
      params.volatilityPct,
      params.momentumPct
    );
    if (params.peakAboveEntry && params.drawdownFromPeakPct >= trailingThreshold) {
      return { trigger: DynamicExitTrigger.TRAILING_STOP, sellPercent: 100 };
    }

    if (!params.takeProfitAlreadyTaken && params.pnlPct >= params.takeProfitPct) {
      return {
        trigger: DynamicExitTrigger.TAKE_PROFIT,
        sellPercent: this.dynamicTakeProfitSellPercent(
          params.configuredTakeProfitSellPct,
          params.momentumPct,
          params.volatilityPct,
          params.liquidityDropPct
        ),
      };
    }
    return null;
  },

  dynamicMaximumDrawdownThreshold(
    hardCeilingPct: number,
    volatilityPct: number,
    momentumPct: number,
    liquidityDropPct: number,
    cumulativeSoldPct: number
  ): number {
    if (!Number.isFinite(hardCeilingPct) || hardCeilingPct <= 0) return 0;
    const ceiling = clamp(hardCeilingPct, 1.0, 100.0);
    const volatility = Number.isFinite(volatilityPct) ? clamp(volatilityPct, 0.0, 100.0) : 0.0;
    const momentum = Number.isFinite(momentumPct) ? momentumPct : 0.0;
    const liquidityDrop = Number.isFinite(liquidityDropPct) ? Math.max(0.0, liquidityDropPct) : 0.0;
    const harvested = Number.isFinite(cumulativeSoldPct) ? clamp(cumulativeSoldPct, 0.0, 100.0) : 0.0;

    const volatilityRoom = (volatility / 100.0) * 0.10;
    const momentumRoom =
      momentum >= 20.0 ? 0.10 :
      momentum >= 5.0 ? 0.05 :
      momentum <= -25.0 ? -0.20 :
      momentum <= -10.0 ? -0.05 : 0.0;
    const liquidityPenalty =
      liquidityDrop >= 35.0 ? 0.35 :
      liquidityDrop >= 20.0 ? 0.20 :
      liquidityDrop >= 10.0 ? 0.10 : 0.0;
    const realizedHarvestRoom = (harvested / 100.0) * 0.10;
    const multiplier = clamp(0.90 + volatilityRoom + momentumRoom + realizedHarvestRoom - liquidityPenalty, 0.35, 1.0);
    return clamp(ceiling * multiplier, Math.min(1.0, ceiling), ceiling);
  },

  dynamicTrailingThreshold(
    basePct: number,
    maxDrawdownPct: number,
    volatilityPct: number,
    momentumPct: number
  ): number {
    const volatilityAdjustment = (clamp(volatilityPct, 0.0, 100.0) / 100.0) * 0.35;
    const momentumAdjustment =
      momentumPct >= 20.0 ? 0.15 :
      momentumPct <= -10.0 ? -0.20 : 0.0;
    const hardCeiling = Number.isFinite(maxDrawdownPct) && maxDrawdownPct > 0 ? maxDrawdownPct : basePct;
    return clamp(Math.max(3.0, basePct) * (1.0 + volatilityAdjustment + momentumAdjustment), 3.0, Math.max(3.0, hardCeiling));
  },

  dynamicTakeProfitSellPercent(
    configuredPct: number,
    momentumPct: number,
    volatilityPct: number,
    liquidityDropPct: number
  ): number {
    const base = clamp(configuredPct, 10.0, 100.0);
    const momentumFactor =
      momentumPct >= 20.0 ? 0.65 :
      momentumPct >= 5.0 ? 0.80 :
      momentumPct <= -10.0 ? 1.25 : 1.0;
    const volatilityFactor =
      volatilityPct >= 50.0 ? 1.15 :
      volatilityPct >= 25.0 ? 1.05 : 1.0;
    const liquidityFactor = liquidityDropPct >= 20.0 ? 1.25 : 1.0;
    return clamp(Math.trunc(base * momentumFactor * volatilityFactor * liquidityFactor), 10, 100);
  },
};
