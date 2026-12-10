package com.example.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticCapitalRotationCoordinatorTest {
  private fun candidate(now: Long = 10_000L) = RotationCandidate(
    mint = "NewMint",
    symbol = "NEW",
    score = 90.0,
    expectedNetReturnPct = 30.0,
    expectedIncrementalValueSol = 0.20,
    probabilityProfit = 0.75,
    analystPass = true,
    securityPass = true,
    liquidityPass = true,
    snapshotAtMillis = now,
    queuedAtMillis = now
  )

  private fun holding(now: Long = 10_000L) = RotationHolding(
    positionId = 7L,
    mint = "OldMint",
    symbol = "OLD",
    score = 60.0,
    snapshotAtMillis = now,
    hasPendingTransaction = false,
    hardRiskExitActive = false
  )

  @Test fun requiresFreshEligibleCandidateAndDeduplicatesMint() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    assertTrue(coordinator.enqueue(candidate(), 10_000L))
    assertTrue(coordinator.enqueue(candidate().copy(symbol = "NEW2"), 10_000L))
    assertEquals(1, coordinator.queuedCount(10_000L))
    assertFalse(coordinator.enqueue(candidate().copy(analystPass = false), 10_000L))
    assertEquals(0, coordinator.queuedCount(50_001L))
  }

  @Test fun requiresTwoFreshAdvantageSnapshotsBeforeReservation() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    assertTrue(coordinator.enqueue(candidate(), 10_000L))
    val first = coordinator.compare(holding(), 10_000L, 0.01, 0.01, 0.01, true)
    assertEquals(RotationState.COMPARING, first.state)
    val second = coordinator.compare(holding(10_100L), 10_100L, 0.01, 0.01, 0.01, true)
    assertEquals(RotationState.ROTATION_RESERVED, second.state)
    assertEquals(30.0, second.scoreGap!!, 0.001)
  }

  @Test fun blocksStaleHoldingAndRiskVeto() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    coordinator.enqueue(candidate(), 10_000L)
    assertTrue(coordinator.compare(holding(1L), 10_000L, 0.01, 0.01, 0.01, true).reason.contains("stale"))
    assertTrue(coordinator.compare(holding(), 10_000L, 0.01, 0.01, 0.01, false).reason.contains("veto"))
    assertEquals(RotationState.COMPARING, coordinator.currentState())
  }

  @Test fun buyCannotOccurBeforeConfirmedSellAndCandidateRevalidation() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    coordinator.enqueue(candidate(), 10_000L)
    coordinator.compare(holding(), 10_000L, 0.01, 0.01, 0.01, true)
    coordinator.compare(holding(10_100L), 10_100L, 0.01, 0.01, 0.01, true)
    assertEquals(RotationState.SELL_REQUESTED, coordinator.markSellRequested(true).state)
    assertEquals(RotationState.SELL_CONFIRMED, coordinator.confirmSell(0.50, 0.01).state)
    assertEquals(RotationState.CANDIDATE_REVALIDATED,
      coordinator.revalidateCandidate(10_200L, 10_200L, true, true, true, true).state)
    assertEquals(RotationState.BUY_REQUESTED, coordinator.markBuyRequested(true).state)
    val (done, settlement) = coordinator.confirmBuy(0.40, 0.01)
    assertEquals(RotationState.COMPLETE, done.state)
    assertNotNull(settlement)
    assertEquals(0.08, settlement!!.retainedSol, 0.000001)
  }

  @Test fun failedCandidateAfterSellLeavesFundsInSolAndAborts() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    coordinator.enqueue(candidate(), 10_000L)
    coordinator.compare(holding(), 10_000L, 0.01, 0.01, 0.01, true)
    coordinator.compare(holding(10_100L), 10_100L, 0.01, 0.01, 0.01, true)
    coordinator.markSellRequested(true)
    coordinator.confirmSell(0.50, 0.01)
    val result = coordinator.revalidateCandidate(10_200L, 1L, true, true, true, true)
    assertEquals(RotationState.ABORTED, result.state)
    assertTrue(result.reason.contains("proceeds remain SOL"))
    assertEquals(RotationState.ABORTED, coordinator.currentState())
  }

  @Test fun liveRotationCannotAdvanceWithoutConfirmedWalletSettlement() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    coordinator.enqueue(candidate(), 10_000L)
    coordinator.compare(holding(), 10_000L, 0.01, 0.01, 0.01, true)
    coordinator.compare(holding(10_100L), 10_100L, 0.01, 0.01, 0.01, true)
    coordinator.markSellRequested(true)
    val result = coordinator.confirmSell(0.50, 0.01, settlementConfirmed = false)
    assertEquals(RotationState.ABORTED, result.state)
    assertTrue(result.reason.contains("not fully settled"))
    assertEquals(RotationState.ABORTED, coordinator.currentState())
  }

  @Test fun riskVetoOnSellAbortsReservation() {
    val coordinator = AutomaticCapitalRotationCoordinator()
    coordinator.enqueue(candidate(), 10_000L)
    coordinator.compare(holding(), 10_000L, 0.01, 0.01, 0.01, true)
    coordinator.compare(holding(10_100L), 10_100L, 0.01, 0.01, 0.01, true)
    assertEquals(RotationState.ABORTED, coordinator.markSellRequested(false).state)
  }
}
