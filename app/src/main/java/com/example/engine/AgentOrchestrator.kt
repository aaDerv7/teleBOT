package com.example.engine

import android.content.Context
import android.view.ViewGroup

import com.example.SnapshotOutcome
import com.example.data.local.PositionEntity
import com.example.data.local.TradeExecutionEntity
import com.example.data.local.TradeLifecycleSnapshotEntity
import com.example.data.local.TradePredictionEntity
import com.example.data.preferences.SettingsPreferencesRepository
import com.example.data.repository.TradingRepository
import com.example.domain.model.AgentConfig
import com.example.domain.model.AgentStatus
import com.example.domain.model.AgentType
import com.example.domain.model.LogLevel
import com.example.domain.model.ScoutDiscoveryMode
import com.example.engine.DynamicExitPolicy
import com.example.engine.DynamicHarvestPolicy
import com.example.engine.DynamicExitTrigger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.json.JSONObject

private data class JupiterRiskMarketData(
  val symbol: String,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val priceUsd: Double?,
  val pool: String,
  val totalSupply: Double? = null,
  val totalSupplyFromChain: Boolean = false,
  val blockId: Long? = null,
  val quoteCreatedAtMillis: Long? = null,
  val fetchedAtMillis: Long = System.currentTimeMillis(),
  val hasDirectLiquidity: Boolean = true,
  val sourceTag: String = "RPC_ONCHAIN",
  val cleanRpcMiss: Boolean = false
)

private data class ReentryRiskWatch(
  val canonicalMint: String,
  val symbol: String,
  val pool: String,
  val totalSupply: Double?,
  val queuedAtMillis: Long,
  val deferred: CompletableDeferred<JupiterRiskMarketData?>
)

private data class PendingLiveSellMeta(
  val reason: String,
  val sellPercent: Int,
  val harvestTargetCumulativePct: Double?,
  val slippagePct: Double,
  val priorityFeeSol: Double,
  val sellLiquidityUsd: Double?,
  val sellFeatures: MarketFeatures
)

private data class PositionPriceActivity(
  val lastMarketCapUsd: Double,
  val lastSignificantMoveAtMs: Long
)

data class MarketIntelligenceSummary(
  val resolvedSampleCount: Int? = null,
  val calibrationBrierScore: Double? = null,
  val backtestTrades: Int? = null,
  val profitFactor: Double? = null,
  val championStrategyId: String? = null,
  val expectancyPct: Double? = null,
  val winRatePct: Double? = null,
  val eligibleForPromotion: Boolean = false
)

data class OrchestratorStatus(
  val isRunning: Boolean = false,
  val isStopping: Boolean = false,
  val closingPositionsCount: Int = 0,
  val stopStatusMessage: String? = null,
  val scoutStatus: AgentStatus = AgentStatus.IDLE,
  val analystStatus: AgentStatus = AgentStatus.IDLE,
  val sniperStatus: AgentStatus = AgentStatus.IDLE,
  val riskStatus: AgentStatus = AgentStatus.IDLE,
  val bankStatus: AgentStatus = AgentStatus.IDLE,
  val pendingAudits: Int = 0,
  val activeSnapshotCount: Int = 0,
  val queuedSnapshotCount: Int = 0,
  val activeSnapshotSymbol: String? = null,
  val activeSnapshotProgressText: String? = null,
  val latestGmgnSummary: String? = null,
  val riskPoolCount: Int = 0,
  val riskLastQuoteAtMs: Long? = null,
  val riskLastBlockId: Long? = null,
  val riskLastError: String? = null
) {
  val runningCount: Int
    get() = listOf(scoutStatus, analystStatus, sniperStatus, riskStatus, bankStatus)
      .count { it != AgentStatus.IDLE }
}

internal class AnalystPriorityIntakeQueue(
  private val maxScoutCapacity: Int = 60,
  private val maxMigrationCapacity: Int = 32
) {
  private val lock = Any()
  private val migrations = ArrayDeque<NewPairSignal>()
  private val scoutCandidates = ArrayDeque<NewPairSignal>()
  private val inQueueByMint = HashMap<String, NewPairSignal>()
  private val wakeupSignal = Channel<Unit>(capacity = Channel.CONFLATED)
  private val migrationWakeup = Channel<Unit>(capacity = Channel.CONFLATED)
  private val scoutWakeup = Channel<Unit>(capacity = Channel.CONFLATED)

  fun tryEnqueue(signal: NewPairSignal): Boolean = synchronized(lock) {
    val key = signal.contractAddress.trim().lowercase(Locale.US)
    if (key.isEmpty()) return false
    val isMigration = signal.isPumpPortalMigration || signal.migrationSignature != null
    val existing = inQueueByMint[key]
    if (existing != null) {
      val existingIsMigration = existing.isPumpPortalMigration || existing.migrationSignature != null
      if (isMigration && !existingIsMigration) {
        scoutCandidates.remove(existing)
        if (migrations.size >= maxMigrationCapacity) {
          val dropped = migrations.removeLast()
          inQueueByMint.remove(dropped.contractAddress.trim().lowercase(Locale.US))
        }
        migrations.addLast(signal)
        inQueueByMint[key] = signal
        migrationWakeup.trySend(Unit)
        wakeupSignal.trySend(Unit)
        return true
      }
      return false
    }
    if (isMigration) {
      if (migrations.size >= maxMigrationCapacity) return false
      migrations.addLast(signal)
      inQueueByMint[key] = signal
      migrationWakeup.trySend(Unit)
    } else {
      if (scoutCandidates.size >= maxScoutCapacity) return false
      scoutCandidates.addLast(signal)
      inQueueByMint[key] = signal
      scoutWakeup.trySend(Unit)
    }
    wakeupSignal.trySend(Unit)
    true
  }

  sealed class AnalystWorkItem {
    data class Migration(val signal: NewPairSignal) : AnalystWorkItem()
    data class ScoutBatch(val signals: List<NewPairSignal>) : AnalystWorkItem()
  }

  suspend fun receiveNext(): NewPairSignal? {
    while (true) {
      synchronized(lock) {
        val next = migrations.removeFirstOrNull() ?: scoutCandidates.removeFirstOrNull()
        if (next != null) {
          inQueueByMint.remove(next.contractAddress.trim().lowercase(Locale.US))
          return next
        }
      }
      val woken = wakeupSignal.receiveCatching()
      if (woken.isClosed) return null
    }
  }

  suspend fun receiveNextBatch(maxScoutBatchSize: Int = 8): AnalystWorkItem? {
    val safeBatchSize = maxScoutBatchSize.coerceAtLeast(1)
    while (true) {
      synchronized(lock) {
        val migration = migrations.removeFirstOrNull()
        if (migration != null) {
          inQueueByMint.remove(migration.contractAddress.trim().lowercase(Locale.US))
          return AnalystWorkItem.Migration(migration)
        }
        if (scoutCandidates.isNotEmpty()) {
          val batch = ArrayList<NewPairSignal>(minOf(safeBatchSize, scoutCandidates.size))
          while (batch.size < safeBatchSize && scoutCandidates.isNotEmpty()) {
            val next = scoutCandidates.removeFirst()
            inQueueByMint.remove(next.contractAddress.trim().lowercase(Locale.US))
            batch += next
          }
          return AnalystWorkItem.ScoutBatch(batch)
        }
      }
      val woken = wakeupSignal.receiveCatching()
      if (woken.isClosed) return null
    }
  }

  suspend fun receiveNextMigration(): NewPairSignal? {
    while (true) {
      synchronized(lock) {
        val next = migrations.removeFirstOrNull()
        if (next != null) {
          inQueueByMint.remove(next.contractAddress.trim().lowercase(Locale.US))
          return next
        }
      }
      val woken = migrationWakeup.receiveCatching()
      if (woken.isClosed) return null
    }
  }

  suspend fun receiveNextScout(): NewPairSignal? {
    while (true) {
      synchronized(lock) {
        val next = scoutCandidates.removeFirstOrNull()
        if (next != null) {
          inQueueByMint.remove(next.contractAddress.trim().lowercase(Locale.US))
          return next
        }
      }
      val woken = scoutWakeup.receiveCatching()
      if (woken.isClosed) return null
    }
  }

  fun migrationSize(): Int = synchronized(lock) { migrations.size }

  fun scoutSize(): Int = synchronized(lock) { scoutCandidates.size }

  fun size(): Int = synchronized(lock) { migrations.size + scoutCandidates.size }

  fun containsMint(mint: String): Boolean = synchronized(lock) {
    inQueueByMint.containsKey(mint.trim().lowercase(Locale.US))
  }

  fun clear(): Int = synchronized(lock) {
    val count = migrations.size + scoutCandidates.size
    migrations.clear()
    scoutCandidates.clear()
    inQueueByMint.clear()
    count
  }
}

