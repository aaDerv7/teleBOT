package com.example

import com.example.engine.SequentialEntryRecoveryPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SequentialEntryRecoveryPolicyTest {
  @Test
  fun lossCannotReenterBeforeCooldown() {
    val decision = SequentialEntryRecoveryPolicy.evaluate(
      previousClosedAtMillis = 100_000L,
      closeReason = "TP",
      netEvPct = 2.0,
      nowMillis = 159_999L
    )
    assertFalse(decision.allowed)
  }

  @Test
  fun ordinaryLossCanRecoverAfterCooldownWithPositiveNetEv() {
    val decision = SequentialEntryRecoveryPolicy.evaluate(
      previousClosedAtMillis = 100_000L,
      closeReason = "TP",
      netEvPct = 0.25,
      nowMillis = 160_000L
    )
    assertTrue(decision.allowed)
  }

  @Test
  fun zeroOrNegativeNetEvCannotRecover() {
    listOf(0.0, -0.1).forEach { ev ->
      val decision = SequentialEntryRecoveryPolicy.evaluate(
        previousClosedAtMillis = 100_000L,
        closeReason = "TP",
        netEvPct = ev,
        nowMillis = 200_000L
      )
      assertFalse(decision.allowed)
    }
  }

  @Test
  fun terminalRiskExitCannotRecoverEvenAfterCooldown() {
    val decision = SequentialEntryRecoveryPolicy.evaluate(
      previousClosedAtMillis = 100_000L,
      closeReason = "LIQUIDITY_COLLAPSE",
      netEvPct = 5.0,
      nowMillis = 200_000L
    )
    assertFalse(decision.allowed)
  }

  @Test
  fun missingTimestampOrNetEvFailsClosed() {
    assertFalse(SequentialEntryRecoveryPolicy.evaluate(null, "TP", 1.0, 200_000L).allowed)
    assertFalse(SequentialEntryRecoveryPolicy.evaluate(100_000L, "TP", null, 200_000L).allowed)
  }
}
