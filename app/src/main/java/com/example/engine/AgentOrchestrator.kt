package com.example.engine

import com.example.data.local.PositionEntity
import com.example.data.preferences.SettingsPreferencesRepository
import com.example.data.repository.TradingRepository
import com.example.domain.model.AgentConfig
import com.example.domain.model.AgentStatus
import com.example.domain.model.AgentType
import com.example.domain.model.IncomingTelegramMessage
import com.example.domain.model.LogLevel
import com.example.domain.model.TargetPool
import com.example.domain.model.TelegramAuthState
import com.example.telegram.TelegramGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class OrchestratorStatus(
  val isRunning: Boolean = false,
  val scoutStatus: AgentStatus = AgentStatus.IDLE,
  val analystStatus: AgentStatus = AgentStatus.IDLE,
  val sniperStatus: AgentStatus = AgentStatus.IDLE,
  val riskStatus: AgentStatus = AgentStatus.IDLE,
  val bankStatus: AgentStatus = AgentStatus.IDLE,
  val pendingAudits: Int = 0
) {
  val runningCount: Int
    get() = listOf(scoutStatus, analystStatus, sniperStatus, riskStatus, bankStatus)
      .count { it != AgentStatus.IDLE }
}

class AgentOrchestrator(
  private val telegramGateway: TelegramGateway,
  private val repository: TradingRepository,
  private val preferences: SettingsPreferencesRepository,
  private val pumpPortal: PumpPortalWebSocketClient
) {
  companion object {
    const val TROJAN_BOT = "@solana_trojanbot"
    private const val RISK_POLL_INTERVAL_MS = 15_000L
    private const val SEEN_CA_TTL_MS = 30L * 60L * 1000L
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private val _status = MutableStateFlow(OrchestratorStatus())
  val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

  private val _currentConfig = MutableStateFlow(AgentConfig())

  private val scoutQueue = Channel<NewPairSignal>(capacity = 64)
  private val nativeAnalyst = NativeAnalystClient()
  private val _analystAudits = MutableStateFlow<List<AnalystAuditRecord>>(emptyList())
  val analystAudits: StateFlow<List<AnalystAuditRecord>> = _analystAudits.asStateFlow()
  private val seenContracts = ConcurrentHashMap<String, Long>()
  private val pendingLiveBuys = ConcurrentHashMap<String, AnalystAuditRecord>()

  private var pipelineJobs: List<Job> = emptyList()

  init {
    scope.launch {
      val initial = preferences.agentConfigFlow.first()
      _currentConfig.value = initial
      repository.ensureInitialized(initial.solPriceUsd)
      preferences.agentConfigFlow.collect { updated ->
        _currentConfig.value = updated
        if (updated.engineEnabled && !_status.value.isRunning) {
          start()
        } else if (!updated.engineEnabled && _status.value.isRunning) {
          stop()
        }
      }
    }
  }

  fun start() {
    if (_status.value.isRunning) return
    val cfg = _currentConfig.value

    _status.value = OrchestratorStatus(
      isRunning = true,
      scoutStatus = AgentStatus.WATCHING,
      analystStatus = AgentStatus.READY,
      sniperStatus = AgentStatus.ARMED,
      riskStatus = AgentStatus.WATCHING,
      bankStatus = AgentStatus.READY,
      pendingAudits = 0
    )

    val configListenerJob = scope.launch {
      repository.addLog(
        AgentType.TDLIB,
        LogLevel.INFO,
        "Orchestrator armed in ${if (cfg.isLiveMode) "LIVE" else "PAPER"} mode • Scout: PumpPortal migrations"
      )
    }

    val messageRouterJob = scope.launch {
      telegramGateway.incomingMessages.collect { msg ->
        handleIncomingMessage(msg)
      }
    }

    pumpPortal.start()

    val pumpPortalJob = scope.launch {
      pumpPortal.migrations.collect { migration ->
        handlePumpPortalMigration(migration, _currentConfig.value)
      }
    }

    val analystDispatcherJob = scope.launch {
      for (candidate in scoutQueue) {
        if (!isActive) break
        dispatchScoutToAnalyst(candidate, _currentConfig.value)
      }
    }

    val riskPollJob = scope.launch {
      while (isActive) {
        delay(RISK_POLL_INTERVAL_MS)
        pollOpenPositions()
      }
    }

    pipelineJobs = listOf(configListenerJob, messageRouterJob, pumpPortalJob, analystDispatcherJob, riskPollJob)
  }

  fun stop() {
    pipelineJobs.forEach { it.cancel() }
    pipelineJobs = emptyList()
    pumpPortal.stop()
    _status.value = OrchestratorStatus(isRunning = false)
    scope.launch {
      repository.addLog(AgentType.TDLIB, LogLevel.INFO, "Orchestrator paused")
    }
  }

  suspend fun panicSell(position: PositionEntity) {
    val config = _currentConfig.value
    repository.markPositionPendingSell(position.id)
    repository.addLog(
      AgentType.RISK,
      LogLevel.WARN,
      "PANIC SELL triggered for $${position.symbol} (${position.contractAddress.take(6)}...)",
      position.contractAddress
    )

    if (!position.isPaper) {
      val cmd = "/sell ${position.contractAddress} 100%"
      val result = telegramGateway.sendMessageToBot(TROJAN_BOT, cmd)
      if (result.isFailure) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.ERROR,
          "Failed to dispatch Trojan panic sell: ${result.exceptionOrNull()?.message}",
          position.contractAddress
        )
      } else {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.EXEC,
          "Dispatched Panic Sell command to $TROJAN_BOT",
          position.contractAddress
        )
      }
    } else {
      processClosedPosition(
        position = position,
        exitPnlPct = position.pnlPct,
        exitPnlSol = position.pnlSol,
        sellFraction = 1.0,
        reason = "PANIC_SELL",
        config = config
      )
    }
  }

  private suspend fun handleIncomingMessage(msg: IncomingTelegramMessage) {
    val config = _currentConfig.value
    val senderLower = msg.senderUsername.lowercase(Locale.US)
    if (senderLower.contains("solana_trojanbot") || senderLower == TROJAN_BOT.lowercase(Locale.US)) {
      handleTrojanReply(msg.text, config)
    } else if (BotMessageParser.parseTrojanMessage(msg.text) != null) {
      handleTrojanReply(msg.text, config)
    }
  }

  private suspend fun handlePumpPortalMigration(
    migration: PumpPortalMigration,
    config: AgentConfig
  ) {
    val pool = when {
      migration.pool.contains("raydium", true) -> "Raydium"
      migration.pool.contains("pump", true) -> "PumpSwap"
      else -> migration.pool
    }
    val symbol = migration.cachedSymbol?.takeIf { it.isNotBlank() }
      ?: migration.cachedName?.takeIf { it.isNotBlank() }
      ?: migration.mint.take(4)
    val signal = NewPairSignal(
      contractAddress = migration.mint,
      symbol = symbol.uppercase(Locale.US),
      liquidityUsd = 0.0,
      marketCapUsd = 0.0,
      pool = pool
    )
    repository.addLog(
      AgentType.SCOUT,
      LogLevel.INFO,
      "PumpPortal migration • ${signal.symbol} • ${signal.pool}" +
        if (migration.signature.isNotBlank()) " • tx ${migration.signature.take(8)}..." else "",
      signal.contractAddress
    )
    processScoutSignal(signal, config)
  }

  private suspend fun processScoutSignal(signal: NewPairSignal, config: AgentConfig) {
    val now = System.currentTimeMillis()

    // Prune expired entries
    seenContracts.entries.removeIf { now - it.value > SEEN_CA_TTL_MS }
    if (seenContracts.putIfAbsent(signal.contractAddress, now) != null) {
      return
    }

    // Pool filter
    val poolMatches = when (config.targetPool) {
      TargetPool.ALL -> true
      TargetPool.RAYDIUM -> signal.pool.equals("Raydium", ignoreCase = true)
      TargetPool.PUMPSWAP -> signal.pool.equals("PumpSwap", ignoreCase = true)
    }
    if (!poolMatches) {
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.INFO,
        "Filtered $${signal.symbol} (${signal.pool} != ${config.targetPool.label})",
        signal.contractAddress
      )
      return
    }

    repository.addLog(
      AgentType.SCOUT, LogLevel.INFO,
      "Queued ${signal.symbol} for native security + market analysis",
      signal.contractAddress
    )
    val queued = scoutQueue.trySend(signal)
    if (queued.isFailure) {
      repository.addLog(AgentType.ANALYST, LogLevel.WARN, "Analyst queue full; candidate not submitted", signal.contractAddress)
    }
  }


  private suspend fun dispatchScoutToAnalyst(candidate: NewPairSignal, config: AgentConfig) {
    repository.addLog(AgentType.ANALYST, LogLevel.INFO,
      "Analyzing ${candidate.symbol} • RugCheck + DexScreener parallel", candidate.contractAddress)

    val (rug, firstDex) = coroutineScope {
      val security = async { runCatching { nativeAnalyst.fetchRugCheck(candidate.contractAddress) }.getOrNull() }
      val market = async { runCatching { nativeAnalyst.fetchDexMarket(candidate.contractAddress) }.getOrNull() }
      security.await() to market.await()
    }
    var dex = firstDex
    if (dex == null) { delay(1_500L); dex = nativeAnalyst.fetchDexMarket(candidate.contractAddress) }
    if (dex == null) { delay(2_500L); dex = nativeAnalyst.fetchDexMarket(candidate.contractAddress) }

    val reasons = mutableListOf<String>()
    val riskLevel = rug?.riskLevel ?: "Unavailable"
    val symbol = dex?.symbol?.takeIf { it.isNotBlank() } ?: rug?.symbol?.takeIf { it.isNotBlank() } ?: candidate.symbol
    val liquidity = dex?.liquidityUsd
    val marketCap = dex?.marketCapUsd
    if (rug == null) reasons += "RugCheck report unavailable"
    if (dex == null) reasons += "DexScreener pair not indexed"

    var decision = AnalystDecision.PENDING
    if (rug != null && dex != null) {
      if (config.requireMintDisabled && !rug.mintDisabled) reasons += "Mint authority active"
      if (config.requireFreezeDisabled && !rug.freezeDisabled) reasons += "Freeze authority active"
      if (rug.top10HoldersPct == null) reasons += "Top 10 holder data unavailable"
      else if (rug.top10HoldersPct > config.maxTop10HoldersPct) reasons += "Top 10 holders ${formatPct(rug.top10HoldersPct)}% > ${formatPct(config.maxTop10HoldersPct)}%"
      if (rug.devHoldingPct == null) reasons += "Creator holding data unavailable"
      else if (rug.devHoldingPct > config.maxDevHoldingPct) reasons += "Dev holding ${formatPct(rug.devHoldingPct)}% > ${formatPct(config.maxDevHoldingPct)}%"
      if (rug.insiderPct == null) reasons += "Insider cluster data unavailable"
      else if (rug.insiderPct > config.maxInsiderBundlePct) reasons += "Insider holding ${formatPct(rug.insiderPct)}% > ${formatPct(config.maxInsiderBundlePct)}%"
      if (rug.riskLevel.equals("Danger", true)) reasons += "RugCheck risk level: Danger"
      if (rug.riskLevel.equals("Warn", true)) reasons += "RugCheck risk level: Warn — manual review required"
      if (rug.riskLevel.equals("Unknown", true)) reasons += "RugCheck risk classification unavailable"
      if (liquidity == null || liquidity <= 0.0) reasons += "Liquidity data unavailable"
      else if (liquidity < config.minLiquidityUsd) reasons += "Liquidity $${formatCompact(liquidity)} < min $${formatCompact(config.minLiquidityUsd)}"
      if (marketCap == null || marketCap <= 0.0) reasons += "Market cap / FDV unavailable"
      else if (marketCap > config.maxMarketCapUsd) reasons += "Market cap $${formatCompact(marketCap)} > max $${formatCompact(config.maxMarketCapUsd)}"

      val hardFailure = reasons.any { it.contains("active", true) || it.contains(" > ") || it.contains("Danger", true) }
      decision = when {
        reasons.isEmpty() -> AnalystDecision.PASS
        hardFailure -> AnalystDecision.REJECTED
        else -> AnalystDecision.PENDING
      }
    }

    val audit = AnalystAuditRecord(
      mint = candidate.contractAddress, symbol = symbol, pool = dex?.pool ?: candidate.pool,
      decision = decision, riskLevel = riskLevel, riskScore = rug?.riskScore,
      top10HoldersPct = rug?.top10HoldersPct, devHoldingPct = rug?.devHoldingPct,
      insiderPct = rug?.insiderPct, liquidityUsd = liquidity, marketCapUsd = marketCap,
      reasons = reasons.ifEmpty { listOf("RugCheck Good • configured security and market checks passed") }
    )
    _analystAudits.value = (listOf(audit) + _analystAudits.value).take(50)
    when (decision) {
      AnalystDecision.PASS -> {
        repository.addLog(AgentType.ANALYST, LogLevel.PASS,
          "LOLOS ${audit.symbol} • RugCheck ${audit.riskLevel} • Top10 ${formatPct(audit.top10HoldersPct ?: 0.0)}% • Liq $${formatCompact(liquidity ?: 0.0)} • MC $${formatCompact(marketCap ?: 0.0)}",
          audit.mint)
        triggerSniper(audit, audit.pool, config)
      }
      AnalystDecision.REJECTED -> repository.addLog(AgentType.ANALYST, LogLevel.WARN,
        "DITOLAK ${audit.symbol}: ${reasons.joinToString(" • ")}", audit.mint)
      AnalystDecision.PENDING -> repository.addLog(AgentType.ANALYST, LogLevel.INFO,
        "PENDING ${audit.symbol}: ${reasons.joinToString(" • ")}", audit.mint)
    }
  }

  private suspend fun triggerSniper(
    report: AnalystAuditRecord,
    pool: String,
    config: AgentConfig
  ) {
    val isPaper = !config.isLiveMode
    val active = repository.getActivePositionsOnce(isPaper = isPaper)
    if (active.size >= config.maxConcurrentPositions) {
      repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        "Skipped $${report.symbol}: max concurrent positions (${active.size}/${config.maxConcurrentPositions}) reached",
        report.mint
      )
      return
    }

    if (config.isLiveMode) {
      pendingLiveBuys[report.mint] = report
      val sendRes = telegramGateway.sendMessageToBot(TROJAN_BOT, report.mint)
      if (sendRes.isSuccess) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.EXEC,
          "LIVE BUY sent to $TROJAN_BOT for $${report.symbol} (${String.format(Locale.US, "%.2f", config.tradeSizeSol)} SOL)",
          report.mint
        )
      } else {
        pendingLiveBuys.remove(report.mint)
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.ERROR,
          "LIVE BUY failed for $${report.symbol}: ${sendRes.exceptionOrNull()?.message}",
          report.mint
        )
      }
    } else {
      val openResult = repository.openPosition(
        contractAddress = report.mint,
        symbol = report.symbol,
        pool = pool,
        entryMarketCapUsd = report.marketCapUsd ?: return,
        investedSol = config.tradeSizeSol,
        isPaper = true,
        solPriceUsd = config.solPriceUsd
      )
      if (openResult.isSuccess) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.EXEC,
          "PAPER BUY $${report.symbol} • ${String.format(Locale.US, "%.2f", config.tradeSizeSol)} SOL @ MC $${formatCompact(report.marketCapUsd ?: 0.0)}",
          report.mint
        )
      } else {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "PAPER BUY blocked for $${report.symbol}: ${openResult.exceptionOrNull()?.message}",
          report.mint
        )
      }
    }
  }

  private suspend fun handleTrojanReply(text: String, config: AgentConfig) {
    val event = BotMessageParser.parseTrojanMessage(text) ?: return
    when (event) {
      is TrojanEvent.BuyConfirmation -> {
        event.walletBalanceSol?.let { bal ->
          repository.setLiveWalletBalance(bal, config.solPriceUsd)
        }
        val matchedReport = event.contractAddress?.let { pendingLiveBuys.remove(it) }
          ?: pendingLiveBuys.entries.firstOrNull { (_, r) ->
            event.symbol != null && r.symbol.equals(event.symbol, ignoreCase = true)
          }?.also { pendingLiveBuys.remove(it.key) }?.value

        val ca = event.contractAddress ?: matchedReport?.mint ?: return
        val symbol = event.symbol ?: matchedReport?.symbol ?: ca.take(4)
        val entryMc = event.entryMarketCapUsd ?: matchedReport?.marketCapUsd ?: return
        val spentSol = event.spentSol ?: config.tradeSizeSol

        val result = repository.openPosition(
          contractAddress = ca,
          symbol = symbol,
          pool = matchedReport?.pool ?: config.targetPool.label,
          entryMarketCapUsd = entryMc,
          investedSol = spentSol,
          isPaper = false,
          solPriceUsd = config.solPriceUsd
        )
        if (result.isSuccess) {
          repository.addLog(
            AgentType.SNIPER,
            LogLevel.PASS,
            "LIVE ENTRY confirmed $$symbol • ${String.format(Locale.US, "%.2f", spentSol)} SOL @ MC $${formatCompact(entryMc)}",
            ca
          )
        }
      }
      is TrojanEvent.SellReceipt -> {
        event.walletBalanceSol?.let { bal ->
          repository.setLiveWalletBalance(bal, config.solPriceUsd)
        }
        val activeLive = repository.getActivePositionsOnce(isPaper = false)
        val matchedPos = activeLive.firstOrNull { pos ->
          (event.contractAddress != null && pos.contractAddress == event.contractAddress) ||
            (event.symbol != null && pos.symbol.equals(event.symbol, ignoreCase = true))
        } ?: return

        val sellFraction = (config.sellPercentagePerSignal / 100.0).coerceIn(0.1, 1.0)
        val realizedSol = event.pnlSol ?: event.receivedSol?.minus(matchedPos.investedSol * sellFraction) ?: matchedPos.pnlSol
        val realizedPct = event.pnlPct ?: if (matchedPos.investedSol > 0.0) (realizedSol / matchedPos.investedSol) * 100.0 else 0.0

        processClosedPosition(
          position = matchedPos,
          exitPnlPct = realizedPct,
          exitPnlSol = realizedSol,
          sellFraction = sellFraction,
          reason = "TROJAN_SIGNAL",
          config = config
        )
      }
    }
  }

  private suspend fun pollOpenPositions() {
    val config = _currentConfig.value
    val activePositions = repository.getActivePositionsOnce(isPaper = !config.isLiveMode)
    if (activePositions.isEmpty()) return
    for (position in activePositions) {
      val market = nativeAnalyst.fetchDexMarket(position.contractAddress) ?: continue
      if (market.marketCapUsd > 0.0) evaluateRiskOnMarketUpdate(position, market.marketCapUsd, config)
      delay(250L)
    }
  }

  private suspend fun evaluateRiskOnMarketUpdate(
    position: PositionEntity,
    marketCapUsd: Double,
    config: AgentConfig
  ) {
    val updated = repository.updatePositionMarketCap(
      positionId = position.id,
      newMarketCapUsd = marketCapUsd,
      solPriceUsd = config.solPriceUsd
    ) ?: return

    val drawdownFromPeakPct = if (updated.peakMarketCapUsd > 0.0) {
      ((updated.peakMarketCapUsd - updated.currentMarketCapUsd) / updated.peakMarketCapUsd) * 100.0
    } else 0.0

    val triggerReason: String? = when {
      updated.pnlPct >= config.takeProfitPct -> "TP"
      updated.pnlPct <= -config.stopLossPct -> "SL"
      updated.peakMarketCapUsd > updated.entryMarketCapUsd &&
        drawdownFromPeakPct >= config.trailingStopPct -> "TRAILING_STOP"
      else -> null
    }

    if (triggerReason != null) {
      repository.addLog(
        AgentType.RISK,
        LogLevel.EXEC,
        "$triggerReason triggered on $${updated.symbol} (${formatSignedPct(updated.pnlPct)})",
        updated.contractAddress
      )
      if (!updated.isPaper) {
        val sellPct = config.sellPercentagePerSignal.toInt().coerceIn(10, 100)
        telegramGateway.sendMessageToBot(TROJAN_BOT, "/sell ${updated.contractAddress} $sellPct%")
      } else {
        processClosedPosition(
          position = updated,
          exitPnlPct = updated.pnlPct,
          exitPnlSol = updated.pnlSol * (config.sellPercentagePerSignal / 100.0),
          sellFraction = config.sellPercentagePerSignal / 100.0,
          reason = triggerReason,
          config = config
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
    config: AgentConfig
  ) {
    val closed = repository.closePosition(
      positionId = position.id,
      exitPnlPct = exitPnlPct,
      exitPnlSol = exitPnlSol,
      sellFraction = sellFraction,
      reason = reason,
      solPriceUsd = config.solPriceUsd
    ) ?: return

    repository.addLog(
      AgentType.BANK,
      if (exitPnlSol >= 0.0) LogLevel.PASS else LogLevel.WARN,
      "Closed $${closed.symbol} ($reason) • ${formatSignedPct(exitPnlPct)} (${formatSignedSol(exitPnlSol)})",
      closed.contractAddress
    )

    if (config.autoCompoundEnabled && exitPnlSol > 0.0) {
      val reinvestRatio = (config.profitReinvestRatePct / 100.0).coerceIn(0.0, 1.0)
      val nextTradeSizeSol = config.tradeSizeSol + (exitPnlSol * reinvestRatio)
      preferences.updateTradeSizeSol(nextTradeSizeSol)
      repository.addLog(
        AgentType.BANK,
        LogLevel.INFO,
        "Auto-compounded trade size: ${String.format(Locale.US, "%.3f", config.tradeSizeSol)} -> ${String.format(Locale.US, "%.3f", nextTradeSizeSol)} SOL",
        closed.contractAddress
      )
    }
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
