export interface PaperSellSettlement {
  sellFraction: number;
  costBasisSoldSol: number;
  grossProceedsSol: number;
  estimatedFeeSol: number;
  netProceedsSol: number;
  netPnlSol: number;
  netPnlPct: number;
}

export const PaperExecutionMath = {
  settleSell(
    currentValueSol: number,
    investedCostBasisSol: number,
    sellFraction: number,
    estimatedFeeSol: number
  ): PaperSellSettlement {
    const fraction = Math.min(1.0, Math.max(0.05, sellFraction));
    const costBasis = Math.max(0, investedCostBasisSol) * fraction;
    const grossProceeds = Math.max(0, currentValueSol) * fraction;
    const fee = Math.max(0, estimatedFeeSol);
    const netProceeds = Math.max(0, grossProceeds - fee);
    const netPnl = netProceeds - costBasis;
    const netPnlPct = costBasis > 0 ? (netPnl / costBasis) * 100.0 : -100.0;

    return {
      sellFraction: fraction,
      costBasisSoldSol: costBasis,
      grossProceedsSol: grossProceeds,
      estimatedFeeSol: fee,
      netProceedsSol: netProceeds,
      netPnlSol: netPnl,
      netPnlPct,
    };
  },
};
