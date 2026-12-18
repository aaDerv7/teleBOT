package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.MarketTickEntity
import com.example.data.local.TradeLifecycleSnapshotEntity
import com.example.data.preferences.SettingsPreferencesRepository
import com.example.data.repository.TradingRepository
import com.example.domain.model.PositionStatus
import com.example.engine.AgentOrchestrator
import com.example.engine.AnalystPriorityIntakeQueue
import com.example.engine.LightningWalletStore
import com.example.engine.NewPairSignal
import com.example.engine.PumpPortalLightningClient
import com.example.engine.PumpPortalWebSocketClient
import com.example.engine.PortfolioRiskBudgetPolicy
import com.example.engine.UnifiedRiskExecutionEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TradingMathAndStopTest {

  private lateinit var context: Context
  private lateinit var db: AppDatabase
  private lateinit var repository: TradingRepository

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    repository = TradingRepository(db)
    runBlocking { repository.ensureInitialized(150.0) }
  }

  @After
  fun tearDown() {
    db.close()
  }

  @Test
  fun adaptiveRiskSizesFromLossToStopLossIncludingFeesAndCapsFirstPosition() {
    val decision = UnifiedRiskExecutionEngine.adaptiveRisk(
      spendableSol = 2.0,
      walletBalanceSol = 2.0,
      riskPerTradePct = 1.0,
      stopLossPct = 20.0,
      volatilityPct = 0.0,
      liquidityChangePct = 0.0,
      probabilityProfit = null,
      roundTripCostPct = 3.0,
      fixedRoundTripFeeSol = 0.002,
      maxPositionShareOfSpendable = 0.25,
      remainingPortfolioRiskBudgetSol = 0.20
    )
    // Risk budget = 0.02 SOL; minus 0.002 fixed fee = 0.018 SOL; divided by (20% + 3%) = 0.07826 SOL
    assertEquals(0.02, decision.riskBudgetSol, 1e-6)
    assertEquals(0.018 / 0.23, decision.riskSizedSol, 1e-6)
    assertEquals(23.0, decision.effectiveStopLossPct, 1e-6)
    assertFalse(decision.cappedByPositionCeiling)

    // Wide budget gets capped at 25% of spendable even for first entry
    val tightStop = UnifiedRiskExecutionEngine.adaptiveRisk(
      spendableSol = 2.0,
      walletBalanceSol = 2.0,
      riskPerTradePct = 5.0,
      stopLossPct = 5.0,
      volatilityPct = 0.0,
      liquidityChangePct = 0.0,
      probabilityProfit = null,
      roundTripCostPct = 2.0,
      fixedRoundTripFeeSol = 0.001,
      maxPositionShareOfSpendable = 0.25,
      remainingPortfolioRiskBudgetSol = 0.20
    )
    assertTrue(tightStop.cappedByPositionCeiling)
    assertEquals(0.5, tightStop.riskSizedSol, 1e-6)
  }

  @Test
  fun adaptiveRiskRejectsTinyBalanceUnviableFeesInvalidDataAndExhaustedPortfolioCap() {
    val feeExceedsBudget = UnifiedRiskExecutionEngine.adaptiveRisk(
      spendableSol = 0.05,
      walletBalanceSol = 0.05,
      riskPerTradePct = 1.0, // budget = 0.0005 SOL
      stopLossPct = 20.0,
      volatilityPct = 0.0,
      liquidityChangePct = 0.0,
      probabilityProfit = null,
      roundTripCostPct = 3.0,
      fixedRoundTripFeeSol = 0.002 // exceeds 0.0005 SOL budget
    )
    assertEquals(0.0, feeExceedsBudget.riskSizedSol, 0.0)
    assertEquals("fee exceeds risk budget", feeExceedsBudget.rejectedReason)

    val invalidPriceInputs = UnifiedRiskExecutionEngine.adaptiveRisk(
      spendableSol = Double.NaN,
      walletBalanceSol = 1.0,
      riskPerTradePct = 1.0,
      stopLossPct = 20.0,
      volatilityPct = 0.0,
      liquidityChangePct = 0.0,
      probabilityProfit = null
    )
    assertEquals(0.0, invalidPriceInputs.riskSizedSol, 0.0)
    assertEquals("invalid sizing inputs", invalidPriceInputs.rejectedReason)

    val exhaustedPortfolioCap = UnifiedRiskExecutionEngine.adaptiveRisk(
      spendableSol = 5.0,
      walletBalanceSol = 5.0,
      riskPerTradePct = 1.0,
      stopLossPct = 20.0,
      volatilityPct = 0.0,
      liquidityChangePct = 0.0,
      probabilityProfit = null,
      fixedRoundTripFeeSol = 0.001,
      remainingPortfolioRiskBudgetSol = 0.0
    )
    assertEquals(0.0, exhaustedPortfolioCap.riskSizedSol, 0.0)
    assertNotNull(exhaustedPortfolioCap.rejectedReason)
  }

  @Test
  fun partialHarvestFreesPortfolioRiskOnlyAfterSettlementIsCommitted() = runBlocking {
    val opened = repository.openPosition(
      contractAddress = "RiskHarvestMint111111111111111111111111111",
      symbol = "RISK",
      pool = "PumpSwap",
      entryMarketCapUsd = 50_000.0,
      investedSol = 0.02,
      isPaper = true,
      solPriceUsd = 150.0,
      principalSol = 0.02
    ).getOrThrow()
    repository.initializePositionHarvest(opened.id, initialTokenAmount = 1_000.0)

    fun riskBudget(positions: List<com.example.data.local.PositionEntity>) =
      PortfolioRiskBudgetPolicy.calculate(
        activePositions = positions,
        portfolioEquitySol = 1.0,
        effectiveMaxPositions = 4,
        riskPerTradePct = 1.0,
        stopLossPct = 30.0,
        estimatedSideFeeSol = { 0.0 }
      )

    // A submitted/pending SELL has not settled: the full exposure must remain reserved.
    assertTrue(repository.claimPositionForSell(opened.id))
    val pending = repository.getActivePositionsOnce(isPaper = true).single()
    assertEquals("PENDING_SELL", pending.status)
    assertEquals(0.006, riskBudget(listOf(pending)).usedRiskSol, 1e-9)
    assertEquals(0.034, riskBudget(listOf(pending)).remainingRiskSol, 1e-9)

    // Once 50% of the remaining tokens are confirmed sold, the ledger reduces
    // investedSol/principalSol atomically and only the remaining exposure is reserved.
    repository.releasePositionSellClaim(opened.id)
    val partiallyHarvested = repository.closePosition(
      positionId = opened.id,
      sellFraction = 0.5,
      reason = "PARTIAL_HARVEST",
      solPriceUsd = 150.0,
      harvestSoldTokenAmount = 500.0,
      harvestTargetCumulativePct = 50.0
    )
    assertNotNull(partiallyHarvested)
    val remaining = repository.getActivePositionsOnce(isPaper = true).single()
    assertEquals("OPEN", remaining.status)
    assertEquals(500.0, remaining.remainingTokenAmount!!, 1e-9)
    assertEquals(0.01, remaining.investedSol, 1e-9)
    assertEquals(0.01, remaining.principalSol, 1e-9)
    assertEquals(0.003, riskBudget(listOf(remaining)).usedRiskSol, 1e-9)
    assertEquals(0.037, riskBudget(listOf(remaining)).remainingRiskSol, 1e-9)
  }

  @Test
  fun analystPriorityIntakeQueueDeduplicatesAndPrioritizesMigrations() = runBlocking {
    val queue = AnalystPriorityIntakeQueue(maxScoutCapacity = 4, maxMigrationCapacity = 4)
    val mintA = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val mintB = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"

    assertTrue(queue.tryEnqueue(NewPairSignal(contractAddress = mintA, symbol = "SCOUT_A", liquidityUsd = 20_000.0, marketCapUsd = 40_000.0, pool = "PumpSwap", isPumpPortalMigration = false)))
    // Duplicate trending signal is rejected
    assertFalse(queue.tryEnqueue(NewPairSignal(contractAddress = mintA, symbol = "SCOUT_A", liquidityUsd = 21_000.0, marketCapUsd = 41_000.0, pool = "PumpSwap", isPumpPortalMigration = false)))
    assertTrue(queue.tryEnqueue(NewPairSignal(contractAddress = mintB, symbol = "SCOUT_B", liquidityUsd = 20_000.0, marketCapUsd = 40_000.0, pool = "PumpSwap", isPumpPortalMigration = false)))
    // PumpPortal migration promotes mintB ahead of scout mintA
    assertTrue(queue.tryEnqueue(NewPairSignal(contractAddress = mintB, symbol = "MIG_B", liquidityUsd = 22_000.0, marketCapUsd = 44_000.0, pool = "PumpSwap", migrationSignature = "sig1", isPumpPortalMigration = true)))

    assertEquals(2, queue.size())
    val first = queue.receiveNext()!!
    val second = queue.receiveNext()!!
    assertEquals(mintB, first.contractAddress)
    assertTrue(first.isPumpPortalMigration)
    assertEquals(mintA, second.contractAddress)
    assertEquals(0, queue.clear())
  }

  @Test
  fun intakeQueueKeepsScoutAndMigrationLanesIndependent() = runBlocking {
    val queue = AnalystPriorityIntakeQueue()
    val migMint = "MigMint111111111111111111111111111111111111"
    assertTrue(queue.tryEnqueue(NewPairSignal(contractAddress = migMint, symbol = "MIG", liquidityUsd = 0.0, marketCapUsd = 0.0, pool = "PumpSwap", migrationSignature = "sig0", isPumpPortalMigration = true)))

    // Fill Scout background queue up to default cap (60); 61st trending coin is rejected without disturbing migration lane
    for (i in 1..60) {
      assertTrue(queue.tryEnqueue(NewPairSignal(contractAddress = "ScoutMint$i", symbol = "S$i", liquidityUsd = 10_000.0, marketCapUsd = 20_000.0, pool = "PumpSwap", isPumpPortalMigration = false)))
    }
    assertFalse(queue.tryEnqueue(NewPairSignal(contractAddress = "ScoutMint61", symbol = "S61", liquidityUsd = 10_000.0, marketCapUsd = 20_000.0, pool = "PumpSwap", isPumpPortalMigration = false)))
    assertEquals(1, queue.migrationSize())
    assertEquals(60, queue.scoutSize())

    // Dequeue Scout lane independently even while migration is queued
    val firstScout = queue.receiveNextScout()!!
    assertEquals("ScoutMint1", firstScout.contractAddress)
    assertEquals(1, queue.migrationSize())
    assertEquals(migMint, queue.receiveNextMigration()!!.contractAddress)
    assertEquals(0, queue.migrationSize())
    assertEquals(59, queue.clear())
  }

  @Test
  fun marketTickPrunePreservesActivePositionTicksWhileRemovingOldClosedTicks() = runBlocking {
    val activeMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val closedMint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    repository.openPosition(
      contractAddress = activeMint,
      symbol = "ACTIVE",
      pool = "PumpSwap",
      entryMarketCapUsd = 30_000.0,
      investedSol = 0.01,
      isPaper = true,
      solPriceUsd = 150.0,
      principalSol = 0.01
    ).getOrThrow()

    // Invalid price tick must be ignored
    repository.recordMarketTick(MarketTickEntity(mint = activeMint, timestampMillis = 5_000L, priceUsd = Double.NaN, marketCapUsd = 30_000.0, liquidityUsd = 10_000.0))
    repository.recordMarketTick(MarketTickEntity(mint = activeMint, timestampMillis = 1_000L, priceUsd = 0.0001, marketCapUsd = 30_000.0, liquidityUsd = 10_000.0))
    repository.recordMarketTick(MarketTickEntity(mint = closedMint, timestampMillis = 1_000L, priceUsd = 0.0001, marketCapUsd = 30_000.0, liquidityUsd = 10_000.0))

    db.marketTickDao().pruneBefore(50_000L)

    assertEquals(1, repository.getMarketTicks(activeMint).size)
    assertEquals(0, repository.getMarketTicks(closedMint).size)
  }

  @Test
  fun stopAndLiquidateClosesBotOwnedPositionsAndFlagsUnclosedPendingPositions() = runBlocking {
    val orchestrator = AgentOrchestrator(
      lightningClient = PumpPortalLightningClient(),
      walletStore = LightningWalletStore(context),
      repository = repository,
      preferences = SettingsPreferencesRepository(context),
      pumpPortal = PumpPortalWebSocketClient.getInstance()
    )
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val opened = repository.openPosition(
      contractAddress = mint,
      symbol = "BOTPOS",
      pool = "PumpSwap",
      entryMarketCapUsd = 25_000.0,
      investedSol = 0.02,
      isPaper = true,
      solPriceUsd = 150.0,
      principalSol = 0.02
    ).getOrThrow()

    orchestrator.start()
    assertTrue(orchestrator.status.value.isRunning)

    val allClosed = orchestrator.stopAndLiquidate()
    assertTrue(allClosed)
    assertFalse(orchestrator.status.value.isRunning)
    assertFalse(orchestrator.status.value.isStopping)
    assertEquals(0, orchestrator.status.value.closingPositionsCount)
    assertTrue(repository.getActivePositionsOnce(isPaper = true).isEmpty())

    val closed = db.positionDao().getById(opened.id)!!
    assertEquals(PositionStatus.CLOSED.name, closed.status)
    assertEquals("BOT_STOP", closed.closeReason)
  }

  @Test
  fun recalibrateUntradedPaperBaselineKeeps10UsdValueAndStopsAfterFirstTrade() = runBlocking {
    val recalibrated = repository.recalibrateUntradedPaperBaseline(62.5)
    assertTrue(recalibrated)

    val walletAfterSync = repository.getWalletOnce(isPaper = true)
    assertEquals(10.0 / 62.5, walletAfterSync.solBalance, 1e-6)
    assertEquals(10.0 / 62.5, walletAfterSync.initialSolBalance, 1e-6)

    val snapshots = repository.observePortfolioSnapshots(isPaper = true).first()
    assertTrue(snapshots.isNotEmpty())
    assertTrue(snapshots.all { kotlin.math.abs(it.totalValueUsd - 10.0) < 0.01 })

    // Once a trade opens, recalibration must never alter the user's ledger again.
    repository.openPosition(
      contractAddress = "TestMintBaseline1111111111111111111111111",
      symbol = "BASE",
      pool = "PumpSwap",
      entryMarketCapUsd = 50_000.0,
      investedSol = 0.002,
      isPaper = true,
      solPriceUsd = 62.5,
      maxExposurePerMintSol = 0.005,
      principalSol = 0.002
    ).getOrThrow()

    assertFalse(repository.recalibrateUntradedPaperBaseline(80.0))
    assertEquals(10.0 / 62.5, repository.getWalletOnce(isPaper = true).initialSolBalance, 1e-6)
  }

  @Test
  fun latestLifecycleSnapshotIdUpdatesWhenSellFollowsClosePosition() = runBlocking {
    val opened = repository.openPosition(
      contractAddress = "TestMintSnap11111111111111111111111111111",
      symbol = "SNAP",
      pool = "PumpSwap",
      entryMarketCapUsd = 100_000.0,
      investedSol = 0.001,
      isPaper = true,
      solPriceUsd = 62.5,
      maxExposurePerMintSol = 0.005,
      principalSol = 0.001
    ).getOrThrow()

    repository.recordLifecycleSnapshot(
      TradeLifecycleSnapshotEntity(
        positionId = opened.id,
        mint = opened.contractAddress,
        symbol = "SNAP",
        mode = "PAPER",
        eventType = "BUY",
        timestampMillis = 1_000L,
        marketCapUsd = 100_000.0,
        snapshotJson = """{"marketTimestampMillis":1000}"""
      )
    )
    val idAfterBuy = repository.observeLatestLifecycleSnapshotId().first()
    assertTrue(idAfterBuy > 0L)

    repository.closePosition(
      positionId = opened.id,
      reason = "TIME_STOP",
      solPriceUsd = 62.5
    )
    repository.recordLifecycleSnapshot(
      TradeLifecycleSnapshotEntity(
        positionId = opened.id,
        mint = opened.contractAddress,
        symbol = "SNAP",
        mode = "PAPER",
        eventType = "SELL",
        timestampMillis = 2_000L,
        marketCapUsd = 98_000.0,
        snapshotJson = """{"marketTimestampMillis":2000}"""
      )
    )

    val idAfterSell = repository.observeLatestLifecycleSnapshotId().first()
    assertTrue(idAfterSell > idAfterBuy)
    val latestMap = repository.getLatestLifecycleSnapshotsForPositions(listOf(opened.id))
    assertEquals("SELL", latestMap[opened.id]?.eventType)
  }

  @Test
  fun stopAndLiquidateReclaimsAndClosesStuckPaperPendingSellPosition() = runBlocking {
    val orchestrator = AgentOrchestrator(
      lightningClient = PumpPortalLightningClient(),
      walletStore = LightningWalletStore(context),
      repository = repository,
      preferences = SettingsPreferencesRepository(context),
      pumpPortal = PumpPortalWebSocketClient.getInstance()
    )
    val opened = repository.openPosition(
      contractAddress = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV",
      symbol = "PEND",
      pool = "PumpSwap",
      entryMarketCapUsd = 25_000.0,
      investedSol = 0.02,
      isPaper = true,
      solPriceUsd = 150.0,
      principalSol = 0.02
    ).getOrThrow()
    assertTrue(repository.claimPositionForSell(opened.id))

    orchestrator.start()
    val allClosed = orchestrator.stopAndLiquidate()
    assertTrue(allClosed)
    assertTrue(repository.getActivePositionsOnce(isPaper = true).isEmpty())

    val closed = db.positionDao().getById(opened.id)!!
    assertEquals(PositionStatus.CLOSED.name, closed.status)
    assertEquals("BOT_STOP", closed.closeReason)
  }
}
