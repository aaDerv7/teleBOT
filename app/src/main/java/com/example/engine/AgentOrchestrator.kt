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
import kotlinx.coroutines.channels.Channel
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
    const val RICK_BOT = "@RickBurpBot"
    const val TROJAN_BOT = "@solana_trojanbot"
    private const val SCOUT_RATE_LIMIT_MS = 3_000L
    private const val RISK_POLL_INTERVAL_MS = 15_000L
    private const val SEEN_CA_TTL_MS = 30L * 60L * 1000L
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private val _status = MutableStateFlow(OrchestratorStatus())
  val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

  private val _currentConfig = MutableStateFlow(AgentConfig())

  private val scoutQueue = Channel<NewPairSignal>(capacity = 64)
  private val seenContracts = ConcurrentHashMap<String, Long>()
  private val pendingAudits = ConcurrentHashMap<String, NewPairSignal>()
  private val pendingLiveBuys = ConcurrentHashMap<String, RickAuditReport>()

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
      pendingAudits = pendingAudits.size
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

    val scoutDispatcherJob = scope.launch {
      for (candidate in scoutQueue) {
        if (!isActive) break
        dispatchScoutToRick(candidate)
        delay(SCOUT_RATE_LIMIT_MS)
      }
    }

    val riskPollJob = scope.launch {
      while (isActive) {
        delay(RISK_POLL_INTERVAL_MS)
        pollOpenPositions()
      }
    }

    pipelineJobs = listOf(configListenerJob, messageRouterJob, pumpPortalJob, scoutDispatcherJob, riskPollJob)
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
    when {
      senderLower.contains("rickburpbot") || senderLower == RICK_BOT.lowercase(Locale.US) -> {
        handleRickReply(msg.text, config)
      }
      senderLower.contains("solana_trojanbot") || senderLower == TROJAN_BOT.lowercase(Locale.US) -> {
        handleTrojanReply(msg.text, config)
      }
      else -> {
        // Fallback detection if chatId wasn't mapped yet via SearchPublicChat
        val ca = BotMessageParser.extractContractAddress(msg.text)
        if (ca != null && pendingAudits.containsKey(ca)) {
          handleRickReply(msg.text, config)
        } else if (BotMessageParser.parseTrojanMessage(msg.text) != null) {
          handleTrojanReply(msg.text, config)
        }
      }
    }
  }

  private suspend fun handlePumpPortalMigration(
    migration: PumpPortalMigration,
    config: AgentConfig
  ) {
    val dex = pumpPortal.fetchDexMetadata(migration.mint)
    val pool = when {
      migration.pool.contains("raydium", true) -> "Raydium"
      migration.pool.contains("pump", true) -> "PumpSwap"
      dex?.pool?.equals("Raydium", true) == true -> "Raydium"
      dex?.pool?.equals("PumpSwap", true) == true -> "PumpSwap"
      else -> migration.pool
    }
    val symbol = dex?.symbol?.takeIf { it.isNotBlank() }
      ?: migration.cachedSymbol?.takeIf { it.isNotBlank() }
      ?: migration.cachedName?.takeIf { it.isNotBlank() }
      ?: migration.mint.take(4)
    val signal = NewPairSignal(
      contractAddress = migration.mint,
      symbol = symbol.uppercase(Locale.US),
      liquidityUsd = dex?.liquidityUsd ?: 0.0,
      marketCapUsd = dex?.marketCapUsd ?: 0.0,
      pool = pool
    )
    repository.addLog(
      AgentType.SCOUT,
      LogLevel.INFO,
      "PumpPortal migration • \${signal.symbol} • \${signal.pool}" +
        if (migration.signature.isNotBlank()) " • tx \${migration.signature.take(8)}..." else "",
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

    if (signal.liquidityUsd > 0.0 && signal.liquidityUsd < config.minLiquidityUsd) {
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.INFO,
        "Skipped $${signal.symbol}: Liq $${formatCompact(signal.liquidityUsd)} < min $${formatCompact(config.minLiquidityUsd)}",
        signal.contractAddress
      )
      return
    }

    if (signal.marketCapUsd > 0.0 && signal.marketCapUsd > config.maxMarketCapUsd) {
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.INFO,
        "Skipped $${signal.symbol}: MC $${formatCompact(signal.marketCapUsd)} > max $${formatCompact(config.maxMarketCapUsd)}",
        signal.contractAddress
      )
      return
    }

    repository.addLog(
      AgentType.SCOUT,
      LogLevel.PASS,
      "Queued $${signal.symbol} (${signal.pool}) • Liq $${formatCompact(signal.liquidityUsd)} • MC $${formatCompact(signal.marketCapUsd)}",
      signal.contractAddress
    )
    scoutQueue.trySend(signal)
  }

  private suspend fun dispatchScoutToRick(candidate: NewPairSignal) {
    if (telegramGateway.authState.value != TelegramAuthState.Ready) {
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.WARN,
        "Skipped Rick audit for $${candidate.symbol}: Telegram not connected",
        candidate.contractAddress
      )
      return
    }

    pendingAudits[candidate.contractAddress] = candidate
    _status.value = _status.value.copy(pendingAudits = pendingAudits.size)

    val result = telegramGateway.sendMessageToBot(RICK_BOT, candidate.contractAddress)
    if (result.isSuccess) {
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.INFO,
        "Sent $${candidate.symbol} CA to $RICK_BOT (3s rate limit)",
        candidate.contractAddress
      )
    } else {
      pendingAudits.remove(candidate.contractAddress)
      _status.value = _status.value.copy(pendingAudits = pendingAudits.size)
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.ERROR,
        "Failed sending CA to $RICK_BOT: ${result.exceptionOrNull()?.message}",
        candidate.contractAddress
      )
    }
  }

  private suspend fun handleRickReply(text: String, config: AgentConfig) {
    val report = BotMessageParser.parseRickAuditReport(text) ?: return

    report.solPriceUsd?.let { solPrice ->
      preferences.updateSolPriceUsd(solPrice)
    }

    // 1. Check if this is a Risk price update for an active position
    val activePos = repository.findActiveByContract(report.contractAddress, isPaper = !config.isLiveMode)
    if (activePos != null) {
      evaluateRiskOnRickUpdate(activePos, report, config)
      return
    }

    // 2. Otherwise evaluate as an Analyst audit
    val candidate = pendingAudits.remove(report.contractAddress)
    _status.value = _status.value.copy(pendingAudits = pendingAudits.size)
    if (candidate == null && !_status.value.isRunning) return

    val failures = mutableListOf<String>()
    if (report.marketCapUsd > config.maxMarketCapUsd) {
      failures += "MC $${formatCompact(report.marketCapUsd)} > $${formatCompact(config.maxMarketCapUsd)}"
    }
    if (report.liquidityUsd > 0.0 && report.liquidityUsd < config.minLiquidityUsd) {
      failures += "Liq $${formatCompact(report.liquidityUsd)} < $${formatCompact(config.minLiquidityUsd)}"
    }
    if (report.top10HoldersPct > config.maxTop10HoldersPct) {
      failures += "Top10 ${formatPct(report.top10HoldersPct)}% > ${formatPct(config.maxTop10HoldersPct)}%"
    }
    if (report.devHoldingPct > config.maxDevHoldingPct) {
      failures += "Dev ${formatPct(report.devHoldingPct)}% > ${formatPct(config.maxDevHoldingPct)}%"
    }
    if (report.insiderBundlePct > config.maxInsiderBundlePct) {
      failures += "Bundle ${formatPct(report.insiderBundlePct)}% > ${formatPct(config.maxInsiderBundlePct)}%"
    }
    if (report.snipersCount > config.maxSnipersCount) {
      failures += "Snipers ${report.snipersCount} > ${config.maxSnipersCount}"
    }
    if (config.requireMintDisabled && !report.mintDisabled) {
      failures += "Mint Auth Active"
    }
    if (config.requireFreezeDisabled && !report.freezeDisabled) {
      failures += "Freeze Auth Active"
    }

    if (failures.isNotEmpty()) {
      repository.addLog(
        AgentType.ANALYST,
        LogLevel.WARN,
        "Rejected $${report.symbol}: ${failures.joinToString(" • ")}",
        report.contractAddress
      )
      return
    }

    repository.addLog(
      AgentType.ANALYST,
      LogLevel.PASS,
      "SAFE $${report.symbol} • Top10 ${formatPct(report.top10HoldersPct)}% • MC $${formatCompact(report.marketCapUsd)}",
      report.contractAddress
    )

    triggerSniper(report, candidate?.pool ?: BotMessageParser.detectPool(text), config)
  }

  private suspend fun triggerSniper(
    report: RickAuditReport,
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
        report.contractAddress
      )
      return
    }

    if (config.isLiveMode) {
      pendingLiveBuys[report.contractAddress] = report
      val sendRes = telegramGateway.sendMessageToBot(TROJAN_BOT, report.contractAddress)
      if (sendRes.isSuccess) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.EXEC,
          "LIVE BUY sent to $TROJAN_BOT for $${report.symbol} (${String.format(Locale.US, "%.2f", config.tradeSizeSol)} SOL)",
          report.contractAddress
        )
      } else {
        pendingLiveBuys.remove(report.contractAddress)
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.ERROR,
          "LIVE BUY failed for $${report.symbol}: ${sendRes.exceptionOrNull()?.message}",
          report.contractAddress
        )
      }
    } else {
      val openResult = repository.openPosition(
        contractAddress = report.contractAddress,
        symbol = report.symbol,
        pool = pool,
        entryMarketCapUsd = report.marketCapUsd,
        investedSol = config.tradeSizeSol,
        isPaper = true,
        solPriceUsd = config.solPriceUsd
      )
      if (openResult.isSuccess) {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.EXEC,
          "PAPER BUY $${report.symbol} • ${String.format(Locale.US, "%.2f", config.tradeSizeSol)} SOL @ MC $${formatCompact(report.marketCapUsd)}",
          report.contractAddress
        )
      } else {
        repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          "PAPER BUY blocked for $${report.symbol}: ${openResult.exceptionOrNull()?.message}",
          report.contractAddress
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

        val ca = event.contractAddress ?: matchedReport?.contractAddress ?: return
        val symbol = event.symbol ?: matchedReport?.symbol ?: ca.take(4)
        val entryMc = event.entryMarketCapUsd ?: matchedReport?.marketCapUsd ?: 50_000.0
        val spentSol = event.spentSol ?: config.tradeSizeSol

        val result = repository.openPosition(
          contractAddress = ca,
          symbol = symbol,
          pool = config.targetPool.label,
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
    if (telegramGateway.authState.value != TelegramAuthState.Ready) return

    val activePositions = repository.getActivePositionsOnce(isPaper = !config.isLiveMode)
    if (activePositions.isEmpty()) return

    for (position in activePositions) {
      telegramGateway.sendMessageToBot(RICK_BOT, position.contractAddress)
      delay(1_200L)
    }
  }

  private suspend fun evaluateRiskOnRickUpdate(
    position: PositionEntity,
    report: RickAuditReport,
    config: AgentConfig
  ) {
    val updated = repository.updatePositionMarketCap(
      positionId = position.id,
      newMarketCapUsd = report.marketCapUsd,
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
