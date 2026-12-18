package com.example

import com.example.engine.ReentryPolicy
import com.example.engine.ReentryValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReentryPolicyTest {

  @Test
  fun hasZeroPostTpCooldownForImmediateFreshCheck() {
    assertEquals(0L, ReentryPolicy.REENTRY_COOLDOWN_MS)
    assertEquals(0L, ReentryPolicy.remainingCooldownMillis(closedAtMillis = null, nowMillis = 100_000L))
    assertEquals(0L, ReentryPolicy.remainingCooldownMillis(closedAtMillis = 0L, nowMillis = 100_000L))
    assertEquals(0L, ReentryPolicy.remainingCooldownMillis(closedAtMillis = 100_000L, nowMillis = 100_500L))
    assertEquals(0L, ReentryPolicy.remainingCooldownMillis(closedAtMillis = 100_000L, nowMillis = 130_000L))
  }

  @Test
  fun allowsHealthyDipAndConsolidationWithinBounds() {
    val result = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 3_900.0,
      freshLiquidityUsd = 2_000.0,
      anchorMarketCapUsd = 4_100.0,
      anchorLiquidityUsd = 2_100.0,
      maxMarketCapUsd = 50_000.0
    )
    assertEquals(ReentryValidationResult.Allowed, result)

    val edgeLow = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 2_870.0, // exact 0.70x
      freshLiquidityUsd = 1_470.0, // exact 0.70x
      anchorMarketCapUsd = 4_100.0,
      anchorLiquidityUsd = 2_100.0,
      maxMarketCapUsd = 50_000.0
    )
    assertEquals(ReentryValidationResult.Allowed, edgeLow)

    val edgeHigh = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 4_715.0, // exact 1.15x
      freshLiquidityUsd = 2_500.0,
      anchorMarketCapUsd = 4_100.0,
      anchorLiquidityUsd = 2_100.0,
      maxMarketCapUsd = 50_000.0
    )
    assertEquals(ReentryValidationResult.Allowed, edgeHigh)
  }

  @Test
  fun rejectsSharpDropOrMispricedQuoteLikeGokuLoop() {
    // Mirrors $2.1K fresh quote vs $4.1K SELL anchor (~0.51x, >30% drop)
    val result = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 2_100.0,
      freshLiquidityUsd = 2_000.0,
      anchorMarketCapUsd = 4_100.0,
      anchorLiquidityUsd = 2_000.0,
      maxMarketCapUsd = 50_000.0
    )
    assertTrue(result is ReentryValidationResult.Rejected)
    assertTrue((result as ReentryValidationResult.Rejected).reason.contains("dropped"))
  }

  @Test
  fun rejectsChasingAboveSellAnchorAndExceedingMaxMc() {
    val chasing = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 5_000.0, // +22% > +15% cap
      freshLiquidityUsd = 2_500.0,
      anchorMarketCapUsd = 4_100.0,
      anchorLiquidityUsd = 2_100.0,
      maxMarketCapUsd = 50_000.0
    )
    assertTrue(chasing is ReentryValidationResult.Rejected)
    assertTrue((chasing as ReentryValidationResult.Rejected).reason.contains("above"))

    val overMax = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 55_000.0,
      freshLiquidityUsd = 10_000.0,
      anchorMarketCapUsd = 52_000.0,
      anchorLiquidityUsd = 10_000.0,
      maxMarketCapUsd = 50_000.0
    )
    assertTrue(overMax is ReentryValidationResult.Rejected)
    assertTrue((overMax as ReentryValidationResult.Rejected).reason.contains("Max Market Cap"))
  }

  @Test
  fun rejectsLiquidityDropAndInvalidNumbers() {
    val liqDrop = ReentryPolicy.validateFreshQuote(
      freshMarketCapUsd = 4_000.0,
      freshLiquidityUsd = 1_300.0, // ~38% drop > 30% limit
      anchorMarketCapUsd = 4_100.0,
      anchorLiquidityUsd = 2_100.0,
      maxMarketCapUsd = 50_000.0
    )
    assertTrue(liqDrop is ReentryValidationResult.Rejected)
    assertTrue((liqDrop as ReentryValidationResult.Rejected).reason.contains("liquidity"))

    assertTrue(
      ReentryPolicy.validateFreshQuote(
        freshMarketCapUsd = Double.NaN,
        freshLiquidityUsd = 2_000.0,
        anchorMarketCapUsd = 4_100.0,
        anchorLiquidityUsd = 2_000.0,
        maxMarketCapUsd = 50_000.0
      ) is ReentryValidationResult.Rejected
    )
    assertTrue(
      ReentryPolicy.validateFreshQuote(
        freshMarketCapUsd = 4_000.0,
        freshLiquidityUsd = 0.0,
        anchorMarketCapUsd = 4_100.0,
        anchorLiquidityUsd = 2_000.0,
        maxMarketCapUsd = 50_000.0
      ) is ReentryValidationResult.Rejected
    )
  }
}
