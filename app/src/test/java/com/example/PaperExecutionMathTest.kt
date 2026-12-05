package com.example

import com.example.engine.PaperExecutionMath
import org.junit.Assert.assertEquals
import org.junit.Test

class PaperExecutionMathTest {
  @Test
  fun fullSell_reconcilesBuyAndSellWalletDeltasToNetPnl() {
    // Values correspond to the displayed forensic example, within UI rounding.
    val investedCostBasis = 0.00238537
    val grossSellProceeds = 0.00203838
    val sellFee = 0.00008038
    val expectedNetProceeds = grossSellProceeds - sellFee

    val settlement = PaperExecutionMath.settleSell(
      currentValueSol = grossSellProceeds,
      investedCostBasisSol = investedCostBasis,
      sellFraction = 1.0,
      estimatedFeeSol = sellFee
    )

    val buyWalletDelta = -investedCostBasis
    val sellWalletDelta = settlement.netProceedsSol
    val ledgerNetCashFlow = buyWalletDelta + sellWalletDelta

    assertEquals(expectedNetProceeds, settlement.netProceedsSol, 1e-12)
    assertEquals(settlement.netPnlSol, ledgerNetCashFlow, 1e-12)
    assertEquals(-0.00042737, settlement.netPnlSol, 1e-12)
  }

  @Test
  fun partialSell_allocatesCostBasisAndFeeOnlyToSoldFraction() {
    val settlement = PaperExecutionMath.settleSell(
      currentValueSol = 0.01,
      investedCostBasisSol = 0.008,
      sellFraction = 0.25,
      estimatedFeeSol = 0.0001
    )

    assertEquals(0.002, settlement.costBasisSoldSol, 1e-12)
    assertEquals(0.0025, settlement.grossProceedsSol, 1e-12)
    assertEquals(0.0024, settlement.netProceedsSol, 1e-12)
    assertEquals(0.0004, settlement.netPnlSol, 1e-12)
  }

  @Test
  fun sellFeeIsNotSubtractedTwice() {
    val settlement = PaperExecutionMath.settleSell(
      currentValueSol = 0.005,
      investedCostBasisSol = 0.004,
      sellFraction = 1.0,
      estimatedFeeSol = 0.0002
    )

    assertEquals(0.0048, settlement.netProceedsSol, 1e-12)
    assertEquals(0.0008, settlement.netPnlSol, 1e-12)
  }

  @Test
  fun thinPoolPriceImpactReducesPaperProceedsAndPnl() {
    val settlement = PaperExecutionMath.settleSell(
      currentValueSol = 0.010,
      investedCostBasisSol = 0.008,
      sellFraction = 1.0,
      estimatedFeeSol = 0.0001,
      estimatedPriceImpactPct = 5.0
    )

    assertEquals(5.0, settlement.estimatedPriceImpactPct, 1e-12)
    assertEquals(0.0095, settlement.grossProceedsSol, 1e-12)
    assertEquals(0.0094, settlement.netProceedsSol, 1e-12)
    assertEquals(0.0014, settlement.netPnlSol, 1e-12)
  }
}
