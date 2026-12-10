package com.example

import com.example.engine.CapitalOpportunityPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapitalOpportunityPolicyTest {

  @Test
  fun strongerNetEvProbabilityAndConfidenceRaiseCandidateScore() {
    val weak = CapitalOpportunityPolicy.scoreCandidate(
      expectedNetReturnPct = 2.0,
      probabilityProfit = 0.52,
      quantConfidence = 0.50,
      momentumPct = 0.0,
      liquidityChangePct = 0.0,
      riskScore = 50.0,
      riskLevel = "MEDIUM"
    )
    val strong = CapitalOpportunityPolicy.scoreCandidate(
      expectedNetReturnPct = 25.0,
      probabilityProfit = 0.82,
      quantConfidence = 0.85,
      momentumPct = 8.0,
      liquidityChangePct = 12.0,
      riskScore = 10.0,
      riskLevel = "LOW"
    )

    assertNotNull(weak)
    assertNotNull(strong)
    assertTrue(strong!! > weak!!)
  }

  @Test
  fun weakOldHoldingScoresBelowFreshProfitableMomentumPosition() {
    val weak = CapitalOpportunityPolicy.scoreHeldPosition(
      pnlPct = -4.0,
      momentumPct = -5.0,
      volatilityPct = 35.0,
      liquidityChangePct = -18.0,
      maxFavorableExcursionPct = 2.0,
      holdDurationMillis = 7L * 60_000L,
      cumulativeSoldPct = 0.0
    )
    val strong = CapitalOpportunityPolicy.scoreHeldPosition(
      pnlPct = 18.0,
      momentumPct = 12.0,
      volatilityPct = 8.0,
      liquidityChangePct = 8.0,
      maxFavorableExcursionPct = 25.0,
      holdDurationMillis = 90_000L,
      cumulativeSoldPct = 25.0
    )

    assertNotNull(weak)
    assertNotNull(strong)
    assertTrue(strong!! > weak!!)
  }

  @Test
  fun rotationAdvantageRequiresFifteenPointMargin() {
    assertFalse(CapitalOpportunityPolicy.hasRotationAdvantage(70.0, 60.0))
    assertTrue(CapitalOpportunityPolicy.hasRotationAdvantage(75.0, 60.0))
    assertFalse(CapitalOpportunityPolicy.hasRotationAdvantage(Double.NaN, 20.0))
  }

  @Test
  fun candidateWithoutQuantEvOrWinProbabilityCannotBeRanked() {
    assertTrue(CapitalOpportunityPolicy.scoreCandidate(
      expectedNetReturnPct = null,
      probabilityProfit = 0.8,
      quantConfidence = 0.8,
      momentumPct = 5.0,
      liquidityChangePct = 5.0,
      riskScore = 10.0,
      riskLevel = "LOW"
    ) == null)
    assertTrue(CapitalOpportunityPolicy.scoreCandidate(
      expectedNetReturnPct = 15.0,
      probabilityProfit = null,
      quantConfidence = 0.8,
      momentumPct = 5.0,
      liquidityChangePct = 5.0,
      riskScore = 10.0,
      riskLevel = "LOW"
    ) == null)
  }
}
