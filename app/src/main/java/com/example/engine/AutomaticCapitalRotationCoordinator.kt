package com.example.engine

import java.util.Locale

/**
 * Deterministic, exchange-agnostic state coordinator for guarded PAPER and LIVE capital rotation.
 * PAPER/LIVE execution adapters must independently enforce mode, wallet, RISK, settlement,
 * and reconciliation checks before advancing each state.
 * This class never submits transactions. The orchestrator remains responsible for
 * obtaining fresh snapshots, RISK approval, and simulated ledger settlement.
 */
enum class RotationState {
  IDLE, CANDIDATE_QUEUED, COMPARING, ROTATION_RESERVED, SELL_REQUESTED,
  SELL_CONFIRMED, CANDIDATE_REVALIDATED, BUY_REQUESTED, BUY_CONFIRMED,
  COMPLETE, ABORTED
}

data class RotationCandidate(
  val mint: String,
  val symbol: String,
  val score: Double,
  val expectedNetReturnPct: Double,
  val expectedIncrementalValueSol: Double,
  val probabilityProfit: Double,
  val analystPass: Boolean,
  val securityPass: Boolean,
  val liquidityPass: Boolean,
  val snapshotAtMillis: Long,
  val queuedAtMillis: Long
)

data class RotationHolding(
  val positionId: Long,
  val mint: String,
  val symbol: String,
  val score: Double,
  val snapshotAtMillis: Long,
  val hasPendingTransaction: Boolean,
  val hardRiskExitActive: Boolean
)

data class RotationDecision(
  val state: RotationState,
  val candidate: RotationCandidate?,
  val holding: RotationHolding?,
  val scoreGap: Double?,
  val reason: String
)

data class PaperRotationSettlement(
  val sellGrossSol: Double,
  val sellFeeSol: Double,
  val buyFeeSol: Double,
  val buySpendSol: Double,
  val retainedSol: Double
)

