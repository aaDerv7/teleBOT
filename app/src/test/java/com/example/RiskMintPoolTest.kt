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

  @Test
  fun defaultsToMax30BatchAndManagesBuyEnterSellExitLifecycle() {
    val pool = RiskMintPool()
    val active = (1..28).map { "BuyMint$it" }
    val watches = (1..5).map { "WatchMint$it" }

    val batch = pool.syncPool(activeMints = active, watchMints = watches)
    assertEquals(30, batch.size)
    assertEquals(28, pool.activeSize())
    assertTrue(batch.contains("WatchMint1"))
    assertTrue(batch.contains("WatchMint2"))
    assertFalse(batch.contains("WatchMint3"))

    // Sniper BUY enters active pool; SELL removes mint from batch cleanly
    pool.enrollActivePosition("BuyMint29", totalSupply = 1_000_000_000.0)
    assertEquals(29, pool.activeSize())
    assertTrue(pool.currentBatchMints().contains("BuyMint29"))

    pool.removeOnExit("BuyMint29", stillOpenOnSameMint = false)
    assertEquals(28, pool.activeSize())
    assertFalse(pool.currentBatchMints().contains("BuyMint29"))
  }

  @Test
  fun resetsLiquiditySeriesWhenSwitchingBetweenJupiterAndFreeDexSources() {
    val pool = RiskMintPool()
    pool.enrollActivePosition("MintSwitch1", totalSupply = 1_000_000_000.0)

    pool.recordLiquiditySample("MintSwitch1", 20_000.0, sourceTag = "FREE_DEX")
    pool.recordLiquiditySample("MintSwitch1", 20_000.0, sourceTag = "FREE_DEX")
    val beforeSwitch = pool.recordLiquiditySample("MintSwitch1", 20_000.0, sourceTag = "FREE_DEX")
    assertEquals(3, beforeSwitch.size)

    // Switching to JUPITER_V3 (1-sided LP) must reset the series instead of triggering a false collapse
    val afterSwitch = pool.recordLiquiditySample("MintSwitch1", 8_000.0, sourceTag = "JUPITER_V3")
    assertEquals(listOf(8_000.0), afterSwitch)
    assertFalse(LiquidityAwareExitEngine.assess(afterSwitch, 8_000.0).collapsed)

    // Graduating from Pump.fun bonding curve to PumpSwap AMM also resets baseline cleanly
    pool.recordLiquiditySample("MintGrad1", 34_000.0, sourceTag = "RPC_PUMPFUN")
    pool.recordLiquiditySample("MintGrad1", 34_000.0, sourceTag = "RPC_PUMPFUN")
    pool.recordLiquiditySample("MintGrad1", 34_000.0, sourceTag = "RPC_PUMPFUN")
    val afterGrad = pool.recordLiquiditySample("MintGrad1", 15_000.0, sourceTag = "RPC_PUMPSWAP")
    assertEquals(listOf(15_000.0), afterGrad)
    assertFalse(LiquidityAwareExitEngine.assess(afterGrad, 15_000.0).collapsed)
  }

  @Test
  fun seedsEntryLiquidityBaselineAndClearsOnExit() {
    val pool = RiskMintPool()
    pool.enrollActivePosition("MintBaseline1", totalSupply = 1_000_000_000.0)

    // Non-positive or non-finite values are ignored
    pool.seedEntryLiquidityBaseline("MintBaseline1", 0.0)
    pool.seedEntryLiquidityBaseline("MintBaseline1", Double.NaN)
    assertEquals(0.0, pool.entryLiquidityBaseline("MintBaseline1"), 0.0001)

    // Valid entry liquidity is stored case-insensitively and usable immediately
    pool.seedEntryLiquidityBaseline("MintBaseline1", 18_500.0)
    assertEquals(18_500.0, pool.entryLiquidityBaseline("mintbaseline1"), 0.0001)

    // Exit clears the entry baseline so subsequent re-entries start fresh
    pool.removeOnExit("MintBaseline1", stillOpenOnSameMint = false)
    assertEquals(0.0, pool.entryLiquidityBaseline("MintBaseline1"), 0.0001)
  }

  @Test
  fun holdsUnconfirmedSingleTickMcSpikeAndRejectsSameSlotSelfConfirmation() {
    val pool = RiskMintPool()
    pool.enrollActivePosition("MintSpike1", totalSupply = 1_000_000_000.0, baselineMarketCapUsd = 1_800.0)

    // Baseline quote at slot 1000 ($1,800 MC)
    val baseSnap = JupiterRiskSnapshot("MintSpike1", 0.0000018, 12_000.0, 1000L, null, 1_000L, 1_000L)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, pool.acceptQuote(baseSnap, 1_800.0).first)

    // Single-slot spike to $2,700 (+50%) at slot 1001 -> must NOT latch Peak MC yet
    val spikeSnap = JupiterRiskSnapshot("MintSpike1", 0.0000027, 12_000.0, 1001L, null, 1_400L, 1_400L)
    val (s1, q1) = pool.acceptQuote(spikeSnap, 2_700.0)
    assertEquals(RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING, s1)
    assertEquals(1_800.0, q1!!.marketCapUsd, 0.01)
    assertEquals(1_800.0, pool.lastSnapshot("MintSpike1")!!.marketCapUsd, 0.01)

    // Same-slot echo at slot 1001 must NOT self-confirm
    val sameSlotEcho = JupiterRiskSnapshot("MintSpike1", 0.0000027, 12_000.0, 1001L, null, 1_500L, 1_500L)
    assertEquals(RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING, pool.acceptQuote(sameSlotEcho, 2_700.0).first)

    // Next slot reverts back to normal ($1,820) -> phantom $2,700 spike discarded cleanly
    val revertSnap = JupiterRiskSnapshot("MintSpike1", 0.00000182, 12_000.0, 1002L, null, 1_800L, 1_800L)
    val (s2, q2) = pool.acceptQuote(revertSnap, 1_820.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, s2)
    assertEquals(1_820.0, q2!!.marketCapUsd, 0.01)
  }

  @Test
  fun confirmsGenuineMultiSlotBreakoutAndAcceptsCrashesImmediately() {
    val pool = RiskMintPool()
    pool.enrollActivePosition("MintBreak1", totalSupply = 1_000_000_000.0)
    pool.seedBaselineMarketCapIfAbsent("MintBreak1", 1_800.0)

    // Even on first tick after restart (no prior cached quote), seedBaseline protects against 1-tick 2.7k spike
    val tick1Spike = JupiterRiskSnapshot("MintBreak1", 0.0000027, 14_000.0, 2001L, null, 1_000L, 1_000L)
    assertEquals(RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING, pool.acceptQuote(tick1Spike, 2_700.0).first)

    // Confirmed on next slot (2002) holding >= 80% of spike ($2,650) -> ACCEPTED immediately
    val tick2Confirm = JupiterRiskSnapshot("MintBreak1", 0.00000265, 14_000.0, 2002L, null, 1_400L, 1_400L)
    val (confirmStatus, confirmQuote) = pool.acceptQuote(tick2Confirm, 2_650.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, confirmStatus)
    assertEquals(2_650.0, confirmQuote!!.marketCapUsd, 0.01)

    // Sudden crash ($2,650 -> $700) must NEVER be delayed by upward spike guard
    val crashSnap = JupiterRiskSnapshot("MintBreak1", 0.0000007, 4_000.0, 2003L, null, 1_800L, 1_800L)
    val (crashStatus, crashQuote) = pool.acceptQuote(crashSnap, 700.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, crashStatus)
    assertEquals(700.0, crashQuote!!.marketCapUsd, 0.01)
  }

  @Test
  fun protectsVerifiedOnChainTotalSupplyAgainstUnverifiedOverwrites() {
    val pool = RiskMintPool()
    val mint = "MintSupplyGuard1"

    // Unverified GMGN supply (500M) can be seeded initially
    pool.cacheTotalSupply(mint, 500_000_000.0, fromChain = false)
    assertFalse(pool.hasOnChainTotalSupply(mint))
    assertEquals(500_000_000.0, pool.getCachedTotalSupply(mint)!!, 1.0)

    // Authentic on-chain Mint supply (1B) upgrades it
    pool.cacheTotalSupply(mint, 1_000_000_000.0, fromChain = true)
    assertTrue(pool.hasOnChainTotalSupply(mint))
    assertEquals(1_000_000_000.0, pool.getCachedTotalSupply(mint)!!, 1.0)

    // Subsequent unverified GMGN/position seeds (500M) must NEVER overwrite 1B
    pool.cacheTotalSupply(mint, 500_000_000.0, fromChain = false)
    pool.enrollActivePosition(mint, totalSupply = 500_000_000.0, baselineMarketCapUsd = 2_000.0, supplyFromChain = false)
    assertEquals(1_000_000_000.0, pool.getCachedTotalSupply(mint)!!, 1.0)
    assertTrue(pool.hasOnChainTotalSupply(mint))
  }

  @Test
  fun processedWsSpikeCannotSelfConfirmAndLaggingConfirmedHttpReconcilesWithoutStaleLockout() {
    val pool = RiskMintPool()
    val mint = "MintHybridWs1"
    pool.enrollActivePosition(mint, totalSupply = 1_000_000_000.0, baselineMarketCapUsd = 1_800.0)

    // Initial confirmed baseline at slot 3000
    val base = JupiterRiskSnapshot(mint, 0.0000018, 12_000.0, 3000L, null, 1_000L, 1_000L, isConfirmed = true)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, pool.acceptQuote(base, 1_800.0).first)

    // Processed WS microfork spikes to $2,700 across two consecutive processed slots (3005, 3006)
    val wsSpike1 = JupiterRiskSnapshot(mint, 0.0000027, 12_000.0, 3005L, null, 1_400L, 1_400L, isConfirmed = false)
    val wsSpike2 = JupiterRiskSnapshot(mint, 0.00000275, 12_000.0, 3006L, null, 1_800L, 1_800L, isConfirmed = false)
    assertEquals(RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING, pool.acceptQuote(wsSpike1, 2_700.0).first)
    assertEquals(RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING, pool.acceptQuote(wsSpike2, 2_750.0).first)
    assertEquals(1_800.0, pool.lastSnapshot(mint)!!.marketCapUsd, 0.01)

    // Lagging confirmed HTTP snapshot at slot 3004 (behind WS 3006, ahead of confirmed 3000)
    // must NOT be dropped as STALE_BLOCK_REJECTED and must keep ticking normally
    val httpReal = JupiterRiskSnapshot(mint, 0.00000185, 12_000.0, 3004L, null, 2_000L, 2_000L, isConfirmed = true)
    val (httpStatus, httpCached) = pool.acceptQuote(httpReal, 1_850.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, httpStatus)
    assertEquals(1_850.0, httpCached!!.marketCapUsd, 0.01)
    assertEquals(1_850.0, pool.lastSnapshot(mint)!!.marketCapUsd, 0.01)
  }

  @Test
  fun confirmedHttpSnapshotImmediatelyConfirmsRealProcessedWsSpike() {
    val pool = RiskMintPool()
    val mint = "MintHybridConfirm1"
    pool.enrollActivePosition(mint, totalSupply = 1_000_000_000.0, baselineMarketCapUsd = 1_800.0)

    val base = JupiterRiskSnapshot(mint, 0.0000018, 12_000.0, 4000L, null, 1_000L, 1_000L, isConfirmed = true)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, pool.acceptQuote(base, 1_800.0).first)

    // Real breakout hits processed WS first at slot 4002 -> held pending confirmation
    val wsBreak = JupiterRiskSnapshot(mint, 0.0000027, 14_000.0, 4002L, null, 1_400L, 1_400L, isConfirmed = false)
    assertEquals(RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING, pool.acceptQuote(wsBreak, 2_700.0).first)

    // Confirmed HTTP reconciler arrives on the same slot 4002 agreeing with breakout -> ACCEPTED immediately
    val httpConfirm = JupiterRiskSnapshot(mint, 0.00000268, 14_000.0, 4002L, null, 1_900L, 1_900L, isConfirmed = true)
    val (status, cached) = pool.acceptQuote(httpConfirm, 2_680.0)
    assertEquals(RiskPoolAcceptStatus.ACCEPTED, status)
    assertEquals(2_680.0, cached!!.marketCapUsd, 0.01)
  }
}
