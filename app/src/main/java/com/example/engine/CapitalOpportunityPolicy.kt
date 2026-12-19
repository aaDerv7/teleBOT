package com.example.engine

/**
 * Heuristic 0..100 comparison of a fresh Analyst PASS against capital already
 * deployed in OPEN positions. This is a ranking signal, not a probability.
 *
 * Candidate EV is the QUANT expected net return (fees already included by the
 * prediction pipeline); security risk is a penalty. Held-position score uses
 * current PnL, recent market features, peak progress and hold age.
 */
object CapitalOpportunityPolicy {
  const val ROTATION_ADVANTAGE_THRESHOLD = 15.0

  fun scoreCandidate(
    expectedNetReturnPct: Double?,
    probabilityProfit: Double?,
    quantConfidence: Double?,
    momentumPct: Double?,
    liquidityChangePct: Double?,
    riskScore: Double?,
    riskLevel: String?
  ): Double? {
    val ev = expectedNetReturnPct?.takeIf { it.isFinite() } ?: return null
    val probability = probabilityProfit?.takeIf { it.isFinite() } ?: return null
    val confidence = quantConfidence?.takeIf { it.isFinite() }
    val momentum = momentumPct?.takeIf { it.isFinite() } ?: 0.0
    val liquidity = liquidityChangePct?.takeIf { it.isFinite() } ?: 0.0

    val profitProbability = normalizeProbability(probability)
    val confidenceScore = confidence?.let(::normalizeProbability) ?: 50.0
    val securityRisk = riskScore?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)
      ?: riskPenaltyFromLevel(riskLevel)
    val securityScore = 100.0 - securityRisk

    return (
      scale(ev, -10.0, 40.0) * 0.35 +
        profitProbability * 0.20 +
        confidenceScore * 0.15 +
        scale(momentum, -20.0, 20.0) * 0.15 +
        scale(liquidity, -30.0, 15.0) * 0.10 +
        securityScore * 0.05
      ).coerceIn(0.0, 100.0)
  }

  fun scoreHeldPosition(
    pnlPct: Double,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityChangePct: Double,
    maxFavorableExcursionPct: Double,
    holdDurationMillis: Long,
    cumulativeSoldPct: Double,
    stagnantDurationMillis: Long = 0L
  ): Double? {
    val inputs = listOf(pnlPct, momentumPct, volatilityPct, liquidityChangePct, maxFavorableExcursionPct, cumulativeSoldPct)
    if (inputs.any { !it.isFinite() } || holdDurationMillis < 0L || stagnantDurationMillis < 0L) return null

    val ageScore = when {
      holdDurationMillis < 2L * 60_000L -> 100.0
      holdDurationMillis < 4L * 60_000L -> 80.0
      holdDurationMillis < 6L * 60_000L -> 60.0
      holdDurationMillis < 8L * 60_000L -> 40.0
      else -> 25.0
    }
    val volatilityScore = 100.0 - scale(volatilityPct.coerceAtLeast(0.0), 0.0, 50.0)
    // Dead/stuck flat coins (< 0.5% move while PnL <= 2%) get prioritized for capital rotation.
    val stagnationPenalty = if (pnlPct <= 2.0) {
      when {
        stagnantDurationMillis >= 15_000L -> 50.0
        stagnantDurationMillis >= 12_000L -> 40.0
        stagnantDurationMillis >= 10_000L -> 25.0
        else -> 0.0
      }
    } else 0.0

    return (
      scale(momentumPct, -20.0, 20.0) * 0.30 +
        scale(pnlPct, -30.0, 30.0) * 0.20 +
        scale(liquidityChangePct, -30.0, 15.0) * 0.20 +
        volatilityScore * 0.10 +
        scale(maxFavorableExcursionPct.coerceAtLeast(0.0), 0.0, 50.0) * 0.10 +
        ageScore * 0.05 +
        cumulativeSoldPct.coerceIn(0.0, 100.0) * 0.05 -
        stagnationPenalty
      ).coerceIn(0.0, 100.0)
  }

  fun hasRotationAdvantage(
    candidateScore: Double,
    heldPositionScore: Double,
    minimumAdvantage: Double = ROTATION_ADVANTAGE_THRESHOLD
  ): Boolean {
    if (!candidateScore.isFinite() || !heldPositionScore.isFinite() ||
      !minimumAdvantage.isFinite() || minimumAdvantage < 0.0) return false
    return candidateScore - heldPositionScore >= minimumAdvantage
  }

  private fun normalizeProbability(value: Double): Double {
    val percent = if (value in 0.0..1.0) value * 100.0 else value
    return percent.coerceIn(0.0, 100.0)
  }

  private fun riskPenaltyFromLevel(level: String?): Double = when (level?.uppercase()) {
    "LOW" -> 10.0
    "MEDIUM" -> 40.0
    "HIGH" -> 75.0
    "CRITICAL", "DANGER" -> 95.0
    else -> 50.0
  }

  private fun scale(value: Double, min: Double, max: Double): Double =
    ((value - min) / (max - min) * 100.0).coerceIn(0.0, 100.0)
}