class AutomaticCapitalRotationCoordinator(
  private val queueCapacity: Int = 20,
  private val candidateTtlMillis: Long = 30_000L,
  private val snapshotMaxAgeMillis: Long = 5_000L,
  private val minimumScoreGap: Double = 15.0,
  private val requiredConfirmations: Int = 2
) {
  private val queue = LinkedHashMap<String, RotationCandidate>()
  private var state = RotationState.IDLE
  private var selectedCandidate: RotationCandidate? = null
  private var selectedHolding: RotationHolding? = null
  private var lastComparedKey: String? = null
  private var consecutiveAdvantages = 0
  private var confirmedSellProceedsSol = 0.0
  private var confirmedSellFeeSol = 0.0
  private var abortReason: String? = null

  @Synchronized
  fun enqueue(candidate: RotationCandidate, nowMillis: Long): Boolean {
    val mint = candidate.mint.trim().lowercase(Locale.US)
    if (mint.isBlank() || !candidate.analystPass || !candidate.securityPass ||
      !candidate.liquidityPass || !candidate.score.isFinite() ||
      !candidate.expectedNetReturnPct.isFinite() || candidate.expectedNetReturnPct <= 0.0 ||
      !candidate.expectedIncrementalValueSol.isFinite() || candidate.expectedIncrementalValueSol <= 0.0 ||
      !candidate.probabilityProfit.isFinite() || candidate.probabilityProfit !in 0.0..1.0 ||
      !isFresh(candidate.snapshotAtMillis, nowMillis)) return false
    expire(nowMillis)
    queue[mint] = candidate.copy(mint = mint, queuedAtMillis = nowMillis)
    while (queue.size > queueCapacity.coerceAtLeast(1)) {
      queue.remove(queue.entries.first().key)
    }
    if (state == RotationState.IDLE || state == RotationState.COMPLETE || state == RotationState.ABORTED) {
      state = RotationState.CANDIDATE_QUEUED
    }
    return true
  }

  @Synchronized
  fun compare(
    holding: RotationHolding,
    nowMillis: Long,
    estimatedSellCostSol: Double,
    estimatedBuyCostSol: Double,
    uncertaintyBufferSol: Double,
    riskAllowsSell: Boolean
  ): RotationDecision {
    expire(nowMillis)
    val candidate = queue.values.maxByOrNull { it.score }
      ?: return decision(null, holding, null, "No fresh eligible queued candidate")
    state = RotationState.COMPARING
    if (!isFresh(candidate.snapshotAtMillis, nowMillis) ||
      nowMillis - candidate.queuedAtMillis !in 0L..candidateTtlMillis) {
      return decision(candidate, holding, null, "Candidate expired or stale")
    }
    if (!isFresh(holding.snapshotAtMillis, nowMillis)) {
      return decision(candidate, holding, null, "Held-position PublicNode RPC snapshot stale")
    }
    if (holding.hasPendingTransaction || holding.hardRiskExitActive) {
      return decision(candidate, holding, null, "Holding is not rotation-eligible")
    }
    if (!riskAllowsSell) return decision(candidate, holding, null, "RISK vetoed SELL")
    val gap = candidate.score - holding.score
    val costs = estimatedSellCostSol + estimatedBuyCostSol + uncertaintyBufferSol
    if (!costs.isFinite() || costs < 0.0) return decision(candidate, holding, gap, "Invalid cost estimate")
    // Expected net return is already fee-adjusted by QUANT. Costs here are the
    // incremental switching costs, not a second subtraction of candidate entry fees.
    val expectedEdgeSol = candidate.expectedIncrementalValueSol
    if (gap < minimumScoreGap || expectedEdgeSol <= costs) {
      lastComparedKey = null
      consecutiveAdvantages = 0
      return decision(candidate, holding, gap, "Advantage/cost threshold not met")
    }
    val key = "${candidate.mint}:${holding.positionId}"
    consecutiveAdvantages = if (lastComparedKey == key) consecutiveAdvantages + 1 else 1
    lastComparedKey = key
    if (consecutiveAdvantages < requiredConfirmations) {
      return decision(candidate, holding, gap, "Hysteresis pending ($consecutiveAdvantages/$requiredConfirmations)")
    }
    selectedCandidate = candidate
    selectedHolding = holding
    state = RotationState.ROTATION_RESERVED
    return decision(candidate, holding, gap, "Rotation reserved; awaiting mode-specific SELL")
  }

  @Synchronized
  fun markSellRequested(riskAllowsSell: Boolean): RotationDecision {
    if (state != RotationState.ROTATION_RESERVED) return decision(selectedCandidate, selectedHolding, null, "No rotation reservation")
    if (!riskAllowsSell) return abort("RISK vetoed SELL")
    state = RotationState.SELL_REQUESTED
    return decision(selectedCandidate, selectedHolding, null, "SELL requested; awaiting confirmed settlement")
  }

  @Synchronized
  fun confirmSell(
    proceedsSol: Double,
    actualFeeSol: Double,
    settlementConfirmed: Boolean = true
  ): RotationDecision {
    if (state != RotationState.SELL_REQUESTED) return abort("SELL confirmation arrived in invalid state")
    if (!settlementConfirmed) return abort("SELL is not fully settled; BUY prohibited and funds remain unavailable")
    if (!proceedsSol.isFinite() || proceedsSol <= 0.0 || !actualFeeSol.isFinite() || actualFeeSol < 0.0 ||
      actualFeeSol >= proceedsSol) return abort("Invalid SELL settlement")
    confirmedSellProceedsSol = proceedsSol
    confirmedSellFeeSol = actualFeeSol
    state = RotationState.SELL_CONFIRMED
    return decision(selectedCandidate, selectedHolding, null, "SELL settlement confirmed; revalidation required before BUY")
  }

  @Synchronized
  fun revalidateCandidate(
    nowMillis: Long,
    freshSnapshotAtMillis: Long,
    analystPass: Boolean,
    securityPass: Boolean,
    liquidityPass: Boolean,
    riskAllowsBuy: Boolean
  ): RotationDecision {
    if (state != RotationState.SELL_CONFIRMED) return abort("Candidate revalidation before SELL settlement")
    val candidate = selectedCandidate ?: return abort("Candidate missing after SELL")
    if (!analystPass || !securityPass || !liquidityPass || !riskAllowsBuy ||
      !isFresh(freshSnapshotAtMillis, nowMillis) ||
      nowMillis - candidate.queuedAtMillis !in 0L..candidateTtlMillis) {
      return abort("Candidate failed post-SELL revalidation; proceeds remain SOL")
    }
    state = RotationState.CANDIDATE_REVALIDATED
    return decision(candidate, selectedHolding, null, "Candidate revalidated; confirmed proceeds available")
  }

  @Synchronized
  fun markBuyRequested(riskAllowsBuy: Boolean): RotationDecision {
    if (state != RotationState.CANDIDATE_REVALIDATED) return abort("BUY attempted before SELL confirmation/revalidation")
    if (!riskAllowsBuy) return abort("RISK vetoed BUY; proceeds remain SOL")
    state = RotationState.BUY_REQUESTED
    return decision(selectedCandidate, selectedHolding, null, "BUY requested from confirmed net SELL proceeds")
  }

  @Synchronized
  fun confirmBuy(buySpendSol: Double, buyFeeSol: Double): Pair<RotationDecision, PaperRotationSettlement?> {
    if (state != RotationState.BUY_REQUESTED) return abort("BUY confirmation arrived in invalid state") to null
    val available = (confirmedSellProceedsSol - confirmedSellFeeSol).coerceAtLeast(0.0)
    if (!buySpendSol.isFinite() || !buyFeeSol.isFinite() || buySpendSol < 0.0 || buyFeeSol < 0.0 ||
      buySpendSol + buyFeeSol > available + 1e-9) {
      return abort("BUY exceeds confirmed proceeds; no synthetic balance allocation") to null
    }
    val settlement = PaperRotationSettlement(
      sellGrossSol = confirmedSellProceedsSol,
      sellFeeSol = confirmedSellFeeSol,
      buyFeeSol = buyFeeSol,
      buySpendSol = buySpendSol,
      retainedSol = (available - buySpendSol - buyFeeSol).coerceAtLeast(0.0)
    )
    state = RotationState.COMPLETE
    queue.remove(selectedCandidate?.mint)
    resetSelection()
    return decision(null, null, null, "Capital rotation complete") to settlement
  }

  @Synchronized
  fun abort(reason: String): RotationDecision {
    state = RotationState.ABORTED
    abortReason = reason
    resetSelection(keepState = true)
    return decision(null, null, null, reason)
  }

  @Synchronized
  fun currentState(): RotationState = state

  @Synchronized
  fun queuedCount(nowMillis: Long): Int {
    expire(nowMillis)
    return queue.size
  }

  private fun expire(nowMillis: Long) {
    queue.entries.removeAll { (_, value) ->
      nowMillis - value.queuedAtMillis !in 0L..candidateTtlMillis ||
        !isFresh(value.snapshotAtMillis, nowMillis)
    }
  }

  private fun isFresh(timestamp: Long, now: Long): Boolean =
    timestamp > 0L && now - timestamp in 0L..snapshotMaxAgeMillis

  private fun decision(
    candidate: RotationCandidate?,
    holding: RotationHolding?,
    gap: Double?,
    reason: String
  ) = RotationDecision(state, candidate, holding, gap, reason)

  private fun resetSelection(keepState: Boolean = false) {
    selectedCandidate = null
    selectedHolding = null
    lastComparedKey = null
    consecutiveAdvantages = 0
    confirmedSellProceedsSol = 0.0
    confirmedSellFeeSol = 0.0
    if (!keepState && state != RotationState.COMPLETE) state = RotationState.IDLE
  }
}
