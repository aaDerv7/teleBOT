export const PositionPnlMath = {
  percent(totalPnlSol: number, originalInvestedSol: number): number {
    if (!Number.isFinite(totalPnlSol) || !Number.isFinite(originalInvestedSol) || originalInvestedSol <= 0) {
      return 0;
    }
    return (totalPnlSol / originalInvestedSol) * 100.0;
  },
};
