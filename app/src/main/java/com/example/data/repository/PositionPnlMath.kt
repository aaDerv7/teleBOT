package com.example.data.repository

/**
 * PnL percentage is always measured against the original entry cost basis.
 * Realized partial exits remain in total PnL but never shrink the denominator.
 */
object PositionPnlMath {
  fun percent(totalPnlSol: Double, originalInvestedSol: Double): Double {
    if (!totalPnlSol.isFinite() || !originalInvestedSol.isFinite() || originalInvestedSol <= 0.0) return 0.0
    return totalPnlSol / originalInvestedSol * 100.0
  }
}
