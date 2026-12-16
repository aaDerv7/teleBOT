package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.AgentLogEntity
import com.example.data.local.AnalystAuditEntity
import com.example.data.local.AppDatabase
import com.example.data.local.PortfolioSnapshotEntity
import com.example.data.local.PositionEntity
import com.example.data.local.WalletBalanceEntity
import com.example.data.local.TradeExecutionEntity
import com.example.data.local.MarketTickEntity
import com.example.data.local.TradePredictionEntity
import com.example.data.local.TradeLifecycleSnapshotEntity
import com.example.domain.model.AgentType
import com.example.domain.model.LogLevel
import com.example.domain.model.PositionStatus
import com.example.engine.AnalystAuditRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class TradingRepository(private val database: AppDatabase) {

  private val positionDao = database.positionDao()
  private val snapshotDao = database.portfolioSnapshotDao()
  private val logDao = database.agentLogDao()
  private val walletDao = database.walletBalanceDao()
  private val executionDao = database.tradeExecutionDao()
  private val marketTickDao = database.marketTickDao()
  private val predictionDao = database.tradePredictionDao()
  private val lifecycleSnapshotDao = database.tradeLifecycleSnapshotDao()
  private val analystAuditDao = database.analystAuditDao()
  private val auditJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  @Volatile private var lastMarketTickPruneAtMs: Long = 0L
  @Volatile private var lastSnapshotPruneAtMs: Long = 0L
  private val lastSnapshotAtByMode = java.util.concurrent.ConcurrentHashMap<Boolean, Long>()

  fun observeActivePositions(isPaper: Boolean): Flow<List<PositionEntity>> =
    positionDao.observeActivePositions(isPaper)

  fun observeClosedPositions(isPaper: Boolean): Flow<List<PositionEntity>> =
    positionDao.observeClosedPositions(isPaper)

  fun observePortfolioSnapshots(isPaper: Boolean): Flow<List<PortfolioSnapshotEntity>> =
    snapshotDao.observeSnapshots(isPaper)

  fun observeLatestLogs(): Flow<List<AgentLogEntity>> =
    logDao.observeLatestLogs()

  fun observeWallet(isPaper: Boolean): Flow<WalletBalanceEntity> {
    val walletId = walletId(isPaper)
    return walletDao.observeWallet(walletId).map { existing ->
      existing ?: defaultWallet(isPaper)
    }
  }

  suspend fun ensureInitialized(solPriceUsd: Double = 144.78) {
    database.withTransaction {
      val existingPaper = walletDao.getWalletOnce("paper")
      if (existingPaper == null) {
        walletDao.upsert(defaultWallet(isPaper = true))
      } else if (kotlin.math.abs(existingPaper.initialSolBalance - 14.85) < 0.000001) {
        // One-time migration from the old demo wallet to a $10 USD paper account.
        val initialSol = 10.0 / solPriceUsd.coerceAtLeast(0.000001)
        walletDao.upsert(existingPaper.copy(
          solBalance = initialSol,
          initialSolBalance = initialSol,
          realizedPnlSol = 0.0,
          updatedAtMillis = System.currentTimeMillis()
        ))
        snapshotDao.deleteAllForMode(isPaper = true)
      }
      if (snapshotDao.countForMode(isPaper = true) == 0) {
        val paper = walletDao.getWalletOnce("paper") ?: defaultWallet(isPaper = true)
        seedInitialSnapshots(isPaper = true, initialSol = paper.solBalance, solPriceUsd = solPriceUsd)
      }
      if (walletDao.getWalletOnce("live") == null) {
        val live = defaultWallet(isPaper = false)
        walletDao.upsert(live)
        if (snapshotDao.countForMode(isPaper = false) == 0) {
          seedInitialSnapshots(isPaper = false, initialSol = live.solBalance, solPriceUsd = solPriceUsd)
        }
      }
    }
  }

  suspend fun getActivePositionsOnce(isPaper: Boolean): List<PositionEntity> =
    positionDao.getActivePositionsOnce(isPaper)

  suspend fun getClosedPositionsOnce(isPaper: Boolean): List<PositionEntity> =
    positionDao.getClosedPositionsOnce(isPaper)

  suspend fun recordPrediction(prediction: TradePredictionEntity) {
    predictionDao.insert(prediction)
  }

  suspend fun attachPredictionToPosition(predictionId: String?, positionId: Long) {
    if (!predictionId.isNullOrBlank()) predictionDao.attachPosition(predictionId, positionId)
  }

  suspend fun resolvePrediction(predictionId: String?, outcomePct: Double) {
    if (!predictionId.isNullOrBlank() && outcomePct.isFinite()) {
      predictionDao.resolve(predictionId, outcomePct, System.currentTimeMillis())
    }
  }

  suspend fun discardUnattachedPrediction(predictionId: String?) {
    if (!predictionId.isNullOrBlank()) {
      predictionDao.deleteUnattached(predictionId)
    }
  }

  suspend fun getRecentPredictions(limit: Int = 200): List<TradePredictionEntity> =
    predictionDao.recent(limit.coerceIn(1, 1000))

  suspend fun recordLifecycleSnapshot(snapshot: TradeLifecycleSnapshotEntity): Long =
    lifecycleSnapshotDao.insert(snapshot)

  suspend fun getLatestLifecycleSnapshot(mint: String, mode: String, eventType: String): TradeLifecycleSnapshotEntity? =
    lifecycleSnapshotDao.latest(mint, mode, eventType)

  fun observeLatestLifecycleSnapshotId(): Flow<Long> =
    lifecycleSnapshotDao.observeLatestSnapshotId()

  suspend fun getLatestLifecycleSnapshotsForPositions(
    positionIds: List<Long>
  ): Map<Long, TradeLifecycleSnapshotEntity> {
    if (positionIds.isEmpty()) return emptyMap()
    val rows = if (positionIds.size <= 250) {
      lifecycleSnapshotDao.latestForPositions(positionIds)
    } else {
      positionIds.chunked(250).flatMap { lifecycleSnapshotDao.latestForPositions(it) }
    }
    val result = LinkedHashMap<Long, TradeLifecycleSnapshotEntity>(positionIds.size)
    for (row in rows) {
      val posId = row.positionId ?: continue
      if (!result.containsKey(posId)) {
        result[posId] = row
      }
    }
    return result
  }

  suspend fun getLifecycleHistory(mint: String, mode: String, limit: Int = 100): List<TradeLifecycleSnapshotEntity> =
    lifecycleSnapshotDao.history(mint, mode, limit.coerceIn(1, 1000)).asReversed()

  suspend fun recordMarketTick(tick: MarketTickEntity) {
    val validPrice = tick.priceUsd == null || (tick.priceUsd.isFinite() && tick.priceUsd > 0.0)
    if (!tick.marketCapUsd.isFinite() || tick.marketCapUsd <= 0.0 ||
      !tick.liquidityUsd.isFinite() || tick.liquidityUsd < 0.0 ||
      !validPrice) return
    marketTickDao.insert(tick)
    pruneMarketTicksIfNeeded()
  }

  suspend fun recordMarketTicks(ticks: List<MarketTickEntity>) {
    val valid = ticks.filter {
      val validPrice = it.priceUsd == null || (it.priceUsd.isFinite() && it.priceUsd > 0.0)
      it.marketCapUsd.isFinite() && it.marketCapUsd > 0.0 &&
        it.liquidityUsd.isFinite() && it.liquidityUsd >= 0.0 &&
        validPrice
    }
    if (valid.isEmpty()) return
    marketTickDao.insertAll(valid)
    pruneMarketTicksIfNeeded()
  }

  private suspend fun pruneMarketTicksIfNeeded() {
    val now = System.currentTimeMillis()
    if (now - lastMarketTickPruneAtMs < PRUNE_INTERVAL_MS) return
    lastMarketTickPruneAtMs = now
    marketTickDao.pruneBefore(now - 7L * 24L * 60L * 60L * 1000L)
  }

  suspend fun getMarketTicks(mint: String, limit: Int = 120): List<MarketTickEntity> =
    marketTickDao.recent(mint, limit.coerceIn(2, 500)).asReversed()

  suspend fun getRecentMarketHistory(limit: Int = 2_000): List<MarketTickEntity> =
    marketTickDao.recentAll(limit.coerceIn(100, 10_000)).asReversed()

  suspend fun findActiveByContract(ca: String, isPaper: Boolean): PositionEntity? =
    positionDao.findActiveByContract(ca, isPaper)

  suspend fun countAllEntriesForMint(ca: String, isPaper: Boolean): Int =
    positionDao.countAllByContract(ca, isPaper)

  suspend fun getLatestEntryForMint(ca: String, isPaper: Boolean): PositionEntity? =
    positionDao.getLatestByContract(ca, isPaper)

  /** Durable mint-level re-entry lock derived from the full position history. */
  suspend fun hasTerminalExitForMint(ca: String, isPaper: Boolean): Boolean =
    positionDao.countTerminalExitByContract(ca, isPaper) > 0

  suspend fun getWalletOnce(isPaper: Boolean): WalletBalanceEntity =
    walletDao.getWalletOnce(walletId(isPaper)) ?: defaultWallet(isPaper)

  suspend fun setLiveWalletBalance(solBalance: Double, solPriceUsd: Double) {
    database.withTransaction {
      val current = walletDao.getWalletOnce("live") ?: defaultWallet(isPaper = false)
      val initial = if (current.initialSolBalance <= 0.0 && solBalance > 0.0) solBalance else current.initialSolBalance
      walletDao.upsert(
        current.copy(
          solBalance = solBalance.coerceAtLeast(0.0),
          initialSolBalance = initial,
          updatedAtMillis = System.currentTimeMillis()
        )
      )
    }
    recordPortfolioSnapshot(isPaper = false, solPriceUsd = solPriceUsd)
  }

  suspend fun resetPaperAccount(solPriceUsd: Double) {
    database.withTransaction {
      val openPositions = positionDao.getActivePositionsOnce(isPaper = true)
      val now = System.currentTimeMillis()
      for (pos in openPositions) {
        positionDao.update(
          pos.copy(
            status = PositionStatus.CLOSED.name,
            closedAtMillis = now,
            closeReason = "PAPER_RESET"
          )
        )
      }
      val baseWallet = defaultWallet(isPaper = true)
      val resetSol = 10.0 / solPriceUsd.coerceAtLeast(0.000001)
      val resetWallet = baseWallet.copy(solBalance = resetSol, initialSolBalance = resetSol)
      walletDao.upsert(resetWallet)
      snapshotDao.deleteAllForMode(isPaper = true)
      seedInitialSnapshots(isPaper = true, initialSol = resetWallet.solBalance, solPriceUsd = solPriceUsd)
    }
    addLog(
      agent = AgentType.BANK,
      level = LogLevel.INFO,
      message = "Paper account reset to $10.00 USD"
    )
  }

  /**
   * Aligns an untraded $10 USD paper account with live SOL/USD price before the first trade opens,
   * preventing stale default SOL pricing from producing a false USD drop on initial sync.
   */
  suspend fun recalibrateUntradedPaperBaseline(liveSolPriceUsd: Double): Boolean {
    if (!liveSolPriceUsd.isFinite() || liveSolPriceUsd !in 5.0..5_000.0) return false
    return database.withTransaction {
      if (positionDao.countAllForMode(isPaper = true) > 0 || executionDao.countForMode("PAPER") > 0) {
        return@withTransaction false
      }
      val existing = walletDao.getWalletOnce("paper") ?: defaultWallet(isPaper = true)
      val untouched = kotlin.math.abs(existing.solBalance - existing.initialSolBalance) < 1e-8 &&
        kotlin.math.abs(existing.realizedPnlSol) < 1e-8
      if (!untouched) return@withTransaction false

      val targetSol = 10.0 / liveSolPriceUsd
      if (kotlin.math.abs(existing.initialSolBalance - targetSol) <= 1e-6) {
        return@withTransaction false
      }
      walletDao.upsert(
        existing.copy(
          solBalance = targetSol,
          initialSolBalance = targetSol,
          realizedPnlSol = 0.0,
          updatedAtMillis = System.currentTimeMillis()
        )
      )
      snapshotDao.deleteAllForMode(isPaper = true)
      seedInitialSnapshots(isPaper = true, initialSol = targetSol, solPriceUsd = liveSolPriceUsd)
      true
    }
  }

  suspend fun openPosition(
    contractAddress: String,
    symbol: String,
    pool: String,
    entryMarketCapUsd: Double,
    investedSol: Double,
    isPaper: Boolean,
    solPriceUsd: Double,
    tokenName: String? = null,
    tokenImageUrl: String? = null,
    maxEntriesPerMint: Int = 3,
    maxExposurePerMintSol: Double = 1.5,
    principalSol: Double = investedSol,
    predictionId: String? = null,
    totalSupply: Double? = null,
    recoveryApproved: Boolean = false
  ): Result<PositionEntity> {
    return database.withTransaction {
      val activeForMint = positionDao.countActiveByContract(contractAddress, isPaper)
      if (activeForMint > 0) {
        return@withTransaction Result.failure(IllegalStateException("Sequential entry blocked: previous entry is still open"))
      }
      val completedEntries = positionDao.countAllByContract(contractAddress, isPaper)
      val mintLimit = maxEntriesPerMint.coerceIn(1, 20)
      if (completedEntries >= mintLimit) {
        return@withTransaction Result.failure(IllegalStateException("Max sequential entries reached ($completedEntries/$mintLimit)"))
      }
      if (positionDao.countTerminalExitByContract(contractAddress, isPaper) > 0) {
        return@withTransaction Result.failure(IllegalStateException("Mint sequence permanently halted after terminal exit (Stop Loss / Max Drawdown / Liquidity Collapse)"))
      }
      if (completedEntries > 0) {
        val previous = positionDao.getLatestByContract(contractAddress, isPaper)
        if (previous == null || previous.status != PositionStatus.CLOSED.name) {
          return@withTransaction Result.failure(IllegalStateException("Previous entry is not fully closed"))
        }
        if (previous.pnlSol <= 0.0 && !recoveryApproved) {
          return@withTransaction Result.failure(IllegalStateException("Previous losing entry requires QUANT recovery approval"))
        }
      }
      val currentExposure = positionDao.sumActiveExposureByContract(contractAddress, isPaper)
      val exposureLimit = maxExposurePerMintSol.coerceAtLeast(0.001)
      if (currentExposure + principalSol > exposureLimit + 0.00000001) {
        return@withTransaction Result.failure(
          IllegalStateException("Max exposure per coin reached (" + String.format("%.4f", currentExposure) + "/" + String.format("%.4f", exposureLimit) + " SOL)")
        )
      }

      val wallet = walletDao.getWalletOnce(walletId(isPaper)) ?: defaultWallet(isPaper)
      if (isPaper && wallet.solBalance < investedSol) {
        return@withTransaction Result.failure(
          IllegalStateException("Insufficient paper SOL (${String.format("%.2f", wallet.solBalance)} < $investedSol)")
        )
      }

      walletDao.upsert(
        wallet.copy(
          solBalance = (wallet.solBalance - investedSol).coerceAtLeast(0.0),
          updatedAtMillis = System.currentTimeMillis()
        )
      )

      val position = PositionEntity(
        contractAddress = contractAddress,
        symbol = symbol,
        pool = pool,
        tokenName = tokenName,
        tokenImageUrl = tokenImageUrl,
        totalSupply = totalSupply?.takeIf { it.isFinite() && it > 0.0 },
        entryMarketCapUsd = entryMarketCapUsd.coerceAtLeast(1.0),
        currentMarketCapUsd = entryMarketCapUsd.coerceAtLeast(1.0),
        peakMarketCapUsd = entryMarketCapUsd.coerceAtLeast(1.0),
        investedSol = investedSol,
        principalSol = principalSol.coerceAtLeast(0.0),
        predictionId = predictionId,
        realizedPnlSol = 0.0,
        currentValueSol = principalSol.coerceAtLeast(0.0),
        pnlPct = 0.0,
        pnlSol = 0.0,
        isPaper = isPaper,
        status = PositionStatus.OPEN.name,
        openedAtMillis = System.currentTimeMillis()
      )
      val id = positionDao.insert(position)
      Result.success(position.copy(id = id))
    }.also { result ->
      if (result.isSuccess) {
        recordPortfolioSnapshot(isPaper = isPaper, solPriceUsd = solPriceUsd)
      }
    }
  }

  suspend fun updatePositionMarketCap(
    positionId: Long,
    newMarketCapUsd: Double,
    solPriceUsd: Double
  ): PositionEntity? {
    val updated = database.withTransaction {
      val pos = positionDao.getById(positionId) ?: return@withTransaction null
      if (pos.status == PositionStatus.CLOSED.name) return@withTransaction pos
      // Invalid or missing market data must never overwrite a previously valid mark.
      if (!newMarketCapUsd.isFinite() || newMarketCapUsd <= 0.0) return@withTransaction pos

      val safeEntryMc = pos.entryMarketCapUsd.takeIf { it.isFinite() && it > 0.0 } ?: return@withTransaction pos
      val multiplier = newMarketCapUsd / safeEntryMc
      val newValueSol = (pos.principalSol * multiplier).coerceAtLeast(0.0)
      // PnL and risk triggers include the actual/estimated buy-side cost in investedSol.
      val unrealizedPnlSol = newValueSol - pos.investedSol
      // pnlSol is total position PnL (realized partial exits + remaining unrealized PnL).
      val newPnlSol = pos.realizedPnlSol + unrealizedPnlSol
      // Keep the displayed percentage consistent with total PnL (including prior partial exits).
      // Use the remaining principal as a fallback when a legacy/settlement row has zero cost basis.
      val pnlDenominator = pos.originalInvestedSol.takeIf { it.isFinite() && it > 0.0 }
        ?: maxOf(pos.investedSol, pos.principalSol).takeIf { it > 0.0 }
      val newPnlPct = if (pnlDenominator != null) PositionPnlMath.percent(newPnlSol, pnlDenominator)
        else ((newMarketCapUsd / safeEntryMc) - 1.0) * 100.0
      val newPeak = maxOf(pos.peakMarketCapUsd, newMarketCapUsd)

      val next = pos.copy(
        currentMarketCapUsd = newMarketCapUsd,
        peakMarketCapUsd = newPeak,
        currentValueSol = newValueSol,
        pnlPct = newPnlPct,
        pnlSol = newPnlSol,
        maxFavorableExcursionPct = maxOf(pos.maxFavorableExcursionPct, newPnlPct),
        maxAdverseExcursionPct = minOf(pos.maxAdverseExcursionPct, newPnlPct)
      )
      positionDao.update(next)
      next
    }
    if (updated != null) {
      recordPortfolioSnapshot(
        isPaper = updated.isPaper,
        solPriceUsd = solPriceUsd,
        minIntervalMillis = PORTFOLIO_SNAPSHOT_MIN_INTERVAL_MS
      )
    }
    return updated
  }

  suspend fun claimPositionForSell(positionId: Long): Boolean = database.withTransaction {
    positionDao.claimForSell(positionId) > 0
  }

  suspend fun initializePositionHarvest(positionId: Long, initialTokenAmount: Double?) {
    if (initialTokenAmount == null || !initialTokenAmount.isFinite() || initialTokenAmount <= 0.0) return
    database.withTransaction {
      val pos = positionDao.getById(positionId) ?: return@withTransaction
      if (pos.initialTokenAmount != null && pos.initialTokenAmount > 0.0) return@withTransaction
      positionDao.update(pos.copy(
        initialTokenAmount = initialTokenAmount,
        confirmedSoldTokenAmount = 0.0,
        remainingTokenAmount = initialTokenAmount,
        cumulativeSoldPct = 0.0,
        remainingPct = 100.0,
        lastQuantSellTargetPct = 0.0
      ))
    }
  }

  suspend fun releasePositionSellClaim(positionId: Long) {
    database.withTransaction { positionDao.releaseSellClaim(positionId) }
  }

  suspend fun closePosition(
    positionId: Long,
    exitPnlPct: Double? = null,
    exitPnlSol: Double? = null,
    sellFraction: Double = 1.0,
    reason: String,
    solPriceUsd: Double,
    harvestSoldTokenAmount: Double? = null,
    harvestTargetCumulativePct: Double? = null,
    harvestMarketCapUsd: Double? = null
  ): PositionEntity? {
    val closed = database.withTransaction {
      val pos = positionDao.getById(positionId) ?: return@withTransaction null
      if (pos.status == PositionStatus.CLOSED.name) return@withTransaction null

      if (!sellFraction.isFinite() || !solPriceUsd.isFinite() || solPriceUsd <= 0.0) return@withTransaction null
      val clampedFraction = sellFraction.coerceIn(0.000001, 1.0)
      val unrealizedPnlBeforeSell = pos.pnlSol - pos.realizedPnlSol
      val sanitizedExitPnlSol = exitPnlSol?.takeIf { it.isFinite() }
      val realizedPnlSol = sanitizedExitPnlSol ?: (unrealizedPnlBeforeSell * clampedFraction)
      val returnedSol = (pos.investedSol * clampedFraction + realizedPnlSol).coerceAtLeast(0.0)
      val cumulativeRealizedPnl = pos.realizedPnlSol + realizedPnlSol
      val originalBasis = pos.originalInvestedSol.takeIf { it.isFinite() && it > 0.0 }
        ?: maxOf(pos.investedSol, pos.principalSol)

      // Harvest accounting is committed in the same DB transaction as financial settlement.
      val harvestState = if (harvestSoldTokenAmount != null) {
        val initial = pos.initialTokenAmount?.takeIf { it.isFinite() && it > 0.0 }
          ?: return@withTransaction null
        val previousSold = pos.confirmedSoldTokenAmount.coerceAtLeast(0.0)
        val remaining = pos.remainingTokenAmount?.takeIf { it.isFinite() && it >= 0.0 }
          ?: (initial - previousSold).coerceAtLeast(0.0)
        val soldNow = harvestSoldTokenAmount
        if (!soldNow.isFinite() || soldNow <= 0.0 || soldNow > remaining + maxOf(initial * 1e-8, 1e-12)) {
          return@withTransaction null
        }
        val totalSold = (previousSold + soldNow).coerceAtMost(initial)
        val remainingNow = (initial - totalSold).coerceAtLeast(0.0)
        val soldPct = (totalSold / initial * 100.0).coerceIn(0.0, 100.0)
        listOf(
          totalSold, remainingNow, soldPct, (100.0 - soldPct).coerceIn(0.0, 100.0),
          maxOf(pos.lastQuantSellTargetPct, harvestTargetCumulativePct ?: soldPct).coerceIn(0.0, 100.0)
        )
      } else null
      val harvestFullyClosed = harvestState?.get(1)?.let {
        it <= maxOf((pos.initialTokenAmount ?: 0.0) * 1e-8, 1e-12)
      }
      val fullyClosed = if (harvestState != null) harvestFullyClosed == true else clampedFraction >= 0.999999
      val profitCapture = if (fullyClosed) {
        com.example.engine.ProfitCaptureAnalytics.calculate(
          originalInvestedSol = originalBasis,
          cumulativeRealizedPnlSol = cumulativeRealizedPnl,
          entryMarketCapUsd = pos.entryMarketCapUsd,
          peakMarketCapUsd = pos.peakMarketCapUsd
        )
      } else null

      val wallet = walletDao.getWalletOnce(walletId(pos.isPaper)) ?: defaultWallet(pos.isPaper)
      walletDao.upsert(
        wallet.copy(
          solBalance = wallet.solBalance + returnedSol,
          realizedPnlSol = wallet.realizedPnlSol + realizedPnlSol,
          updatedAtMillis = System.currentTimeMillis()
        )
      )

      val initialTokensForFullClose = pos.initialTokenAmount?.takeIf { it.isFinite() && it > 0.0 }
      val next = if (fullyClosed) {
        pos.copy(
          status = PositionStatus.CLOSED.name,
          pnlPct = if (originalBasis > 0.0) PositionPnlMath.percent(cumulativeRealizedPnl, originalBasis) else (exitPnlPct ?: pos.pnlPct),
          pnlSol = cumulativeRealizedPnl,
          realizedPnlSol = cumulativeRealizedPnl,
          currentValueSol = returnedSol,
          closedAtMillis = System.currentTimeMillis(),
          closeReason = when {
            pos.closeReason?.uppercase()?.let { it in TERMINAL_EXIT_REASONS } == true -> pos.closeReason
            reason.uppercase() in TERMINAL_EXIT_REASONS -> reason
            else -> reason
          },
          confirmedSoldTokenAmount = harvestState?.get(0) ?: initialTokensForFullClose ?: pos.confirmedSoldTokenAmount,
          remainingTokenAmount = harvestState?.get(1) ?: initialTokensForFullClose?.let { 0.0 } ?: pos.remainingTokenAmount,
          cumulativeSoldPct = harvestState?.get(2) ?: initialTokensForFullClose?.let { 100.0 } ?: pos.cumulativeSoldPct,
          remainingPct = harvestState?.get(3) ?: initialTokensForFullClose?.let { 0.0 } ?: pos.remainingPct,
          lastQuantSellTargetPct = harvestState?.get(4)
            ?: initialTokensForFullClose?.let { maxOf(pos.lastQuantSellTargetPct, harvestTargetCumulativePct ?: 100.0).coerceIn(0.0, 100.0) }
            ?: pos.lastQuantSellTargetPct,
          lastSellMarketCapUsd = harvestMarketCapUsd ?: pos.lastSellMarketCapUsd,
          profitCaptureEfficiencyPct = profitCapture?.efficiencyPct ?: pos.profitCaptureEfficiencyPct,
          missedUpsideSol = profitCapture?.missedUpsideSol ?: pos.missedUpsideSol
        )
      } else {
        // Partial sell leaves remaining exposure open
        val remainingRatio = 1.0 - clampedFraction
        pos.copy(
          status = PositionStatus.OPEN.name,
          investedSol = pos.investedSol * remainingRatio,
          principalSol = pos.principalSol * remainingRatio,
          realizedPnlSol = cumulativeRealizedPnl,
          currentValueSol = pos.currentValueSol * remainingRatio,
          pnlSol = cumulativeRealizedPnl + unrealizedPnlBeforeSell * remainingRatio,
          pnlPct = if (originalBasis > 0.0) {
            PositionPnlMath.percent(
              cumulativeRealizedPnl + unrealizedPnlBeforeSell * remainingRatio,
              originalBasis
            )
          } else 0.0,
          closeReason = when {
            pos.closeReason?.uppercase()?.let { it in TERMINAL_EXIT_REASONS } == true -> pos.closeReason
            reason.uppercase() in TERMINAL_EXIT_REASONS -> reason
            else -> pos.closeReason ?: reason
          },
          confirmedSoldTokenAmount = harvestState?.get(0) ?: pos.confirmedSoldTokenAmount,
          remainingTokenAmount = harvestState?.get(1) ?: pos.remainingTokenAmount,
          cumulativeSoldPct = harvestState?.get(2) ?: pos.cumulativeSoldPct,
          remainingPct = harvestState?.get(3) ?: pos.remainingPct,
          lastQuantSellTargetPct = harvestState?.get(4) ?: pos.lastQuantSellTargetPct,
          lastSellMarketCapUsd = harvestMarketCapUsd ?: pos.lastSellMarketCapUsd
        )
      }
      positionDao.update(next)
      next
    }
    if (closed != null) {
      recordPortfolioSnapshot(isPaper = closed.isPaper, solPriceUsd = solPriceUsd)
    }
    return closed
  }

  suspend fun recordPortfolioSnapshot(
    isPaper: Boolean,
    solPriceUsd: Double,
    minIntervalMillis: Long = 0L
  ) {
    val now = System.currentTimeMillis()
    if (minIntervalMillis > 0L) {
      val lastAt = lastSnapshotAtByMode[isPaper] ?: 0L
      if (now - lastAt < minIntervalMillis) return
    }
    lastSnapshotAtByMode[isPaper] = now

    val wallet = walletDao.getWalletOnce(walletId(isPaper)) ?: defaultWallet(isPaper)
    val openPositions = positionDao.getActivePositionsOnce(isPaper)
    val positionsValueSol = openPositions.sumOf { it.currentValueSol }
    val totalSol = wallet.solBalance + positionsValueSol
    val totalUsd = totalSol * solPriceUsd
    val initialSol = wallet.initialSolBalance.takeIf { it > 0.0 } ?: totalSol
    val pnlSol = totalSol - initialSol
    val pnlUsd = pnlSol * solPriceUsd
    val pnlPct = if (initialSol > 0.0) (pnlSol / initialSol) * 100.0 else 0.0

    snapshotDao.insert(
      PortfolioSnapshotEntity(
        timestampMillis = now,
        totalValueUsd = totalUsd,
        totalValueSol = totalSol,
        pnlUsd = pnlUsd,
        pnlPct = pnlPct,
        isPaper = isPaper
      )
    )
    if (now - lastSnapshotPruneAtMs >= PRUNE_INTERVAL_MS) {
      lastSnapshotPruneAtMs = now
      snapshotDao.pruneOldForMode(isPaper = isPaper, keepLimit = 720)
    }
  }

  fun observeExecutions(): Flow<List<TradeExecutionEntity>> = executionDao.observeAll()

  suspend fun recordExecution(execution: TradeExecutionEntity): Long = executionDao.insert(execution)

  suspend fun updateExecution(execution: TradeExecutionEntity) = executionDao.update(execution)

  suspend fun findPendingSellExecution(positionId: Long): TradeExecutionEntity? =
    executionDao.findPendingSell(positionId)

  suspend fun addLog(
    agent: AgentType,
    level: LogLevel,
    message: String,
    contractAddress: String? = null
  ) {
    logDao.insert(
      AgentLogEntity(
        timestampMillis = System.currentTimeMillis(),
        agentName = agent.name,
        level = level.name,
        message = message,
        contractAddress = contractAddress
      )
    )
    logDao.pruneOldLogs()
  }

  suspend fun clearLogs() {
    logDao.clearAll()
  }

  suspend fun saveAnalystAudit(record: AnalystAuditRecord) {
    runCatching {
      analystAuditDao.upsert(
        AnalystAuditEntity(
          mint = record.mint,
          checkedAtMillis = record.checkedAtMillis,
          payloadJson = auditJson.encodeToString(record)
        )
      )
      analystAuditDao.pruneOld(keepLimit = 50)
    }
  }

  suspend fun getRecentAnalystAudits(limit: Int = 50): List<AnalystAuditRecord> =
    runCatching {
      analystAuditDao.getRecent(limit.coerceIn(1, 50)).mapNotNull { entity ->
        runCatching { auditJson.decodeFromString<AnalystAuditRecord>(entity.payloadJson) }.getOrNull()
      }
    }.getOrDefault(emptyList())

  suspend fun clearAnalystAudits() {
    runCatching { analystAuditDao.clearAll() }
  }

  private suspend fun seedInitialSnapshots(isPaper: Boolean, initialSol: Double, solPriceUsd: Double) {
    val now = System.currentTimeMillis()
    val baseUsd = initialSol * solPriceUsd
    val points = 12
    val stepMs = 5L * 60L * 1000L
    for (i in 0..points) {
      snapshotDao.insert(
        PortfolioSnapshotEntity(
          timestampMillis = now - (points - i) * stepMs,
          totalValueUsd = baseUsd,
          totalValueSol = initialSol,
          pnlUsd = 0.0,
          pnlPct = 0.0,
          isPaper = isPaper
        )
      )
    }
  }

  private fun walletId(isPaper: Boolean): String = if (isPaper) "paper" else "live"

  private fun defaultWallet(isPaper: Boolean): WalletBalanceEntity {
    val initialSol = if (isPaper) 10.0 / 144.78 else 0.0
    return WalletBalanceEntity(
      id = walletId(isPaper),
      solBalance = initialSol,
      initialSolBalance = initialSol,
      realizedPnlSol = 0.0
    )
  }

  companion object {
    private const val PRUNE_INTERVAL_MS = 5L * 60L * 1000L
    private const val PORTFOLIO_SNAPSHOT_MIN_INTERVAL_MS = 10_000L
    private val TERMINAL_EXIT_REASONS = setOf(
      "SL", "STOP_LOSS", "MAX_DRAWDOWN", "LIQUIDITY_COLLAPSE", "PANIC_SELL"
    )
  }
}
