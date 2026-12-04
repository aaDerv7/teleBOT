package com.example

import com.example.engine.JupiterRiskSnapshot
import com.example.engine.LiquidityAwareExitEngine
import com.example.engine.RiskMintPool
import com.example.engine.RiskPoolAcceptStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskMintPoolTest {

  @Test
  fun enforcesMax50MintsAndPrioritizesActivePositionsOverWatches() {
    val pool = RiskMintPool(maxPoolSize = 50)
    val active = (1..45).map { "ActiveMint$it" }
    val watches = (1..10).map { "WatchMint$it" }

    val batch = pool.syncPool(activeMints = active, watchMints = watches)
    assertEquals(50, batch.size)
    assertEquals(45, pool.activeSize())
    assertTrue(batch.containsAll(active))
    assertTrue(batch.contains("WatchMint1"))
    assertTrue(batch.contains("WatchMint5"))
    assertFalse(batch.contains("WatchMint6"))
  }

  @Test
  fun removesMintOnExitWhileRetainingLastSnapshotAndSupply() {
    val pool = RiskMintPool(maxPoolSize = 50)
    pool.enrollActivePosition("MintExit1", totalSupply = 1_000_000_000.0)
    val snap = JupiterRiskSnapshot(
      mint = "MintExit1",
      priceUsd = 0.000029,
      liquidityUsd = 12_500.0,
      blockId = 390_000_100L,
      priceChange24hPct = 15.0,
      quoteCreatedAtMillis = 1_700_000_000_000L,
      fetchedAtMillis = 1_700_000_000_500L
    )
    val (status, cached) = pool.acceptQuote(snap, resolvedMarketCapUsd = 29_000.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, status)
    assertNotNull(cached)
    assertEquals(1, pool.activeSize())

    // Exit removes mint from active pool but retains last snapshot for closed position & re-entry
    pool.removeOnExit("MintExit1", stillOpenOnSameMint = false)
    assertEquals(0, pool.activeSize())
    assertTrue(pool.currentBatchMints().isEmpty())

    val retained = pool.lastSnapshot("MintExit1")
    assertNotNull(retained)
    assertEquals(29_000.0, retained!!.marketCapUsd, 0.01)
    assertEquals(390_000_100L, retained.blockId)
    assertEquals(1_000_000_000.0, pool.getCachedTotalSupply("MintExit1")!!, 0.1)
  }

  @Test
  fun rejectsOlderBlockIdQuotesAndPreservesLatestQuote() {
    val pool = RiskMintPool(maxPoolSize = 50)
    pool.enrollActivePosition("MintBlock1", totalSupply = 1_000_000_000.0)

    val newerSnap = JupiterRiskSnapshot(
      mint = "MintBlock1",
      priceUsd = 0.000029,
      liquidityUsd = 15_000.0,
      blockId = 500_000_010L,
      priceChange24hPct = 5.0,
      quoteCreatedAtMillis = 2_000L,
      fetchedAtMillis = 2_100L
    )
    val (s1, q1) = pool.acceptQuote(newerSnap, resolvedMarketCapUsd = 29_000.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, s1)
    assertEquals(29_000.0, q1!!.marketCapUsd, 0.01)

    val staleBlockSnap = JupiterRiskSnapshot(
      mint = "MintBlock1",
      priceUsd = 0.0000042,
      liquidityUsd = 3_000.0,
      blockId = 500_000_002L,
      priceChange24hPct = -80.0,
      quoteCreatedAtMillis = 1_000L,
      fetchedAtMillis = 2_200L
    )
    val (s2, q2) = pool.acceptQuote(staleBlockSnap, resolvedMarketCapUsd = 4_200.0)
    assertEquals(RiskPoolAcceptStatus.STALE_BLOCK_REJECTED, s2)
    assertEquals(29_000.0, q2!!.marketCapUsd, 0.01)
    assertEquals(500_000_010L, pool.lastSnapshot("MintBlock1")!!.blockId)
  }

  @Test
  fun isolatesJupiterLiquiditySeriesSoEarlyTicksDoNotFalseCollapseAgainstGmgn() {
    val pool = RiskMintPool(maxPoolSize = 50)
    pool.enrollActivePosition("MintLiq1", totalSupply = 1_000_000_000.0)

    // First 2 Jupiter ticks (even if lower than GMGN's entry liquidity) cannot trigger collapse
    // until a 3-sample Jupiter baseline + 2 consecutive drops exist.
    val h1 = pool.recordLiquiditySample("MintLiq1", 5_000.0)
    assertFalse(LiquidityAwareExitEngine.assess(h1, 5_000.0).collapsed)
    val h2 = pool.recordLiquiditySample("MintLiq1", 5_000.0)
    assertFalse(LiquidityAwareExitEngine.assess(h2, 5_000.0).collapsed)
    val h3 = pool.recordLiquiditySample("MintLiq1", 5_000.0)
    assertFalse(LiquidityAwareExitEngine.assess(h3, 5_000.0).collapsed)

    // 1 drop after 3 Jupiter baseline ticks = suspected only
    val h4 = pool.recordLiquiditySample("MintLiq1", 2_000.0)
    assertFalse(LiquidityAwareExitEngine.assess(h4, 2_000.0).collapsed)

    // 2nd consecutive drop = confirmed Jupiter liquidity collapse
    val h5 = pool.recordLiquiditySample("MintLiq1", 1_900.0)
    assertTrue(LiquidityAwareExitEngine.assess(h5, 1_900.0).collapsed)

    // Exit clears the series so future re-entry builds a fresh baseline
    pool.removeOnExit("MintLiq1", stillOpenOnSameMint = false)
    assertTrue(pool.liquiditySeries("MintLiq1").isEmpty())
  }
}