class AgentOrchestrator(
  private val lightningClient: PumpPortalLightningClient,
  private val walletStore: LightningWalletStore,
  private val repository: TradingRepository,
  private val preferences: SettingsPreferencesRepository,
  private val pumpPortal: PumpPortalWebSocketClient,
  initialSessionManager: GmgnSessionManager? = null
) {
  companion object {
    private const val RISK_POLL_INTERVAL_MS = 1_000L
    private const val REENTRY_MARKET_SNAPSHOT_TTL_MS = 15_000L
    private const val SOL_PRICE_REFRESH_INTERVAL_MS = 30_000L
    private const val GMGN_SCOUT_POLL_INTERVAL_MS = 2_000L
    private const val GMGN_SCOUT_BUSY_DELAY_MS = 2_500L
    private const val GMGN_SCOUT_COOLDOWN_MS = 4L * 60_000L
    private const val EMPTY_SCOUT_LOG_INTERVAL_MS = 30_000L
    private const val WSOL_MINT = "So11111111111111111111111111111111111111112"
    const val MAX_CONCURRENT_GMGN_SNAPSHOTS = 1
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  // Serialized GMGN Direct / Idle-WebView Analyst worker: Semaphore(1) @ ~3 RPS.
  private val analystSemaphore = Semaphore(MAX_CONCURRENT_GMGN_SNAPSHOTS)
  private val activeGmgnCounter = AtomicInteger(0)
  private val queuedGmgnCounter = AtomicInteger(0)
  private val activeRestCounter = AtomicInteger(0)
  private val queuedRestCounter = AtomicInteger(0)
  private val activeSnapshotLabels = ConcurrentHashMap<String, String>()
  @Volatile private var latestGmgnSummaryText: String? = null
  @Volatile private var gmgnSessionManager: GmgnSessionManager? = initialSessionManager
  private val gmgnScoutCooldowns = ConcurrentHashMap<String, Long>()
  // Runtime deduplication for the REST trending lane only; PumpPortal → GMGN is intentionally untouched.
  private val restScoutSeenMints = ConcurrentHashMap.newKeySet<String>()

  private val _status = MutableStateFlow(OrchestratorStatus())
  val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

  private val _currentConfig = MutableStateFlow(AgentConfig())

  private val analystIntakeQueue = AnalystPriorityIntakeQueue()
  private val onChainRiskClient = SolanaOnChainRiskClient()
  private val fastRestAnalyst = FastRestAnalystClient(sessionManagerProvider = { gmgnSessionManager })
  private val trendingFeedClient = SolanaTrendingFeedClient()
  private val riskMintPool = RiskMintPool(maxPoolSize = SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH)
  private val exitConfirmationTracker = ExitConfirmationTracker(requiredDestructiveTicks = 2)
  private val capitalRotationCoordinator = AutomaticCapitalRotationCoordinator()
  private val capitalRotationMutex = Mutex()
  private val lastRiskDataWarningAt = ConcurrentHashMap<String, Long>()
  private val panicSoldMintKeys = ConcurrentHashMap.newKeySet<String>()
  private val reentryRiskWatchlist = ConcurrentHashMap<String, ReentryRiskWatch>()
  private val _analystAudits = MutableStateFlow<List<AnalystAuditRecord>>(emptyList())
  private val analystAuditsLock = Any()
  val analystAudits: StateFlow<List<AnalystAuditRecord>> = _analystAudits.asStateFlow()
  private val _marketIntelligence = MutableStateFlow(MarketIntelligenceSummary())
  val marketIntelligence: StateFlow<MarketIntelligenceSummary> = _marketIntelligence.asStateFlow()
  private val pendingLiveSells = ConcurrentHashMap.newKeySet<Long>()
  private val unconfirmedLiveBuyMintKeys = ConcurrentHashMap.newKeySet<String>()
  private val reconcilingPendingSellIds = ConcurrentHashMap.newKeySet<Long>()
  private val pendingLiveSellMeta = ConcurrentHashMap<Long, PendingLiveSellMeta>()
  private val capitalRotationLiveSettlements = ConcurrentHashMap<Long, Pair<Double, Double>>()
  private val lastPendingSellReconcileAt = ConcurrentHashMap<Long, Long>()
  // Reserves funds across parallel Analyst PASS events so each entry sizes against a distinct balance slice.
  private val liveEntryReservationMutex = Mutex()
  private val stopMutex = Mutex()
  private val mintEntryMutexes = ConcurrentHashMap<String, Mutex>()
  private val riskMintEvalMutexes = ConcurrentHashMap<String, Mutex>()
  private val lastRiskEvalByMint = ConcurrentHashMap<String, Pair<Long, Long?>>()
  private val postEntryRiskTickCounts = ConcurrentHashMap<Long, Int>()
  private val positionPriceActivityById = ConcurrentHashMap<Long, PositionPriceActivity>()
  private val latestRealtimeSnapByMint = ConcurrentHashMap<String, OnChainRiskSnapshot>()
  private val realtimeMintWorkerJobs = ConcurrentHashMap<String, Job>()
  private val realtimeWorkerSpawnLock = Any()
  private var reservedLiveEntrySol = 0.0
  @Volatile private var stoppingInProgress = false
  @Volatile private var recentConfirmationLatencyMs = 0L
  @Volatile private var lastSolPriceSyncAtMs = 0L
  @Volatile private var lastJupiterDiagnosticsLogAtMs = 0L
  @Volatile private var lastBacktestSummaryAtMs = 0L
  @Volatile private var cachedPaperPeakLearning: PeakCaptureLearningProfile? = null
  @Volatile private var cachedLivePeakLearning: PeakCaptureLearningProfile? = null

  private var intakeAndDiscoveryJobs: List<Job> = emptyList()
  private var pipelineJobs: List<Job> = emptyList()

  init {
    scope.launch {
      val initial = preferences.agentConfigFlow.first()
      _currentConfig.value = initial
      repository.ensureInitialized(initial.solPriceUsd)
      val savedAudits = repository.getRecentAnalystAudits(50)
      if (savedAudits.isNotEmpty()) {
        synchronized(analystAuditsLock) {
          if (_analystAudits.value.isEmpty()) {
            _analystAudits.value = savedAudits
          }
        }
        if (latestGmgnSummaryText == null) {
          val latest = savedAudits.first()
          latestGmgnSummaryText = "${latest.symbol} • ${latest.signalAction} • EV ${formatSignedPct(latest.expectedNetReturnPct ?: 0.0)} • Risk ${(latest.riskScore ?: 0.0).toInt()} (${latest.analysisSource})"
          refreshSnapshotStatusBanner()
        }
      }
      refreshCalibrationSummaryFromDb(if (initial.isLiveMode) "LIVE" else "PAPER")
      refreshBacktestTournamentSummary(initial, force = true)
      var lastModeIsLive: Boolean? = initial.isLiveMode
      preferences.agentConfigFlow.collect { updated ->
        val previousConfig = _currentConfig.value
        _currentConfig.value = updated
        if (_status.value.isRunning) {
          val currentStatus = _status.value
          _status.value = currentStatus.copy(
            scoutStatus = if (!updated.scoutAutoEnabled) AgentStatus.IDLE else if (!previousConfig.scoutAutoEnabled) AgentStatus.WATCHING else currentStatus.scoutStatus,
            analystStatus = if (!updated.analystAutoEnabled) AgentStatus.IDLE else if (!previousConfig.analystAutoEnabled) AgentStatus.READY else currentStatus.analystStatus,
            sniperStatus = if (!updated.sniperAutoEnabled) AgentStatus.IDLE else if (!previousConfig.sniperAutoEnabled) AgentStatus.ARMED else currentStatus.sniperStatus,
            riskStatus = AgentStatus.WATCHING,
            bankStatus = if (!updated.bankAutoEnabled) AgentStatus.IDLE else if (!previousConfig.bankAutoEnabled) AgentStatus.READY else currentStatus.bankStatus
          )
        }
        if (lastModeIsLive != updated.isLiveMode) {
          lastModeIsLive = updated.isLiveMode
          refreshCalibrationSummaryFromDb(if (updated.isLiveMode) "LIVE" else "PAPER")
        }
        if (updated.engineEnabled && !_status.value.isRunning && !stoppingInProgress) {
          start()
        } else if (!updated.engineEnabled && _status.value.isRunning && !stoppingInProgress) {
          stop()
        }
      }
    }
  }

  fun start() {
    if (_status.value.isRunning || stoppingInProgress) return
    val cfg = _currentConfig.value

    _status.value = OrchestratorStatus(
      isRunning = true,
      isStopping = false,
      closingPositionsCount = 0,
      stopStatusMessage = null,
      scoutStatus = if (cfg.scoutAutoEnabled) AgentStatus.WATCHING else AgentStatus.IDLE,
      analystStatus = if (cfg.analystAutoEnabled) AgentStatus.READY else AgentStatus.IDLE,
      sniperStatus = if (cfg.sniperAutoEnabled) AgentStatus.ARMED else AgentStatus.IDLE,
      riskStatus = AgentStatus.WATCHING,
      bankStatus = if (cfg.bankAutoEnabled) AgentStatus.READY else AgentStatus.IDLE,
      pendingAudits = 0
    )

    val configListenerJob = scope.launch {
      val scoutLabel = when (cfg.scoutDiscoveryMode) {
        ScoutDiscoveryMode.MIGRATION_ONLY -> "PumpPortal New Migrated Coin"
        ScoutDiscoveryMode.GMGN_TRENDING -> "Trending Feed (DexScreener + GeckoTerminal)"
        ScoutDiscoveryMode.HYBRID -> "Hybrid (PumpPortal + Trending Feed)"
      }
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.INFO,
        "Orchestrator armed in ${if (cfg.isLiveMode) "LIVE" else "PAPER"} mode • Scout: $scoutLabel • HARVEST ${cfg.harvestProfile.label.uppercase(Locale.US)}"
      )
      refreshBacktestTournamentSummary(cfg, force = false)
      val rpcStart = onChainRiskClient.fetchMarketsBatch(
        mints = emptyList(),
        knownSolPriceUsd = _currentConfig.value.solPriceUsd,
        includeSolPrice = true
      )
      val pythSol = rpcStart.resolvedSolPriceUsd
      if (pythSol != null && pythSol.isFinite() && pythSol in 5.0..5_000.0) {
        syncLiveSolPrice(pythSol, _currentConfig.value)
        _status.value = _status.value.copy(
          riskLastQuoteAtMs = System.currentTimeMillis(),
          riskLastBlockId = rpcStart.slot ?: _status.value.riskLastBlockId,
          riskLastError = null
        )
      } else if (rpcStart.errorMessage != null) {
        _status.value = _status.value.copy(
          riskLastError = rpcStart.errorMessage
        )
      }
    }

    val pumpPortalDiagnosticsJob = scope.launch {
      var lastLoggedState = ""
      pumpPortal.connectionStatus.collect { diagnostic ->
        val stateChanged = diagnostic.state != lastLoggedState
        if (stateChanged) {
          lastLoggedState = diagnostic.state
          val detail = diagnostic.lastError?.let { " • $it" }.orEmpty()
          repository.addLog(
            AgentType.SCOUT,
            if (listOf("ERROR", "FAILED", "BUFFER FULL", "WITHOUT MINT", "DISCONNECTED").any { diagnostic.state.contains(it) }) LogLevel.WARN else LogLevel.INFO,
            "PumpPortal WS: ${diagnostic.state} • migrations ${diagnostic.migrationEvents} • messages ${diagnostic.receivedMessages}$detail"
          )
        }
      }
    }

    // Attach the SharedFlow collector BEFORE opening the socket. With replay=0,
    // a migration arriving in the connect/subscribe race would otherwise be dropped.
    val pumpPortalJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
      pumpPortal.newPairs.collect { migration ->
        handlePumpPortalMigration(migration, _currentConfig.value)
      }
    }
    pumpPortal.start()
    gmgnSessionManager?.warmUp()
    fastRestAnalyst.warmUpConnections()

    // Unified GMGN Analyst Worker: Semaphore(1), migrations 1-on-1 priority, Scout batches up to 8 via mutil_window.
    val gmgnAnalystDispatcherJob = scope.launch {
      while (isActive) {
        val workItem = analystIntakeQueue.receiveNextBatch(FastRestAnalystClient.MAX_MUTIL_WINDOW_BATCH_SIZE) ?: break
        queuedGmgnCounter.set(analystIntakeQueue.migrationSize())
        queuedRestCounter.set(analystIntakeQueue.scoutSize())
        refreshSnapshotStatusBanner()
        if (stoppingInProgress || !_currentConfig.value.engineEnabled) continue

        analystSemaphore.withPermit {
          if (stoppingInProgress || !_currentConfig.value.engineEnabled) return@withPermit

          val cooldownMs = fastRestAnalyst.currentCooldownRemainingMs()
          if (cooldownMs > 0L) {
            delay(cooldownMs)
          }
          if (stoppingInProgress || !_currentConfig.value.engineEnabled) return@withPermit

          var hit429 = false
          var logMint: String? = null
          when (workItem) {
            is AnalystPriorityIntakeQueue.AnalystWorkItem.Migration -> {
              val candidate = workItem.signal
              logMint = candidate.contractAddress
              activeGmgnCounter.incrementAndGet()
              activeSnapshotLabels[candidate.contractAddress] = "${candidate.symbol} (GMGN)"
              refreshSnapshotStatusBanner(
                activeSymbol = candidate.symbol,
                progressText = "GMGN Direct (migration)"
              )
              try {
                hit429 = beginGmgnCandidate(candidate, _currentConfig.value)
              } finally {
                activeSnapshotLabels.remove(candidate.contractAddress)
                activeGmgnCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                queuedGmgnCounter.set(analystIntakeQueue.migrationSize())
                queuedRestCounter.set(analystIntakeQueue.scoutSize())
                refreshSnapshotStatusBanner()
              }
            }
            is AnalystPriorityIntakeQueue.AnalystWorkItem.ScoutBatch -> {
              val batch = workItem.signals
              logMint = batch.firstOrNull()?.contractAddress
              activeRestCounter.addAndGet(batch.size)
              batch.forEach { sig ->
                activeSnapshotLabels[sig.contractAddress] = "${sig.symbol} (GMGN Batch)"
              }
              val firstSym = batch.firstOrNull()?.symbol.orEmpty()
              val batchLabel = if (batch.size > 1) "$firstSym +${batch.size - 1}" else firstSym
              refreshSnapshotStatusBanner(
                activeSymbol = batchLabel,
                progressText = "GMGN Batch (${batch.size} coins)"
              )
              try {
                hit429 = beginGmgnScoutBatch(batch, _currentConfig.value)
              } finally {
                batch.forEach { sig -> activeSnapshotLabels.remove(sig.contractAddress) }
                activeRestCounter.updateAndGet { (it - batch.size).coerceAtLeast(0) }
                queuedGmgnCounter.set(analystIntakeQueue.migrationSize())
                queuedRestCounter.set(analystIntakeQueue.scoutSize())
                refreshSnapshotStatusBanner()
              }
            }
          }
          if (hit429) {
            val backoffMs = maxOf(
              FastRestAnalystClient.RATE_LIMIT_429_COOLDOWN_MS,
              fastRestAnalyst.currentCooldownRemainingMs()
            )
            repository.addLog(
              AgentType.ANALYST,
              LogLevel.WARN,
              "GMGN HTTP 429 • Holding Analyst worker for ${backoffMs / 1000L}s before resuming queue",
              logMint
            )
            delay(backoffMs)
          } else {
            delay(fastRestAnalyst.recommendedPacingDelayMs())
          }
        }
      }
    }

    onChainRiskClient.seedSolPriceUsd(_currentConfig.value.solPriceUsd)
    onChainRiskClient.startRealtimeStream()
    val realtimeRiskJob = scope.launch {
      onChainRiskClient.realtimeUpdates.collect { rpcSnap ->
        dispatchRealtimeOnChainSnapshot(rpcSnap)
      }
    }

    val riskPollJob = scope.launch {
      // Fixed-rate monotonic schedule: target starts are anchored to 1,000ms (1 RPS) slots.
      // A slow cycle never overlaps the next one; missed slots are skipped, not queued.
      var nextPollAtMs = System.nanoTime() / 1_000_000L
      var lastFailureLogAtMs = 0L
      while (isActive) {
        val waitMs = (nextPollAtMs - System.nanoTime() / 1_000_000L).coerceAtLeast(0L)
        if (waitMs > 0L) delay(waitMs)

        try {
          pollOpenPositions()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
          throw cancelled
        } catch (error: Exception) {
          val nowMs = System.nanoTime() / 1_000_000L
          if (nowMs - lastFailureLogAtMs >= 15_000L) {
            lastFailureLogAtMs = nowMs
            runCatching {
              repository.addLog(
                AgentType.RISK,
                LogLevel.WARN,
                "RISK POLL CYCLE FAILED • ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}"
              )
            }
          }
        }

        val finishedAtMs = System.nanoTime() / 1_000_000L
        nextPollAtMs += RISK_POLL_INTERVAL_MS
        if (nextPollAtMs <= finishedAtMs) {
          // Avoid skipping an entire 1,000ms slot boundary when a network call overruns by a few ms;
          // SolanaOnChainRiskClient's paceMutex already enforces >= 1,000ms (1 RPS) spacing between requests.
          nextPollAtMs = finishedAtMs
        }
      }
    }

    val gmgnScoutJob = scope.launch {
      var cycle = 0
      var lastEmptyScanLogAtMs = 0L
      var lastRateLimitLogAtMs = 0L
      var lastRateLimitSources = ""
      while (isActive) {
        val cfg = _currentConfig.value
        if (!cfg.scoutAutoEnabled || cfg.scoutDiscoveryMode == ScoutDiscoveryMode.MIGRATION_ONLY) {
          delay(4_000L)
          continue
        }
        // Let background GMGN Analyst worker drain queued bulk coins before polling another batch.
        if (analystIntakeQueue.scoutSize() >= 45) {
          delay(GMGN_SCOUT_BUSY_DELAY_MS)
          continue
        }
        var submitted = 0
        try {
          val isPaper = !cfg.isLiveMode
          val activePositionsList = repository.getActivePositionsOnce(isPaper = isPaper)
          val fetchResult = trendingFeedClient.fetchTrendingCandidates(
            targetPool = cfg.targetPool,
            maxMarketCapUsd = cfg.maxMarketCapUsd,
            maxResults = 30,
            cycle = cycle++,
            allowedPools = cfg.effectiveAllowedPools()
          )
          val discovered = fetchResult.candidates
          val nowMs = System.currentTimeMillis()
          if (fetchResult.rateLimitedSources.isNotEmpty()) {
            val sourceText = fetchResult.rateLimitedSources.joinToString(" + ")
            if (sourceText != lastRateLimitSources || nowMs - lastRateLimitLogAtMs >= 20_000L) {
              lastRateLimitSources = sourceText
              lastRateLimitLogAtMs = nowMs
              repository.addLog(
                AgentType.SCOUT,
                LogLevel.WARN,
                "SCOUT RATE LIMIT BACKOFF • $sourceText paused briefly (HTTP 429)"
              )
            }
          } else {
            lastRateLimitSources = ""
          }
          gmgnScoutCooldowns.entries.removeIf { nowMs - it.value > GMGN_SCOUT_COOLDOWN_MS }
          val activeMints = activePositionsList
            .mapTo(HashSet()) { it.contractAddress.lowercase(Locale.US) }
          val recentAudits = synchronized(analystAuditsLock) {
            _analystAudits.value.take(20).mapTo(HashSet()) { it.mint.lowercase(Locale.US) }
          }
          val activeSnapshots = activeSnapshotLabels.keys.mapTo(HashSet()) { it.lowercase(Locale.US) }

          for (item in discovered) {
            if (analystIntakeQueue.scoutSize() >= 60) break
            val mint = item.signal.contractAddress
            val mintLower = mint.lowercase(Locale.US)
            if (mintLower in activeMints || mintLower in recentAudits || mintLower in activeSnapshots) continue
            if (mintLower in restScoutSeenMints) continue
            if (analystIntakeQueue.containsMint(mint)) continue
            val lastSeen = gmgnScoutCooldowns[mintLower]
            if (lastSeen != null && nowMs - lastSeen < GMGN_SCOUT_COOLDOWN_MS) continue
            if (isMintBlockedFromEntry(mint, isPaper = isPaper)) continue

            if (processScoutSignal(item.signal, cfg)) {
              restScoutSeenMints.add(mintLower)
              gmgnScoutCooldowns[mintLower] = nowMs
              submitted++
            }
          }
          if (submitted > 0) {
            val paceLabel = "batch ≤${FastRestAnalystClient.MAX_MUTIL_WINDOW_BATCH_SIZE}"
            repository.addLog(
              AgentType.SCOUT,
              LogLevel.INFO,
              "SCOUT BULK QUEUED • +$submitted/${discovered.size} trending coins • background queue ${analystIntakeQueue.scoutSize()}/60 ($paceLabel)"
            )
          } else if (nowMs - lastEmptyScanLogAtMs >= EMPTY_SCOUT_LOG_INTERVAL_MS) {
            lastEmptyScanLogAtMs = nowMs
            repository.addLog(
              AgentType.SCOUT,
              LogLevel.INFO,
              "SCOUT SCAN • checked ${discovered.size} pools • 0 new matches (cooldown or > $${formatCompact(cfg.maxMarketCapUsd)} MC)"
            )
          }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
          throw cancelled
        } catch (error: Exception) {
          repository.addLog(
            AgentType.SCOUT,
            LogLevel.WARN,
            "SCOUT FEED ERROR • ${error.javaClass.simpleName}: ${error.message ?: "scan failed"}"
          )
        }
        val nextDelayMs = maxOf(
          if (analystIntakeQueue.scoutSize() >= 10) GMGN_SCOUT_BUSY_DELAY_MS * 2 else GMGN_SCOUT_POLL_INTERVAL_MS,
          minOf(
            trendingFeedClient.currentDexCooldownRemainingMs().takeIf { it > 0L } ?: GMGN_SCOUT_POLL_INTERVAL_MS,
            10_000L
          )
        )
        delay(nextDelayMs)
      }
    }

    intakeAndDiscoveryJobs = listOf(configListenerJob, pumpPortalDiagnosticsJob, pumpPortalJob, gmgnAnalystDispatcherJob, gmgnScoutJob)
    pipelineJobs = intakeAndDiscoveryJobs + riskPollJob + realtimeRiskJob
  }

  fun stop() {
    scope.launch {
      stopAndLiquidate()
    }
  }

  /**
   * Halts new entries & discovery queues, cancels queued audits/re-entry watches, and liquidates all
   * bot-owned active positions (without issuing duplicate sells on in-flight PENDING_SELL records)
   * before transitioning out of STOPPING.
   */
  suspend fun stopAndLiquidate(): Boolean = stopMutex.withLock {
    if (!_status.value.isRunning && !stoppingInProgress) {
      return@withLock true
    }
    stoppingInProgress = true
    try {
      // 1. Immediately halt discovery, new intake, risk polling, and queued re-entries so no
      // concurrent worker can claim or conflict with positions while stopAndLiquidate runs.
      intakeAndDiscoveryJobs.forEach { it.cancel() }
      intakeAndDiscoveryJobs = emptyList()
      pipelineJobs.forEach { it.cancel() }
      pipelineJobs = emptyList()
      synchronized(realtimeWorkerSpawnLock) {
        realtimeMintWorkerJobs.values.forEach { it.cancel() }
        realtimeMintWorkerJobs.clear()
        latestRealtimeSnapByMint.clear()
      }
      onChainRiskClient.stopRealtimeStream()
      pumpPortal.stop()
      gmgnSessionManager?.destroySession()
      val clearedQueue = analystIntakeQueue.clear()
      queuedGmgnCounter.set(0)
      queuedRestCounter.set(0)
      reentryRiskWatchlist.values.forEach { it.deferred.cancel() }
      reentryRiskWatchlist.clear()

      val cfg = _currentConfig.value
      val isPaper = !cfg.isLiveMode
      val initialActive = repository.getActivePositionsOnce(isPaper = isPaper)
      _status.value = _status.value.copy(
        isRunning = true,
        isStopping = true,
        closingPositionsCount = initialActive.size,
        stopStatusMessage = if (initialActive.isEmpty()) "Stopping orchestrator..." else "Stopping bot • closing ${initialActive.size} position(s)...",
        scoutStatus = AgentStatus.IDLE,
        analystStatus = AgentStatus.IDLE,
        sniperStatus = AgentStatus.IDLE,
        riskStatus = if (initialActive.isEmpty()) AgentStatus.IDLE else AgentStatus.ARMED,
        bankStatus = if (initialActive.isEmpty()) AgentStatus.IDLE else AgentStatus.READY,
        queuedSnapshotCount = 0
      )
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.WARN,
        "BOT STOP triggered • cancelled $clearedQueue queued signal(s) • closing ${initialActive.size} bot position(s)"
      )

      if (initialActive.isNotEmpty()) {
        val deadlineMs = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < deadlineMs) {
          val remaining = repository.getActivePositionsOnce(isPaper = isPaper)
          if (remaining.isEmpty()) break
          _status.value = _status.value.copy(
            isStopping = true,
            closingPositionsCount = remaining.size,
            stopStatusMessage = "Closing ${remaining.size} bot position(s)..."
          )
          for (pos in remaining) {
            when (pos.status) {
              "OPEN" -> {
                if (!pos.isPaper) {
                  executeLiveSell(
                    position = pos,
                    sellPercent = 100,
                    reason = "BOT_STOP",
                    config = cfg,
                    harvestTargetCumulativePct = pos.initialTokenAmount?.let { 100.0 }
                  )
                } else {
                  val remainingSynthetic = pos.remainingTokenAmount
                  processClosedPosition(
                    position = pos,
                    exitPnlPct = pos.pnlPct,
                    exitPnlSol = pos.pnlSol - pos.realizedPnlSol,
                    sellFraction = 1.0,
                    reason = "BOT_STOP",
                    config = cfg,
                    harvestSoldTokenAmount = if (remainingSynthetic != null && remainingSynthetic > 0.0 && pos.initialTokenAmount != null && pos.initialTokenAmount > 0.0) remainingSynthetic else null,
                    harvestTargetCumulativePct = pos.initialTokenAmount?.takeIf { it > 0.0 }?.let { 100.0 },
                    harvestMarketCapUsd = pos.currentMarketCapUsd
                  )
                }
              }
              "PENDING_SELL" -> {
                if (!pos.isPaper) {
                  reconcilePendingLiveSell(pos, cfg, manualTrigger = true)
                } else {
                  // Paper sells are synchronous DB settlements; any leftover PENDING_SELL after
                  // stopping Risk workers can be safely reclaimed and closed immediately.
                  repository.releasePositionSellClaim(pos.id)
                  val reclaimed = repository.getActivePositionsOnce(isPaper = true)
                    .firstOrNull { it.id == pos.id && it.status == "OPEN" }
                  if (reclaimed != null) {
                    val remainingSynthetic = reclaimed.remainingTokenAmount
                    processClosedPosition(
                      position = reclaimed,
                      exitPnlPct = reclaimed.pnlPct,
                      exitPnlSol = reclaimed.pnlSol - reclaimed.realizedPnlSol,
                      sellFraction = 1.0,
                      reason = "BOT_STOP",
                      config = cfg,
                      harvestSoldTokenAmount = if (remainingSynthetic != null && remainingSynthetic > 0.0 && reclaimed.initialTokenAmount != null && reclaimed.initialTokenAmount > 0.0) remainingSynthetic else null,
                      harvestTargetCumulativePct = reclaimed.initialTokenAmount?.takeIf { it > 0.0 }?.let { 100.0 },
                      harvestMarketCapUsd = reclaimed.currentMarketCapUsd
                    )
                  }
                }
              }
            }
          }
          val afterPass = repository.getActivePositionsOnce(isPaper = isPaper)
          if (afterPass.isEmpty()) break
          delay(1_200L)
        }
      }

      lastRiskEvalByMint.clear()
      riskMintEvalMutexes.clear()
      postEntryRiskTickCounts.clear()
      positionPriceActivityById.clear()
      exitConfirmationTracker.clearAll()
      activeGmgnCounter.set(0)
      queuedGmgnCounter.set(0)
      activeRestCounter.set(0)
      queuedRestCounter.set(0)
      activeSnapshotLabels.clear()

      val finalRemaining = repository.getActivePositionsOnce(isPaper = isPaper)
      if (finalRemaining.isEmpty()) {
        _status.value = OrchestratorStatus(
          isRunning = false,
          isStopping = false,
          closingPositionsCount = 0,
          stopStatusMessage = null,
          latestGmgnSummary = latestGmgnSummaryText
        )
        repository.addLog(AgentType.SCOUT, LogLevel.INFO, "Orchestrator stopped • all bot positions closed")
        true
      } else {
        val summary = finalRemaining.joinToString(", ") { "${it.symbol} (${it.status})" }
        _status.value = OrchestratorStatus(
          isRunning = false,
          isStopping = false,
          closingPositionsCount = finalRemaining.size,
          stopStatusMessage = "STOP INCOMPLETE • ${finalRemaining.size} position(s) still open/pending: $summary",
          latestGmgnSummary = latestGmgnSummaryText
        )
        repository.addLog(
          AgentType.RISK,
          LogLevel.ERROR,
          "BOT STOP INCOMPLETE • ${finalRemaining.size} position(s) remain unclosed/pending: $summary"
        )
        false
      }
    } finally {
      stoppingInProgress = false
    }
  }

  private fun mintModeKey(mint: String, isPaper: Boolean): String =
    "${if (isPaper) "P" else "L"}:${mint.lowercase(Locale.US)}"

  private suspend fun isMintBlockedFromEntry(mint: String, isPaper: Boolean): Boolean =
    mintModeKey(mint, isPaper) in panicSoldMintKeys ||
      mintModeKey(mint, isPaper) in unconfirmedLiveBuyMintKeys ||
      repository.hasTerminalExitForMint(mint, isPaper)

  suspend fun panicSell(position: PositionEntity) {
    panicSoldMintKeys.add(mintModeKey(position.contractAddress, position.isPaper))
    val mintLower = position.contractAddress.lowercase(Locale.US)
    gmgnScoutCooldowns[mintLower] = System.currentTimeMillis()
    reentryRiskWatchlist.remove(mintLower)?.deferred?.cancel()
    val config = _currentConfig.value
    repository.addLog(AgentType.RISK, LogLevel.WARN, "PANIC SELL triggered for ${position.symbol} • re-entry permanently locked", position.contractAddress)
    if (!position.isPaper) {
      executeLiveSell(
        position = position,
        sellPercent = 100,
        reason = "PANIC_SELL",
        config = config,
        harvestTargetCumulativePct = position.initialTokenAmount?.let { 100.0 }
      )
    } else {
      val remainingSynthetic = position.remainingTokenAmount
      processClosedPosition(
        position = position,
        exitPnlPct = position.pnlPct,
        exitPnlSol = position.pnlSol - position.realizedPnlSol,
        sellFraction = 1.0,
        reason = "PANIC_SELL",
        config = config,
        harvestSoldTokenAmount = if (remainingSynthetic != null && position.initialTokenAmount != null) remainingSynthetic else null,
        harvestTargetCumulativePct = position.initialTokenAmount?.let { 100.0 },
        harvestMarketCapUsd = position.currentMarketCapUsd
      )
    }
  }

  suspend fun reconcileOrUnlockPendingSell(position: PositionEntity) {
    val config = _currentConfig.value
    reconcilePendingLiveSell(position, config, manualTrigger = true)
  }

  private suspend fun handlePumpPortalMigration(
    migration: PumpPortalNewPair,
    config: AgentConfig
  ) {
    if (stoppingInProgress || !config.engineEnabled || !config.canDiscoverCandidates()) return
    if (config.scoutDiscoveryMode == ScoutDiscoveryMode.GMGN_TRENDING) return
    val mintLower = migration.mint.lowercase(Locale.US)
    if (isMintBlockedFromEntry(migration.mint, isPaper = !config.isLiveMode)) return
    gmgnScoutCooldowns[mintLower] = System.currentTimeMillis()
    if (activeSnapshotLabels.keys.any { it.equals(migration.mint, ignoreCase = true) }) return
    val rawPool = migration.pool.trim()
    val pool = when {
      rawPool.contains("raydium", true) -> "Raydium"
      rawPool.contains("pumpswap", true) || rawPool.contains("pump_swap", true) || rawPool.contains("pump_amm", true) || rawPool.contains("pump-amm", true) -> "PumpSwap"
      rawPool.contains("meteora", true) || rawPool.contains("dlmm", true) || rawPool.contains("damm", true) ||
        rawPool.equals("dbc", true) || rawPool.contains("_dbc", true) || rawPool.contains("-dbc", true) -> "Meteora"
      rawPool.contains("orca", true) || rawPool.contains("whirlpool", true) -> "Orca"
      rawPool.contains("pump", true) -> "Pump.fun"
      rawPool.isBlank() || rawPool.equals("Unknown", true) -> "Unknown"
      else -> rawPool
    }
    if (!pool.equals("Unknown", true) && !config.matchesAllowedPool(pool)) return
    val symbol = migration.cachedSymbol?.takeIf { it.isNotBlank() }
      ?: migration.cachedName?.takeIf { it.isNotBlank() }
      ?: migration.mint.take(4)
    val signal = NewPairSignal(
      contractAddress = migration.mint,
      symbol = symbol.uppercase(Locale.US),
      liquidityUsd = 0.0,
      marketCapUsd = 0.0,
      pool = pool,
      migrationSignature = migration.signature.takeIf { it.isNotBlank() },
      firstSeenAtMs = System.currentTimeMillis(),
      poolAddressHint = migration.pool.takeIf { it.isNotBlank() && !it.equals("PumpSwap", true) && !it.equals("Raydium", true) },
      isPumpPortalMigration = true
    )
    // Publish the pair to the UI/Analyst queue before writing non-critical log rows.
    processScoutSignal(signal, config)
    repository.addLog(
      AgentType.SCOUT,
      LogLevel.INFO,
      "SCOUT NEW MIGRATED COIN • ${signal.symbol} • ${signal.pool}" +
        if (migration.signature.isNotBlank()) " • tx ${migration.signature.take(8)}..." else "",
      signal.contractAddress
    )
  }

  private suspend fun processScoutSignal(signal: NewPairSignal, config: AgentConfig): Boolean {
    if (stoppingInProgress || !config.engineEnabled || !config.canDiscoverCandidates()) return false
    if (!config.analystAutoEnabled) {
      repository.addLog(AgentType.ANALYST, LogLevel.INFO,
        "ANALYST PAUSED • ${signal.symbol} discovered but not queued for audit", signal.contractAddress)
      return false
    }
    if (activeSnapshotLabels.keys.any { it.equals(signal.contractAddress, ignoreCase = true) }) return false
    // Migration events identify tokens that have graduated to a DEX pool.
    // Analyst validates the actual pool and liquidity before any entry.

    // Publish the Analyst row at Scout intake, not when a worker eventually dequeues it.
    val placeholder = AnalystAuditRecord(
      mint = signal.contractAddress,
      symbol = signal.symbol,
      pool = signal.pool,
      decision = AnalystDecision.PENDING,
      riskLevel = "Checking",
      riskScore = null,
      top10HoldersPct = null,
      devHoldingPct = null,
      insiderPct = null,
      liquidityUsd = null,
      marketCapUsd = null,
      reasons = listOf("Waiting for Analyst audit")
    )
    synchronized(analystAuditsLock) {
      _analystAudits.value = (listOf(placeholder) + _analystAudits.value.filterNot { it.mint == signal.contractAddress }).take(50)
    }

    val queued = analystIntakeQueue.tryEnqueue(signal)
    val isMigration = signal.isPumpPortalMigration || signal.migrationSignature != null
    if (isMigration) {
      queuedGmgnCounter.set(analystIntakeQueue.migrationSize())
    } else {
      queuedRestCounter.set(analystIntakeQueue.scoutSize())
    }
    refreshSnapshotStatusBanner()
    if (queued) {
      if (isMigration) {
        repository.addLog(AgentType.SCOUT, LogLevel.PASS,
          "MIGRATION DETECTED • ${signal.symbol} • sent to GMGN Analyst", signal.contractAddress)
      }
    } else {
      repository.addLog(AgentType.ANALYST, LogLevel.WARN,
        "Analyst queue full or duplicate; ${signal.symbol} not queued", signal.contractAddress)
    }
    return queued
  }


  fun attachGmgnSnapshotHost(context: Context, hostContainer: ViewGroup) {
    val manager = gmgnSessionManager ?: GmgnSessionManager.getInstance(context).also { gmgnSessionManager = it }
    manager.attachHostContainer(hostContainer)
    if (_status.value.isRunning) {
      manager.warmUp()
    }
  }

  private fun refreshSnapshotStatusBanner(
    activeSymbol: String? = null,
    progressText: String? = null
  ) {
    val activeCount = activeGmgnCounter.get().coerceAtLeast(0) + activeRestCounter.get().coerceAtLeast(0)
    val queuedCount = queuedGmgnCounter.get().coerceAtLeast(0) + queuedRestCounter.get().coerceAtLeast(0)
    val fallbackLabel = activeSnapshotLabels.values.firstOrNull()
    _status.value = _status.value.copy(
      pendingAudits = activeCount + queuedCount,
      activeSnapshotCount = activeCount,
      queuedSnapshotCount = queuedCount,
      activeSnapshotSymbol = activeSymbol ?: fallbackLabel?.substringBefore(" ("),
      activeSnapshotProgressText = if (activeCount > 0) (progressText ?: fallbackLabel) else null,
      latestGmgnSummary = latestGmgnSummaryText
    )
  }

  private suspend fun validateCandidateReadyForAnalyst(candidate: NewPairSignal, config: AgentConfig): Boolean {
    if (stoppingInProgress || !config.engineEnabled) {
      recordGmgnSkipped(candidate, "Bot stopping or disabled before Analyst started")
      return false
    }
    if (!config.analystAutoEnabled || !_currentConfig.value.analystAutoEnabled) {
      recordGmgnSkipped(candidate, "Analyst Auto is OFF; candidate audit skipped")
      return false
    }
    if (isMintBlockedFromEntry(candidate.contractAddress, isPaper = !config.isLiveMode)) {
      recordGmgnSkipped(candidate, "Mint locked after terminal exit or Panic Sell")
      return false
    }
    val isPumpPortalMigration = candidate.isPumpPortalMigration || candidate.migrationSignature != null
    val maxQueueAgeMs = if (isPumpPortalMigration) 25_000L else 120_000L
    if (System.currentTimeMillis() - candidate.firstSeenAtMs > maxQueueAgeMs) {
      recordGmgnSkipped(candidate, "Candidate expired in queue before Analyst started")
      return false
    }
    return true
  }

  /**
   * Executes a single GMGN token analysis request (1 Coin = 1 Request).
   * Returns `true` if GMGN returned HTTP 429 so the worker holds backoff.
   */
  private suspend fun beginGmgnCandidate(candidate: NewPairSignal, config: AgentConfig): Boolean {
    if (!validateCandidateReadyForAnalyst(candidate, config)) return false

    val outcome = try {
      fastRestAnalyst.analyzeToken(
        mint = candidate.contractAddress,
        fallbackSymbol = candidate.symbol,
        fallbackPool = candidate.pool,
        poolAddressHint = candidate.poolAddressHint,
        fallbackPriceUsd = candidate.priceUsd,
        fallbackLiquidityUsd = candidate.liquidityUsd,
        fallbackMarketCapUsd = candidate.marketCapUsd,
        fallbackBuysCount = candidate.buysCount,
        fallbackSellsCount = candidate.sellsCount,
        fallbackPriceChange1mPct = null,
        fallbackVolumeUsd = candidate.volumeUsd
      )
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      recordGmgnSkipped(candidate, "GMGN Analyst error • ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}")
      return false
    }

    return processAnalystOutcome(candidate, config, outcome)
  }

  /**
   * Analyzes up to 8 Scout trending candidates in **1** GMGN `mutil_window_token_info` request
   * alongside **1** Solana RPC `getMultipleAccounts` batch call.
   * Returns `true` if GMGN returned HTTP 429 so the worker holds backoff.
   */
  private suspend fun beginGmgnScoutBatch(candidates: List<NewPairSignal>, config: AgentConfig): Boolean {
    val readyCandidates = ArrayList<NewPairSignal>(candidates.size)
    for (candidate in candidates) {
      if (validateCandidateReadyForAnalyst(candidate, config)) {
        readyCandidates += candidate
      }
    }
    if (readyCandidates.isEmpty()) return false
    if (readyCandidates.size == 1) {
      return beginGmgnCandidate(readyCandidates.first(), config)
    }

    val outcomesByMint = try {
      fastRestAnalyst.analyzeTokensBatch(
        readyCandidates.map { candidate ->
          FastRestAnalystClient.BatchTokenRequest(
            mint = candidate.contractAddress,
            fallbackSymbol = candidate.symbol,
            fallbackPool = candidate.pool,
            poolAddressHint = candidate.poolAddressHint,
            fallbackPriceUsd = candidate.priceUsd,
            fallbackLiquidityUsd = candidate.liquidityUsd,
            fallbackMarketCapUsd = candidate.marketCapUsd,
            fallbackBuysCount = candidate.buysCount,
            fallbackSellsCount = candidate.sellsCount,
            fallbackVolumeUsd = candidate.volumeUsd
          )
        }
      )
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      for (candidate in readyCandidates) {
        recordGmgnSkipped(candidate, "GMGN Batch Analyst error • ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}")
      }
      return false
    }

    var anyHit429 = false
    for (candidate in readyCandidates) {
      val outcome = outcomesByMint[candidate.contractAddress.trim().lowercase(Locale.US)]
      if (outcome == null) {
        recordGmgnSkipped(candidate, "GMGN batch result missing for token")
        continue
      }
      if (processAnalystOutcome(candidate, _currentConfig.value, outcome)) {
        anyHit429 = true
      }
    }
    return anyHit429
  }

  private suspend fun processAnalystOutcome(
    candidate: NewPairSignal,
    config: AgentConfig,
    outcome: SnapshotOutcome
  ): Boolean {
    val hit429 = outcome.endpointStatuses.any { it.httpStatus == 429 }
    if (hit429) {
      recordGmgnSkipped(candidate, "GMGN HTTP 429 rate limit • worker paused 12s")
      return true
    }

    if (outcome.isEmpty200) {
      recordGmgnSkipped(candidate, "GMGN: 200 EMPTY (data token kosong / belum terindeks)")
      return false
    }

    val infoReady = outcome.endpointStatuses.any { it.key == "info" && it.hasData }
    val securityReady = outcome.endpointStatuses.any { it.key == "security" && it.hasData }
    if (!infoReady && !securityReady) {
      val statusSummary = outcome.endpointStatuses.joinToString(" • ") { it.statusText }
      recordGmgnSkipped(candidate, "GMGN incomplete ($statusSummary)")
      return false
    }
    outcome.result.pool.let { poolMeta ->
      if (poolMeta.dexName.contains("pumpswap", ignoreCase = true) ||
        poolMeta.dexName.contains("pump-amm", ignoreCase = true) ||
        poolMeta.dexName.contains("pump_amm", ignoreCase = true)
      ) {
        onChainRiskClient.seedPumpSwapPoolAddress(candidate.contractAddress, poolMeta.poolAddress)
      }
    }

    val persistedTicks = repository.getMarketTicks(candidate.contractAddress).map {
      MarketTick(
        timestampMillis = it.timestampMillis,
        price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
        liquidityUsd = it.liquidityUsd,
        buyVolumeUsd = it.buyVolumeUsd,
        sellVolumeUsd = it.sellVolumeUsd,
        buyCount = it.buyCount,
        sellCount = it.sellCount,
        source = it.source
      )
    }
    val mapped = GmgnSignalMapper.mapOutcome(
      mint = candidate.contractAddress,
      fallbackSymbol = candidate.symbol,
      fallbackPool = candidate.pool,
      outcome = outcome,
      config = config,
      persistedTicks = persistedTicks,
      securityJson = outcome.rawPayloadJson,
      infoJson = outcome.rawPayloadJson
    )
    evaluateMappedCandidate(candidate, config, mapped)
    repository.addLog(
      AgentType.ANALYST,
      if (mapped.snapshotComplete) LogLevel.INFO else LogLevel.WARN,
      "GMGN ANALYST • ${mapped.market.symbol} • ${mapped.elapsedMs}ms • ${mapped.signalAction} • 1m ${mapped.priceChange1mPct?.let { formatSignedPct(it) } ?: "N/A"} • EV ${formatSignedPct(mapped.expectedEvPct)} • Risk ${mapped.compositeRiskScore.toInt()}",
      candidate.contractAddress
    )
    return false
  }

  private suspend fun recordGmgnSkipped(candidate: NewPairSignal, reason: String) {
    val skipped = AnalystAuditRecord(
      mint = candidate.contractAddress,
      symbol = candidate.symbol,
      pool = candidate.pool,
      decision = AnalystDecision.SKIPPED,
      riskLevel = "Unavailable",
      riskScore = null,
      top10HoldersPct = null,
      devHoldingPct = null,
      insiderPct = null,
      liquidityUsd = null,
      marketCapUsd = null,
      reasons = listOf(reason),
      signalAction = "SKIP",
      snapshotStatusLabel = if (reason.contains("200 EMPTY", ignoreCase = true)) "200_EMPTY" else "SKIPPED"
    )
    synchronized(analystAuditsLock) {
      _analystAudits.value = (listOf(skipped) + _analystAudits.value.filterNot { it.mint == skipped.mint }).take(50)
    }
    repository.saveAnalystAudit(skipped)
    latestGmgnSummaryText = "${candidate.symbol} • SKIP • ${if (reason.contains("200 EMPTY", ignoreCase = true)) "200 EMPTY" else "Snapshot unavailable"}"
    refreshSnapshotStatusBanner()
    repository.addLog(AgentType.ANALYST, LogLevel.WARN, "SKIP ${candidate.symbol} • $reason", candidate.contractAddress)
  }

  private suspend fun evaluateMappedCandidate(
    candidate: NewPairSignal,
    config: AgentConfig,
    mapped: GmgnMappedEvaluation
  ) {
    val market = mapped.market
    val rug = mapped.security
    val features = mapped.marketFeatures
    if (market.priceUsd > 0.0 || market.liquidityUsd > 0.0) {
      repository.recordMarketTick(com.example.data.local.MarketTickEntity(
        mint = candidate.contractAddress,
        priceUsd = market.priceUsd.takeIf { it > 0.0 },
        marketCapUsd = market.marketCapUsd,
        liquidityUsd = market.liquidityUsd,
        buyVolumeUsd = market.volume24hUsd,
        buyCount = market.buysCount,
        sellCount = market.sellsCount
      ))
    }

    val riskLevel = rug?.riskLevel ?: if (!mapped.snapshotComplete) "Incomplete" else "Checking"
    val decision = mapped.decision
    val reasons = mapped.reasons

    val resolvedTotalSupply = market.totalSupply
      ?: if (market.marketCapUsd > 0.0 && market.priceUsd > 0.0) {
        market.marketCapUsd / market.priceUsd
      } else null
    riskMintPool.cacheTotalSupply(candidate.contractAddress, resolvedTotalSupply)

    val auditSource = rug?.source ?: "GMGN"
    val analysisSourceLabel = "GMGN"

    val audit = AnalystAuditRecord(
      mint = candidate.contractAddress,
      symbol = market.symbol,
      pool = market.pool,
      decision = decision,
      riskLevel = riskLevel,
      riskScore = mapped.compositeRiskScore,
      top10HoldersPct = rug?.top10HoldersPct,
      devHoldingPct = rug?.devHoldingPct,
      insiderPct = rug?.insiderPct,
      liquidityUsd = market.liquidityUsd,
      marketCapUsd = market.marketCapUsd,
      reasons = reasons.ifEmpty { listOf("Audit passed • BUY signal active") },
      tokenName = market.tokenName ?: rug?.name?.takeIf { it.isNotBlank() },
      imageUrl = market.imageUrl,
      predictionId = null,
      momentumPct = mapped.priceChange1mPct ?: mapped.marketMomentumPct ?: features.momentumPct.takeIf { features.regime != MarketRegime.INSUFFICIENT_DATA },
      volatilityPct = features.volatilityPct,
      liquidityChangePct = features.liquidityChangePct,
      marketRegime = features.regime.name,
      probabilityProfit = null,
      probabilityLoss = null,
      expectedNetReturnPct = mapped.expectedEvPct,
      quantConfidence = null,
      orderFlowAvailable = features.orderFlowAvailable || (market.buysCount + market.sellsCount) > 0,
      signalAction = mapped.signalAction,
      completedModules = mapped.completedModules,
      totalModules = mapped.totalModules,
      snapshotElapsedMs = mapped.elapsedMs,
      snapshotStatusLabel = mapped.snapshotStatusLabel,
      completedModuleNames = mapped.completedModuleNames,
      sniperCount = rug?.sniperCount ?: 0,
      bundlerCount = rug?.bundlerCount ?: 0,
      insiderCount = rug?.insiderCount ?: 0,
      smartMoneyHolderCount = rug?.smartMoneyHolderCount ?: 0,
      bundlerPct = rug?.bundlerPct,
      isLpBurned = rug?.isLpBurned,
      rugRatioPct = rug?.rugRatioPct,
      priceChange1mPct = mapped.priceChange1mPct,
      topTradersCount = mapped.topTradersCount,
      topTradersNetPnlUsd = mapped.topTradersNetPnlUsd,
      profitableTradersCount = mapped.profitableTradersCount,
      smartMoneyTradersCount = mapped.smartMoneyTradersCount,
      gmgnSignalCount = mapped.gmgnSignalCount,
      totalSupply = resolvedTotalSupply,
      analysisSource = analysisSourceLabel
    )
    synchronized(analystAuditsLock) {
      _analystAudits.value = (listOf(audit) + _analystAudits.value.filterNot { it.mint == audit.mint }).take(50)
    }
    latestGmgnSummaryText = "${audit.symbol} • ${mapped.signalAction} • EV ${formatSignedPct(mapped.expectedEvPct)} • Risk ${mapped.compositeRiskScore.toInt()} ($auditSource)"
    refreshSnapshotStatusBanner()

    when (decision) {
      AnalystDecision.PASS -> {
        val quantAudit = recordInitialEntryQuant(audit, if (config.isLiveMode) "LIVE" else "PAPER")
        synchronized(analystAuditsLock) {
          _analystAudits.value = (listOf(quantAudit) + _analystAudits.value.filterNot { it.mint == quantAudit.mint }).take(50)
        }
        repository.saveAnalystAudit(quantAudit)
        repository.addLog(AgentType.ANALYST, LogLevel.PASS,
          "BUY • LOLOS ${quantAudit.symbol} • $auditSource ${quantAudit.riskLevel} (Risk ${mapped.compositeRiskScore.toInt()}, EV ${formatSignedPct(mapped.expectedEvPct)}) • Top10 ${quantAudit.top10HoldersPct?.let { "${formatPct(it)}%" } ?: "N/A"} • Liq ${formatCompact(market.liquidityUsd)} • MC ${formatCompact(market.marketCapUsd)} • QUANT P(win) ${String.format(Locale.US, "%.1f", (quantAudit.probabilityProfit ?: 0.0) * 100)}%",
          quantAudit.mint)
        triggerSniper(quantAudit, quantAudit.pool, config)
      }
      AnalystDecision.REJECTED -> {
        repository.saveAnalystAudit(audit)
        repository.addLog(AgentType.ANALYST, LogLevel.WARN,
          "SKIP • DITOLAK ${audit.symbol} (Risk ${mapped.compositeRiskScore.toInt()}, EV ${formatSignedPct(mapped.expectedEvPct)}): ${reasons.joinToString(" • ")}", audit.mint)
      }
      AnalystDecision.PENDING -> {
        repository.saveAnalystAudit(audit)
        repository.addLog(AgentType.ANALYST, LogLevel.INFO,
          "SKIP • PENDING ${audit.symbol}: ${reasons.joinToString(" • ")}", audit.mint)
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "MANUAL REVIEW REQUIRED • ${audit.symbol} • $auditSource snapshot incomplete or security warning; automatic entry blocked",
          audit.mint
        )
      }
      AnalystDecision.SKIPPED -> {
        repository.saveAnalystAudit(audit)
        repository.addLog(AgentType.ANALYST, LogLevel.WARN,
          "SKIP ${audit.symbol}: ${reasons.joinToString(" • ")}", audit.mint)
      }
    }
  }

  private suspend fun recordInitialEntryQuant(
    audit: AnalystAuditRecord,
    mode: String
  ): AnalystAuditRecord {
    val prior = repository.getRecentPredictions(500).filter {
      it.outcomeNetReturnPct != null && it.mode == mode
    }
    val returns = prior.mapNotNull { it.outcomeNetReturnPct?.takeIf { value -> value.isFinite() } }
    val wins = returns.filter { it > 0.05 }
    val losses = returns.filter { it < -0.05 }
    val other = returns.size - wins.size - losses.size
    val base = ProbabilityEngine.estimate(
      wins = wins.size,
      losses = losses.size,
      other = other,
      averageWinPct = wins.map { it }.average().takeIf { it.isFinite() } ?: 0.0,
      averageLossPct = losses.map { kotlin.math.abs(it) }.average().takeIf { it.isFinite() } ?: 0.0,
      // Outcomes already include recorded/estimated execution costs.
      roundTripCostPct = 0.0
    )
    val regime = runCatching { MarketRegime.valueOf(audit.marketRegime ?: "") }
      .getOrDefault(MarketRegime.INSUFFICIENT_DATA)
    val probability = ProbabilityEngine.estimateConditioned(
      base = base,
      resolved = prior,
      mint = audit.mint,
      regime = regime,
      momentumPct = audit.momentumPct ?: 0.0,
      volatilityPct = audit.volatilityPct ?: 0.0,
      liquidityChangePct = audit.liquidityChangePct ?: 0.0
    )
    val predictionId = java.util.UUID.randomUUID().toString()
    repository.recordPrediction(TradePredictionEntity(
      predictionId = predictionId,
      mint = audit.mint,
      mode = mode,
      marketRegime = regime.name,
      momentumPct = audit.momentumPct ?: 0.0,
      volatilityPct = audit.volatilityPct ?: 0.0,
      liquidityChangePct = audit.liquidityChangePct ?: 0.0,
      probabilityProfit = probability.probabilityProfit,
      probabilityLoss = probability.probabilityLoss,
      probabilityOther = probability.probabilityOther,
      confidence = probability.confidence,
      expectedNetReturnPct = audit.expectedNetReturnPct ?: 0.0
    ))
    repository.addLog(AgentType.ANALYST, LogLevel.INFO,
      "INITIAL QUANT • ${audit.symbol} • P(win) ${String.format(Locale.US, "%.1f", probability.probabilityProfit * 100)}% • ${audit.analysisSource} EV ${audit.expectedNetReturnPct?.let { formatSignedPct(it) } ?: "N/A"} • ${if (probability.modelApplied) "3-CLASS MODEL" else "BAYESIAN BASELINE"} • evidence ${if (probability.evidenceSufficient) "VALIDATED" else "INSUFFICIENT"} • holdout Brier ${probability.calibrationBrierScore?.let { String.format(Locale.US, "%.3f", it) } ?: "N/A"} • sample support ${String.format(Locale.US, "%.1f", probability.confidence * 100)}% • resolved samples ${returns.size}",
      audit.mint)
    _marketIntelligence.value = _marketIntelligence.value.copy(
      resolvedSampleCount = returns.size,
      calibrationBrierScore = probability.calibrationBrierScore ?: _marketIntelligence.value.calibrationBrierScore
    )
    return audit.copy(
      predictionId = predictionId,
      isReentryQuant = false,
      probabilityProfit = probability.probabilityProfit,
      probabilityLoss = probability.probabilityLoss,
      expectedNetReturnPct = audit.expectedNetReturnPct,
      quantConfidence = probability.confidence
    )
  }

  private data class LiveEntryAllocation(
    val apiKey: String,
    val walletAddress: String,
    val entrySizeSol: Double,
    val reservedSol: Double,
    val slippagePct: Double,
    val priorityFeeSol: Double
  )

  private suspend fun triggerSniper(
    report: AnalystAuditRecord,
    pool: String,
    config: AgentConfig,
    marketRefresh: Deferred<JupiterRiskMarketData?>? = null,
    reentryAnchorMarketCapUsd: Double? = null,
    reentryAnchorLiquidityUsd: Double? = null
  ) {
    val mintMutex = mintEntryMutexes.computeIfAbsent(report.mint.trim().lowercase(Locale.US)) { Mutex() }
    mintMutex.withLock {
      triggerSniperLocked(
        initialReport = report,
        pool = pool,
        inputConfig = config,
        marketRefresh = marketRefresh,
        reentryAnchorMarketCapUsd = reentryAnchorMarketCapUsd,
        reentryAnchorLiquidityUsd = reentryAnchorLiquidityUsd
      )
    }
  }

  private suspend fun triggerSniperLocked(
    initialReport: AnalystAuditRecord,
    pool: String,
    inputConfig: AgentConfig,
    marketRefresh: Deferred<JupiterRiskMarketData?>? = null,
    rotationSpendCapSol: Double? = null,
    allowAutomaticRotation: Boolean = true,
    rotationCapacityReleased: Boolean = false,
    reentryAnchorMarketCapUsd: Double? = null,
    reentryAnchorLiquidityUsd: Double? = null
  ) {
    if (stoppingInProgress || !inputConfig.engineEnabled) return
    if (!inputConfig.canOpenPosition(initialReport.isReentryQuant) ||
      !_currentConfig.value.canOpenPosition(initialReport.isReentryQuant)) {
      val reason = if (!inputConfig.sniperAutoEnabled || !_currentConfig.value.sniperAutoEnabled) "Sniper Auto is OFF" else "Scout or Analyst Auto is OFF"
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "BUY BLOCKED • ${initialReport.symbol} • $reason; open positions remain under RISK", initialReport.mint)
      return
    }
    val mode = if (inputConfig.isLiveMode) "LIVE" else "PAPER"
    val isPaper = !inputConfig.isLiveMode
    if (isMintBlockedFromEntry(initialReport.mint, isPaper)) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "BUY BLOCKED • ${initialReport.symbol} • mint permanently locked after STOP_LOSS / MAX_DRAWDOWN / LIQUIDITY_COLLAPSE / PANIC_SELL / BOT_STOP",
        initialReport.mint)
      return
    }
    var report = refreshReentryMarketIfReady(
      report = initialReport,
      marketRefresh = marketRefresh,
      mode = mode,
      effectiveConfig = _currentConfig.value,
      anchorMarketCapUsd = reentryAnchorMarketCapUsd,
      anchorLiquidityUsd = reentryAnchorLiquidityUsd
    ) ?: return
    if (initialReport.isReentryQuant &&
      (report.expectedNetReturnPct ?: 0.0) < 0.0) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "RE-ENTRY SKIPPED • Net EV is negative ${String.format(Locale.US, "%.2f", report.expectedNetReturnPct)}%",
        report.mint)
      return
    }
    val config = inputConfig
    val active = repository.getActivePositionsOnce(isPaper = isPaper)
    val balanceForCapacity = repository.getWalletOnce(isPaper = isPaper).solBalance.coerceAtLeast(0.0)
    val effectiveMaxPositions = calculateMaxConcurrentPositions(balanceForCapacity, config)
    if (!rotationCapacityReleased &&
      (effectiveMaxPositions <= 0 || active.size >= effectiveMaxPositions)) {
      if (active.isNotEmpty() && !report.isReentryQuant) {
        if (allowAutomaticRotation && config.automaticCapitalRotationEnabled &&
          executeAutomaticCapitalRotation(report, active, config, marketRefresh)) return
        if (effectiveMaxPositions > 0) logCapitalOpportunityAtCapacity(report, active)
      }
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "Skipped ${report.symbol}: active positions ${active.size}/${effectiveMaxPositions} (balance-aware capacity; ceiling ${config.maxConcurrentPositions})", report.mint)
      return
    }

    val sameMintActive = active.filter { it.contractAddress.equals(report.mint, ignoreCase = true) }
    if (sameMintActive.isNotEmpty()) {
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "SEQUENTIAL ENTRY WAIT • ${report.symbol} • previous entry is still open", report.mint)
      return
    }

    val mintLimit = config.maxEntriesPerMint.coerceIn(1, 20)
    val completedEntries = repository.countAllEntriesForMint(report.mint, isPaper)
    if (completedEntries >= mintLimit) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "SEQUENCE COMPLETE • ${report.symbol} • max entries reached ($completedEntries/$mintLimit)", report.mint)
      return
    }
    if (isMintBlockedFromEntry(report.mint, isPaper)) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "SEQUENCE HALTED • ${report.symbol} • previous terminal exit (STOP_LOSS / MAX_DRAWDOWN / LIQUIDITY_COLLAPSE / PANIC_SELL / BOT_STOP)", report.mint)
      return
    }
    var recoveryApproved = false
    if (completedEntries > 0) {
      val previous = repository.getLatestEntryForMint(report.mint, isPaper)
      if (previous == null || previous.status != "CLOSED") {
        repository.addLog(AgentType.SNIPER, LogLevel.INFO,
          "SEQUENTIAL ENTRY WAIT • ${report.symbol} • previous entry is not fully closed", report.mint)
        return
      }
      if (previous.pnlSol <= 0.0) {
        val recovery = SequentialEntryRecoveryPolicy.evaluate(
          closeReason = previous.closeReason,
          marketRegime = report.marketRegime,
          momentumPct = report.momentumPct,
          volatilityPct = report.volatilityPct,
          liquidityChangePct = report.liquidityChangePct,
          probabilityProfit = report.probabilityProfit,
          probabilityLoss = report.probabilityLoss,
          netEvPct = report.expectedNetReturnPct
        )
        if (!recovery.allowed) {
          repository.addLog(AgentType.SNIPER, LogLevel.INFO,
            "SEQUENTIAL ENTRY RECOVERY WAIT • ${report.symbol} • ${recovery.reason}", report.mint)
          return
        }
        recoveryApproved = true
      }
    }

    if (!initialReport.isReentryQuant) {
      val (verifiedReport, proceed) = verifyFirstEntryWithJupiter(report, config)
      if (!proceed) return
      report = verifiedReport
    }
    val effectiveConfig = config.copy(solPriceUsd = _currentConfig.value.solPriceUsd)

    val invalidReason = validateEntryMarketData(report, effectiveConfig)
    if (invalidReason != null) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "BUY BLOCKED • ${report.symbol} • invalid market/config data: $invalidReason", report.mint)
      return
    }
    if (!effectiveConfig.matchesAllowedPool(report.pool)) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "BUY BLOCKED • ${report.symbol} • Pool ${report.pool} excluded by filter (${effectiveConfig.allowedPoolsSummary()})", report.mint)
      return
    }

    val currentMintExposure = active
      .filter { it.contractAddress.equals(report.mint, ignoreCase = true) }
      .sumOf { it.principalSol }
    // The configured value is a hard ceiling. The effective per-mint exposure
    // is dynamically reduced to the largest pool-supported amount under Max Price Impact.
    val exposureCeiling = effectiveConfig.maxExposurePerMintSol.coerceIn(0.001, 100.0)
    val exposureLimit = minOf(
      exposureCeiling,
      capEntryByMaxPriceImpact(report, exposureCeiling, effectiveConfig)
    )
    val remainingMintExposure = (exposureLimit - currentMintExposure).coerceAtLeast(0.0)
    repository.addLog(
      AgentType.SNIPER, LogLevel.INFO,
      "DYNAMIC EXPOSURE • ceiling ${String.format(Locale.US, "%.3f", exposureCeiling)} SOL • pool capacity ${String.format(Locale.US, "%.3f", exposureLimit)} SOL • used ${String.format(Locale.US, "%.3f", currentMintExposure)} SOL • available ${String.format(Locale.US, "%.3f", remainingMintExposure)} SOL",
      report.mint
    )
    if (remainingMintExposure < 0.001) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "BUY BLOCKED • " + report.symbol + " max exposure reached (" + String.format(Locale.US, "%.3f", currentMintExposure) + "/" + String.format(Locale.US, "%.3f", exposureLimit) + " SOL)", report.mint)
      return
    }

    if (!config.isLiveMode) {
      val walletBalanceSol = repository.getWalletOnce(isPaper = true).solBalance.coerceAtLeast(0.0)
      val spendableAfterReserve = (walletBalanceSol - config.walletReserveSol.coerceAtLeast(0.0)).coerceAtLeast(0.0)
      // Preserve the wallet reserve in Paper just as in Live mode.
      val totalOpenPositionsValueSol = active.sumOf { it.currentValueSol.coerceAtLeast(0.0) }
      val portfolioEquitySol = walletBalanceSol + totalOpenPositionsValueSol
      val remainingPortfolioRiskSol = remainingPortfolioRiskBudgetSol(active, portfolioEquitySol, effectiveMaxPositions, config)
      val calculatedSize = calculateEntrySize(
        report, config, portfolioEquitySol, spendableAfterReserve,
        remainingPortfolioRiskSol = remainingPortfolioRiskSol, isLive = false
      ) ?: return
      if (stoppingInProgress || !_currentConfig.value.engineEnabled || isMintBlockedFromEntry(report.mint, isPaper)) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "PAPER BUY CANCELLED • engine stopping or mint terminal lock active", report.mint)
        return
      }
      var entrySizeSol = minOf(
        calculatedSize, remainingMintExposure,
        rotationSpendCapSol ?: Double.POSITIVE_INFINITY
      )
      if (entrySizeSol < 0.001) return
      var executionQuote = AdaptiveExecutionPolicy.quote(
        configuredSlippagePct = config.slippagePct,
        configuredPriorityFeeSol = config.priorityFeeSol,
        orderSizeSol = entrySizeSol,
        liquidityUsd = report.liquidityUsd,
        volatilityPct = report.volatilityPct ?: 0.0,
        urgency = 0.35,
        networkCongestion = networkCongestionEstimate(),
        walletBalanceSol = walletBalanceSol
      )
      if (rotationSpendCapSol != null) {
        val rotationMaxAffordable = ((rotationSpendCapSol - executionQuote.feeBudgetSol) / 1.01).coerceAtLeast(0.0)
        entrySizeSol = minOf(entrySizeSol, rotationMaxAffordable)
        if (entrySizeSol < 0.001) return
        executionQuote = AdaptiveExecutionPolicy.quote(
          configuredSlippagePct = config.slippagePct,
          configuredPriorityFeeSol = config.priorityFeeSol,
          orderSizeSol = entrySizeSol,
          liquidityUsd = report.liquidityUsd,
          volatilityPct = report.volatilityPct ?: 0.0,
          urgency = 0.35,
          networkCongestion = networkCongestionEstimate(),
          walletBalanceSol = walletBalanceSol
        )
      }
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "DYNAMIC EXECUTION • risk ${String.format(Locale.US, "%.1f", executionQuote.executionRiskScorePct)}% • slippage ${String.format(Locale.US, "%.1f", executionQuote.slippagePct)}% • priority ${String.format(Locale.US, "%.6f", executionQuote.priorityFeeSol)} SOL • est. RT cost ${String.format(Locale.US, "%.2f", executionQuote.estimatedRoundTripCostPct)}%",
        report.mint)
      if (config.autoSizingEnabled) {
        val fixedPaperFee = executionQuote.feeBudgetSol
        val maxAffordablePaper = ((spendableAfterReserve - fixedPaperFee) / 1.01).coerceAtLeast(0.0)
        entrySizeSol = minOf(entrySizeSol, maxAffordablePaper)
        if (entrySizeSol < 0.001) {
          repository.addLog(AgentType.SNIPER, LogLevel.WARN,
            "BUY BLOCKED • wallet cannot cover 0.001 SOL min entry + estimated BUY fee", report.mint)
          return
        }
      }
      val executionConfig = effectiveConfig.copy(priorityFeeSol = executionQuote.priorityFeeSol)
      if (!passesFeeBurdenCheck(report, entrySizeSol, executionQuote, executionConfig)) return
      val buyFeeEstimateSol = estimatedSideFeeSol(executionConfig, entrySizeSol)
      if (entrySizeSol + buyFeeEstimateSol > spendableAfterReserve ||
        (rotationSpendCapSol != null && entrySizeSol + buyFeeEstimateSol > rotationSpendCapSol)) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "BUY BLOCKED • wallet cannot cover entry + estimated BUY fee", report.mint)
        return
      }
      val entryCostSol = entrySizeSol + buyFeeEstimateSol
      val rawEntryMc = report.marketCapUsd ?: return
      val buyMarket = repository.getMarketTicks(report.mint, 1).lastOrNull()
      val entrySupply = resolveTotalSupply(report.mint, report.totalSupply, rawEntryMc, buyMarket?.priceUsd)
      val buyImpactPct = (estimatePriceImpactPct(report.liquidityUsd, entrySizeSol, effectiveConfig) ?: 0.0).coerceIn(0.0, 25.0)
      val entryMc = rawEntryMc * (1.0 + buyImpactPct / 100.0)
      val openResult = repository.openPosition(
        contractAddress = report.mint, symbol = report.symbol, pool = pool,
        entryMarketCapUsd = entryMc, investedSol = entryCostSol, isPaper = true,
        solPriceUsd = effectiveConfig.solPriceUsd, tokenName = report.tokenName, tokenImageUrl = report.imageUrl,
        maxEntriesPerMint = effectiveConfig.maxEntriesPerMint,
        maxExposurePerMintSol = exposureLimit,
        recoveryApproved = recoveryApproved,
        principalSol = entrySizeSol,
        predictionId = report.predictionId,
        totalSupply = entrySupply
      )
      if (openResult.isSuccess) {
        val opened = openResult.getOrNull()!!
        positionPriceActivityById[opened.id] = PositionPriceActivity(entryMc, System.currentTimeMillis())
        riskMintPool.enrollActivePosition(
          opened.contractAddress,
          entrySupply,
          baselineMarketCapUsd = entryMc,
          supplyFromChain = riskMintPool.hasOnChainTotalSupply(opened.contractAddress)
        )
        report.liquidityUsd?.let { riskMintPool.seedEntryLiquidityBaseline(opened.contractAddress, it) }
        onChainRiskClient.seedSolPriceUsd(effectiveConfig.solPriceUsd)
        onChainRiskClient.seedTotalSupply(opened.contractAddress, entrySupply)
        onChainRiskClient.syncRealtimeWatchMints(riskMintPool.currentBatchMints())
        repository.initializePositionHarvest(opened.id, 1.0) // Paper uses one synthetic whole-position unit; percentages remain exact.
        repository.attachPredictionToPosition(report.predictionId, opened.id)
        repository.recordExecution(TradeExecutionEntity(
          positionId = opened.id, contractAddress = report.mint, symbol = report.symbol,
          side = "BUY", mode = "PAPER", pool = pool, status = "SIMULATED",
          requestedAmountSol = entrySizeSol, walletDeltaSol = -entryCostSol,
          networkFeeSol = buyFeeEstimateSol, requestedSlippagePct = executionQuote.slippagePct,
          requestedPriorityFeeSol = executionQuote.priorityFeeSol,
          estimatedPriceImpactPct = buyImpactPct,
          liquiditySnapshotUsd = report.liquidityUsd,
          notes = "Paper execution; simulated AMM entry impact ${String.format(Locale.US, "%.2f", buyImpactPct)}%."
        ))
        val poolSnapshot = riskMintPool.lastSnapshot(report.mint)
        recordLifecycleSnapshot(
          positionId = opened.id, mint = report.mint, symbol = report.symbol, pool = pool,
          mode = "PAPER", eventType = "BUY", executionPriceSolPerToken = null,
          tokenAmountDelta = null, walletDeltaSol = -entryCostSol, networkFeeSol = buyFeeEstimateSol,
          netPnlSol = null, marketPriceUsd = buyMarket?.priceUsd ?: poolSnapshot?.priceUsd, marketCapUsd = entryMc,
          liquidityUsd = report.liquidityUsd, momentumPct = report.momentumPct,
          volatilityPct = report.volatilityPct, liquidityChangePct = report.liquidityChangePct,
          probabilityProfit = report.probabilityProfit, expectedNetReturnPct = report.expectedNetReturnPct,
          predictionId = report.predictionId, transactionSignature = null,
          marketTimestampMillis = buyMarket?.timestampMillis ?: report.checkedAtMillis,
          blockId = poolSnapshot?.blockId,
          marketContextSource = if (report.isReentryQuant) "PublicNode RPC / SELL anchor" else "${report.analysisSource} initial snapshot"
        )
        repository.addLog(
        AgentType.SNIPER, LogLevel.EXEC,
        "PAPER BUY ${report.symbol} • ${String.format(Locale.US, "%.3f", entrySizeSol)} SOL + est. fee ${String.format(Locale.US, "%.4f", buyFeeEstimateSol)} SOL @ MC ${formatCompact(entryMc)} • pool ${riskMintPool.activeSize()}/${SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH}",
        report.mint)
      } else repository.addLog(
        AgentType.SNIPER, LogLevel.WARN,
        "PAPER BUY blocked for ${report.symbol}: ${openResult.exceptionOrNull()?.message}", report.mint
      )
      return
    }

    // Serialize only the balance-read + allocation step. Once reserved, other Sniper
    // workers can proceed without waiting for this BUY to finish.
    val allocation = liveEntryReservationMutex.withLock {
      val apiKey = walletStore.apiKey()
      val walletAddress = walletStore.publicAddress()
      if (apiKey.isNullOrBlank() || walletAddress.isNullOrBlank()) {
        repository.addLog(AgentType.SNIPER, LogLevel.ERROR,
          "LIVE BUY BLOCKED • Lightning wallet is not connected", report.mint)
        return@withLock null
      }
      // Read the shared Wallet tab balance. Wallet is the single balance source;
      // the reservation lock prevents parallel Sniper entries from allocating the same SOL.
      val walletBalanceSol = repository.getWalletOnce(isPaper = false).solBalance.coerceAtLeast(0.0)
      if (walletBalanceSol <= 0.0) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "LIVE BUY BLOCKED • Wallet balance is empty or not refreshed yet", report.mint)
        return@withLock null
      }
      val reserveSol = config.walletReserveSol.coerceAtLeast(0.0)
      // Size first against balance available after wallet reserve and other pending orders.
      val spendableBeforeFees = (walletBalanceSol - reserveSol - reservedLiveEntrySol).coerceAtLeast(0.0)
      if (spendableBeforeFees < 0.001) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "BUY BLOCKED • wallet ${String.format(Locale.US, "%.4f", walletBalanceSol)} SOL; reserve + pending entries leave < 0.001 SOL available",
          report.mint)
        return@withLock null
      }
      val totalOpenPositionsValueSol = active.sumOf { it.currentValueSol.coerceAtLeast(0.0) }
      val portfolioEquitySol = walletBalanceSol + totalOpenPositionsValueSol
      val remainingPortfolioRiskSol = remainingPortfolioRiskBudgetSol(active, portfolioEquitySol, effectiveMaxPositions, config)
      val calculatedSize = calculateEntrySize(
        report, config, portfolioEquitySol, spendableBeforeFees,
        remainingPortfolioRiskSol = remainingPortfolioRiskSol, isLive = true
      ) ?: return@withLock null
      var entrySizeSol = minOf(
        calculatedSize, remainingMintExposure,
        rotationSpendCapSol ?: Double.POSITIVE_INFINITY
      )
      if (entrySizeSol < 0.001) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "BUY BLOCKED • remaining coin exposure is below 0.001 SOL", report.mint)
        return@withLock null
      }
      val executionQuote = AdaptiveExecutionPolicy.quote(
        configuredSlippagePct = config.slippagePct,
        configuredPriorityFeeSol = config.priorityFeeSol,
        orderSizeSol = entrySizeSol,
        liquidityUsd = report.liquidityUsd,
        volatilityPct = report.volatilityPct ?: 0.0,
        urgency = 0.35,
        networkCongestion = networkCongestionEstimate(),
        walletBalanceSol = walletBalanceSol
      )
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "DYNAMIC EXECUTION • risk ${String.format(Locale.US, "%.1f", executionQuote.executionRiskScorePct)}% • slippage ${String.format(Locale.US, "%.1f", executionQuote.slippagePct)}% • priority ${String.format(Locale.US, "%.6f", executionQuote.priorityFeeSol)} SOL • est. RT cost ${String.format(Locale.US, "%.2f", executionQuote.estimatedRoundTripCostPct)}%",
        report.mint)
      if (config.autoSizingEnabled) {
        val maxAffordableLive = ((spendableBeforeFees - (executionQuote.priorityFeeSol + 0.002)) / 1.01).coerceAtLeast(0.0)
        entrySizeSol = minOf(entrySizeSol, maxAffordableLive)
        if (entrySizeSol < 0.001) {
          repository.addLog(AgentType.SNIPER, LogLevel.WARN,
            "BUY BLOCKED • wallet cannot cover 0.001 SOL min entry + execution fee buffer after reserve", report.mint)
          return@withLock null
        }
      }
      if (rotationSpendCapSol != null) {
        val rotationMaxAffordable = ((rotationSpendCapSol - executionQuote.priorityFeeSol - 0.002) / 1.01).coerceAtLeast(0.0)
        entrySizeSol = minOf(entrySizeSol, rotationMaxAffordable)
        if (entrySizeSol < 0.001) {
          repository.addLog(AgentType.SNIPER, LogLevel.WARN,
            "ROTATION BUY BLOCKED • confirmed SELL proceeds cannot cover BUY principal + execution fees", report.mint)
          return@withLock null
        }
      }
      val executionConfig = config.copy(priorityFeeSol = executionQuote.priorityFeeSol)
      if (!passesFeeBurdenCheck(report, entrySizeSol, executionQuote, executionConfig)) return@withLock null
      val feeBufferSol = executionQuote.priorityFeeSol + 0.002 + entrySizeSol * 0.01
      val availableEntryBudget = minOf(spendableBeforeFees, rotationSpendCapSol ?: spendableBeforeFees)
      if (entrySizeSol + feeBufferSol > availableEntryBudget) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "BUY BLOCKED • wallet cannot cover entry + execution fee buffer after reserve", report.mint)
        return@withLock null
      }
      // Reserve the order AND its fee buffer before releasing the lock.
      val reservedSol = entrySizeSol + feeBufferSol
      reservedLiveEntrySol += reservedSol
      LiveEntryAllocation(apiKey, walletAddress, entrySizeSol, reservedSol, executionQuote.slippagePct, executionQuote.priorityFeeSol)
    } ?: return

    var releaseReservation = true
    try {
      val submissionStartedAt = System.currentTimeMillis()
      if (stoppingInProgress || !_currentConfig.value.engineEnabled || isMintBlockedFromEntry(report.mint, isPaper = false)) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "LIVE BUY CANCELLED • engine stopping or mint terminal lock active before execution", report.mint)
        return
      }
      val result = lightningClient.trade(
        allocation.apiKey, "buy", report.mint, allocation.entrySizeSol, true,
        allocation.slippagePct, allocation.priorityFeeSol, pumpPortalPool(pool)
      )
      if (!result.isSuccess) {
        repository.addLog(AgentType.SNIPER, LogLevel.ERROR,
          "LIGHTNING BUY failed: ${result.error}", report.mint)
        return
      }
      val signature = result.signature!!
      repository.addLog(AgentType.SNIPER, LogLevel.EXEC,
        "LIGHTNING BUY submitted • ${String.format(Locale.US, "%.3f", allocation.entrySizeSol)} SOL • ${signature.take(10)}…",
        report.mint)
      val buyConfirmed = lightningClient.awaitConfirmation(signature)
      recentConfirmationLatencyMs = (System.currentTimeMillis() - submissionStartedAt).coerceAtLeast(0L)
      if (!buyConfirmed) {
        // The transaction may have landed despite a confirmation timeout. Keep its
        // reservation for this process session rather than risk double-spending.
        releaseReservation = false
        unconfirmedLiveBuyMintKeys.add(mintModeKey(report.mint, isPaper = false))
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "BUY confirmation timeout; funds remain reserved and mint locked against duplicate BUY until restart • ${signature.take(10)}…",
          report.mint)
        return
      }
      val settlement = lightningClient.getWalletSettlement(signature, allocation.walletAddress, report.mint)
      val actualSpendSol = settlement?.walletDeltaSol?.let { (-it).takeIf { spent -> spent > 0.0 } }
      val recordedCostSol = actualSpendSol ?: (allocation.entrySizeSol + estimatedSideFeeSol(config.copy(priorityFeeSol = allocation.priorityFeeSol), allocation.entrySizeSol))
      if (settlement == null) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "BUY SETTLEMENT UNAVAILABLE • using conservative estimated cost; verify transaction • ${signature.take(10)}…",
          report.mint)
      }
      val buyMarket = repository.getMarketTicks(report.mint, 1).lastOrNull()
      val preTradeEntryMc = report.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }
      val entrySupply = resolveTotalSupply(report.mint, report.totalSupply, preTradeEntryMc, buyMarket?.priceUsd)
      // Anchor Entry MC & initial Peak MC directly to the verified on-chain PublicNode spot MC
      // (same source as RISK and universal charts like DexScreener/Axiom/Birdeye/Jupiter/GMGN).
      // Never derive Entry MC / Peak MC from walletDelta÷tokenDelta because swap fees, PumpPortal
      // fees, slippage, or a stale SOL/USD snapshot inflate it and create fake initial drawdowns.
      // Real wallet cost stays in investedSol so PnL SOL, MAE, and Stop Loss remain 100% honest.
      val freshOnChainSpotMc = riskMintPool.lastSnapshot(report.mint)
        ?.takeIf {
          System.currentTimeMillis() - it.fetchedAtMillis in 0L..15_000L &&
            it.marketCapUsd.isFinite() && it.marketCapUsd > 0.0
        }
        ?.marketCapUsd
      val entryMc = freshOnChainSpotMc ?: preTradeEntryMc ?: return
      val effectivePrincipalSol = actualSpendSol?.let { minOf(allocation.entrySizeSol, it) } ?: allocation.entrySizeSol
      val openResult = repository.openPosition(
        report.mint, report.symbol, pool, entryMc, recordedCostSol, false,
        effectiveConfig.solPriceUsd, report.tokenName, report.imageUrl, effectiveConfig.maxEntriesPerMint,
        exposureLimit, effectivePrincipalSol,
        recoveryApproved = recoveryApproved,
        predictionId = report.predictionId,
        totalSupply = entrySupply
      )
      if (openResult.isSuccess) {
        val opened = openResult.getOrNull()!!
        positionPriceActivityById[opened.id] = PositionPriceActivity(entryMc, System.currentTimeMillis())
        riskMintPool.enrollActivePosition(
          opened.contractAddress,
          entrySupply,
          baselineMarketCapUsd = entryMc,
          supplyFromChain = riskMintPool.hasOnChainTotalSupply(opened.contractAddress)
        )
        report.liquidityUsd?.let { riskMintPool.seedEntryLiquidityBaseline(opened.contractAddress, it) }
        onChainRiskClient.seedSolPriceUsd(effectiveConfig.solPriceUsd)
        onChainRiskClient.seedTotalSupply(opened.contractAddress, entrySupply)
        onChainRiskClient.syncRealtimeWatchMints(riskMintPool.currentBatchMints())
        // Live harvest is enabled only when the confirmed BUY transaction supplied an actual token delta.
        repository.initializePositionHarvest(opened.id, settlement?.tokenAmountDelta?.takeIf { it > 0.0 }?.let { kotlin.math.abs(it) })
        repository.attachPredictionToPosition(report.predictionId, opened.id)
        repository.recordExecution(TradeExecutionEntity(
          positionId = opened.id, contractAddress = report.mint, symbol = report.symbol,
          side = "BUY", mode = "LIVE", pool = pool, status = "CONFIRMED",
          requestedAmountSol = allocation.entrySizeSol,
          walletDeltaSol = settlement?.walletDeltaSol,
          networkFeeSol = settlement?.networkFeeSol,
          requestedSlippagePct = allocation.slippagePct,
          requestedPriorityFeeSol = allocation.priorityFeeSol,
          estimatedPriceImpactPct = estimatePriceImpactPct(report.liquidityUsd, allocation.entrySizeSol, effectiveConfig),
          liquiditySnapshotUsd = report.liquidityUsd,
          transactionSignature = signature,
          tokenAmountDelta = settlement?.tokenAmountDelta,
          effectivePriceSolPerToken = settlement?.effectivePriceSolPerToken,
          parsedSlot = settlement?.slot,
          parsedBlockTime = settlement?.blockTime,
          parseStatus = settlement?.parseStatus,
          notes = if (settlement == null) "Settlement unavailable; recorded cost uses estimate." else "Confirmed wallet settlement."
        ))
        val poolSnapshot = riskMintPool.lastSnapshot(report.mint)
        recordLifecycleSnapshot(
          positionId = opened.id, mint = report.mint, symbol = report.symbol, pool = pool,
          mode = "LIVE", eventType = "BUY",
          executionPriceSolPerToken = settlement?.effectivePriceSolPerToken,
          tokenAmountDelta = settlement?.tokenAmountDelta,
          walletDeltaSol = settlement?.walletDeltaSol,
          networkFeeSol = settlement?.networkFeeSol, netPnlSol = null,
          marketPriceUsd = buyMarket?.priceUsd ?: poolSnapshot?.priceUsd, marketCapUsd = entryMc, liquidityUsd = report.liquidityUsd,
          momentumPct = report.momentumPct, volatilityPct = report.volatilityPct,
          liquidityChangePct = report.liquidityChangePct,
          probabilityProfit = report.probabilityProfit, expectedNetReturnPct = report.expectedNetReturnPct,
          predictionId = report.predictionId, transactionSignature = signature,
          marketTimestampMillis = buyMarket?.timestampMillis ?: report.checkedAtMillis,
          blockId = poolSnapshot?.blockId,
          marketContextSource = if (report.isReentryQuant) "PublicNode RPC / SELL anchor" else "${report.analysisSource} initial snapshot"
        )
        // openPosition already deducts the confirmed entry from the shared Wallet balance.
        repository.addLog(AgentType.SNIPER, LogLevel.PASS,
          "LIVE ENTRY confirmed ${report.symbol} • ${String.format(Locale.US, "%.3f", allocation.entrySizeSol)} SOL • pool ${riskMintPool.activeSize()}/${SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH} • ${signature.take(10)}…",
          report.mint)
      } else repository.addLog(
        AgentType.SNIPER, LogLevel.ERROR,
        "Buy landed but position record failed: ${openResult.exceptionOrNull()?.message}", report.mint
      )
    } finally {
      if (releaseReservation) {
        liveEntryReservationMutex.withLock {
          reservedLiveEntrySol = (reservedLiveEntrySol - allocation.reservedSol).coerceAtLeast(0.0)
        }
      }
    }
  }

  private suspend fun verifyFirstEntryWithJupiter(
    report: AnalystAuditRecord,
    config: AgentConfig
  ): Pair<AnalystAuditRecord, Boolean> {
    val activeConfig = _currentConfig.value
    val pumpOnlyStrictFilter = !activeConfig.allowsAllPools() &&
      com.example.domain.model.TargetPool.RAYDIUM !in activeConfig.effectiveAllowedPools()
    var sourceTag = "RPC_ONCHAIN"
    var verifiedSupply: Double? = null
    var verifiedSupplyFromChain = false
    var verifiedPool: String = report.pool
    val snap: JupiterRiskSnapshot = if (riskMintPool.activeSize() > 0) {
      // RISK is already polling PublicNode RPC every 1,000ms (1 RPS) for open positions.
      // Piggyback inside the very next RISK batch via reentryRiskWatchlist instead of
      // firing a competing request that doubles interval or triggers rate limits.
      val existing = riskMintPool.lastSnapshot(report.mint)
      val existingChainSupply = if (riskMintPool.hasOnChainTotalSupply(report.mint)) {
        riskMintPool.getCachedTotalSupply(report.mint)?.takeIf { it.isFinite() && it > 0.0 }
      } else null
      if (existing != null &&
        existingChainSupply != null &&
        System.currentTimeMillis() - existing.fetchedAtMillis <= 1_500L
      ) {
        verifiedSupply = existingChainSupply
        verifiedSupplyFromChain = true
        JupiterRiskSnapshot(
          mint = report.mint,
          priceUsd = existing.priceUsd,
          liquidityUsd = existing.liquidityUsd,
          blockId = existing.blockId,
          priceChange24hPct = null,
          quoteCreatedAtMillis = existing.quoteCreatedAtMillis,
          fetchedAtMillis = existing.fetchedAtMillis
        )
      } else if (riskMintPool.activeSize() >= SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH) {
        return report to true
      } else {
        val watchData = awaitPiggybackedRiskSnapshot(
          mint = report.mint,
          symbol = report.symbol,
          pool = report.pool,
          totalSupply = report.totalSupply,
          timeoutMillis = 2_600L
        )
        if (watchData == null || watchData.cleanRpcMiss) {
          val unsupportedQuote = onChainRiskClient.unsupportedQuoteMint(report.mint)
          if (unsupportedQuote != null) {
            repository.addLog(
              AgentType.SNIPER,
              LogLevel.WARN,
              "FIRST ENTRY BLOCKED • ${report.symbol} • Pump.fun curve uses non-SOL/USDC quote (${unsupportedQuote.take(6)}...)",
              report.mint
            )
            return report to false
          }
          if (watchData?.cleanRpcMiss == true && pumpOnlyStrictFilter) {
            repository.addLog(
              AgentType.SNIPER,
              LogLevel.WARN,
              "FIRST ENTRY BLOCKED • ${report.symbol} • No active Pump.fun or PumpSwap pool found on-chain (filter: ${activeConfig.allowedPoolsSummary()})",
              report.mint
            )
            return report to false
          }
          return report to true
        }
        sourceTag = watchData.sourceTag
        val onChainVenue = if (sourceTag == "RPC_PUMPFUN") "Pump.fun" else "PumpSwap"
        if (!activeConfig.allowsAllPools() && !activeConfig.matchesAllowedPool(onChainVenue)) {
          repository.addLog(
            AgentType.SNIPER,
            LogLevel.WARN,
            "FIRST ENTRY BLOCKED • ${report.symbol} • On-chain pool is $onChainVenue (excluded by ${activeConfig.allowedPoolsSummary()})",
            report.mint
          )
          return report to false
        }
        verifiedPool = onChainVenue
        verifiedSupply = watchData.totalSupply?.takeIf { it.isFinite() && it > 0.0 }
          ?: riskMintPool.getCachedTotalSupply(report.mint)?.takeIf { it.isFinite() && it > 0.0 }
        verifiedSupplyFromChain = watchData.totalSupplyFromChain || riskMintPool.hasOnChainTotalSupply(report.mint)
        if (verifiedSupply != null) {
          riskMintPool.cacheTotalSupply(report.mint, verifiedSupply, fromChain = verifiedSupplyFromChain)
        }
        JupiterRiskSnapshot(
          mint = report.mint,
          priceUsd = watchData.priceUsd ?: return report to true,
          liquidityUsd = watchData.liquidityUsd.takeIf { watchData.hasDirectLiquidity && it > 0.0 },
          blockId = watchData.blockId,
          priceChange24hPct = null,
          quoteCreatedAtMillis = watchData.quoteCreatedAtMillis,
          fetchedAtMillis = watchData.fetchedAtMillis,
          isConfirmed = true
        )
      }
    } else {
      val batch = withTimeoutOrNull(2_500L) {
        onChainRiskClient.fetchMarketsBatch(
          mints = listOf(report.mint),
          knownSolPriceUsd = activeConfig.solPriceUsd,
          includeSolPrice = true
        )
      } ?: return report to true
      if (batch.rateLimited || batch.errorMessage != null && batch.snapshots.isEmpty()) {
        return report to true
      }

      val solPrice = batch.resolvedSolPriceUsd
      if (solPrice != null && solPrice.isFinite() && solPrice in 5.0..5_000.0) {
        syncLiveSolPrice(solPrice, activeConfig)
      }

      val mintKey = report.mint.lowercase(Locale.US)
      val unsupportedQuote = batch.unsupportedQuoteMints[mintKey]
      if (unsupportedQuote != null) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "FIRST ENTRY BLOCKED • ${report.symbol} • Pump.fun curve uses non-SOL/USDC quote (${unsupportedQuote.take(6)}...)",
          report.mint
        )
        return report to false
      }

      val rpcSnap = batch.snapshots[mintKey] ?: run {
        if (pumpOnlyStrictFilter && !batch.rateLimited && batch.errorMessage == null) {
          repository.addLog(
            AgentType.SNIPER,
            LogLevel.WARN,
            "FIRST ENTRY BLOCKED • ${report.symbol} • No active Pump.fun or PumpSwap pool found on-chain (filter: ${activeConfig.allowedPoolsSummary()})",
            report.mint
          )
          return report to false
        }
        return report to true
      }
      sourceTag = rpcSnap.sourceTag
      val onChainVenue = if (sourceTag == "RPC_PUMPFUN") "Pump.fun" else "PumpSwap"
      if (!activeConfig.allowsAllPools() && !activeConfig.matchesAllowedPool(onChainVenue)) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "FIRST ENTRY BLOCKED • ${report.symbol} • On-chain pool is $onChainVenue (excluded by ${activeConfig.allowedPoolsSummary()})",
          report.mint
        )
        return report to false
      }
      verifiedPool = onChainVenue
      verifiedSupply = rpcSnap.totalSupply?.takeIf { it.isFinite() && it > 0.0 }
      verifiedSupplyFromChain = verifiedSupply != null
      if (verifiedSupply != null) {
        riskMintPool.cacheTotalSupply(rpcSnap.mint, verifiedSupply, fromChain = true)
      }
      JupiterRiskSnapshot(
        mint = rpcSnap.mint,
        priceUsd = rpcSnap.priceUsd,
        liquidityUsd = rpcSnap.liquidityUsd,
        blockId = rpcSnap.slot,
        priceChange24hPct = null,
        quoteCreatedAtMillis = rpcSnap.fetchedAtMillis,
        fetchedAtMillis = rpcSnap.fetchedAtMillis,
        isConfirmed = rpcSnap.confirmed
      )
    }
    val baselineLiquidity = report.liquidityUsd?.takeIf { it.isFinite() && it > 0.0 }
    val sourceLabel = report.analysisSource.ifBlank { "Analyst" }
    val isFastRest = sourceLabel.equals("Fast REST", ignoreCase = true)
    // Only flag Fast REST LP collapse on severe deterioration (>=75% or <$1K); keep full baseline LP when within normal variance.
    val lpDropThresholdPct = if (isFastRest) 75.0 else 35.0
    if (baselineLiquidity != null && snap.liquidityUsd != null && snap.liquidityUsd.isFinite()) {
      val lpDropPct = ((baselineLiquidity - snap.liquidityUsd) / baselineLiquidity) * 100.0
      if (lpDropPct >= lpDropThresholdPct || (isFastRest && snap.liquidityUsd < 1_000.0)) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "FIRST ENTRY BLOCKED • ${report.symbol} • LP dropped ${formatPct(lpDropPct)}% since $sourceLabel ($${formatCompact(baselineLiquidity)} → $${formatCompact(snap.liquidityUsd)})",
          report.mint
        )
        return report to false
      }
    }
    val liveLiquidity = when {
      isFastRest && baselineLiquidity != null && (snap.liquidityUsd == null || snap.liquidityUsd >= baselineLiquidity * 0.25) ->
        baselineLiquidity
      else -> snap.liquidityUsd ?: report.liquidityUsd
    }

    val baselineMc = report.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }
    val supply = resolveTotalSupply(
      mint = report.mint,
      explicitSupply = verifiedSupply ?: report.totalSupply,
      knownMarketCapUsd = baselineMc,
      knownPriceUsd = null,
      fromChain = verifiedSupplyFromChain
    )
    val liveMc = if (supply != null && supply > 0.0) {
      (snap.priceUsd * supply).takeIf { it.isFinite() && it > 0.0 }
    } else null

    if (liveMc != null && baselineMc != null) {
      val driftPct = ((liveMc - baselineMc) / baselineMc) * 100.0
      if (driftPct <= -10.0) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "FIRST ENTRY BLOCKED • ${report.symbol} • dumped ${formatSignedPct(driftPct)} since $sourceLabel (${formatCompact(baselineMc)} → ${formatCompact(liveMc)})",
          report.mint
        )
        return report to false
      }
      if (liveMc > config.maxMarketCapUsd) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "FIRST ENTRY BLOCKED • ${report.symbol} • live PublicNode RPC MC $${formatCompact(liveMc)} > max $${formatCompact(config.maxMarketCapUsd)}",
          report.mint
        )
        return report to false
      }
    }

    val resolvedMc = liveMc ?: baselineMc
    if (resolvedMc != null && resolvedMc > 0.0) {
      riskMintPool.acceptQuote(snap, resolvedMc)
      repository.recordMarketTick(
        com.example.data.local.MarketTickEntity(
          mint = report.mint,
          timestampMillis = snap.fetchedAtMillis,
          priceUsd = snap.priceUsd,
          marketCapUsd = resolvedMc,
          liquidityUsd = liveLiquidity ?: 0.0,
          source = sourceTag
        )
      )
    }

    return report.copy(
      pool = verifiedPool,
      marketCapUsd = resolvedMc ?: report.marketCapUsd,
      liquidityUsd = liveLiquidity,
      totalSupply = verifiedSupply ?: supply ?: report.totalSupply,
      checkedAtMillis = snap.fetchedAtMillis
    ) to true
  }

  private suspend fun awaitPiggybackedRiskSnapshot(
    mint: String,
    symbol: String,
    pool: String,
    totalSupply: Double?,
    timeoutMillis: Long
  ): JupiterRiskMarketData? {
    val mintKey = mint.lowercase()
    val nowMs = System.currentTimeMillis()
    val created = CompletableDeferred<JupiterRiskMarketData?>()
    val newWatch = ReentryRiskWatch(
      canonicalMint = mint,
      symbol = symbol,
      pool = pool,
      totalSupply = totalSupply,
      queuedAtMillis = nowMs,
      deferred = created
    )
    val activeWatch = reentryRiskWatchlist.compute(mintKey) { _, existing ->
      if (existing != null && existing.deferred.isActive && (nowMs - existing.queuedAtMillis) <= 15_000L) {
        existing
      } else {
        newWatch
      }
    }!!
    val deferred = activeWatch.deferred
    return try {
      withTimeoutOrNull(timeoutMillis) { deferred.await() }
    } finally {
      if (deferred === created) {
        created.cancel()
        reentryRiskWatchlist.entries.removeIf {
          it.key == mintKey && it.value.deferred === deferred
        }
      } else if (!deferred.isActive) {
        reentryRiskWatchlist.entries.removeIf {
          it.key == mintKey && it.value.deferred === deferred
        }
      }
    }
  }

  private fun validateEntryMarketData(
    report: AnalystAuditRecord,
    config: AgentConfig
  ): String? {
    if (!config.solPriceUsd.isFinite() || config.solPriceUsd <= 0.0) return "SOL/USD price unavailable"
    if (!config.riskPerTradePct.isFinite() || config.riskPerTradePct <= 0.0) return "invalid risk/trade setting"
    if (!config.stopLossPct.isFinite() || config.stopLossPct <= 0.0 || config.stopLossPct > 100.0) return "invalid stop-loss %"
    val mc = report.marketCapUsd
    if (mc == null || !mc.isFinite() || mc <= 0.0) return "invalid market cap"
    val liq = report.liquidityUsd
    if (liq == null || !liq.isFinite() || liq <= 0.0) return "invalid liquidity"
    val supply = resolveTotalSupply(report.mint, report.totalSupply, mc, null)
    if (supply == null || !supply.isFinite() || supply <= 0.0) return "invalid token supply/price decimals"
    return null
  }

  /**
   * Compares a fresh Analyst PASS with the weakest currently held position when
   * all slots are occupied. This is deliberately observational in v1: RISK does
   * not sell an existing position solely because another coin scores higher.
   */
  private suspend fun executeAutomaticCapitalRotation(
    candidate: AnalystAuditRecord,
    activePositions: List<PositionEntity>,
    config: AgentConfig,
    marketRefresh: Deferred<JupiterRiskMarketData?>?
  ): Boolean = capitalRotationMutex.withLock {
    val isPaper = !config.isLiveMode
    if (!config.automaticCapitalRotationEnabled || candidate.decision != AnalystDecision.PASS ||
      candidate.isReentryQuant || candidate.mint.isBlank() ||
      activePositions.any { it.contractAddress.equals(candidate.mint, ignoreCase = true) }) return@withLock false

    val (freshCandidate, candidateValid) = verifyFirstEntryWithJupiter(candidate, config)
    if (!candidateValid) return@withLock false
    val candidateScore = CapitalOpportunityPolicy.scoreCandidate(
      expectedNetReturnPct = freshCandidate.expectedNetReturnPct,
      probabilityProfit = freshCandidate.probabilityProfit,
      quantConfidence = freshCandidate.quantConfidence,
      momentumPct = freshCandidate.momentumPct,
      liquidityChangePct = freshCandidate.liquidityChangePct,
      riskScore = freshCandidate.riskScore,
      riskLevel = freshCandidate.riskLevel
    ) ?: return@withLock false
    val expectedReturn = freshCandidate.expectedNetReturnPct?.takeIf { it.isFinite() && it > 0.0 }
      ?: return@withLock false
    val probability = freshCandidate.probabilityProfit?.takeIf { it.isFinite() && it in 0.0..1.0 }
      ?: return@withLock false
    val expectedIncrementalValueSol = config.tradeSizeSol * expectedReturn / 100.0 * probability
    if (!expectedIncrementalValueSol.isFinite() || expectedIncrementalValueSol <= 0.0) return@withLock false

    suspend fun holdingSnapshot(position: PositionEntity): RotationHolding? {
      val history = repository.getMarketTicks(position.contractAddress, 45)
      val latest = history.lastOrNull() ?: return null
      val now = System.currentTimeMillis()
      if (now - latest.timestampMillis !in 0L..5_000L || !latest.source.startsWith("RPC_")) return null
      val features = MarketIntelligenceEngine.analyze(history.map {
        MarketTick(
          timestampMillis = it.timestampMillis,
          price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
          liquidityUsd = it.liquidityUsd,
          buyVolumeUsd = it.buyVolumeUsd,
          sellVolumeUsd = it.sellVolumeUsd,
          buyCount = it.buyCount,
          sellCount = it.sellCount,
          source = it.source
        )
      })
      if (features.sampleCount < 2) return null
      val stagnantMs = positionPriceActivityById[position.id]
        ?.let { (now - it.lastSignificantMoveAtMs).coerceAtLeast(0L) } ?: 0L
      val score = CapitalOpportunityPolicy.scoreHeldPosition(
        pnlPct = position.pnlPct,
        momentumPct = features.momentumPct,
        volatilityPct = features.volatilityPct,
        liquidityChangePct = features.liquidityChangePct,
        maxFavorableExcursionPct = position.maxFavorableExcursionPct,
        holdDurationMillis = (now - position.openedAtMillis).coerceAtLeast(0L),
        cumulativeSoldPct = position.cumulativeSoldPct,
        stagnantDurationMillis = stagnantMs
      ) ?: return null
      val pending = pendingLiveSells.contains(position.id) ||
        reconcilingPendingSellIds.contains(position.id) ||
        pendingLiveSellMeta.containsKey(position.id)
      return RotationHolding(
        positionId = position.id,
        mint = position.contractAddress,
        symbol = position.symbol,
        score = score,
        snapshotAtMillis = latest.timestampMillis,
        hasPendingTransaction = pending,
        hardRiskExitActive = exitConfirmationTracker.hasPendingDestructiveExit(position.id)
      )
    }

    val eligiblePositions = activePositions.filter {
      it.isPaper == isPaper &&
        !it.contractAddress.equals(freshCandidate.mint, ignoreCase = true)
    }
    val ranked = eligiblePositions.mapNotNull { position ->
      holdingSnapshot(position)?.let { snapshot -> position to snapshot }
    }.minByOrNull { it.second.score } ?: return@withLock false

    val now = System.currentTimeMillis()
    val rotationCandidate = RotationCandidate(
      mint = freshCandidate.mint,
      symbol = freshCandidate.symbol,
      score = candidateScore,
      expectedNetReturnPct = expectedReturn,
      expectedIncrementalValueSol = expectedIncrementalValueSol,
      probabilityProfit = probability,
      analystPass = true,
      securityPass = true,
      liquidityPass = (freshCandidate.liquidityUsd ?: 0.0) > 0.0,
      snapshotAtMillis = freshCandidate.checkedAtMillis,
      queuedAtMillis = now
    )
    if (!capitalRotationCoordinator.enqueue(rotationCandidate, now)) return@withLock false

    val holding = ranked.first
    val sellCost = estimatedSideFeeSol(config, holding.currentValueSol)
    val buyCost = estimatedSideFeeSol(config, config.tradeSizeSol.coerceAtLeast(0.001))
    val uncertaintyBuffer = maxOf(0.0001, holding.currentValueSol * 0.002)
    var decision = capitalRotationCoordinator.compare(
      ranked.second, now, sellCost, buyCost, uncertaintyBuffer,
      riskAllowsSell = !ranked.second.hasPendingTransaction && !ranked.second.hardRiskExitActive
    )
    if (decision.state != RotationState.COMPARING) return@withLock false

    delay(RISK_POLL_INTERVAL_MS)
    val latestHolding = repository.getActivePositionsOnce(isPaper)
      .firstOrNull { it.id == holding.id } ?: return@withLock false
    val secondSnapshot = holdingSnapshot(latestHolding) ?: return@withLock false
    if (secondSnapshot.snapshotAtMillis <= ranked.second.snapshotAtMillis) {
      capitalRotationCoordinator.abort("Waiting for a distinct fresh PublicNode RPC RISK tick before confirming rotation")
      return@withLock false
    }
    if (secondSnapshot.hasPendingTransaction || secondSnapshot.hardRiskExitActive) {
      capitalRotationCoordinator.abort("RISK or pending transaction vetoed rotation before SELL")
      return@withLock false
    }
    decision = capitalRotationCoordinator.compare(
      secondSnapshot, System.currentTimeMillis(), sellCost, buyCost, uncertaintyBuffer,
      riskAllowsSell = true
    )
    if (decision.state != RotationState.ROTATION_RESERVED) {
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "CAPITAL ROTATION WATCH • ${freshCandidate.symbol} • ${decision.reason}", freshCandidate.mint)
      return@withLock false
    }

    val currentConfig = _currentConfig.value
    if (!currentConfig.automaticCapitalRotationEnabled || currentConfig.isLiveMode != config.isLiveMode ||
      stoppingInProgress || exitConfirmationTracker.hasPendingDestructiveExit(latestHolding.id) ||
      pendingLiveSells.contains(latestHolding.id) || reconcilingPendingSellIds.contains(latestHolding.id)) {
      capitalRotationCoordinator.abort("Mode changed, engine stopping, or RISK veto before SELL")
      return@withLock false
    }
    capitalRotationCoordinator.markSellRequested(riskAllowsSell = true)
    val walletBefore = repository.getWalletOnce(isPaper).solBalance
    val estimatedSellFee = estimatedSideFeeSol(config, latestHolding.currentValueSol)
    if (isPaper) {
      processClosedPosition(
        position = latestHolding,
        exitPnlPct = latestHolding.pnlPct,
        exitPnlSol = latestHolding.pnlSol,
        sellFraction = 1.0,
        reason = "CAPITAL_ROTATION",
        config = config,
        harvestSoldTokenAmount = latestHolding.remainingTokenAmount,
        harvestTargetCumulativePct = 100.0,
        harvestMarketCapUsd = latestHolding.currentMarketCapUsd
      )
    } else {
      executeLiveSell(
        position = latestHolding,
        sellPercent = 100,
        reason = "CAPITAL_ROTATION",
        config = config,
        harvestTargetCumulativePct = 100.0
      )
    }

    val liveSettlement = if (isPaper) null else capitalRotationLiveSettlements.remove(latestHolding.id)
    val remainingOldPosition = repository.getActivePositionsOnce(isPaper)
      .any { it.id == latestHolding.id }
    if (remainingOldPosition) {
      capitalRotationCoordinator.abort("SELL not fully settled/closed; BUY prohibited")
      repository.addLog(AgentType.RISK, LogLevel.WARN,
        "CAPITAL ROTATION HALTED • ${latestHolding.symbol} SELL not confirmed and settled • no BUY submitted",
        latestHolding.contractAddress)
      return@withLock false
    }
    val walletAfter = repository.getWalletOnce(isPaper).solBalance
    val netProceeds = if (isPaper) {
      (walletAfter - walletBefore).takeIf { it.isFinite() && it > 0.0 }
    } else {
      liveSettlement?.first?.takeIf { it.isFinite() && it > 0.0 }
    }
    if (netProceeds == null) {
      capitalRotationCoordinator.abort("Confirmed wallet settlement did not provide positive SELL proceeds")
      repository.addLog(AgentType.RISK, LogLevel.ERROR,
        "CAPITAL ROTATION HALTED • confirmed wallet proceeds unavailable • no BUY submitted",
        latestHolding.contractAddress)
      return@withLock false
    }
    val actualSellFee = if (isPaper) estimatedSellFee else
      liveSettlement?.second?.takeIf { it.isFinite() && it >= 0.0 } ?: run {
        capitalRotationCoordinator.abort("LIVE network fee unavailable from confirmed SELL settlement")
        repository.addLog(AgentType.RISK, LogLevel.ERROR,
          "CAPITAL ROTATION HALTED • LIVE SELL fee unavailable • no BUY submitted",
          latestHolding.contractAddress)
        return@withLock false
      }
    val grossProceeds = netProceeds + actualSellFee
    val sellDecision = capitalRotationCoordinator.confirmSell(
      proceedsSol = grossProceeds,
      actualFeeSol = actualSellFee,
      settlementConfirmed = true
    )
    if (sellDecision.state != RotationState.SELL_CONFIRMED) return@withLock false

    val sellSettledAtMillis = System.currentTimeMillis()
    val (revalidatedCandidate, revalidationPassed) =
      verifyFirstEntryWithJupiter(freshCandidate, _currentConfig.value)
    val postSellQuoteIsFresh = revalidatedCandidate.checkedAtMillis >= sellSettledAtMillis &&
      System.currentTimeMillis() - revalidatedCandidate.checkedAtMillis in 0L..1_500L
    if (!revalidationPassed || !postSellQuoteIsFresh ||
      revalidatedCandidate.decision != AnalystDecision.PASS ||
      (revalidatedCandidate.liquidityUsd ?: 0.0) <= 0.0 ||
      (revalidatedCandidate.expectedNetReturnPct ?: 0.0) <= 0.0 ||
      exitConfirmationTracker.hasPendingDestructiveExit(latestHolding.id) ||
      !_currentConfig.value.automaticCapitalRotationEnabled ||
      _currentConfig.value.isLiveMode != config.isLiveMode ||
      !_currentConfig.value.engineEnabled || stoppingInProgress) {
      capitalRotationCoordinator.abort("Candidate failed post-SELL validation; proceeds remain SOL")
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "CAPITAL ROTATION ABORTED • ${freshCandidate.symbol} failed post-SELL revalidation • SOL retained",
        freshCandidate.mint)
      return@withLock false
    }
    val revalidated = capitalRotationCoordinator.revalidateCandidate(
      nowMillis = System.currentTimeMillis(),
      freshSnapshotAtMillis = revalidatedCandidate.checkedAtMillis,
      analystPass = revalidatedCandidate.decision == AnalystDecision.PASS,
      securityPass = true,
      liquidityPass = (revalidatedCandidate.liquidityUsd ?: 0.0) > 0.0,
      riskAllowsBuy = true
    )
    if (revalidated.state != RotationState.CANDIDATE_REVALIDATED) return@withLock false

    val spendCap = netProceeds
    if (spendCap < 0.001) {
      capitalRotationCoordinator.abort("Confirmed SELL proceeds cannot cover minimum BUY and fees; SOL retained")
      return@withLock false
    }
    capitalRotationCoordinator.markBuyRequested(riskAllowsBuy = true)
    repository.addLog(AgentType.SNIPER, LogLevel.PASS,
      "CAPITAL ROTATION • SELL settled ${String.format(Locale.US, "%.6f", netProceeds)} SOL • revalidated ${revalidatedCandidate.symbol} • BUY capped to confirmed proceeds",
      revalidatedCandidate.mint)
    triggerSniperLocked(
      initialReport = revalidatedCandidate,
      pool = revalidatedCandidate.pool,
      inputConfig = _currentConfig.value,
      marketRefresh = marketRefresh,
      rotationSpendCapSol = spendCap,
      allowAutomaticRotation = false,
      rotationCapacityReleased = true
    )
    val opened = repository.getActivePositionsOnce(isPaper)
      .firstOrNull { it.contractAddress.equals(revalidatedCandidate.mint, ignoreCase = true) }
    if (opened != null) {
      val buyFee = estimatedSideFeeSol(config, opened.principalSol)
      val (buyDecision, _) = capitalRotationCoordinator.confirmBuy(opened.principalSol, buyFee)
      if (buyDecision.state == RotationState.COMPLETE) {
        repository.addLog(AgentType.SNIPER, LogLevel.PASS,
          "CAPITAL ROTATION COMPLETE • ${latestHolding.symbol} → ${opened.symbol} • ${if (isPaper) "PAPER" else "LIVE"}",
          opened.contractAddress)
      } else {
        repository.addLog(AgentType.RISK, LogLevel.ERROR,
          "CAPITAL ROTATION BUY RECORDED BUT SETTLEMENT EXCEEDED RESERVED PROCEEDS • verify wallet/position ledger",
          opened.contractAddress)
      }
    } else {
      capitalRotationCoordinator.abort("Normal Sniper BUY did not open candidate; confirmed proceeds remain SOL")
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "CAPITAL ROTATION STOPPED • BUY not opened • confirmed proceeds remain SOL",
        revalidatedCandidate.mint)
    }
    true
  }

  private suspend fun logCapitalOpportunityAtCapacity(
    candidate: AnalystAuditRecord,
    activePositions: List<PositionEntity>
  ) {
    val now = System.currentTimeMillis()
    val candidateAge = now - candidate.checkedAtMillis
    if (candidateAge !in 0L..30_000L) {
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "CAPITAL OPPORTUNITY • ${candidate.symbol} not ranked • Analyst snapshot stale (${candidateAge}ms)",
        candidate.mint)
      return
    }

    val candidateScore = CapitalOpportunityPolicy.scoreCandidate(
      expectedNetReturnPct = candidate.expectedNetReturnPct,
      probabilityProfit = candidate.probabilityProfit,
      quantConfidence = candidate.quantConfidence,
      momentumPct = candidate.momentumPct,
      liquidityChangePct = candidate.liquidityChangePct,
      riskScore = candidate.riskScore,
      riskLevel = candidate.riskLevel
    )
    if (candidateScore == null) {
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "CAPITAL OPPORTUNITY • ${candidate.symbol} not ranked • QUANT EV / P(win) unavailable",
        candidate.mint)
      return
    }

    val heldScores = activePositions.mapNotNull { position ->
      val history = repository.getMarketTicks(position.contractAddress, 45)
      val latest = history.lastOrNull() ?: return@mapNotNull null
      val quoteAge = now - latest.timestampMillis
      if (quoteAge !in 0L..5_000L || !latest.source.startsWith("RPC_")) return@mapNotNull null

      val features = MarketIntelligenceEngine.analyze(history.map {
        MarketTick(
          timestampMillis = it.timestampMillis,
          price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
          liquidityUsd = it.liquidityUsd,
          buyVolumeUsd = it.buyVolumeUsd,
          sellVolumeUsd = it.sellVolumeUsd,
          buyCount = it.buyCount,
          sellCount = it.sellCount,
          source = it.source
        )
      })
      if (features.sampleCount < 2) return@mapNotNull null

      val stagnantMs = positionPriceActivityById[position.id]
        ?.let { (now - it.lastSignificantMoveAtMs).coerceAtLeast(0L) } ?: 0L
      val score = CapitalOpportunityPolicy.scoreHeldPosition(
        pnlPct = position.pnlPct,
        momentumPct = features.momentumPct,
        volatilityPct = features.volatilityPct,
        liquidityChangePct = features.liquidityChangePct,
        maxFavorableExcursionPct = position.maxFavorableExcursionPct,
        holdDurationMillis = (now - position.openedAtMillis).coerceAtLeast(0L),
        cumulativeSoldPct = position.cumulativeSoldPct,
        stagnantDurationMillis = stagnantMs
      ) ?: return@mapNotNull null
      position to score
    }

    val weakest = heldScores.minByOrNull { it.second }
    if (weakest == null) {
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "CAPITAL OPPORTUNITY • ${candidate.symbol} score ${String.format(Locale.US, "%.1f", candidateScore)} • comparison unavailable (no fresh PublicNode RPC RISK snapshot for held positions)",
        candidate.mint)
      return
    }

    val gap = candidateScore - weakest.second
    val rotationAdvantage = CapitalOpportunityPolicy.hasRotationAdvantage(candidateScore, weakest.second)
    val status = if (rotationAdvantage) "ROTATION ADVANTAGE" else "HOLD CURRENT"
    repository.addLog(
      AgentType.SNIPER,
      if (rotationAdvantage) LogLevel.WARN else LogLevel.INFO,
      "CAPITAL OPPORTUNITY • candidate ${candidate.symbol} ${String.format(Locale.US, "%.1f", candidateScore)}/100 vs weakest ${weakest.first.symbol} ${String.format(Locale.US, "%.1f", weakest.second)}/100 • gap ${String.format(Locale.US, "%+.1f", gap)} • net EV ${candidate.expectedNetReturnPct?.let { formatSignedPct(it) } ?: "n/a"} • $status • WATCH ONLY (no forced sell)",
      candidate.mint
    )
  }

  private fun remainingPortfolioRiskBudgetSol(
    activePositions: List<PositionEntity>,
    portfolioEquitySol: Double,
    effectiveMaxPositions: Int,
    config: AgentConfig
  ): Double = PortfolioRiskBudgetPolicy.calculate(
    activePositions = activePositions,
    portfolioEquitySol = portfolioEquitySol,
    effectiveMaxPositions = effectiveMaxPositions,
    riskPerTradePct = config.riskPerTradePct,
    stopLossPct = config.stopLossPct,
    estimatedSideFeeSol = { position ->
      estimatedSideFeeSol(config, position.principalSol)
    }
  ).remainingRiskSol

  private fun calculateMaxConcurrentPositions(walletBalanceSol: Double, config: AgentConfig): Int {
    val ceiling = config.maxConcurrentPositions.coerceIn(1, 20)
    if (!config.autoMaxPositionsEnabled) return ceiling
    val spendable = (walletBalanceSol - config.walletReserveSol.coerceAtLeast(0.0)).coerceAtLeast(0.0)
    if (spendable < 0.001) return 0
    // Reserve roughly 20% of spendable funds per concurrent slot, plus estimated round-trip fees.
    // The configured global value remains a hard ceiling, never a target to exceed.
    val targetPrincipalPerSlot = minOf(config.maxTradeSizeSol.coerceAtLeast(0.001), spendable * 0.20)
    val dynamicFee = AdaptiveExecutionPolicy.quote(
      configuredSlippagePct = config.slippagePct,
      configuredPriorityFeeSol = config.priorityFeeSol,
      orderSizeSol = targetPrincipalPerSlot,
      liquidityUsd = null,
      walletBalanceSol = walletBalanceSol
    )
    val slotBudget = targetPrincipalPerSlot + (dynamicFee.feeBudgetSol + targetPrincipalPerSlot * 0.01) * 2.0
    if (slotBudget <= 0.0) return 0
    return (spendable / slotBudget).toInt().coerceIn(0, ceiling)
  }

  private suspend fun capEntryByMaxPriceImpact(
    report: AnalystAuditRecord,
    requestedSizeSol: Double,
    config: AgentConfig
  ): Double {
    val liquidityUsd = report.liquidityUsd ?: return 0.0
    if (!liquidityUsd.isFinite() || liquidityUsd <= 0.0 || !config.solPriceUsd.isFinite() || config.solPriceUsd <= 0.0 || requestedSizeSol <= 0.0) return 0.0
    val capped = minOf(
      requestedSizeSol,
      UnifiedRiskExecutionEngine.dynamicExposureCap(
        hardCeilingSol = requestedSizeSol,
        liquidityUsd = liquidityUsd,
        solPriceUsd = config.solPriceUsd,
        maxPriceImpactPct = config.maxPriceImpactPct
      )
    )
    val maxImpactPct = config.maxPriceImpactPct.coerceIn(0.5, 20.0)
    val oneSideReserveUsd = liquidityUsd / 2.0
    fun impact(sizeSol: Double): Double {
      val notionalUsd = sizeSol * config.solPriceUsd
      return notionalUsd / (oneSideReserveUsd + notionalUsd) * 100.0
    }
    if (capped + 1e-9 < requestedSizeSol) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "DYNAMIC EXPOSURE REDUCED • requested ${String.format(Locale.US, "%.4f", requestedSizeSol)} SOL • allowed ${String.format(Locale.US, "%.4f", capped)} SOL • estimated impact ${String.format(Locale.US, "%.2f", impact(capped))}% • ceiling ${String.format(Locale.US, "%.2f", maxImpactPct)}%",
        report.mint)
    } else if (capped >= 0.001) {
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "DYNAMIC EXPOSURE PASS • ${String.format(Locale.US, "%.4f", capped)} SOL • estimated entry/exit impact ${String.format(Locale.US, "%.2f", impact(capped))}% • pool TVL estimate $ ${formatCompact(liquidityUsd)}",
        report.mint)
    }
    return capped
  }

  private suspend fun passesFeeBurdenCheck(
    report: AnalystAuditRecord,
    entrySizeSol: Double,
    executionQuote: AdaptiveExecutionQuote,
    config: AgentConfig
  ): Boolean {
    val roundTripFeeSol = estimatedSideFeeSol(config, entrySizeSol) * 2.0
    val feeBurdenPct = if (entrySizeSol > 0.0) roundTripFeeSol / entrySizeSol * 100.0 else Double.POSITIVE_INFINITY
    val totalRoundTripCostPct = maxOf(feeBurdenPct, executionQuote.estimatedRoundTripCostPct)
    val expectedEvPct = report.expectedNetReturnPct?.takeIf { it.isFinite() }
    val unviableVsTarget = config.takeProfitPct.isFinite() && config.takeProfitPct > 0.0 && totalRoundTripCostPct >= config.takeProfitPct
    val unviableVsEv = expectedEvPct != null && expectedEvPct > 0.0 && totalRoundTripCostPct >= expectedEvPct + 2.0
    if (!feeBurdenPct.isFinite() || feeBurdenPct > 10.0 || totalRoundTripCostPct > 15.0 || unviableVsTarget || unviableVsEv) {
      val fixedRoundTripFeeSol = executionQuote.feeBudgetSol * 2.0
      val minimumEntrySol = fixedRoundTripFeeSol / 0.08
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "FEE CHECK BLOCKED • entry ${String.format(Locale.US, "%.4f", entrySizeSol)} SOL • fee burden ${String.format(Locale.US, "%.1f", feeBurdenPct)}% • total RT cost ${String.format(Locale.US, "%.1f", totalRoundTripCostPct)}% • required entry ≥ ${String.format(Locale.US, "%.4f", minimumEntrySol)} SOL",
        report.mint)
      return false
    }
    repository.addLog(AgentType.SNIPER, LogLevel.INFO,
      "FEE CHECK PASS • entry ${String.format(Locale.US, "%.4f", entrySizeSol)} SOL • est. round-trip ${String.format(Locale.US, "%.6f", roundTripFeeSol)} SOL (${String.format(Locale.US, "%.1f", feeBurdenPct)}%)",
      report.mint)
    return true
  }

  // One estimated side includes PumpPortal Lightning's 1% service fee, priority fee and base network fee.
  // Live PnL uses confirmed wallet settlement, which captures actual service/network costs.
  private fun estimatedSideFeeSol(config: AgentConfig, tradeSizeSol: Double = 0.0): Double =
    config.priorityFeeSol.coerceAtLeast(0.000001) + 0.00001 + tradeSizeSol.coerceAtLeast(0.0) * 0.01

  // Fee-aware risk sizing: SL loss + round-trip cost <= risk budget, bounded by single-position share and portfolio risk cap.
  private suspend fun calculateEntrySize(
    report: AnalystAuditRecord,
    config: AgentConfig,
    walletBalanceSol: Double,
    spendableSol: Double,
    remainingPortfolioRiskSol: Double? = null,
    isLive: Boolean
  ): Double? {
    if (!spendableSol.isFinite() || spendableSol < 0.001 || !walletBalanceSol.isFinite() || walletBalanceSol <= 0.0) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "BUY BLOCKED • spendable balance is below 0.001 SOL", report.mint)
      return null
    }
    if (remainingPortfolioRiskSol != null && remainingPortfolioRiskSol <= 0.0) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "BUY BLOCKED • total open positions portfolio risk cap reached", report.mint)
      return null
    }
    if (config.autoSizingEnabled) {
      val previewQuote = AdaptiveExecutionPolicy.quote(
        configuredSlippagePct = config.slippagePct,
        configuredPriorityFeeSol = config.priorityFeeSol,
        orderSizeSol = minOf(config.maxTradeSizeSol, spendableSol * 0.25),
        liquidityUsd = report.liquidityUsd,
        volatilityPct = report.volatilityPct ?: 0.0,
        urgency = 0.35,
        networkCongestion = networkCongestionEstimate(),
        walletBalanceSol = walletBalanceSol
      )
      val fixedRoundTripFeeSol = (previewQuote.priorityFeeSol.coerceAtLeast(0.000001) + if (isLive) 0.001 else 0.00001) * 2.0
      val adaptiveRisk = UnifiedRiskExecutionEngine.adaptiveRisk(
        spendableSol = spendableSol,
        walletBalanceSol = walletBalanceSol,
        riskPerTradePct = config.riskPerTradePct,
        stopLossPct = config.stopLossPct,
        volatilityPct = report.volatilityPct ?: 0.0,
        liquidityChangePct = report.liquidityChangePct ?: 0.0,
        probabilityProfit = report.probabilityProfit,
        roundTripCostPct = previewQuote.estimatedRoundTripCostPct.coerceIn(2.0, 20.0),
        fixedRoundTripFeeSol = fixedRoundTripFeeSol,
        maxPositionShareOfSpendable = 0.25,
        remainingPortfolioRiskBudgetSol = remainingPortfolioRiskSol
      )
      if (adaptiveRisk.rejectedReason != null) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "AUTO SIZE BLOCKED • ${adaptiveRisk.rejectedReason}", report.mint)
        return null
      }
      val riskBudgetSol = adaptiveRisk.riskBudgetSol
      val riskLimited = adaptiveRisk.riskSizedSol
      val fixedEntryFee = previewQuote.priorityFeeSol.coerceAtLeast(0.000001) + if (isLive) 0.002 else 0.00001
      val maxAffordableBySpendable = ((spendableSol - fixedEntryFee) / 1.01).coerceAtLeast(0.0)
      var sized = minOf(config.maxTradeSizeSol, riskLimited, maxAffordableBySpendable)
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "ADAPTIVE RISK • base ${String.format(Locale.US, "%.2f", config.riskPerTradePct)}% • SL+cost ${String.format(Locale.US, "%.1f", adaptiveRisk.effectiveStopLossPct)}% • mult ${String.format(Locale.US, "%.2f", adaptiveRisk.multiplier)} • budget ${String.format(Locale.US, "%.6f", riskBudgetSol)} SOL • size ${String.format(Locale.US, "%.4f", sized)} SOL${if (adaptiveRisk.cappedByPositionCeiling) " (25% cap)" else ""}",
        report.mint)
      val closedForKelly = repository.getClosedPositionsOnce(isPaper = !isLive)
      val resolvedReturns = closedForKelly.map { it.pnlPct }.filter { it.isFinite() }
      val winsForKelly = resolvedReturns.filter { it > 0.05 }
      val lossesForKelly = resolvedReturns.filter { it < -0.05 }
      if (report.isReentryQuant && resolvedReturns.size >= 12 && winsForKelly.isNotEmpty() && lossesForKelly.isNotEmpty()) {
        val kelly = FractionalKellyEngine.calculate(
          probabilityProfit = report.probabilityProfit ?: 0.5,
          averageWinPct = winsForKelly.average(),
          averageLossPct = lossesForKelly.map { kotlin.math.abs(it) }.average(),
          walletBalanceSol = walletBalanceSol,
          riskPerTradePct = config.riskPerTradePct,
          stopLossPct = config.stopLossPct,
          maxTradeSizeSol = config.maxTradeSizeSol,
          spendableSol = spendableSol,
          fraction = config.kellyMode.fraction,
          probabilityLoss = report.probabilityLoss,
          roundTripCostPct = previewQuote.estimatedRoundTripCostPct.coerceIn(0.0, 20.0)
        )
        sized = minOf(sized, kelly.recommendedSizeSol)
        repository.addLog(AgentType.SNIPER, LogLevel.INFO,
          "KELLY • n=${resolvedReturns.size} • full ${String.format(Locale.US, "%.2f", kelly.fullKellyFraction * 100)}% • applied ${String.format(Locale.US, "%.2f", kelly.fractionalKellyFraction * 100)}% • ${config.kellyMode.name} • size cap ${String.format(Locale.US, "%.4f", kelly.recommendedSizeSol)} SOL",
          report.mint)
      }
      if (!sized.isFinite() || sized < 0.001) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "AUTO SIZE BLOCKED • risk/fee/wallet limits produce entry below 0.001 SOL", report.mint)
        return null
      }
      return sized
    }
    if (config.tradeSizeSol > spendableSol) {
      repository.addLog(AgentType.SNIPER, LogLevel.WARN,
        "MANUAL BUY BLOCKED • requested ${String.format(Locale.US, "%.3f", config.tradeSizeSol)} SOL exceeds spendable ${String.format(Locale.US, "%.3f", spendableSol)} SOL",
        report.mint)
      return null
    }
    return config.tradeSizeSol
  }

  private suspend fun executeLiveSell(
    position: PositionEntity,
    sellPercent: Int,
    reason: String,
    config: AgentConfig,
    harvestTargetCumulativePct: Double? = null
  ) {
    if (!pendingLiveSells.add(position.id)) return
    var claimed = false
    var transactionSubmitted = false
    try {
      claimed = repository.claimPositionForSell(position.id)
      if (!claimed) return
      val apiKey = walletStore.apiKey()
      val walletAddress = walletStore.publicAddress()
      if (apiKey.isNullOrBlank() || walletAddress.isNullOrBlank()) {
        repository.addLog(AgentType.SNIPER, LogLevel.ERROR, "LIVE SELL blocked: Lightning wallet is not connected", position.contractAddress)
        return
      }
      val percent = sellPercent.coerceIn(1, 100)
      // Pre-trade RPC balance verification applies only to partial discretionary harvests;
      // emergency/full protective exits must never be blocked by a lagging RPC balance lookup.
      val requiresBalanceVerification = (reason == "DYNAMIC_HARVEST" || (reason == "TP" && percent < 100)) &&
        harvestTargetCumulativePct != null && position.initialTokenAmount != null
      if (requiresBalanceVerification) {
        val trackedRemaining = position.remainingTokenAmount
          ?.takeIf { it.isFinite() && it > 0.0 }
        val chainRemaining = lightningClient.getTokenBalance(walletAddress, position.contractAddress)
        if (trackedRemaining == null || chainRemaining == null) {
          repository.addLog(AgentType.RISK, LogLevel.ERROR,
            "HARVEST BLOCKED • cannot verify on-chain token balance against Position ID",
            position.contractAddress)
          return
        }
        val tolerance = maxOf(trackedRemaining * 0.001, 1e-9)
        if (kotlin.math.abs(chainRemaining - trackedRemaining) > tolerance) {
          repository.addLog(AgentType.RISK, LogLevel.ERROR,
            "HARVEST BLOCKED • on-chain balance differs from Position ID remainder • tracked ${String.format(Locale.US, "%.8f", trackedRemaining)} • chain ${String.format(Locale.US, "%.8f", chainRemaining)}",
            position.contractAddress)
          return
        }
      }
      val urgency = if (reason.contains("PANIC", true) || reason == "SL" || reason == "MAX_DRAWDOWN" || reason.contains("TRAILING", true) || reason == "BREAKEVEN_STOP" || reason == "LIQUIDITY_COLLAPSE") 1.0 else 0.65
      val (sellFeatures, sellLiquidityUsd) = marketContextForMint(position.contractAddress)
      val executionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct, config.priorityFeeSol, position.principalSol * percent / 100.0,
        liquidityUsd = sellLiquidityUsd, volatilityPct = sellFeatures.volatilityPct,
        urgency = urgency, networkCongestion = networkCongestionEstimate()
      )
      repository.addLog(AgentType.RISK, LogLevel.INFO,
        "EXIT EXECUTION INTELLIGENCE • execution risk score ${String.format(Locale.US, "%.1f", executionQuote.executionRiskScorePct)}% • slippage ${String.format(Locale.US, "%.1f", executionQuote.slippagePct)}% • priority fee ${String.format(Locale.US, "%.6f", executionQuote.priorityFeeSol)} SOL",
        position.contractAddress)
      val submissionStartedAt = System.currentTimeMillis()
      val result = lightningClient.trade(apiKey, "sell", position.contractAddress, "$percent%", false, executionQuote.slippagePct, executionQuote.priorityFeeSol, pumpPortalPool(position.pool))
      if (!result.isSuccess) {
        repository.addLog(AgentType.SNIPER, LogLevel.ERROR, "LIGHTNING SELL failed: ${result.error}", position.contractAddress)
        return
      }
      transactionSubmitted = true
      val signature = result.signature!!
      val sellMeta = PendingLiveSellMeta(
        reason = reason,
        sellPercent = percent,
        harvestTargetCumulativePct = harvestTargetCumulativePct,
        slippagePct = executionQuote.slippagePct,
        priorityFeeSol = executionQuote.priorityFeeSol,
        sellLiquidityUsd = sellLiquidityUsd,
        sellFeatures = sellFeatures
      )
      pendingLiveSellMeta[position.id] = sellMeta
      val submittedExecutionId = repository.recordExecution(TradeExecutionEntity(
        positionId = position.id,
        contractAddress = position.contractAddress,
        symbol = position.symbol,
        side = "SELL",
        mode = "LIVE",
        pool = position.pool,
        status = "SUBMITTED",
        requestedAmountSol = position.principalSol * percent / 100.0,
        requestedSlippagePct = executionQuote.slippagePct,
        requestedPriorityFeeSol = executionQuote.priorityFeeSol,
        estimatedPriceImpactPct = estimatePriceImpactPct(sellLiquidityUsd, position.principalSol * percent / 100.0, config),
        liquiditySnapshotUsd = sellLiquidityUsd,
        transactionSignature = signature,
        notes = "SELL $percent% ($reason) submitted; awaiting confirmation."
      ))
      val submittedRow = repository.findPendingSellExecution(position.id)
        ?: if (submittedExecutionId > 0L) TradeExecutionEntity(
          id = submittedExecutionId,
          positionId = position.id,
          contractAddress = position.contractAddress,
          symbol = position.symbol,
          side = "SELL",
          mode = "LIVE",
          pool = position.pool,
          status = "SUBMITTED",
          requestedAmountSol = position.principalSol * percent / 100.0,
          requestedSlippagePct = executionQuote.slippagePct,
          requestedPriorityFeeSol = executionQuote.priorityFeeSol,
          estimatedPriceImpactPct = estimatePriceImpactPct(sellLiquidityUsd, position.principalSol * percent / 100.0, config),
          liquiditySnapshotUsd = sellLiquidityUsd,
          transactionSignature = signature
        ) else null

      repository.addLog(AgentType.SNIPER, LogLevel.EXEC, "LIGHTNING SELL submitted • ${signature.take(10)}…", position.contractAddress)
      val confirmState = lightningClient.awaitConfirmationState(signature)
      recentConfirmationLatencyMs = (System.currentTimeMillis() - submissionStartedAt).coerceAtLeast(0L)
      when (confirmState) {
        TxConfirmationState.FAILED_ON_CHAIN -> {
          if (submittedRow != null) {
            repository.updateExecution(submittedRow.copy(status = "FAILED", notes = "On-chain SELL transaction failed."))
          }
          pendingLiveSellMeta.remove(position.id)
          repository.releasePositionSellClaim(position.id)
          exitConfirmationTracker.clear(position.id)
          repository.addLog(AgentType.RISK, LogLevel.ERROR,
            "SELL FAILED ON-CHAIN • unlocked position for retry • ${signature.take(10)}…",
            position.contractAddress)
          return
        }
        TxConfirmationState.TIMEOUT -> {
          repository.addLog(AgentType.RISK, LogLevel.WARN,
            "SELL confirmation timeout; queued for automatic reconciliation • ${signature.take(10)}…",
            position.contractAddress)
          return
        }
        TxConfirmationState.CONFIRMED -> {
          finalizeLiveSellSettlement(
            position = position,
            signature = signature,
            walletAddress = walletAddress,
            meta = sellMeta,
            submittedRow = submittedRow,
            config = config
          )
        }
      }
    } finally {
      if (claimed && !transactionSubmitted) {
        repository.releasePositionSellClaim(position.id)
        exitConfirmationTracker.clear(position.id)
      }
      pendingLiveSells.remove(position.id)
    }
  }

  private suspend fun finalizeLiveSellSettlement(
    position: PositionEntity,
    signature: String,
    walletAddress: String,
    meta: PendingLiveSellMeta,
    submittedRow: TradeExecutionEntity?,
    config: AgentConfig
  ): Boolean {
    val settlement = lightningClient.getWalletSettlement(signature, walletAddress, position.contractAddress)
    if (settlement == null) {
      repository.addLog(AgentType.RISK, LogLevel.WARN,
        "SELL confirmed on-chain; awaiting RPC settlement in reconciliation • ${signature.take(10)}…",
        position.contractAddress)
      return false
    }
    val netReceivedSol = settlement.walletDeltaSol
    var soldTokenAmount = settlement.tokenAmountDelta?.let { kotlin.math.abs(it) }
    val harvestEnabled = meta.harvestTargetCumulativePct != null && position.initialTokenAmount != null
    val remainingTokenAmount = position.remainingTokenAmount
    if (harvestEnabled && soldTokenAmount == null && (meta.sellPercent >= 100 || meta.reason == "PANIC_SELL")) {
      val chainRemaining = lightningClient.getTokenBalance(walletAddress, position.contractAddress)
      if (chainRemaining != null && remainingTokenAmount != null && remainingTokenAmount > 0.0) {
        val dust = maxOf(position.initialTokenAmount * 1e-6, 1e-9)
        soldTokenAmount = if (chainRemaining <= dust) {
          remainingTokenAmount
        } else {
          (remainingTokenAmount - chainRemaining).coerceIn(0.0, remainingTokenAmount)
        }
      }
    }
    if (harvestEnabled && (soldTokenAmount == null ||
        (settlement.tokenAmountDelta != null && settlement.tokenAmountDelta >= 0.0) ||
        remainingTokenAmount == null || remainingTokenAmount <= 0.0 ||
        soldTokenAmount > remainingTokenAmount + maxOf(remainingTokenAmount * 1e-8, 1e-12))) {
      repository.addLog(AgentType.RISK, LogLevel.ERROR,
        "HARVEST RECONCILIATION FAILED • confirmed token delta missing or inconsistent • pending reconcile",
        position.contractAddress)
      return false
    }
    val fraction = if (harvestEnabled) {
      (soldTokenAmount!! / remainingTokenAmount!!).coerceIn(0.0, 1.0)
    } else meta.sellPercent / 100.0
    if (fraction <= 0.0) {
      repository.addLog(AgentType.RISK, LogLevel.ERROR,
        "SELL settlement reported zero token movement • pending reconcile",
        position.contractAddress)
      return false
    }
    val costBasisSoldSol = position.investedSol * fraction
    val realizedNetPnlSol = netReceivedSol - costBasisSoldSol
    val realizedNetPnlPct = if (costBasisSoldSol > 0.0) realizedNetPnlSol / costBasisSoldSol * 100.0 else -100.0
    val confirmedExecution = TradeExecutionEntity(
      id = submittedRow?.id ?: 0L,
      positionId = position.id,
      contractAddress = position.contractAddress,
      symbol = position.symbol,
      side = "SELL",
      mode = "LIVE",
      pool = position.pool,
      status = "CONFIRMED",
      requestedAmountSol = position.principalSol * fraction,
      walletDeltaSol = settlement.walletDeltaSol,
      networkFeeSol = settlement.networkFeeSol,
      requestedSlippagePct = meta.slippagePct,
      requestedPriorityFeeSol = meta.priorityFeeSol,
      estimatedPriceImpactPct = estimatePriceImpactPct(meta.sellLiquidityUsd, position.principalSol * fraction, config),
      liquiditySnapshotUsd = meta.sellLiquidityUsd,
      transactionSignature = signature,
      tokenAmountDelta = settlement.tokenAmountDelta,
      effectivePriceSolPerToken = settlement.effectivePriceSolPerToken,
      parsedSlot = settlement.slot,
      parsedBlockTime = settlement.blockTime,
      parseStatus = settlement.parseStatus,
      timestampMillis = submittedRow?.timestampMillis ?: System.currentTimeMillis(),
      notes = "Confirmed SELL settlement; swap-level token delta and effective price are recorded when available."
    )
    if (submittedRow != null && submittedRow.id > 0L) {
      repository.updateExecution(confirmedExecution)
    } else {
      repository.recordExecution(confirmedExecution)
    }
    val sellMarket = repository.getMarketTicks(position.contractAddress, 1).lastOrNull()
    val poolSnapshot = riskMintPool.lastSnapshot(position.contractAddress)
    val sellPriceUsd = poolSnapshot?.priceUsd ?: sellMarket?.priceUsd
    val sellMarketCapUsd = poolSnapshot?.marketCapUsd ?: sellMarket?.marketCapUsd ?: position.currentMarketCapUsd
    val sellSnapshotLiquidity = poolSnapshot?.liquidityUsd ?: sellMarket?.liquidityUsd
    val harvestAfter = if (harvestEnabled) DynamicHarvestPolicy.reconcile(
      position.initialTokenAmount, position.confirmedSoldTokenAmount, soldTokenAmount!!
    ) else null
    val harvestSoldAfter = harvestAfter?.first
    val harvestRemainingAfter = harvestAfter?.second
    val harvestSoldPctAfter = if (harvestSoldAfter != null && position.initialTokenAmount!! > 0.0)
      harvestSoldAfter / position.initialTokenAmount * 100.0 else null
    val captureAfter = if (harvestEnabled) ProfitCaptureAnalytics.calculate(
      position.originalInvestedSol.takeIf { it > 0.0 } ?: position.investedSol,
      position.realizedPnlSol + realizedNetPnlSol,
      position.entryMarketCapUsd,
      position.peakMarketCapUsd
    ) else null
    recordLifecycleSnapshot(
      positionId = position.id, mint = position.contractAddress, symbol = position.symbol,
      pool = position.pool, mode = "LIVE", eventType = "SELL",
      executionPriceSolPerToken = settlement.effectivePriceSolPerToken,
      tokenAmountDelta = settlement.tokenAmountDelta ?: soldTokenAmount?.let { -it },
      walletDeltaSol = settlement.walletDeltaSol, networkFeeSol = settlement.networkFeeSol,
      netPnlSol = realizedNetPnlSol, marketPriceUsd = sellPriceUsd,
      marketCapUsd = sellMarketCapUsd, liquidityUsd = sellSnapshotLiquidity,
      momentumPct = meta.sellFeatures.momentumPct, volatilityPct = meta.sellFeatures.volatilityPct,
      liquidityChangePct = meta.sellFeatures.liquidityChangePct,
      probabilityProfit = null, expectedNetReturnPct = null,
      predictionId = position.predictionId, transactionSignature = signature,
      marketTimestampMillis = poolSnapshot?.fetchedAtMillis ?: sellMarket?.timestampMillis,
      blockId = poolSnapshot?.blockId,
      marketContextSource = "PublicNode RPC / last pool snapshot",
      initialTokenAmount = position.initialTokenAmount,
      cumulativeSoldTokenAmount = harvestSoldAfter,
      remainingTokenAmount = harvestRemainingAfter,
      cumulativeSoldPct = harvestSoldPctAfter,
      remainingPct = harvestSoldPctAfter?.let { (100.0 - it).coerceIn(0.0, 100.0) },
      lastQuantSellTargetPct = meta.harvestTargetCumulativePct,
      peakMarketCapUsd = position.peakMarketCapUsd,
      profitCaptureEfficiencyPct = captureAfter?.efficiencyPct,
      missedUpsideSol = if (meta.harvestTargetCumulativePct != null &&
        meta.harvestTargetCumulativePct >= 100.0 && harvestRemainingAfter != null &&
        harvestRemainingAfter <= maxOf(position.initialTokenAmount!! * 1e-8, 1e-12))
        captureAfter?.missedUpsideSol else null
    )
    repository.addLog(AgentType.SNIPER, LogLevel.INFO,
      "LIVE SETTLEMENT • net received ${String.format(Locale.US, "%.6f", netReceivedSol)} SOL • network fee ${String.format(Locale.US, "%.6f", settlement.networkFeeSol)} SOL • net PnL ${formatSignedSol(realizedNetPnlSol)}",
      position.contractAddress)
    if (meta.reason.equals("CAPITAL_ROTATION", ignoreCase = true)) {
      capitalRotationLiveSettlements[position.id] = netReceivedSol to settlement.networkFeeSol
    }
    processClosedPosition(
      position, realizedNetPnlPct, realizedNetPnlSol, fraction, meta.reason, config,
      alreadyClaimed = true,
      harvestSoldTokenAmount = if (harvestEnabled) soldTokenAmount else null,
      harvestTargetCumulativePct = meta.harvestTargetCumulativePct,
      harvestMarketCapUsd = sellMarketCapUsd
    )
    pendingLiveSellMeta.remove(position.id)
    lastPendingSellReconcileAt.remove(position.id)
    return true
  }

  private suspend fun reconcilePendingLiveSell(
    position: PositionEntity,
    config: AgentConfig,
    manualTrigger: Boolean
  ) {
    if (position.isPaper || position.status != "PENDING_SELL") return
    if (!pendingLiveSells.add(position.id)) return
    try {
      val nowMs = System.currentTimeMillis()
      if (!manualTrigger) {
        val lastCheck = lastPendingSellReconcileAt[position.id] ?: 0L
        if (nowMs - lastCheck < 3_000L) return
      }
      lastPendingSellReconcileAt[position.id] = nowMs

      val walletAddress = walletStore.publicAddress()
      if (walletAddress.isNullOrBlank()) {
        if (manualTrigger) {
          repository.releasePositionSellClaim(position.id)
          repository.addLog(AgentType.RISK, LogLevel.WARN,
            "PENDING SELL unlocked • Lightning wallet unavailable", position.contractAddress)
        }
        return
      }

      val pendingExec = repository.findPendingSellExecution(position.id)
      val signature = pendingExec?.transactionSignature?.takeIf { it.isNotBlank() }
      if (signature == null) {
        if (manualTrigger) {
          val chainBal = lightningClient.getTokenBalance(walletAddress, position.contractAddress)
          if (chainBal != null && chainBal <= 1e-9) {
            processClosedPosition(
              position = position,
              exitPnlPct = position.pnlPct,
              exitPnlSol = position.pnlSol - position.realizedPnlSol,
              sellFraction = 1.0,
              reason = "RECONCILED_CHAIN_ZERO",
              config = config,
              alreadyClaimed = true,
              harvestSoldTokenAmount = position.remainingTokenAmount,
              harvestTargetCumulativePct = position.initialTokenAmount?.let { 100.0 },
              harvestMarketCapUsd = position.currentMarketCapUsd
            )
            repository.addLog(AgentType.RISK, LogLevel.INFO,
              "PENDING SELL reconciled • on-chain balance is zero; position closed", position.contractAddress)
          } else {
            repository.releasePositionSellClaim(position.id)
            repository.addLog(AgentType.RISK, LogLevel.WARN,
              "PENDING SELL unlocked back to OPEN • no pending tx signature found", position.contractAddress)
          }
        }
        return
      }

      val (sellFeatures, sellLiquidityUsd) = marketContextForMint(position.contractAddress)
      val resolvedMeta = pendingLiveSellMeta[position.id] ?: run {
        val notes = pendingExec.notes.orEmpty()
        val parsedPct = Regex("""SELL (\d+)%""").find(notes)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 100
        val parsedReason = Regex("""\(([^)]+)\)""").find(notes)?.groupValues?.getOrNull(1) ?: "SELL_RECONCILED"
        PendingLiveSellMeta(
          reason = parsedReason,
          sellPercent = parsedPct.coerceIn(1, 100),
          harvestTargetCumulativePct = if (position.initialTokenAmount != null && parsedPct >= 100) 100.0 else null,
          slippagePct = pendingExec.requestedSlippagePct,
          priorityFeeSol = pendingExec.requestedPriorityFeeSol ?: config.priorityFeeSol,
          sellLiquidityUsd = pendingExec.liquiditySnapshotUsd ?: sellLiquidityUsd,
          sellFeatures = sellFeatures
        )
      }

      when (val chainState = lightningClient.getSignatureChainState(signature)) {
        SignatureChainState.CONFIRMED -> {
          finalizeLiveSellSettlement(
            position = position,
            signature = signature,
            walletAddress = walletAddress,
            meta = resolvedMeta,
            submittedRow = pendingExec,
            config = config
          )
        }
        SignatureChainState.FAILED_ON_CHAIN -> {
          repository.updateExecution(pendingExec.copy(status = "FAILED", notes = "On-chain SELL failed during reconciliation."))
          pendingLiveSellMeta.remove(position.id)
          lastPendingSellReconcileAt.remove(position.id)
          repository.releasePositionSellClaim(position.id)
          repository.addLog(AgentType.RISK, LogLevel.ERROR,
            "PENDING SELL failed on-chain • unlocked back to OPEN • ${signature.take(10)}…",
            position.contractAddress)
        }
        SignatureChainState.PENDING, SignatureChainState.UNKNOWN -> {
          val ageMs = nowMs - pendingExec.timestampMillis
          val expired = ageMs > 90_000L || (manualTrigger && chainState == SignatureChainState.UNKNOWN && ageMs > 25_000L)
          if (expired) {
            val chainBal = lightningClient.getTokenBalance(walletAddress, position.contractAddress)
            if (chainBal != null && chainBal > 1e-9) {
              repository.updateExecution(pendingExec.copy(status = "FAILED", notes = "SELL transaction expired/dropped; tokens still in wallet."))
              pendingLiveSellMeta.remove(position.id)
              lastPendingSellReconcileAt.remove(position.id)
              repository.releasePositionSellClaim(position.id)
              repository.addLog(AgentType.RISK, LogLevel.WARN,
                "PENDING SELL unlocked • tx expired and tokens remain on-chain", position.contractAddress)
            } else if (manualTrigger && chainBal != null && chainBal <= 1e-9) {
              repository.updateExecution(pendingExec.copy(status = "CONFIRMED", notes = "Reconciled: on-chain token balance is zero."))
              pendingLiveSellMeta.remove(position.id)
              lastPendingSellReconcileAt.remove(position.id)
              processClosedPosition(
                position = position,
                exitPnlPct = position.pnlPct,
                exitPnlSol = position.pnlSol - position.realizedPnlSol,
                sellFraction = 1.0,
                reason = resolvedMeta.reason,
                config = config,
                alreadyClaimed = true,
                harvestSoldTokenAmount = position.remainingTokenAmount,
                harvestTargetCumulativePct = position.initialTokenAmount?.let { 100.0 },
                harvestMarketCapUsd = position.currentMarketCapUsd
              )
              repository.addLog(AgentType.RISK, LogLevel.INFO,
                "PENDING SELL reconciled • on-chain balance zero; position closed", position.contractAddress)
            }
          }
        }
      }
    } finally {
      pendingLiveSells.remove(position.id)
    }
  }

  private fun estimatePriceImpactPct(
    liquidityUsd: Double?,
    orderSizeSol: Double,
    config: AgentConfig
  ): Double? {
    val liquidity = liquidityUsd?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    if (orderSizeSol <= 0.0 || config.solPriceUsd <= 0.0) return null
    val oneSideReserveUsd = liquidity / 2.0
    val notionalUsd = orderSizeSol * config.solPriceUsd
    return (notionalUsd / (oneSideReserveUsd + notionalUsd) * 100.0).takeIf { it.isFinite() }
  }

  private suspend fun marketContextForMint(mint: String): Pair<MarketFeatures, Double?> {
    val history = repository.getMarketTicks(mint, limit = 45)
    val features = MarketIntelligenceEngine.analyze(history.map {
      MarketTick(
        timestampMillis = it.timestampMillis,
        price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
        liquidityUsd = it.liquidityUsd,
        buyVolumeUsd = it.buyVolumeUsd,
        sellVolumeUsd = it.sellVolumeUsd,
        buyCount = it.buyCount,
        sellCount = it.sellCount,
        source = it.source
      )
    })
    return features to history.lastOrNull()?.liquidityUsd
  }

  private fun networkCongestionEstimate(): Double =
    ((recentConfirmationLatencyMs - 1_000L).toDouble() / 9_000.0).coerceIn(0.0, 1.0)

  private fun pumpPortalPool(pool: String): String = when {
    pool.contains("raydium", true) -> "raydium"
    pool.contains("pumpswap", true) -> "pump-amm"
    pool.contains("pump", true) -> "pump"
    else -> "auto"
  }

  private fun resolveTotalSupply(
    mint: String,
    explicitSupply: Double? = null,
    knownMarketCapUsd: Double? = null,
    knownPriceUsd: Double? = null,
    fromChain: Boolean = false
  ): Double? {
    if (!fromChain && riskMintPool.hasOnChainTotalSupply(mint)) {
      riskMintPool.getCachedTotalSupply(mint)?.takeIf { it.isFinite() && it > 0.0 }?.let {
        return it
      }
    }
    explicitSupply?.takeIf { it.isFinite() && it > 0.0 }?.let {
      riskMintPool.cacheTotalSupply(mint, it, fromChain = fromChain)
      return it
    }
    riskMintPool.getCachedTotalSupply(mint)?.takeIf { it.isFinite() && it > 0.0 }?.let {
      return it
    }
    if (knownMarketCapUsd != null && knownMarketCapUsd.isFinite() && knownMarketCapUsd > 0.0 &&
      knownPriceUsd != null && knownPriceUsd.isFinite() && knownPriceUsd > 0.0
    ) {
      val derived = knownMarketCapUsd / knownPriceUsd
      if (derived.isFinite() && derived > 0.0) {
        riskMintPool.cacheTotalSupply(mint, derived, fromChain = false)
        return derived
      }
    }
    return null
  }

  private suspend fun resolveMarketCapUsd(
    position: PositionEntity,
    priceUsd: Double
  ): Double? {
    if (!priceUsd.isFinite() || priceUsd <= 0.0) return null
    val cachedSupply = position.totalSupply?.takeIf { it.isFinite() && it > 0.0 }
      ?: riskMintPool.getCachedTotalSupply(position.contractAddress)
    if (cachedSupply != null && cachedSupply.isFinite() && cachedSupply > 0.0) {
      riskMintPool.cacheTotalSupply(position.contractAddress, cachedSupply)
      return (priceUsd * cachedSupply).takeIf { it.isFinite() && it > 0.0 }
    }
    val recentTicks = repository.getMarketTicks(position.contractAddress, 25)
    val matchingTick = recentTicks.lastOrNull {
      it.marketCapUsd.isFinite() && it.marketCapUsd > 0.0 &&
        it.priceUsd != null && it.priceUsd.isFinite() && it.priceUsd > 0.0
    }
    if (matchingTick != null) {
      val derivedSupply = matchingTick.marketCapUsd / matchingTick.priceUsd!!
      if (derivedSupply.isFinite() && derivedSupply > 0.0) {
        riskMintPool.cacheTotalSupply(position.contractAddress, derivedSupply)
        return (priceUsd * derivedSupply).takeIf { it.isFinite() && it > 0.0 }
      }
    }
    return null
  }

  private suspend fun syncLiveSolPrice(solPriceUsd: Double, config: AgentConfig) {
    if (!solPriceUsd.isFinite() || solPriceUsd !in 5.0..5_000.0) return
    lastSolPriceSyncAtMs = System.currentTimeMillis()
    if (kotlin.math.abs(solPriceUsd - config.solPriceUsd) >= 0.05) {
      _currentConfig.value = _currentConfig.value.copy(solPriceUsd = solPriceUsd)
      preferences.updateSolPriceUsd(solPriceUsd)
    }
    repository.recalibrateUntradedPaperBaseline(solPriceUsd)
  }

  private suspend fun logThrottledRiskWarning(
    key: String,
    nowMillis: Long,
    message: String,
    contractAddress: String? = key
  ) {
    val lastWarning = lastRiskDataWarningAt[key] ?: 0L
    if (nowMillis - lastWarning >= 15_000L) {
      lastRiskDataWarningAt[key] = nowMillis
      repository.addLog(AgentType.RISK, LogLevel.WARN, message, contractAddress)
    }
  }

  private suspend fun refreshBacktestTournamentSummary(
    config: AgentConfig,
    force: Boolean = false
  ) {
    val now = System.currentTimeMillis()
    if (!force && now - lastBacktestSummaryAtMs < 60_000L) return
    val ticks = repository.getRecentMarketHistory(2_000)
    if (ticks.size < 4) return
    val historyByMint = ticks.groupBy { it.mint }.mapValues { (_, list) ->
      list.map {
        MarketTick(
          timestampMillis = it.timestampMillis,
          price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
          liquidityUsd = it.liquidityUsd,
          buyVolumeUsd = it.buyVolumeUsd,
          sellVolumeUsd = it.sellVolumeUsd,
          buyCount = it.buyCount,
          sellCount = it.sellCount,
          source = it.source
        )
      }
    }
    val roundTripCostPct = (2.0 + config.slippagePct.coerceIn(0.0, 25.0) * 0.1).coerceIn(1.0, 10.0)
    val results = BacktestEngine.run(historyByMint, roundTripCostPct = roundTripCostPct)
    val ranking = StrategyTournament.rank(results)
    val champion = ranking.firstOrNull() ?: return
    lastBacktestSummaryAtMs = now
    val pfText = if (champion.profitFactor.isFinite()) {
      String.format(Locale.US, "%.2f", champion.profitFactor)
    } else "INF"
    _marketIntelligence.value = _marketIntelligence.value.copy(
      backtestTrades = champion.trades,
      profitFactor = champion.profitFactor,
      championStrategyId = champion.strategyId,
      expectancyPct = champion.expectancyPct,
      winRatePct = champion.winRatePct,
      eligibleForPromotion = champion.eligibleForPromotion
    )
    repository.addLog(
      AgentType.ANALYST,
      LogLevel.INFO,
      "QUANT BACKTEST • champion ${champion.strategyId} • backtest n=${champion.trades} • PF=$pfText • win ${String.format(Locale.US, "%.1f", champion.winRatePct)}% • EV ${formatSignedPct(champion.expectancyPct)} • ${if (champion.eligibleForPromotion) "ELIGIBLE" else "COLLECTING"}"
    )
  }

  private suspend fun refreshCalibrationSummaryFromDb(mode: String) {
    val prior = repository.getRecentPredictions(500).filter {
      it.outcomeNetReturnPct != null && it.mode == mode
    }
    val returns = prior.mapNotNull { it.outcomeNetReturnPct?.takeIf { value -> value.isFinite() } }
    val wins = returns.filter { it > 0.05 }
    val losses = returns.filter { it < -0.05 }
    val base = ProbabilityEngine.estimate(
      wins = wins.size,
      losses = losses.size,
      other = returns.size - wins.size - losses.size,
      averageWinPct = wins.average().takeIf { it.isFinite() } ?: 0.0,
      averageLossPct = losses.map { kotlin.math.abs(it) }.average().takeIf { it.isFinite() } ?: 0.0,
      roundTripCostPct = 0.0
    )
    val conditioned = ProbabilityEngine.estimateConditioned(
      base = base,
      resolved = prior,
      mint = "",
      regime = MarketRegime.SIDEWAYS,
      momentumPct = 0.0,
      volatilityPct = 0.0,
      liquidityChangePct = 0.0
    )
    _marketIntelligence.value = _marketIntelligence.value.copy(
      resolvedSampleCount = returns.size,
      calibrationBrierScore = conditioned.calibrationBrierScore
    )
  }

  private suspend fun peakCaptureProfile(isPaper: Boolean): PeakCaptureLearningProfile {
    val cached = if (isPaper) cachedPaperPeakLearning else cachedLivePeakLearning
    if (cached != null) return cached
    val computed = PeakCaptureLearning.calibrate(repository.getClosedPositionsOnce(isPaper))
    if (isPaper) cachedPaperPeakLearning = computed else cachedLivePeakLearning = computed
    return computed
  }

  private suspend fun pollOpenPositions() {
    val nowAtStart = System.currentTimeMillis()
    reentryRiskWatchlist.entries.removeIf {
      !it.value.deferred.isActive || (nowAtStart - it.value.queuedAtMillis > 20_000L)
    }

    val config = _currentConfig.value
    val isPaper = !config.isLiveMode
    val allActive = repository.getActivePositionsOnce(isPaper = isPaper)
    val protectedMints = LinkedHashSet<String>().apply {
      allActive.forEach { add(it.contractAddress.lowercase(Locale.US)) }
      reentryRiskWatchlist.keys.forEach { add(it.lowercase(Locale.US)) }
    }
    // Prune stale in-memory metadata safely without evicting active positions or queued watchlist mints.
    lastRiskDataWarningAt.entries.removeIf { (k, ts) ->
      nowAtStart - ts > 5 * 60_000L && k.lowercase(Locale.US) !in protectedMints
    }
    if (mintEntryMutexes.size > 128) {
      mintEntryMutexes.entries.removeIf { (mint, m) ->
        !m.isLocked && mint.lowercase(Locale.US) !in protectedMints && !analystIntakeQueue.containsMint(mint)
      }
    }
    if (!isPaper) {
      allActive.filter { it.status == "PENDING_SELL" }.forEach { pending ->
        if (reconcilingPendingSellIds.add(pending.id)) {
          scope.launch {
            try {
              reconcilePendingLiveSell(pending, config, manualTrigger = false)
            } finally {
              reconcilingPendingSellIds.remove(pending.id)
            }
          }
        }
      }
    }
    val activePositions = allActive.filter { it.status == "OPEN" }
    activePositions.forEach { pos ->
      riskMintPool.cacheTotalSupply(pos.contractAddress, pos.totalSupply)
      riskMintPool.seedBaselineMarketCapIfAbsent(pos.contractAddress, pos.entryMarketCapUsd)
    }
    val openByMint = activePositions.distinctBy { it.contractAddress.lowercase() }
    val watchEntries = reentryRiskWatchlist.entries.filter { it.value.deferred.isActive }
      .sortedBy { it.value.queuedAtMillis }

    // Active RISK mint pool: max 30 distinct mints. OPEN positions enter on BUY,
    // remaining slots serve queued re-entry watches; exited positions leave the batch on SELL.
    val prioritizedMints = riskMintPool.syncPool(
      activeMints = openByMint.map { it.contractAddress },
      watchMints = watchEntries.map { it.value.canonicalMint }
    )
    if (prioritizedMints.isEmpty()) {
      if (nowAtStart - lastSolPriceSyncAtMs >= SOL_PRICE_REFRESH_INTERVAL_MS) {
        val rpcSolBatch = onChainRiskClient.fetchMarketsBatch(
          mints = emptyList(),
          knownSolPriceUsd = config.solPriceUsd,
          includeSolPrice = true
        )
        val pythSol = rpcSolBatch.resolvedSolPriceUsd
        if (pythSol != null && pythSol.isFinite() && pythSol in 5.0..5_000.0) {
          syncLiveSolPrice(pythSol, config)
          _status.value = _status.value.copy(
            riskPoolCount = 0,
            riskLastQuoteAtMs = System.currentTimeMillis(),
            riskLastBlockId = rpcSolBatch.slot ?: _status.value.riskLastBlockId,
            riskLastError = null
          )
        } else {
          _status.value = _status.value.copy(
            riskPoolCount = 0,
            riskLastError = rpcSolBatch.errorMessage
          )
        }
      } else {
        _status.value = _status.value.copy(
          riskPoolCount = 0,
          riskLastError = null
        )
      }
      return
    }

    val phase1Snapshots = linkedMapOf<String, JupiterRiskSnapshot>()
    val onChainByMint = linkedMapOf<String, OnChainRiskSnapshot>()
    var primaryError: String? = null

    // 100% Free PublicNode On-Chain Lane ONLY: https://solana-rpc.publicnode.com (1 RPS, Batch 30)
    // No fallback providers (no mainnet-beta, no Jupiter, no DexScreener).
    val onChainBatch = onChainRiskClient.fetchMarketsBatch(
      mints = prioritizedMints,
      knownSolPriceUsd = config.solPriceUsd,
      includeSolPrice = true
    )
    val effectiveConfig = onChainBatch.resolvedSolPriceUsd
      ?.takeIf { it.isFinite() && it in 5.0..5_000.0 }
      ?.let { liveSol ->
        syncLiveSolPrice(liveSol, config)
        _currentConfig.value
      } ?: config

    onChainBatch.snapshots.forEach { (mintKey, rpcSnap) ->
      onChainByMint[mintKey] = rpcSnap
      riskMintPool.cacheTotalSupply(rpcSnap.mint, rpcSnap.totalSupply, fromChain = true)
      phase1Snapshots[mintKey] = JupiterRiskSnapshot(
        mint = rpcSnap.mint,
        priceUsd = rpcSnap.priceUsd,
        liquidityUsd = rpcSnap.liquidityUsd,
        blockId = rpcSnap.slot,
        priceChange24hPct = null,
        quoteCreatedAtMillis = rpcSnap.fetchedAtMillis,
        fetchedAtMillis = rpcSnap.fetchedAtMillis,
        isConfirmed = rpcSnap.confirmed
      )
    }
    if (phase1Snapshots.isEmpty() && onChainBatch.errorMessage != null) {
      primaryError = onChainBatch.errorMessage
      logThrottledRiskWarning(
        key = "__rpc_risk_batch_error__",
        nowMillis = System.currentTimeMillis(),
        message = "RISK PUBLICNODE RPC (30/1 RPS) • $primaryError",
        contractAddress = null
      )
      _status.value = _status.value.copy(
        riskPoolCount = riskMintPool.activeSize(),
        riskLastError = primaryError
      )
    }

    if (phase1Snapshots.isNotEmpty()) {
      val phase1MaxAt = phase1Snapshots.values.maxOf { it.fetchedAtMillis }
      val phase1Slot = onChainBatch.slot ?: phase1Snapshots.values.mapNotNull { it.blockId }.maxOrNull()
      _status.value = _status.value.copy(
        riskPoolCount = riskMintPool.activeSize(),
        riskLastQuoteAtMs = maxOf(_status.value.riskLastQuoteAtMs ?: 0L, phase1MaxAt),
        riskLastBlockId = maxOf(_status.value.riskLastBlockId ?: 0L, phase1Slot ?: 0L).takeIf { it > 0L },
        riskLastError = null
      )
      evaluatePollBatchForMints(
        targetSnapshots = phase1Snapshots,
        onChainByMint = onChainByMint,
        targetPositions = activePositions.filter { phase1Snapshots.containsKey(it.contractAddress.lowercase(Locale.US)) },
        targetWatches = watchEntries.filter { phase1Snapshots.containsKey(it.key.lowercase(Locale.US)) },
        effectiveConfig = effectiveConfig,
        reportMissingAsUnavailable = false
      )
    }

    val remainingPositions = activePositions.filter { !phase1Snapshots.containsKey(it.contractAddress.lowercase(Locale.US)) }
    val remainingWatches = watchEntries.filter { it.value.deferred.isActive }
    if (!onChainBatch.rateLimited && onChainBatch.errorMessage == null && remainingWatches.isNotEmpty()) {
      val polledMintKeys = prioritizedMints.mapTo(HashSet()) { it.lowercase(Locale.US) }
      remainingWatches.forEach { (watchMintKey, watch) ->
        if (watchMintKey.lowercase(Locale.US) in polledMintKeys) {
          watch.deferred.complete(
            JupiterRiskMarketData(
              symbol = watch.symbol,
              liquidityUsd = 0.0,
              marketCapUsd = 0.0,
              priceUsd = null,
              pool = "Unknown",
              sourceTag = "RPC_MISS",
              hasDirectLiquidity = false,
              cleanRpcMiss = true
            )
          )
        }
      }
    }
    if (remainingPositions.isNotEmpty() || remainingWatches.isNotEmpty()) {
      evaluatePollBatchForMints(
        targetSnapshots = emptyMap(),
        onChainByMint = onChainByMint,
        targetPositions = remainingPositions,
        targetWatches = remainingWatches.filter { it.value.deferred.isActive },
        effectiveConfig = effectiveConfig,
        reportMissingAsUnavailable = true
      )
    }
  }

  private suspend fun evaluatePollBatchForMints(
    targetSnapshots: Map<String, JupiterRiskSnapshot>,
    onChainByMint: Map<String, OnChainRiskSnapshot>,
    targetPositions: List<PositionEntity>,
    targetWatches: List<Map.Entry<String, ReentryRiskWatch>>,
    effectiveConfig: AgentConfig,
    reportMissingAsUnavailable: Boolean
  ) {
    val now = System.currentTimeMillis()
    val maxSnapshotAgeMs = 8_000L
    val acceptedByMint = linkedMapOf<String, CachedRiskQuote>()
    val positionsByMint = targetPositions.groupBy { it.contractAddress.lowercase(Locale.US) }

    for ((mintKey, positionsForMint) in positionsByMint) {
      val rawSnapshot = targetSnapshots[mintKey]
      if (rawSnapshot == null) {
        if (reportMissingAsUnavailable) {
          positionsForMint.forEach { pos ->
            exitConfirmationTracker.resetOnInvalidQuote(pos.id)
            val unsupportedQuote = onChainRiskClient.unsupportedQuoteMint(pos.contractAddress)
            if (unsupportedQuote != null) {
              logThrottledRiskWarning(
                key = pos.contractAddress,
                nowMillis = now,
                message = "RISK UNSUPPORTED QUOTE • ${pos.symbol} • Pump.fun curve uses non-SOL/USDC quote (${unsupportedQuote.take(6)}...)"
              )
            } else {
              logThrottledRiskWarning(
                key = pos.contractAddress,
                nowMillis = now,
                message = "RISK DATA UNAVAILABLE • ${pos.symbol} • no valid PublicNode RPC quote in batch (${riskMintPool.totalPooledSize()}/${SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH})"
              )
            }
          }
        }
        continue
      }
      val ageMs = now - rawSnapshot.fetchedAtMillis
      if (ageMs < 0L || ageMs > maxSnapshotAgeMs) {
        positionsForMint.forEach { pos ->
          exitConfirmationTracker.resetOnInvalidQuote(pos.id)
          repository.addLog(
            AgentType.RISK,
            LogLevel.WARN,
            "RISK DATA STALE • ${pos.symbol} • age ${ageMs}ms; exit evaluation skipped",
            pos.contractAddress
          )
        }
        continue
      }
      val onChainMeta = onChainByMint[mintKey]
      val computedMarketCapUsd = onChainMeta?.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }
        ?: positionsForMint.firstNotNullOfOrNull { resolveMarketCapUsd(it, rawSnapshot.priceUsd) }
      if (computedMarketCapUsd == null) {
        positionsForMint.forEach { pos ->
          exitConfirmationTracker.resetOnInvalidQuote(pos.id)
          logThrottledRiskWarning(
            key = pos.contractAddress,
            nowMillis = now,
            message = "RISK MC UNAVAILABLE • ${pos.symbol} • usdPrice=${String.format(Locale.US, "%.8g", rawSnapshot.priceUsd)} missing totalSupply baseline"
          )
        }
        continue
      }
      val (acceptStatus, cachedQuote) = riskMintPool.acceptQuote(rawSnapshot, computedMarketCapUsd)
      if (acceptStatus == RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING) {
        positionsForMint.forEach { pos ->
          logThrottledRiskWarning(
            key = "${pos.contractAddress}_mc_spike",
            nowMillis = now,
            message = "RISK SPIKE GUARD • ${pos.symbol} • unconfirmed MC spike (${formatCompact(computedMarketCapUsd)}) awaiting 2nd slot confirmation"
          )
        }
        continue
      }
      if (acceptStatus != RiskPoolAcceptStatus.ACCEPTED || cachedQuote == null) {
        positionsForMint.forEach { pos ->
          exitConfirmationTracker.resetOnInvalidQuote(pos.id)
          logThrottledRiskWarning(
            key = pos.contractAddress,
            nowMillis = now,
            message = "RISK STALE SLOT IGNORED • ${pos.symbol} • slot ${rawSnapshot.blockId} < last accepted slot"
          )
        }
        continue
      }
      acceptedByMint[mintKey] = cachedQuote
    }

    for ((mint, watch) in targetWatches) {
      val mintKey = mint.lowercase(Locale.US)
      val onChainMeta = onChainByMint[mintKey]
      val alreadyAccepted = acceptedByMint[mintKey]
      if (alreadyAccepted != null) {
        val hasDirectLiquidity = alreadyAccepted.liquidityUsd != null && alreadyAccepted.liquidityUsd > 0.0
        val resolvedLiquidity = alreadyAccepted.liquidityUsd
          ?: repository.getMarketTicks(mint, 10).let { ticks ->
            ticks.lastOrNull { it.liquidityUsd > 0.0 }?.liquidityUsd
          }
          ?: 0.0
        watch.deferred.complete(JupiterRiskMarketData(
          symbol = watch.symbol,
          liquidityUsd = resolvedLiquidity,
          marketCapUsd = alreadyAccepted.marketCapUsd,
          priceUsd = alreadyAccepted.priceUsd,
          pool = watch.pool,
          totalSupply = onChainMeta?.totalSupply ?: riskMintPool.getCachedTotalSupply(mint),
          totalSupplyFromChain = onChainMeta?.totalSupply != null || riskMintPool.hasOnChainTotalSupply(mint),
          blockId = alreadyAccepted.blockId,
          quoteCreatedAtMillis = alreadyAccepted.quoteCreatedAtMillis,
          fetchedAtMillis = alreadyAccepted.fetchedAtMillis,
          hasDirectLiquidity = hasDirectLiquidity,
          sourceTag = onChainMeta?.sourceTag ?: "RPC_ONCHAIN"
        ))
        continue
      }
      val rawSnapshot = targetSnapshots[mintKey] ?: continue
      val supply = resolveTotalSupply(mint, onChainMeta?.totalSupply ?: watch.totalSupply)
        ?: repository.getMarketTicks(mint, 10).lastOrNull {
          it.marketCapUsd > 0.0 && it.priceUsd != null && it.priceUsd > 0.0
        }?.let { it.marketCapUsd / it.priceUsd!! }
      val mc = onChainMeta?.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }
        ?: if (supply != null && supply > 0.0) {
          (rawSnapshot.priceUsd * supply).takeIf { it.isFinite() && it > 0.0 }
        } else {
          null
        }
      if (mc == null || !mc.isFinite() || mc <= 0.0) {
        continue
      }
      val (status, acceptedQuote) = riskMintPool.acceptQuote(rawSnapshot, mc)
      if (status != RiskPoolAcceptStatus.ACCEPTED || acceptedQuote == null) continue
      val directLiq = acceptedQuote.liquidityUsd ?: rawSnapshot.liquidityUsd
      val hasDirectLiquidity = directLiq != null && directLiq > 0.0
      val resolvedLiquidity = directLiq
        ?: repository.getMarketTicks(mint, 10).let { ticks ->
          ticks.lastOrNull { it.liquidityUsd > 0.0 }?.liquidityUsd
        }
        ?: 0.0
      watch.deferred.complete(JupiterRiskMarketData(
        symbol = watch.symbol,
        liquidityUsd = resolvedLiquidity,
        marketCapUsd = acceptedQuote.marketCapUsd,
        priceUsd = acceptedQuote.priceUsd,
        pool = watch.pool,
        totalSupply = onChainMeta?.totalSupply ?: supply ?: riskMintPool.getCachedTotalSupply(mint),
        totalSupplyFromChain = onChainMeta?.totalSupply != null || riskMintPool.hasOnChainTotalSupply(mint),
        blockId = acceptedQuote.blockId ?: rawSnapshot.blockId,
        quoteCreatedAtMillis = acceptedQuote.quoteCreatedAtMillis ?: rawSnapshot.quoteCreatedAtMillis,
        fetchedAtMillis = acceptedQuote.fetchedAtMillis,
        hasDirectLiquidity = hasDirectLiquidity,
        sourceTag = onChainMeta?.sourceTag ?: "RPC_ONCHAIN"
      ))
    }

    val mintEntriesToEvaluate = positionsByMint.entries.filter { acceptedByMint.containsKey(it.key) }
    if (mintEntriesToEvaluate.isEmpty()) return

    coroutineScope {
      mintEntriesToEvaluate.map { (mintKey, positionsForMint) ->
        async {
          val cachedQuote = acceptedByMint[mintKey] ?: return@async
          val rawSnapshot = targetSnapshots[mintKey]
          val onChainMeta = onChainByMint[mintKey]
          val sourceBucket = onChainMeta?.sourceTag ?: "RPC_ONCHAIN"
          val tickSource = onChainMeta?.sourceTag ?: "RPC_ONCHAIN"
          val primaryMintAddress = positionsForMint.first().contractAddress

          riskEvalMutexForMint(mintKey).withLock {
            val evalNow = System.currentTimeMillis()
            val isConfirmedSnapshot = rawSnapshot?.isConfirmed == true
            if (!isConfirmedSnapshot && shouldSkipSameSlotEcho(mintKey, cachedQuote.blockId, evalNow)) return@withLock
            lastRiskEvalByMint[mintKey] = evalNow to cachedQuote.blockId
            val reportedLiquidityForCollapse = rawSnapshot?.liquidityUsd ?: 0.0
            val liquidityHistory = riskMintPool.recordLiquiditySample(
              mint = primaryMintAddress,
              reportedLiquidityUsd = rawSnapshot?.liquidityUsd,
              sourceTag = sourceBucket
            )
            val persistedLiquidity = cachedQuote.liquidityUsd
              ?: repository.getMarketTicks(primaryMintAddress, 10).let { ticks ->
                ticks.lastOrNull { it.liquidityUsd > 0.0 }?.liquidityUsd
              }
              ?: 0.0

            repository.recordMarketTick(com.example.data.local.MarketTickEntity(
              mint = primaryMintAddress,
              timestampMillis = cachedQuote.fetchedAtMillis,
              priceUsd = cachedQuote.priceUsd,
              marketCapUsd = cachedQuote.marketCapUsd,
              liquidityUsd = persistedLiquidity,
              buyVolumeUsd = 0.0,
              sellVolumeUsd = 0.0,
              buyCount = 0,
              sellCount = 0,
              source = tickSource
            ))
            for (position in positionsForMint) {
              evaluateRiskOnMarketUpdate(
                position = position,
                marketCapUsd = cachedQuote.marketCapUsd,
                reportedLiquidityForCollapseUsd = reportedLiquidityForCollapse,
                jupiterLiquidityHistory = liquidityHistory,
                displayLiquidityUsd = persistedLiquidity,
                config = effectiveConfig,
                sameMintActivePositions = positionsForMint
              )
            }
          }
        }
      }.awaitAll()
    }
  }

  private fun riskEvalMutexForMint(mintLower: String): Mutex =
    riskMintEvalMutexes.getOrPut(mintLower) { Mutex() }

  private fun shouldSkipSameSlotEcho(mintLower: String, slot: Long?, nowMs: Long): Boolean {
    if (slot == null) return false
    val (prevAt, prevSlot) = lastRiskEvalByMint[mintLower] ?: return false
    return prevSlot != null && slot == prevSlot && (nowMs - prevAt) < 850L
  }

  private fun dispatchRealtimeOnChainSnapshot(rpcSnap: OnChainRiskSnapshot) {
    if (stoppingInProgress || !_currentConfig.value.engineEnabled) return
    val mintKey = rpcSnap.mint.lowercase(Locale.US)
    synchronized(realtimeWorkerSpawnLock) {
      val existing = latestRealtimeSnapByMint[mintKey]
      if (existing == null || existing.slot == null || rpcSnap.slot == null || rpcSnap.slot >= existing.slot) {
        latestRealtimeSnapByMint[mintKey] = rpcSnap
      }
      val activeJob = realtimeMintWorkerJobs[mintKey]
      if (activeJob == null || !activeJob.isActive) {
        lateinit var createdJob: Job
        createdJob = scope.launch(start = CoroutineStart.LAZY) {
          try {
            while (isActive && !stoppingInProgress && _currentConfig.value.engineEnabled) {
              val nextSnap = synchronized(realtimeWorkerSpawnLock) {
                val pending = latestRealtimeSnapByMint.remove(mintKey)
                if (pending == null && realtimeMintWorkerJobs[mintKey] === createdJob) {
                  realtimeMintWorkerJobs.remove(mintKey)
                }
                pending
              } ?: break
              try {
                handleRealtimeOnChainSnapshot(nextSnap)
              } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
              } catch (_: Exception) {
              }
            }
          } finally {
            synchronized(realtimeWorkerSpawnLock) {
              if (realtimeMintWorkerJobs[mintKey] === createdJob) {
                realtimeMintWorkerJobs.remove(mintKey)
              }
            }
          }
        }
        realtimeMintWorkerJobs[mintKey] = createdJob
        createdJob.start()
      }
    }
  }

  private suspend fun handleRealtimeOnChainSnapshot(rpcSnap: OnChainRiskSnapshot) {
    if (stoppingInProgress || !_currentConfig.value.engineEnabled) return
    val mintKey = rpcSnap.mint.lowercase(Locale.US)
    val config = _currentConfig.value
    val isPaper = !config.isLiveMode
    riskMintPool.cacheTotalSupply(rpcSnap.mint, rpcSnap.totalSupply, fromChain = true)

    val jupCompatibleSnap = JupiterRiskSnapshot(
      mint = rpcSnap.mint,
      priceUsd = rpcSnap.priceUsd,
      liquidityUsd = rpcSnap.liquidityUsd,
      blockId = rpcSnap.slot,
      priceChange24hPct = null,
      quoteCreatedAtMillis = rpcSnap.fetchedAtMillis,
      fetchedAtMillis = rpcSnap.fetchedAtMillis,
      isConfirmed = rpcSnap.confirmed
    )

    riskEvalMutexForMint(mintKey).withLock {
      val openSameMint = repository.getActivePositionsOnce(isPaper = isPaper)
        .filter { it.status == "OPEN" && it.contractAddress.equals(rpcSnap.mint, ignoreCase = true) }
      if (openSameMint.isEmpty()) return@withLock

      val now = System.currentTimeMillis()
      val (prevAt, prevSlot) = lastRiskEvalByMint[mintKey] ?: (0L to null)
      if (rpcSnap.slot != null && prevSlot != null && rpcSnap.slot == prevSlot && now - prevAt < 250L) return@withLock

      val firstPos = openSameMint.first()
      val computedMc = rpcSnap.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }
        ?: openSameMint.firstNotNullOfOrNull { resolveMarketCapUsd(it, rpcSnap.priceUsd) }
        ?: return@withLock

      val (acceptStatus, cachedQuote) = riskMintPool.acceptQuote(jupCompatibleSnap, computedMc)
      if (acceptStatus != RiskPoolAcceptStatus.ACCEPTED || cachedQuote == null) return@withLock

      lastRiskEvalByMint[mintKey] = now to cachedQuote.blockId
      _status.value = _status.value.copy(
        riskPoolCount = riskMintPool.activeSize(),
        riskLastQuoteAtMs = maxOf(_status.value.riskLastQuoteAtMs ?: 0L, cachedQuote.fetchedAtMillis),
        riskLastBlockId = maxOf(_status.value.riskLastBlockId ?: 0L, rpcSnap.slot ?: 0L).takeIf { it > 0L }
          ?: _status.value.riskLastBlockId,
        riskLastError = null
      )

      val reportedLiq = rpcSnap.liquidityUsd ?: 0.0
      val liqHistory = riskMintPool.recordLiquiditySample(
        mint = firstPos.contractAddress,
        reportedLiquidityUsd = rpcSnap.liquidityUsd,
        sourceTag = rpcSnap.sourceTag
      )
      val persistedLiq = cachedQuote.liquidityUsd ?: 0.0
      repository.recordMarketTick(com.example.data.local.MarketTickEntity(
        mint = firstPos.contractAddress,
        timestampMillis = cachedQuote.fetchedAtMillis,
        priceUsd = cachedQuote.priceUsd,
        marketCapUsd = cachedQuote.marketCapUsd,
        liquidityUsd = persistedLiq,
        buyVolumeUsd = 0.0,
        sellVolumeUsd = 0.0,
        buyCount = 0,
        sellCount = 0,
        source = rpcSnap.sourceTag
      ))

      for (position in openSameMint) {
        evaluateRiskOnMarketUpdate(
          position = position,
          marketCapUsd = cachedQuote.marketCapUsd,
          reportedLiquidityForCollapseUsd = reportedLiq,
          jupiterLiquidityHistory = liqHistory,
          displayLiquidityUsd = persistedLiq,
          config = config,
          sameMintActivePositions = openSameMint
        )
      }
    }
  }

  private suspend fun evaluateRiskOnMarketUpdate(
    position: PositionEntity,
    marketCapUsd: Double,
    reportedLiquidityForCollapseUsd: Double,
    jupiterLiquidityHistory: List<Double>,
    displayLiquidityUsd: Double,
    config: AgentConfig,
    sameMintActivePositions: List<PositionEntity> = emptyList()
  ) {
    val updated = repository.updatePositionMarketCap(
      positionId = position.id,
      newMarketCapUsd = marketCapUsd,
      solPriceUsd = config.solPriceUsd
    ) ?: return
    val postEntryRiskTicks = postEntryRiskTickCounts.merge(updated.id, 1, Int::plus) ?: 1

    val mintPositions = if (sameMintActivePositions.isNotEmpty()) {
      sameMintActivePositions.map { if (it.id == updated.id) updated else it }
    } else {
      repository.getActivePositionsOnce(isPaper = updated.isPaper)
        .filter { it.contractAddress.equals(updated.contractAddress, ignoreCase = true) }
    }
    val aggregateInvestedSol = mintPositions.sumOf { it.principalSol }
    val aggregateValueSol = mintPositions.sumOf { it.currentValueSol }
    val aggregatePnlSol = mintPositions.sumOf { it.pnlSol }
    val aggregatePnlPct = if (aggregateInvestedSol > 0.0) aggregatePnlSol / aggregateInvestedSol * 100.0 else 0.0
    val aggregateRiskSummary = "COIN RISK • exposure " + String.format(Locale.US, "%.3f", aggregateInvestedSol) +
      " SOL • value " + String.format(Locale.US, "%.3f", aggregateValueSol) +
      " SOL • PnL " + formatSignedSol(aggregatePnlSol) + " (" + formatSignedPct(aggregatePnlPct) + ")"

    val drawdownFromPeakPct = if (updated.peakMarketCapUsd > 0.0) {
      ((updated.peakMarketCapUsd - updated.currentMarketCapUsd) / updated.peakMarketCapUsd) * 100.0
    } else 0.0

    val entryLiquidityFallback = riskMintPool.entryLiquidityBaseline(updated.contractAddress)
    val liquidityAssessment = LiquidityAwareExitEngine.assess(
      recentLiquidityUsd = jupiterLiquidityHistory,
      currentLiquidityUsd = reportedLiquidityForCollapseUsd,
      fallbackBaselineUsd = entryLiquidityFallback
    )
    if (liquidityAssessment.collapsed) {
      repository.addLog(AgentType.RISK, LogLevel.WARN,
        "LIQUIDITY COLLAPSE CONFIRMED • ${updated.symbol} • drop ${String.format(Locale.US, "%.1f", liquidityAssessment.dropPct)}% • baseline ${formatCompact(liquidityAssessment.baselineLiquidityUsd)} • current ${formatCompact(reportedLiquidityForCollapseUsd)} • ${liquidityAssessment.reason} • emergency full exit requested",
        updated.contractAddress)
    }
    val (exitFeatures, _) = marketContextForMint(updated.contractAddress)
    val evalTimestampMs = System.currentTimeMillis()
    val priceActivity = positionPriceActivityById.compute(updated.id) { _, existing ->
      if (existing == null || existing.lastMarketCapUsd <= 0.0) {
        PositionPriceActivity(updated.currentMarketCapUsd, evalTimestampMs)
      } else {
        val relativeMove = kotlin.math.abs(updated.currentMarketCapUsd - existing.lastMarketCapUsd) / existing.lastMarketCapUsd
        if (relativeMove >= 0.005) {
          PositionPriceActivity(updated.currentMarketCapUsd, evalTimestampMs)
        } else {
          existing
        }
      }
    }
    val stagnantDurationMillis = priceActivity?.let { (evalTimestampMs - it.lastSignificantMoveAtMs).coerceAtLeast(0L) } ?: 0L
    val holdDurationMillis = (evalTimestampMs - updated.openedAtMillis).coerceAtLeast(0L)
    val rawExitPlan = DynamicExitPolicy.evaluate(
      pnlPct = updated.pnlPct,
      drawdownFromPeakPct = drawdownFromPeakPct,
      peakAboveEntry = updated.peakMarketCapUsd > updated.entryMarketCapUsd,
      liquidityCollapsed = liquidityAssessment.collapsed,
      stopLossPct = config.stopLossPct,
      maxDrawdownPct = config.maxDrawdownPct,
      trailingStopPct = config.trailingStopPct,
      takeProfitPct = config.takeProfitPct,
      // Auto Harvest owns TP for new positions; when disabled, manual TP/SELL % is restored.
      takeProfitAlreadyTaken = (config.canAutoHarvest() && updated.initialTokenAmount != null) || updated.closeReason == "TP",
      configuredTakeProfitSellPct = config.sellPercentagePerSignal,
      momentumPct = exitFeatures.momentumPct,
      volatilityPct = exitFeatures.volatilityPct,
      liquidityDropPct = liquidityAssessment.dropPct,
      cumulativeSoldPct = updated.cumulativeSoldPct,
      maxFavorableExcursionPct = updated.maxFavorableExcursionPct,
      holdDurationMillis = holdDurationMillis,
      exitProfile = config.harvestProfile,
      autoHarvestEnabled = config.canAutoHarvest(),
      stagnantDurationMillis = stagnantDurationMillis
    )

    when (val confirmation = exitConfirmationTracker.recordEvaluation(updated.id, rawExitPlan)) {
      is ExitConfirmationDecision.AwaitingConfirmation -> {
        repository.addLog(
          AgentType.RISK,
          LogLevel.WARN,
          "SUSPECTED ${confirmation.plan.trigger.name} • ${updated.symbol} • ${formatSignedPct(updated.pnlPct)} • DD ${String.format(Locale.US, "%.1f", drawdownFromPeakPct)}% • awaiting confirmation tick ${confirmation.currentTicks}/${confirmation.requiredTicks}",
          updated.contractAddress
        )
        return
      }
      is ExitConfirmationDecision.Confirmed -> {
        val exitPlan = confirmation.plan
        val triggerReason = when (exitPlan.trigger) {
          DynamicExitTrigger.LIQUIDITY_COLLAPSE -> "LIQUIDITY_COLLAPSE"
          DynamicExitTrigger.MAX_DRAWDOWN -> "MAX_DRAWDOWN"
          DynamicExitTrigger.STOP_LOSS -> "SL"
          DynamicExitTrigger.BREAKEVEN_STOP -> "BREAKEVEN_STOP"
          DynamicExitTrigger.TRAILING_STOP -> "TRAILING_STOP"
          DynamicExitTrigger.TIME_STOP -> "TIME_STOP"
          DynamicExitTrigger.TAKE_PROFIT -> "TP"
        }
        val sellPercent = exitPlan.sellPercent
        val fraction = sellPercent / 100.0
        val exitLabel = if (sellPercent >= 100) "full exit 100%" else "partial TP exit $sellPercent%"
        val targetCumulativePct = updated.initialTokenAmount?.let {
          if (sellPercent >= 100) 100.0
          else (updated.cumulativeSoldPct + (100.0 - updated.cumulativeSoldPct) * fraction).coerceIn(0.0, 100.0)
        }
        val detailSuffix = exitPlan.detailReason?.let { " ($it)" } ?: ""
        repository.addLog(
          AgentType.RISK, LogLevel.EXEC,
          "$triggerReason$detailSuffix triggered on ${updated.symbol} (confirmed ${confirmation.confirmationTicks} tick) • $exitLabel • ${formatSignedPct(updated.pnlPct)}" +
            (exitPlan.effectiveMaxDrawdownPct?.let { " • dynamic DD ${String.format(Locale.US, "%.1f", it)}% / hard cap ${String.format(Locale.US, "%.1f", config.maxDrawdownPct)}%" } ?: "") +
            " • $aggregateRiskSummary",
          updated.contractAddress
        )
        if (!updated.isPaper) {
          scope.launch {
            executeLiveSell(
              updated, sellPercent, triggerReason, config,
              harvestTargetCumulativePct = targetCumulativePct
            )
          }
        } else {
          val remainingSynthetic = updated.remainingTokenAmount
          val soldSynthetic = if (remainingSynthetic != null && updated.initialTokenAmount != null) {
            if (sellPercent >= 100) remainingSynthetic else remainingSynthetic * fraction
          } else null
          processClosedPosition(
            position = updated,
            exitPnlPct = updated.pnlPct,
            exitPnlSol = (updated.currentValueSol - updated.investedSol) * fraction,
            sellFraction = fraction,
            reason = triggerReason,
            config = config,
            harvestSoldTokenAmount = soldSynthetic,
            harvestTargetCumulativePct = targetCumulativePct,
            harvestMarketCapUsd = updated.currentMarketCapUsd
          )
        }
        return
      }
      ExitConfirmationDecision.Hold -> Unit
    }

    val liquidityUsd = displayLiquidityUsd

    // Dynamic Harvest activates from positive remaining-position PnL, not the Settings TP threshold.
    // Fee viability is checked against the exact proposed tranche after QUANT selects its target.
    val remainingCostBasisSol = updated.investedSol.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val remainingGrossPnlPct = if (remainingCostBasisSol > 0.0 && updated.currentValueSol.isFinite()) {
      (updated.currentValueSol - remainingCostBasisSol) / remainingCostBasisSol * 100.0
    } else null

    // Dynamic Harvest is a QUANT target on the original token quantity, not a percentage of the remainder.
    val peakLearning = peakCaptureProfile(updated.isPaper)
    val fastScalpHarvest = config.harvestProfile == com.example.domain.model.HarvestProfile.FAST_SCALP
    val minHarvestSamples = if (fastScalpHarvest) 3 else 4
    val harvest = if (config.canAutoHarvest() &&
      postEntryRiskTicks >= DynamicHarvestPolicy.MIN_POST_ENTRY_RISK_TICKS &&
      exitFeatures.sampleCount >= minHarvestSamples &&
      remainingGrossPnlPct != null
    ) {
      DynamicHarvestPolicy.evaluate(
        pnlPct = remainingGrossPnlPct,
        momentumPct = exitFeatures.momentumPct,
        volatilityPct = exitFeatures.volatilityPct,
        liquidityDropPct = liquidityAssessment.dropPct,
        initialTokenAmount = updated.initialTokenAmount ?: 0.0,
        confirmedSoldTokenAmount = updated.confirmedSoldTokenAmount,
        remainingTokenAmount = updated.remainingTokenAmount ?: 0.0,
        cumulativeSoldPct = updated.cumulativeSoldPct,
        lastQuantSellTargetPct = updated.lastQuantSellTargetPct,
        learnedHarvestBiasPct = peakLearning.harvestBiasPct,
        profile = config.harvestProfile,
        postEntryRiskTicks = postEntryRiskTicks,
        stagnantDurationMillis = stagnantDurationMillis,
        configuredTakeProfitPct = config.takeProfitPct
      )
    } else null
    if (harvest != null) {
      // PumpPortal accepts integer percentages. Round UP so a confirmed sell does not
      // stop short of QUANT's cumulative target and strand a tiny unsold target remainder.
      val sellPercentOfRemainder = kotlin.math.ceil(harvest.sellFractionOfRemaining * 100.0).toInt().coerceIn(0, 100)
      val executionSellFraction = sellPercentOfRemainder / 100.0
      if (sellPercentOfRemainder < 1) {
        repository.addLog(AgentType.ANALYST, LogLevel.INFO,
          "DYNAMIC HARVEST • target increment is below PumpPortal's 1% execution granularity; waiting for a larger target",
          updated.contractAddress)
        return
      }
      val proposedSellFraction = executionSellFraction
      val proposedSellValueSol = updated.currentValueSol * proposedSellFraction
      val proposedExecutionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct, config.priorityFeeSol, proposedSellValueSol,
        liquidityUsd = liquidityUsd, volatilityPct = exitFeatures.volatilityPct,
        urgency = 0.65, networkCongestion = networkCongestionEstimate()
      )
      val proposedFeeConfig = config.copy(priorityFeeSol = proposedExecutionQuote.priorityFeeSol)
      val estimatedExitFeeSol = estimatedSideFeeSol(proposedFeeConfig, proposedSellValueSol)
      val proposedImpactPct = (estimatePriceImpactPct(liquidityUsd, proposedSellValueSol, config) ?: 0.0).coerceIn(0.0, 50.0)
      val proposedImpactCostSol = proposedSellValueSol * (proposedImpactPct / 100.0)
      val proposedCostBasisSol = remainingCostBasisSol * proposedSellFraction
      val proposedGrossPnlSol = (updated.currentValueSol - remainingCostBasisSol) * proposedSellFraction
      val proposedNetPnlPct = DynamicHarvestPolicy.netProfitPctAfterExitFee(
        grossPnlSol = proposedGrossPnlSol,
        estimatedExitFeeSol = estimatedExitFeeSol + proposedImpactCostSol,
        originalInvestedSol = proposedCostBasisSol
      )
      if (proposedNetPnlPct == null || proposedNetPnlPct <= 0.0) {
        repository.addLog(AgentType.ANALYST, LogLevel.INFO,
          "DYNAMIC HARVEST WAIT • proposed tranche is not net-profitable after estimated SELL fee/impact",
          updated.contractAddress)
        return
      }
      repository.addLog(
        AgentType.ANALYST, LogLevel.EXEC,
        "DYNAMIC NET HARVEST • tranche net PnL +${String.format(Locale.US, "%.2f", proposedNetPnlPct)}% • est. SELL costs ${String.format(Locale.US, "%.6f", estimatedExitFeeSol)} SOL • target ${String.format(Locale.US, "%.2f", harvest.targetCumulativePct)}% cumulative • sold ${String.format(Locale.US, "%.2f", harvest.alreadySoldPct)}% • next sell ${sellPercentOfRemainder}% of remaining • Peak Learning n=${peakLearning.sampleCount}",
        updated.contractAddress
      )
      if (!updated.isPaper) {
        scope.launch {
          executeLiveSell(updated, sellPercentOfRemainder, "DYNAMIC_HARVEST", config, harvest.targetCumulativePct)
        }
      } else {
        val syntheticSold = (updated.remainingTokenAmount ?: 0.0) * executionSellFraction
        processClosedPosition(
          position = updated,
          exitPnlPct = updated.pnlPct,
          exitPnlSol = (updated.currentValueSol - updated.investedSol) * executionSellFraction,
          sellFraction = executionSellFraction,
          reason = "DYNAMIC_HARVEST",
          config = config,
          harvestSoldTokenAmount = syntheticSold,
          harvestTargetCumulativePct = harvest.targetCumulativePct,
          harvestMarketCapUsd = updated.currentMarketCapUsd
        )
      }
    }
  }

  private suspend fun processClosedPosition(
    position: PositionEntity,
    exitPnlPct: Double,
    exitPnlSol: Double,
    sellFraction: Double,
    reason: String,
    config: AgentConfig,
    alreadyClaimed: Boolean = false,
    harvestSoldTokenAmount: Double? = null,
    harvestTargetCumulativePct: Double? = null,
    harvestMarketCapUsd: Double? = null
  ) {
    val claimedHere = !alreadyClaimed && repository.claimPositionForSell(position.id)
    if (!alreadyClaimed && !claimedHere) return
    var closedCommitted = false
    val fractionForPolicy: Double
    val sellUrgency: Double
    val sellFeatures: MarketFeatures
    val sellLiquidityUsd: Double?
    val executionQuote: AdaptiveExecutionQuote
    val paperSettlement: PaperSellSettlement?
    val finalPnlPct: Double
    val finalPnlSol: Double
    val closed: PositionEntity?
    try {
      // Paper settlement is calculated once and reused by both the position ledger
      // and execution event, so the SELL fee cannot diverge or be deducted twice.
      fractionForPolicy = sellFraction.coerceIn(0.000001, 1.0)
      sellUrgency = if (reason.contains("PANIC", true) || reason == "SL" || reason == "MAX_DRAWDOWN" || reason.contains("TRAILING", true) || reason == "BREAKEVEN_STOP" || reason == "LIQUIDITY_COLLAPSE") 1.0 else 0.65
      val marketCtx = marketContextForMint(position.contractAddress)
      sellFeatures = marketCtx.first
      sellLiquidityUsd = marketCtx.second
      executionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct, config.priorityFeeSol, position.principalSol * fractionForPolicy,
        liquidityUsd = sellLiquidityUsd, volatilityPct = sellFeatures.volatilityPct,
        urgency = sellUrgency, networkCongestion = networkCongestionEstimate()
      )
      repository.addLog(AgentType.RISK, LogLevel.INFO,
        "PAPER EXIT EXECUTION INTELLIGENCE • execution risk score ${String.format(Locale.US, "%.1f", executionQuote.executionRiskScorePct)}% • slippage ${String.format(Locale.US, "%.1f", executionQuote.slippagePct)}%",
        position.contractAddress)
      val executionConfig = config.copy(priorityFeeSol = executionQuote.priorityFeeSol)
      val sellImpactPct = (estimatePriceImpactPct(sellLiquidityUsd, position.currentValueSol * fractionForPolicy, config) ?: 0.0).coerceIn(0.0, 50.0)
      paperSettlement = if (position.isPaper) {
        val fraction = fractionForPolicy
        val grossProceeds = position.currentValueSol * fraction * (1.0 - sellImpactPct / 100.0)
        PaperExecutionMath.settleSell(
          currentValueSol = position.currentValueSol,
          investedCostBasisSol = position.investedSol,
          sellFraction = fraction,
          estimatedFeeSol = estimatedSideFeeSol(executionConfig, grossProceeds),
          estimatedPriceImpactPct = sellImpactPct
        )
      } else null
      finalPnlPct = paperSettlement?.netPnlPct ?: exitPnlPct
      finalPnlSol = paperSettlement?.netPnlSol ?: exitPnlSol
      closed = repository.closePosition(
        positionId = position.id,
        exitPnlPct = finalPnlPct,
        exitPnlSol = finalPnlSol,
        sellFraction = sellFraction,
        reason = reason,
        solPriceUsd = config.solPriceUsd,
        harvestSoldTokenAmount = harvestSoldTokenAmount,
        harvestTargetCumulativePct = harvestTargetCumulativePct,
        harvestMarketCapUsd = harvestMarketCapUsd
      )
      if (closed != null) {
        closedCommitted = true
      }
    } finally {
      if (claimedHere && !closedCommitted) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
          repository.releasePositionSellClaim(position.id)
        }
      }
    }
    if (closed == null) return
    // Any successfully settled SELL resolves the RISK exit reservation, including partial harvests.
    exitConfirmationTracker.clear(closed.id)

    var shouldDispatchReentry = false
    var reentryConfigSnapshot = _currentConfig.value
    if (closed.status == "CLOSED") {
      postEntryRiskTickCounts.remove(closed.id)
      positionPriceActivityById.remove(closed.id)
      if (closed.isPaper) cachedPaperPeakLearning = null else cachedLivePeakLearning = null
      val stillOpenSameMint = repository.findActiveByContract(closed.contractAddress, closed.isPaper) != null
      riskMintPool.removeOnExit(closed.contractAddress, stillOpenOnSameMint = stillOpenSameMint)
      reentryConfigSnapshot = _currentConfig.value
      val completedEntriesForMint = repository.countAllEntriesForMint(closed.contractAddress, closed.isPaper)
      val mintLimitForReentry = reentryConfigSnapshot.maxEntriesPerMint.coerceIn(1, 20)
      shouldDispatchReentry = !stillOpenSameMint &&
        !stoppingInProgress &&
        reentryConfigSnapshot.engineEnabled &&
        reentryConfigSnapshot.sniperAutoEnabled &&
        closed.realizedPnlSol > 0.0 &&
        completedEntriesForMint < mintLimitForReentry &&
        !isTerminalReentryExit(reason) &&
        !reason.equals("CAPITAL_ROTATION", ignoreCase = true) &&
        !isMintBlockedFromEntry(closed.contractAddress, closed.isPaper)
      // Keep on-chain metadata/pool caches warm while a re-entry watch is pending;
      // dispatchReentryToSniper evicts them in finally if no new position opens.
      if (!stillOpenSameMint && !shouldDispatchReentry) {
        onChainRiskClient.evictMint(closed.contractAddress)
        val closedKey = closed.contractAddress.lowercase(Locale.US)
        synchronized(realtimeWorkerSpawnLock) {
          latestRealtimeSnapByMint.remove(closedKey)
        }
        lastRiskEvalByMint.remove(closedKey)
        riskMintEvalMutexes.remove(closedKey)
      }
      repository.resolvePrediction(position.predictionId, closed.pnlPct)
      val exitHistory = repository.getClosedPositionsOnce(position.isPaper)
      val exitQuality = ExitQualityEngine.summarize(exitHistory.map {
        Triple(it.pnlPct, it.maxFavorableExcursionPct, it.maxAdverseExcursionPct)
      })
      if (exitQuality.sampleCount >= 5) {
        repository.addLog(AgentType.RISK, LogLevel.INFO,
          "EXIT QUALITY • n=${exitQuality.sampleCount} • avg capture ${String.format(Locale.US, "%.1f", exitQuality.averageCapturePct)}% of MFE • giveback ${String.format(Locale.US, "%.1f", exitQuality.averageGivebackPct)}% • avg MAE ${String.format(Locale.US, "%.1f", exitQuality.averageAdverseExcursionPct)}%",
          closed.contractAddress)
      }
      scope.launch { refreshBacktestTournamentSummary(config, force = true) }
    }

    paperSettlement?.let { settlement ->
      repository.recordExecution(TradeExecutionEntity(
        positionId = position.id, contractAddress = position.contractAddress, symbol = position.symbol,
        side = "SELL", mode = "PAPER", pool = position.pool, status = "SIMULATED",
        requestedAmountSol = position.principalSol * settlement.sellFraction,
        walletDeltaSol = settlement.netProceedsSol,
        networkFeeSol = settlement.estimatedFeeSol,
        requestedSlippagePct = executionQuote.slippagePct,
        requestedPriorityFeeSol = executionQuote.priorityFeeSol,
        estimatedPriceImpactPct = settlement.estimatedPriceImpactPct,
        liquiditySnapshotUsd = sellLiquidityUsd,
        notes = "Paper exit estimate; simulated AMM exit impact ${String.format(Locale.US, "%.2f", settlement.estimatedPriceImpactPct)}%."
      ))
      val sellMarket = repository.getMarketTicks(position.contractAddress, 1).lastOrNull()
      val poolSnapshot = riskMintPool.lastSnapshot(position.contractAddress)
      recordLifecycleSnapshot(
        positionId = position.id, mint = position.contractAddress, symbol = position.symbol,
        pool = position.pool, mode = "PAPER", eventType = "SELL",
        executionPriceSolPerToken = null, tokenAmountDelta = null,
        walletDeltaSol = paperSettlement.netProceedsSol,
        networkFeeSol = paperSettlement.estimatedFeeSol, netPnlSol = finalPnlSol,
        marketPriceUsd = poolSnapshot?.priceUsd ?: sellMarket?.priceUsd,
        marketCapUsd = poolSnapshot?.marketCapUsd ?: sellMarket?.marketCapUsd ?: closed.currentMarketCapUsd,
        liquidityUsd = poolSnapshot?.liquidityUsd ?: sellMarket?.liquidityUsd,
        momentumPct = sellFeatures.momentumPct, volatilityPct = sellFeatures.volatilityPct,
        liquidityChangePct = sellFeatures.liquidityChangePct,
        probabilityProfit = null, expectedNetReturnPct = null,
        predictionId = position.predictionId, transactionSignature = null,
        marketTimestampMillis = poolSnapshot?.fetchedAtMillis ?: sellMarket?.timestampMillis,
        blockId = poolSnapshot?.blockId,
        marketContextSource = "PublicNode RPC / last pool snapshot",
        initialTokenAmount = closed.initialTokenAmount,
        cumulativeSoldTokenAmount = closed.confirmedSoldTokenAmount,
        remainingTokenAmount = closed.remainingTokenAmount,
        cumulativeSoldPct = closed.cumulativeSoldPct,
        remainingPct = closed.remainingPct,
        lastQuantSellTargetPct = closed.lastQuantSellTargetPct,
        peakMarketCapUsd = closed.peakMarketCapUsd,
        profitCaptureEfficiencyPct = closed.profitCaptureEfficiencyPct,
        missedUpsideSol = closed.missedUpsideSol
      )
    }
    repository.addLog(
      AgentType.BANK,
      if (finalPnlSol >= 0.0) LogLevel.PASS else LogLevel.WARN,
      "Closed ${closed.symbol} ($reason) • ${formatSignedPct(finalPnlPct)} (${formatSignedSol(finalPnlSol)}) • pool ${riskMintPool.activeSize()}/${SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH}",
      closed.contractAddress
    )

    if (config.canAutoCompound() && finalPnlSol > 0.0) {
      val reinvestRatio = (config.profitReinvestRatePct / 100.0).coerceIn(0.0, 1.0)
      val nextTradeSizeSol = config.tradeSizeSol + (finalPnlSol * reinvestRatio)
      preferences.updateTradeSizeSol(nextTradeSizeSol)
      repository.addLog(
        AgentType.BANK,
        LogLevel.INFO,
        "Auto-compounded trade size: ${String.format(Locale.US, "%.3f", config.tradeSizeSol)} -> ${String.format(Locale.US, "%.3f", nextTradeSizeSol)} SOL",
        closed.contractAddress
      )
    }

    // Re-entry stays inside Sniper: immediately fetch a fresh PublicNode RPC quote,
    // validate against the SELL anchor, Max MC, and fresh Net EV, then enter if worth it. No fallback.
    if (shouldDispatchReentry && !stoppingInProgress && _currentConfig.value.engineEnabled) {
      scope.launch { dispatchReentryToSniper(closed, reentryConfigSnapshot) }
    }
  }

  private fun isTerminalReentryExit(reason: String?): Boolean =
    reason?.uppercase(Locale.US) in setOf(
      "SL", "STOP_LOSS", "MAX_DRAWDOWN", "LIQUIDITY_COLLAPSE",
      "TIME_STOP", "BREAKEVEN_STOP", "PANIC_SELL", "BOT_STOP"
    )

  private suspend fun dispatchReentryToSniper(position: PositionEntity, config: AgentConfig) {
    try {
      if (isTerminalReentryExit(position.closeReason) ||
        isMintBlockedFromEntry(position.contractAddress, position.isPaper)) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY PERMANENTLY BLOCKED • ${position.symbol} • terminal exit ${position.closeReason}",
          position.contractAddress)
        return
      }
      val activeConfig = _currentConfig.value
      if (stoppingInProgress || !activeConfig.engineEnabled || !activeConfig.sniperAutoEnabled ||
        isMintBlockedFromEntry(position.contractAddress, position.isPaper) ||
        repository.findActiveByContract(position.contractAddress, position.isPaper) != null) {
        return
      }
      val mode = if (position.isPaper) "PAPER" else "LIVE"
      val sellAnchor = repository.getLatestLifecycleSnapshot(position.contractAddress, mode, "SELL")
      if (sellAnchor == null) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY BLOCKED • ${position.symbol} • last SELL snapshot unavailable", position.contractAddress)
        return
      }

      val history = repository.getMarketTicks(position.contractAddress, 120)
      val latestTick = history.lastOrNull()
      val tickAgeMs = latestTick?.let { System.currentTimeMillis() - it.timestampMillis }
      val hasFreshLedgerTick = latestTick != null && tickAgeMs != null &&
        tickAgeMs in 0..REENTRY_MARKET_SNAPSHOT_TTL_MS &&
        latestTick.marketCapUsd > 0.0 && latestTick.liquidityUsd > 0.0

      val anchorMarketCap = sellAnchor.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }
      val anchorLiquidity = sellAnchor.liquidityUsd?.takeIf { it.isFinite() && it > 0.0 }
      val currentMarketCapUsd = if (hasFreshLedgerTick) latestTick.marketCapUsd.takeIf { it > 0.0 }
        else anchorMarketCap ?: latestTick?.marketCapUsd?.takeIf { it > 0.0 }
      val currentLiquidityUsd = if (hasFreshLedgerTick) latestTick.liquidityUsd.takeIf { it > 0.0 }
        else anchorLiquidity ?: latestTick?.liquidityUsd?.takeIf { it > 0.0 }
      if (currentMarketCapUsd == null || currentLiquidityUsd == null) {
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY BLOCKED • ${position.symbol} • SELL snapshot lacks market cap/liquidity reference",
          position.contractAddress)
        return
      }

      val features = MarketIntelligenceEngine.analyze(history.map {
        MarketTick(
          timestampMillis = it.timestampMillis,
          price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
          liquidityUsd = it.liquidityUsd, buyVolumeUsd = it.buyVolumeUsd,
          sellVolumeUsd = it.sellVolumeUsd, buyCount = it.buyCount, sellCount = it.sellCount,
          source = it.source
        )
      })
      val moveSinceLastSellPct = if (hasFreshLedgerTick && anchorMarketCap != null) {
        (currentMarketCapUsd / anchorMarketCap - 1.0) * 100.0
      } else 0.0
      val momentumInput = if (hasFreshLedgerTick) {
        features.momentumPct * 0.5 + moveSinceLastSellPct * 0.5
      } else {
        sellAnchor.momentumPct ?: features.momentumPct
      }
      val volatilityInput = if (hasFreshLedgerTick) features.volatilityPct
        else sellAnchor.volatilityPct ?: features.volatilityPct
      val liquidityChangeInput = if (hasFreshLedgerTick) features.liquidityChangePct
        else sellAnchor.liquidityChangePct ?: features.liquidityChangePct
      val closedHistory = repository.getClosedPositionsOnce(position.isPaper)
      val lifecycleHistory = repository.getLifecycleHistory(position.contractAddress, mode, 200)
      val lifecycleBuys = lifecycleHistory.filter { it.eventType == "BUY" && it.positionId != null }
        .associateBy { it.positionId }
      val lifecyclePairs = lifecycleHistory.filter { it.eventType == "SELL" && it.positionId != null }
        .mapNotNull { sell ->
          val buy = lifecycleBuys[sell.positionId] ?: return@mapNotNull null
          val pnl = sell.netPnlSol
          if (pnl == null || !pnl.isFinite()) return@mapNotNull null
          Triple(buy, sell, pnl)
        }
      val lifecycleWins = lifecyclePairs.count { it.third > 0.0 }
      val lifecycleLosses = lifecyclePairs.count { it.third < 0.0 }
      val returns = closedHistory.map { it.pnlPct }.filter { it.isFinite() }
      val wins = returns.filter { it > 0.05 }
      val losses = returns.filter { it < -0.05 }
      val breakeven = returns.size - wins.size - losses.size
      val baseProbability = ProbabilityEngine.estimate(
        wins = wins.size, losses = losses.size, other = breakeven,
        averageWinPct = wins.map { it }.average().takeIf { it.isFinite() } ?: 0.0,
        averageLossPct = losses.map { kotlin.math.abs(it) }.average().takeIf { it.isFinite() } ?: 0.0,
        roundTripCostPct = 0.0
      )
      val priorPredictions = repository.getRecentPredictions(500).filter {
        it.outcomeNetReturnPct != null && it.mode == mode
      }
      val probability = ProbabilityEngine.estimateConditioned(
        base = baseProbability,
        resolved = priorPredictions,
        mint = position.contractAddress,
        regime = features.regime,
        momentumPct = momentumInput,
        volatilityPct = volatilityInput,
        liquidityChangePct = liquidityChangeInput
      )
      val predictionId = java.util.UUID.randomUUID().toString()
      repository.recordPrediction(TradePredictionEntity(
        predictionId = predictionId, mint = position.contractAddress, mode = mode,
        marketRegime = features.regime.name, momentumPct = momentumInput,
        volatilityPct = volatilityInput, liquidityChangePct = liquidityChangeInput,
        probabilityProfit = probability.probabilityProfit,
        probabilityLoss = probability.probabilityLoss,
        probabilityOther = probability.probabilityOther,
        confidence = probability.confidence,
        expectedNetReturnPct = probability.expectedNetReturnPct
      ))
      val groupedClosed = closedHistory.groupBy { it.contractAddress }
      val firstEntryPnl = groupedClosed.values.mapNotNull { rows ->
        rows.minByOrNull { it.openedAtMillis }?.pnlSol
      }
      val reentryPnl = groupedClosed.values.flatMap { rows ->
        rows.sortedBy { it.openedAtMillis }.drop(1).map { it.pnlSol }
      }
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "RE-ENTRY HISTORY • lifecycle pairs ${lifecyclePairs.size} • snapshot W/L ${lifecycleWins}/${lifecycleLosses} • first-entry net ${String.format(Locale.US, "%.4f", firstEntryPnl.sum())} SOL • re-entry net ${String.format(Locale.US, "%.4f", reentryPnl.sum())} SOL",
        position.contractAddress)
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "RE-ENTRY QUANT ${position.symbol} • ${if (probability.modelApplied) "3-CLASS MODEL" else "BAYESIAN BASELINE"} • evidence ${if (probability.evidenceSufficient) "VALIDATED" else "INSUFFICIENT"} • SELL anchor MC ${formatCompact(anchorMarketCap ?: 0.0)} • current MC ${formatCompact(currentMarketCapUsd)} • since SELL ${formatSignedPct(moveSinceLastSellPct)} • momentum ${String.format(Locale.US, "%.2f", momentumInput)}% • P(profit) ${String.format(Locale.US, "%.1f", probability.probabilityProfit * 100)}% • Net EV ${String.format(Locale.US, "%.2f", probability.expectedNetReturnPct)}% • snapshot pairs ${lifecyclePairs.size} • source ${if (hasFreshLedgerTick) "fresh ledger tick" else "last SELL snapshot"}",
        position.contractAddress)

      val resolvedSupply = resolveTotalSupply(
        mint = position.contractAddress,
        explicitSupply = position.totalSupply,
        knownMarketCapUsd = latestTick?.marketCapUsd,
        knownPriceUsd = latestTick?.priceUsd
      )
      val report = AnalystAuditRecord(
        mint = position.contractAddress, symbol = position.symbol,
        pool = position.pool, decision = AnalystDecision.PASS,
        riskLevel = "Prior verification snapshot", riskScore = null,
        top10HoldersPct = null, devHoldingPct = null, insiderPct = null,
        liquidityUsd = currentLiquidityUsd, marketCapUsd = currentMarketCapUsd,
        reasons = listOf("Re-entry requires fresh PublicNode RPC quote and SELL-anchor validation (no fallback)"),
        tokenName = position.tokenName,
        imageUrl = position.tokenImageUrl,
        predictionId = predictionId, isReentryQuant = true, momentumPct = momentumInput,
        volatilityPct = volatilityInput, liquidityChangePct = liquidityChangeInput,
        marketRegime = features.regime.name, probabilityProfit = probability.probabilityProfit,
        probabilityLoss = probability.probabilityLoss,
        expectedNetReturnPct = probability.expectedNetReturnPct,
        quantConfidence = probability.confidence,
        orderFlowAvailable = features.buyPressurePct != null,
        totalSupply = resolvedSupply
      )
      val mintKey = position.contractAddress.lowercase(Locale.US)
      val watchNowMs = System.currentTimeMillis()
      val marketRefresh = CompletableDeferred<JupiterRiskMarketData?>()
      val newWatch = ReentryRiskWatch(position.contractAddress, position.symbol, position.pool, resolvedSupply, watchNowMs, marketRefresh)
      val activeWatch = reentryRiskWatchlist.compute(mintKey) { _, existing ->
        if (existing != null && existing.deferred.isActive && (watchNowMs - existing.queuedAtMillis) <= 15_000L) {
          existing
        } else {
          newWatch
        }
      }!!
      val queuedMarketRefresh = activeWatch.deferred
      repository.addLog(AgentType.SNIPER, LogLevel.INFO,
        "RE-ENTRY WATCHLIST • ${position.symbol} • awaiting fresh PublicNode RPC batch",
        position.contractAddress)

      triggerSniper(
        report = report,
        pool = report.pool,
        config = activeConfig,
        marketRefresh = queuedMarketRefresh,
        reentryAnchorMarketCapUsd = anchorMarketCap,
        reentryAnchorLiquidityUsd = anchorLiquidity
      )
    } finally {
      kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        val stillOpen = repository.findActiveByContract(position.contractAddress, position.isPaper) != null
        if (!stillOpen) {
          onChainRiskClient.evictMint(position.contractAddress)
          val closedKey = position.contractAddress.lowercase(Locale.US)
          synchronized(realtimeWorkerSpawnLock) {
            latestRealtimeSnapByMint.remove(closedKey)
          }
          lastRiskEvalByMint.remove(closedKey)
          riskMintEvalMutexes.remove(closedKey)
        }
      }
    }
  }

  private suspend fun refreshReentryMarketIfReady(
    report: AnalystAuditRecord,
    marketRefresh: Deferred<JupiterRiskMarketData?>?,
    mode: String,
    effectiveConfig: AgentConfig,
    anchorMarketCapUsd: Double? = null,
    anchorLiquidityUsd: Double? = null
  ): AnalystAuditRecord? {
    if (marketRefresh == null) {
      if (report.isReentryQuant) {
        repository.discardUnattachedPrediction(report.predictionId)
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY CANCELLED • ${report.symbol} • missing fresh PublicNode RPC watch",
          report.mint)
        return null
      }
      return report
    }
    val market = try {
      withTimeoutOrNull(15_000L) { marketRefresh.await() }
    } finally {
      reentryRiskWatchlist.entries.removeIf {
        it.key == report.mint.lowercase(Locale.US) && it.value.deferred === marketRefresh
      }
    }
    if (market == null) {
      if (report.isReentryQuant) {
        repository.discardUnattachedPrediction(report.predictionId)
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY CANCELLED • ${report.symbol} • PublicNode RPC quote unavailable/timed out (no fallback)",
          report.mint)
        return null
      }
      return report
    }
    if (market.cleanRpcMiss || market.marketCapUsd <= 0.0 || market.liquidityUsd <= 0.0 || !market.sourceTag.startsWith("RPC_")) {
      if (report.isReentryQuant) {
        repository.discardUnattachedPrediction(report.predictionId)
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY CANCELLED • ${report.symbol} • invalid PublicNode quote (${market.sourceTag})",
          report.mint)
        return null
      }
      return report
    }
    if (report.isReentryQuant) {
      val validation = ReentryPolicy.validateFreshQuote(
        freshMarketCapUsd = market.marketCapUsd,
        freshLiquidityUsd = market.liquidityUsd,
        anchorMarketCapUsd = anchorMarketCapUsd,
        anchorLiquidityUsd = anchorLiquidityUsd,
        maxMarketCapUsd = effectiveConfig.maxMarketCapUsd
      )
      if (validation is ReentryValidationResult.Rejected) {
        repository.discardUnattachedPrediction(report.predictionId)
        repository.addLog(AgentType.SNIPER, LogLevel.WARN,
          "RE-ENTRY CANCELLED • ${report.symbol} • ${validation.reason}",
          report.mint)
        return null
      }
    }

    repository.recordMarketTick(com.example.data.local.MarketTickEntity(
      mint = report.mint,
      timestampMillis = market.fetchedAtMillis,
      priceUsd = market.priceUsd,
      marketCapUsd = market.marketCapUsd,
      liquidityUsd = market.liquidityUsd,
      source = market.sourceTag
    ))
    val history = repository.getMarketTicks(report.mint, 120)
    val features = MarketIntelligenceEngine.analyze(history.map {
      MarketTick(
        timestampMillis = it.timestampMillis,
        price = it.priceUsd?.takeIf { price -> price.isFinite() && price > 0.0 } ?: Double.NaN,
        liquidityUsd = it.liquidityUsd, buyVolumeUsd = it.buyVolumeUsd,
        sellVolumeUsd = it.sellVolumeUsd, buyCount = it.buyCount, sellCount = it.sellCount,
        source = it.source
      )
    })
    val closed = repository.getClosedPositionsOnce(isPaper = mode == "PAPER")
    val returns = closed.map { it.pnlPct }.filter { it.isFinite() }
    val wins = returns.filter { it > 0.05 }
    val losses = returns.filter { it < -0.05 }
    val base = ProbabilityEngine.estimate(
      wins = wins.size, losses = losses.size, other = returns.size - wins.size - losses.size,
      averageWinPct = wins.average().takeIf { it.isFinite() } ?: 0.0,
      averageLossPct = losses.map { kotlin.math.abs(it) }.average().takeIf { it.isFinite() } ?: 0.0,
      roundTripCostPct = 0.0
    )
    val prior = repository.getRecentPredictions(500).filter { it.outcomeNetReturnPct != null && it.mode == mode }
    val probability = ProbabilityEngine.estimateConditioned(
      base = base, resolved = prior, mint = report.mint, regime = features.regime,
      momentumPct = features.momentumPct, volatilityPct = features.volatilityPct,
      liquidityChangePct = features.liquidityChangePct
    )
    val predictionId = java.util.UUID.randomUUID().toString()
    repository.recordPrediction(TradePredictionEntity(
      predictionId = predictionId, mint = report.mint, mode = mode,
      marketRegime = features.regime.name, momentumPct = features.momentumPct,
      volatilityPct = features.volatilityPct, liquidityChangePct = features.liquidityChangePct,
      probabilityProfit = probability.probabilityProfit, probabilityLoss = probability.probabilityLoss,
      probabilityOther = probability.probabilityOther, confidence = probability.confidence,
      expectedNetReturnPct = probability.expectedNetReturnPct
    ))
    repository.discardUnattachedPrediction(report.predictionId)
    _marketIntelligence.value = _marketIntelligence.value.copy(
      resolvedSampleCount = returns.size,
      calibrationBrierScore = probability.calibrationBrierScore ?: _marketIntelligence.value.calibrationBrierScore
    )
    repository.addLog(AgentType.SNIPER, LogLevel.INFO,
      "RE-ENTRY PUBLICNODE REFRESH • ${report.symbol} • ${if (probability.modelApplied) "3-CLASS MODEL" else "BAYESIAN BASELINE"} • evidence ${if (probability.evidenceSufficient) "VALIDATED" else "INSUFFICIENT"} • MC ${formatCompact(market.marketCapUsd)} • liquidity ${formatCompact(market.liquidityUsd)} • P(profit) ${String.format(Locale.US, "%.1f", probability.probabilityProfit * 100)}% • Net EV ${String.format(Locale.US, "%.2f", probability.expectedNetReturnPct)}%",
      report.mint)
    return report.copy(
      liquidityUsd = market.liquidityUsd, marketCapUsd = market.marketCapUsd,
      totalSupply = market.totalSupply ?: report.totalSupply,
      momentumPct = features.momentumPct, volatilityPct = features.volatilityPct,
      liquidityChangePct = features.liquidityChangePct, marketRegime = features.regime.name,
      probabilityProfit = probability.probabilityProfit, probabilityLoss = probability.probabilityLoss,
      expectedNetReturnPct = probability.expectedNetReturnPct, quantConfidence = probability.confidence,
      predictionId = predictionId, checkedAtMillis = System.currentTimeMillis()
    )
  }

  private suspend fun recordLifecycleSnapshot(
    positionId: Long?,
    mint: String,
    symbol: String,
    pool: String,
    mode: String,
    eventType: String,
    executionPriceSolPerToken: Double?,
    tokenAmountDelta: Double?,
    walletDeltaSol: Double?,
    networkFeeSol: Double?,
    netPnlSol: Double?,
    marketPriceUsd: Double?,
    marketCapUsd: Double?,
    liquidityUsd: Double?,
    momentumPct: Double?,
    volatilityPct: Double?,
    liquidityChangePct: Double?,
    probabilityProfit: Double?,
    expectedNetReturnPct: Double?,
    predictionId: String?,
    transactionSignature: String?,
    marketTimestampMillis: Long?,
    initialTokenAmount: Double? = null,
    cumulativeSoldTokenAmount: Double? = null,
    remainingTokenAmount: Double? = null,
    cumulativeSoldPct: Double? = null,
    remainingPct: Double? = null,
    lastQuantSellTargetPct: Double? = null,
    peakMarketCapUsd: Double? = null,
    profitCaptureEfficiencyPct: Double? = null,
    missedUpsideSol: Double? = null,
    blockId: Long? = null,
    marketContextSource: String = "PublicNode RPC / last pool snapshot"
  ) {
    val capturedAt = System.currentTimeMillis()
    val payload = JSONObject()
      .put("mint", mint).put("symbol", symbol).put("pool", pool)
      .put("mode", mode).put("eventType", eventType)
      .put("capturedAtMillis", capturedAt)
      .put("marketTimestampMillis", marketTimestampMillis ?: JSONObject.NULL)
      .put("blockId", blockId ?: JSONObject.NULL)
      .put("executionPriceSolPerToken", executionPriceSolPerToken ?: JSONObject.NULL)
      .put("tokenAmountDelta", tokenAmountDelta ?: JSONObject.NULL)
      .put("walletDeltaSol", walletDeltaSol ?: JSONObject.NULL)
      .put("networkFeeSol", networkFeeSol ?: JSONObject.NULL)
      .put("netPnlSol", netPnlSol ?: JSONObject.NULL)
      .put("marketPriceUsd", marketPriceUsd ?: JSONObject.NULL)
      .put("marketCapUsd", marketCapUsd ?: JSONObject.NULL)
      .put("liquidityUsd", liquidityUsd ?: JSONObject.NULL)
      .put("momentumPct", momentumPct ?: JSONObject.NULL)
      .put("volatilityPct", volatilityPct ?: JSONObject.NULL)
      .put("liquidityChangePct", liquidityChangePct ?: JSONObject.NULL)
      .put("probabilityProfit", probabilityProfit ?: JSONObject.NULL)
      .put("expectedNetReturnPct", expectedNetReturnPct ?: JSONObject.NULL)
      .put("predictionId", predictionId ?: JSONObject.NULL)
      .put("transactionSignature", transactionSignature ?: JSONObject.NULL)
      .put("initialTokenAmount", initialTokenAmount ?: JSONObject.NULL)
      .put("cumulativeSoldTokenAmount", cumulativeSoldTokenAmount ?: JSONObject.NULL)
      .put("remainingTokenAmount", remainingTokenAmount ?: JSONObject.NULL)
      .put("cumulativeSoldPct", cumulativeSoldPct ?: JSONObject.NULL)
      .put("remainingPct", remainingPct ?: JSONObject.NULL)
      .put("lastQuantSellTargetPct", lastQuantSellTargetPct ?: JSONObject.NULL)
      .put("peakMarketCapUsd", peakMarketCapUsd ?: JSONObject.NULL)
      .put("profitCaptureEfficiencyPct", profitCaptureEfficiencyPct ?: JSONObject.NULL)
      .put("missedUpsideSol", missedUpsideSol ?: JSONObject.NULL)
      .put("marketContextSource", marketContextSource)
      .put("executionSource", if (mode == "LIVE") "confirmed Solana transaction settlement" else "paper simulation")
    repository.recordLifecycleSnapshot(TradeLifecycleSnapshotEntity(
      positionId = positionId, mint = mint, symbol = symbol, mode = mode,
      eventType = eventType, timestampMillis = capturedAt,
      executionPriceSolPerToken = executionPriceSolPerToken,
      tokenAmountDelta = tokenAmountDelta, walletDeltaSol = walletDeltaSol,
      networkFeeSol = networkFeeSol, netPnlSol = netPnlSol,
      marketPriceUsd = marketPriceUsd, marketCapUsd = marketCapUsd,
      liquidityUsd = liquidityUsd, momentumPct = momentumPct,
      volatilityPct = volatilityPct, liquidityChangePct = liquidityChangePct,
      probabilityProfit = probabilityProfit, expectedNetReturnPct = expectedNetReturnPct,
      predictionId = predictionId, transactionSignature = transactionSignature,
      snapshotJson = payload.toString()
    ))
  }

  private fun formatCompact(value: Double): String {
    return when {
      value >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
      value >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
      else -> String.format(Locale.US, "%.0f", value)
    }
  }

  private fun formatPct(value: Double): String = String.format(Locale.US, "%.1f", value)

  private fun formatSignedPct(value: Double): String =
    if (value >= 0) "+${String.format(Locale.US, "%.1f", value)}%"
    else "${String.format(Locale.US, "%.1f", value)}%"

  private fun formatSignedSol(value: Double): String =
    if (value >= 0) "+${String.format(Locale.US, "%.3f", value)} SOL"
    else "${String.format(Locale.US, "%.3f", value)} SOL"
}