package com.aistudio.solbot.engine

import com.aistudio.solbot.data.SettingsStore
import com.aistudio.solbot.data.TradingRepository
import android.content.Context
import com.aistudio.solbot.data.WalletCredentialsStore
import com.aistudio.solbot.engine.gmgn.GmgnOnDemandClient
import com.aistudio.solbot.model.AgentConfig
import com.aistudio.solbot.model.AgentStatus
import com.aistudio.solbot.model.AnalystAuditRecord
import com.aistudio.solbot.model.AnalystDecision
import com.aistudio.solbot.model.NewPairSignal
import com.aistudio.solbot.model.OrchestratorStatus
import com.aistudio.solbot.model.PositionEntity
import com.aistudio.solbot.model.PositionStatus
import com.aistudio.solbot.model.TargetPool
import com.aistudio.solbot.model.WalletSettlementPatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

data class ExecutionGateResult(
    val approved: Boolean,
    val reason: String,
    val estimatedPriceImpactPct: Double = 0.0
)

private data class AnalystQueueItem(val signal: NewPairSignal, val poolLabel: String, val enqueuedAtMs: Long)

private data class PendingPairEntry(
    val signal: NewPairSignal,
    val poolLabel: String,
    val enqueuedAtMs: Long,
    var attempts: Int = 0
)

class AgentOrchestrator(
    private val settingsStore: SettingsStore,
    private val repository: TradingRepository,
    private val walletStore: WalletCredentialsStore,
    context: Context
) {
    companion object {
        const val RISK_POLL_INTERVAL_MS = 1_050L
        const val PENDING_MARKET_TTL_MS = 20_000L
        const val MAX_ANALYST_QUEUE_WAIT_MS = 15_000L
        const val MIN_POOL_LIQUIDITY_USD = 2_000.0
        const val MIN_WSOL_POOL_RESERVE = 5.0
        const val CONFIRM_TIMEOUT_MS = 20_000L
        const val SELL_RECONCILE_TIMEOUT_MS = 15_000L
        const val EMERGENCY_SELL_RETRY_DELAY_MS = 250L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pumpPortalTrade = PumpPortalLightningClient { level, message, mint ->
        repository.addLog("EXECUTION", level, message, mint)
    }
    private val jupiterClient = JupiterRiskClient()
    private val gmgnClient = GmgnOnDemandClient(context)
    private val solanaRpc = SolanaRpcClient()

    private val _status = MutableStateFlow(OrchestratorStatus())
    val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

    private val processedMints = ConcurrentHashMap<String, Long>()
    private val pendingPairs = ConcurrentHashMap<String, PendingPairEntry>()
    private val queuedMints = ConcurrentHashMap.newKeySet<String>()
    private val analystQueue = Channel<AnalystQueueItem>(capacity = 8)
    private val liveEntryReservationLock = Any()
    private var reservedLiveEntrySol: Double = 0.0
    private val latestRiskLiquidityByMint = ConcurrentHashMap<String, Double>()

    private var riskJob: Job? = null
    private var analystWorkerJob: Job? = null
    private var balanceSyncJob: Job? = null
    private var statusJob: Job? = null

    private val wsClient = PumpPortalWebSocketClient(
        scope = scope,
        onPair = { signal -> handleIncomingSignal(signal) },
        onDiagnostic = { level, message, mint ->
            repository.addLog("SCOUT", level, message, mint)
        }
    )

    val wsStatus: StateFlow<PumpPortalConnectionStatus> = wsClient.status

    @Volatile
    private var isRunning = false

    private fun buildSolanaRpc(): SolanaRpcClient = solanaRpc

    fun start() {
        if (isRunning) return
        isRunning = true
        settingsStore.updateConfig { it.copy(engineEnabled = true) }
        repository.addLog("SYSTEM", "INFO", "SolBot engine started")

        wsClient.start()

        analystWorkerJob = scope.launch {
            for (item in analystQueue) {
                if (!isRunning || !settingsStore.getConfig().analystAutoEnabled) {
                    pendingPairs.remove(item.signal.contractAddress)
                    queuedMints.remove(item.signal.contractAddress)
                    continue
                }
                if (System.currentTimeMillis() - item.enqueuedAtMs > MAX_ANALYST_QUEUE_WAIT_MS) {
                    pendingPairs.remove(item.signal.contractAddress)
                    queuedMints.remove(item.signal.contractAddress)
                    processedMints[item.signal.contractAddress] = System.currentTimeMillis()
                    repository.addLog("ANALYST", "WARN", "Queued mint expired before GMGN snapshot • entry blocked", item.signal.contractAddress)
                    continue
                }
                evaluateSignalWithGmgn(item.signal, item.poolLabel, isRetry = false)
            }
        }

        riskJob = scope.launch {
            while (isActive && isRunning) {
                val cfg = settingsStore.getConfig()
                if (cfg.riskAutoEnabled) {
                    evaluateActivePositions(cfg)
                }
                delay(RISK_POLL_INTERVAL_MS)
            }
        }

        balanceSyncJob = scope.launch {
            while (isActive && isRunning) {
                syncLiveBalanceInternal()
                delay(10_000L)
            }
        }

        statusJob = scope.launch {
            while (isActive && isRunning) {
                updateStatusSnapshot()
                delay(750L)
            }
        }
        updateStatusSnapshot()
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        settingsStore.updateConfig { it.copy(engineEnabled = false) }
        wsClient.stop()
        analystWorkerJob?.cancel()
        riskJob?.cancel()
        balanceSyncJob?.cancel()
        statusJob?.cancel()
        analystWorkerJob = null
        riskJob = null
        balanceSyncJob = null
        statusJob = null
        repository.addLog("SYSTEM", "WARN", "SolBot engine stopped")
        updateStatusSnapshot()
    }

    fun toggle(): Boolean {
        return if (isRunning) {
            stop()
            false
        } else {
            start()
            true
        }
    }

    private fun updateStatusSnapshot() {
        val cfg = settingsStore.getConfig()
        val isPaper = !cfg.isLiveMode
        val activeCount = repository.getActivePositions(isPaper).size
        val liveReady = if (cfg.isLiveMode) walletStore.isConfigured() else true

        _status.value = OrchestratorStatus(
            isRunning = isRunning,
            scoutStatus = when {
                !isRunning -> AgentStatus.IDLE
                wsStatus.value.connected -> AgentStatus.WATCHING
                else -> AgentStatus.READY
            },
            analystStatus = when {
                !isRunning -> AgentStatus.IDLE
                pendingPairs.isNotEmpty() -> AgentStatus.WATCHING
                cfg.analystAutoEnabled -> AgentStatus.READY
                else -> AgentStatus.IDLE
            },
            sniperStatus = when {
                !isRunning -> AgentStatus.IDLE
                cfg.sniperAutoEnabled && liveReady -> AgentStatus.ARMED
                else -> AgentStatus.IDLE
            },
            riskStatus = when {
                !isRunning -> AgentStatus.IDLE
                activeCount > 0 -> AgentStatus.WATCHING
                cfg.riskAutoEnabled -> AgentStatus.READY
                else -> AgentStatus.IDLE
            },
            bankStatus = when {
                !isRunning -> AgentStatus.IDLE
                cfg.bankAutoEnabled -> AgentStatus.READY
                else -> AgentStatus.IDLE
            },
            pendingAudits = pendingPairs.size
        )
    }

    suspend fun syncLiveBalanceInternal() {
        val address = walletStore.getPublicAddress()
        if (address.isBlank()) return
        val rpc = buildSolanaRpc()
        val bal = pumpPortalTrade.getSolBalance(address, rpc)
        if (bal != null && bal.isFinite()) {
            repository.setLiveWalletBalance(bal)
        }
    }

    private suspend fun handleIncomingSignal(signal: NewPairSignal) {
        val cfg = settingsStore.getConfig()
        if (!isRunning || !cfg.scoutAutoEnabled) return

        val now = System.currentTimeMillis()
        val lastProcessed = processedMints[signal.contractAddress]
        if (lastProcessed != null && now - lastProcessed < 60_000L) return

        val poolLower = signal.pool.lowercase()
        val poolLabel = when {
            poolLower.contains("raydium") -> "Raydium"
            else -> "PumpSwap"
        }

        val targetMatch = when (cfg.targetPool) {
            TargetPool.ALL -> true
            TargetPool.PUMPSWAP -> poolLower.contains("pump") || poolLower.contains("pump-amm")
            TargetPool.RAYDIUM -> poolLower.contains("raydium")
        }
        if (!targetMatch) {
            repository.addLog(
                "SCOUT",
                "INFO",
                "Skipped ${signal.symbol}: pool $poolLabel excluded by ${cfg.targetPool.label}",
                signal.contractAddress
            )
            return
        }

        // Fast hint guard ignoring non-address placeholders like "pump-amm"
        val cleanHint = signal.poolAddressHint?.takeIf {
            !it.equals("pump-amm", ignoreCase = true) && SolanaCrypto.isValidAddress(it)
        }
        val normalizedSignal = signal.copy(poolAddressHint = cleanHint)

        repository.addLog("SCOUT", "INFO", "Detected migrated token ${normalizedSignal.symbol} on $poolLabel", normalizedSignal.contractAddress)

        if (!cfg.analystAutoEnabled) {
            processedMints[normalizedSignal.contractAddress] = now
            return
        }

        if (!queuedMints.add(normalizedSignal.contractAddress)) return
        pendingPairs[normalizedSignal.contractAddress] = PendingPairEntry(normalizedSignal, poolLabel, now)
        val queued = analystQueue.trySend(AnalystQueueItem(normalizedSignal, poolLabel, now))
        if (queued.isFailure) {
            queuedMints.remove(normalizedSignal.contractAddress)
            pendingPairs.remove(normalizedSignal.contractAddress)
            processedMints[normalizedSignal.contractAddress] = now
            repository.addLog("ANALYST", "WARN", "GMGN worker queue full • mint skipped", normalizedSignal.contractAddress)
        }
    }

    private suspend fun evaluateSignalWithGmgn(
        signal: NewPairSignal,
        poolLabel: String,
        isRetry: Boolean
    ) {
        val cfg = settingsStore.getConfig()
        val mint = signal.contractAddress
        pendingPairs[mint] = PendingPairEntry(signal, poolLabel, signal.firstSeenAtMs)
        try {
            repository.upsertAuditRecord(
                AnalystAuditRecord(
                    mint = mint, symbol = signal.symbol, pool = poolLabel,
                    decision = AnalystDecision.PENDING, riskLevel = "Checking",
                    riskScore = null, top10HoldersPct = null, devHoldingPct = null,
                    insiderPct = null, liquidityUsd = null, marketCapUsd = null,
                    reasons = listOf("GMGN on-demand snapshot started"),
                    tokenName = signal.symbol, imageUrl = null, predictionId = null,
                    isReentryQuant = false, momentumPct = null, volatilityPct = null,
                    liquidityChangePct = null, marketRegime = null, probabilityProfit = null,
                    probabilityLoss = null, expectedNetReturnPct = null, quantConfidence = null,
                    orderFlowAvailable = false, checkedAtMillis = System.currentTimeMillis()
                )
            )
            repository.addLog("ANALYST", "INFO", "GMGN snapshot started • per-mint worker • 10s hard deadline", mint)

            val result = gmgnClient.analyze(mint)
            val analysis = result.analysis
            val market = GmgnSnapshotMapper.map(analysis, mint, poolLabel, signal.poolAddressHint)
            val sec = market.security
            val incompleteReasons = mutableListOf<String>()

            if (!result.complete) incompleteReasons += "Missing GMGN endpoints: " + result.missingEndpoints.joinToString(", ").ifBlank { "snapshot timeout" }
            if (market.priceUsd <= 0.0) incompleteReasons += "Token price unavailable"
            if (market.liquidityUsd <= 0.0) incompleteReasons += "Pool liquidity unavailable"
            if (market.marketCapUsd <= 0.0) incompleteReasons += "Market cap/supply unavailable"
            if (sec.riskScore == null) incompleteReasons += "GMGN rug risk score unavailable"
            if (sec.top10HoldersPct == null) incompleteReasons += "Top 10 holder concentration unavailable"
            if (analysis.holders.isEmpty()) incompleteReasons += "Holder endpoint returned no parseable holders"
            if (analysis.traders.isEmpty()) incompleteReasons += "Trader endpoint returned no parseable traders"
            if (cfg.maxInsiderBundlePct > 0.0 && sec.insiderPct == null) incompleteReasons += "Insider holder classification unavailable"
            if (sec.mintDisabled == null) incompleteReasons += "Mint authority status unavailable"
            if (sec.freezeDisabled == null) incompleteReasons += "Freeze authority status unavailable"
            if (cfg.maxDevHoldingPct > 0.0 && sec.devHoldingPct == null) incompleteReasons += "Developer holding percentage unavailable"
            if (market.poolType.contains("pump", true) && market.quoteReserve <= 0.0) incompleteReasons += "PumpSwap quote reserve unavailable"
            if (market.candles.size < 4) incompleteReasons += "Insufficient OHLCV candles (" + market.candles.size + "/4 minimum)"

            // Preserve the last response from every GMGN endpoint in the audit record
            // so diagnostics remain visible after the one-shot WebView is destroyed.
            val endpointDiagnosticReasons = listOf("info", "security", "holders", "traders", "kline").map { key ->
                val status = analysis.endpointStatuses.firstOrNull { it.key == key }
                if (status == null) {
                    "GMGN_DIAG • ${key.uppercase()} • NO RESPONSE • endpoint status missing"
                } else {
                    val http = if (status.httpStatus in 100..599) "HTTP ${status.httpStatus}" else "NO HTTP STATUS"
                    val resultState = if (status.ok && status.hasData) "DATA OK" else "NO VALID DATA"
                    val preview = status.responsePreview.replace("\\s+".toRegex(), " ").take(4000)
                    "GMGN_DIAG • ${status.label} • $http • $resultState • ${status.url} • ${preview.ifBlank { "empty response / fetch error not exposed" }}"
                }
            }

            if (incompleteReasons.isNotEmpty()) {
                processedMints[mint] = System.currentTimeMillis()
                repository.upsertAuditRecord(
                    AnalystAuditRecord(
                        mint = mint, symbol = analysis.info.symbol.ifBlank { signal.symbol },
                        pool = market.poolType, decision = AnalystDecision.SKIPPED, riskLevel = "Unknown",
                        riskScore = sec.riskScore, top10HoldersPct = sec.top10HoldersPct,
                        devHoldingPct = sec.devHoldingPct, insiderPct = sec.insiderPct,
                        liquidityUsd = market.liquidityUsd.takeIf { it > 0.0 },
                        marketCapUsd = market.marketCapUsd.takeIf { it > 0.0 },
                        reasons = listOf("ANALYST_INCOMPLETE • " + result.elapsedMs + "ms") + incompleteReasons + endpointDiagnosticReasons,
                        tokenName = market.tokenName, imageUrl = null, predictionId = null,
                        isReentryQuant = false, momentumPct = null, volatilityPct = null,
                        liquidityChangePct = null, marketRegime = "INSUFFICIENT_DATA",
                        probabilityProfit = null, probabilityLoss = null, expectedNetReturnPct = null,
                        quantConfidence = null, orderFlowAvailable = false,
                        checkedAtMillis = System.currentTimeMillis()
                    )
                )
                repository.addLog("ANALYST", "WARN", "ANALYST_INCOMPLETE • " + signal.symbol + " • " + result.elapsedMs + "ms • entry blocked", mint)
                return
            }

            repository.recordMarketTick(mint, market.priceUsd, market.marketCapUsd, market.liquidityUsd)
            val reasons = mutableListOf<String>()
            if (market.liquidityUsd < MIN_POOL_LIQUIDITY_USD) {
                reasons += "Anti-rug floor: pool liquidity $" + "%.0f".format(market.liquidityUsd) + " < $2,000"
            }
            if (market.poolType.equals("PumpSwap", true) && market.quoteReserve < MIN_WSOL_POOL_RESERVE) {
                reasons += "Anti-rug floor: WSOL pool reserve " + "%.2f".format(market.quoteReserve) + " < 5.0 SOL"
            }
            if (market.liquidityUsd < cfg.minLiquidityUsd) {
                reasons += "Liquidity $" + "%.0f".format(market.liquidityUsd) + " below minimum $" + "%.0f".format(cfg.minLiquidityUsd)
            }
            if (cfg.maxMarketCapUsd > 0.0 && market.marketCapUsd > cfg.maxMarketCapUsd) {
                reasons += "Market Cap $" + "%.0f".format(market.marketCapUsd) + " exceeds ceiling $" + "%.0f".format(cfg.maxMarketCapUsd)
            }
            if (sec.mintDisabled == false) reasons += "Mint authority is still active"
            if (sec.freezeDisabled == false) reasons += "Freeze authority is still active"
            if ((sec.top10HoldersPct ?: 0.0) > cfg.maxTop10HoldersPct) {
                reasons += "Top 10 holders " + "%.1f".format(sec.top10HoldersPct) + "% > " + cfg.maxTop10HoldersPct + "%"
            }
            if ((sec.devHoldingPct ?: 0.0) > cfg.maxDevHoldingPct) {
                reasons += "Dev holding " + "%.1f".format(sec.devHoldingPct) + "% > " + cfg.maxDevHoldingPct + "%"
            }
            if ((sec.insiderPct ?: 0.0) > cfg.maxInsiderBundlePct) {
                reasons += "Insider concentration " + "%.1f".format(sec.insiderPct) + "% > " + cfg.maxInsiderBundlePct + "%"
            }
            if (sec.riskLevel.equals("Danger", true)) reasons += "GMGN security verdict: Danger"
            if (sec.riskLevel.equals("Warn", true)) reasons += "GMGN security warning — manual review required"

            val features = GmgnSnapshotMapper.marketFeatures(market)
            val isPaper = !cfg.isLiveMode
            val mode = if (isPaper) "PAPER" else "LIVE"
            val resolvedPreds = repository.getResolvedPredictions(mode)
            val wins = resolvedPreds.count { (it.outcomeNetReturnPct ?: 0.0) > 0.0 }
            val losses = resolvedPreds.count { (it.outcomeNetReturnPct ?: 0.0) < 0.0 }
            val other = resolvedPreds.size - wins - losses
            val avgWin = resolvedPreds.filter { (it.outcomeNetReturnPct ?: 0.0) > 0.0 }
                .mapNotNull { it.outcomeNetReturnPct }.takeIf { it.isNotEmpty() }?.average() ?: max(25.0, cfg.takeProfitPct * 0.6)
            val avgLoss = resolvedPreds.filter { (it.outcomeNetReturnPct ?: 0.0) < 0.0 }
                .mapNotNull { kotlin.math.abs(it.outcomeNetReturnPct ?: 0.0) }.takeIf { it.isNotEmpty() }?.average() ?: max(15.0, cfg.stopLossPct * 0.8)
            val baseProb = ProbabilityEngine.estimate(wins, losses, other, avgWin, avgLoss, roundTripCostPct = 2.0)
            val prob = ProbabilityEngine.estimateConditioned(
                base = baseProb, resolved = resolvedPreds, mint = mint,
                regime = features.regime, momentumPct = features.momentumPct,
                volatilityPct = features.volatilityPct, liquidityChangePct = features.liquidityChangePct
            )
            val existingForMint = repository.getPositionsByMint(mint, isPaper).isNotEmpty()
            val predId = if (reasons.isEmpty()) UUID.randomUUID().toString() else null
            if (predId != null) repository.createPrediction(predId, mint, mode, features, prob)

            repository.upsertAuditRecord(
                AnalystAuditRecord(
                    mint = mint, symbol = market.tokenSymbol ?: signal.symbol, pool = market.poolType,
                    decision = if (reasons.isEmpty()) AnalystDecision.PASS else AnalystDecision.REJECTED,
                    riskLevel = sec.riskLevel, riskScore = sec.riskScore,
                    top10HoldersPct = sec.top10HoldersPct, devHoldingPct = sec.devHoldingPct,
                    insiderPct = sec.insiderPct, liquidityUsd = market.liquidityUsd,
                    marketCapUsd = market.marketCapUsd,
                    reasons = if (reasons.isEmpty()) listOf("GMGN snapshot passed • holders " + analysis.holders.size + " • traders " + analysis.traders.size + " • " + market.candles.size + " 1m candles; latest marked in-progress") else reasons,
                    tokenName = market.tokenName, imageUrl = null, predictionId = predId,
                    isReentryQuant = existingForMint, momentumPct = features.momentumPct,
                    volatilityPct = features.volatilityPct, liquidityChangePct = features.liquidityChangePct,
                    marketRegime = features.regime.name, probabilityProfit = prob.probabilityProfit,
                    probabilityLoss = prob.probabilityLoss, expectedNetReturnPct = prob.expectedNetReturnPct,
                    quantConfidence = prob.confidence, orderFlowAvailable = false,
                    checkedAtMillis = System.currentTimeMillis()
                )
            )
            processedMints[mint] = System.currentTimeMillis()
            if (reasons.isNotEmpty()) {
                repository.addLog("ANALYST", "WARN", "Rejected " + (market.tokenSymbol ?: signal.symbol) + ": " + reasons.first(), mint)
                return
            }
            repository.addLog("ANALYST", "PASS", (market.tokenSymbol ?: signal.symbol) + " passed GMGN audit (" + market.poolType + ", Liq $" + "%.0f".format(market.liquidityUsd) + ")", mint)
            if (cfg.sniperAutoEnabled) {
                executeBuy(
                    mint = mint, symbol = market.tokenSymbol ?: signal.symbol,
                    pool = market.poolType, market = market, features = features,
                    prob = prob, predictionId = predId, tokenName = market.tokenName
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            processedMints[mint] = System.currentTimeMillis()
            repository.addLog("ANALYST", "ERROR", "GMGN snapshot failed • " + error.javaClass.simpleName + ": " + (error.message ?: "unknown") + " • entry blocked", mint)
        } finally {
            pendingPairs.remove(mint)
            queuedMints.remove(mint)
            updateStatusSnapshot()
        }
    }

    private suspend fun executeBuy(
        mint: String,
        symbol: String,
        pool: String,
        market: GmgnMarketSnapshot,
        features: MarketFeatures,
        prob: ProbabilityEstimate,
        predictionId: String?,
        tokenName: String?
    ) {
        val cfg = settingsStore.getConfig()
        val isPaper = !cfg.isLiveMode
        val mode = if (isPaper) "PAPER" else "LIVE"
        val wallet = repository.getWallet(isPaper)
        val spendable = synchronized(liveEntryReservationLock) {
            val reserved = if (isPaper) 0.0 else reservedLiveEntrySol
            max(0.0, wallet.solBalance - cfg.walletReserveSol - reserved)
        }

        val orderSizeSol = if (cfg.autoSizingEnabled) {
            val riskSized = UnifiedRiskExecutionEngine.adaptiveRisk(
                spendableSol = spendable,
                walletBalanceSol = wallet.solBalance,
                riskPerTradePct = cfg.riskPerTradePct,
                stopLossPct = cfg.stopLossPct,
                volatilityPct = features.volatilityPct,
                liquidityChangePct = features.liquidityChangePct,
                probabilityProfit = prob.probabilityProfit
            )
            val kelly = FractionalKellyEngine.calculate(
                probabilityProfit = prob.probabilityProfit,
                averageWinPct = prob.averageWinPct,
                averageLossPct = prob.averageLossPct,
                walletBalanceSol = wallet.solBalance,
                riskPerTradePct = cfg.riskPerTradePct,
                stopLossPct = cfg.stopLossPct,
                maxTradeSizeSol = cfg.maxTradeSizeSol,
                spendableSol = spendable,
                fraction = cfg.kellyMode.fraction,
                probabilityLoss = prob.probabilityLoss
            )
            val exposureCap = UnifiedRiskExecutionEngine.dynamicExposureCap(
                hardCeilingSol = cfg.maxTradeSizeSol,
                liquidityUsd = market.liquidityUsd,
                solPriceUsd = cfg.solPriceUsd,
                maxPriceImpactPct = cfg.maxPriceImpactPct
            )
            val candidate = if (kelly.edgeAvailable) {
                min(riskSized.riskSizedSol, kelly.recommendedSizeSol)
            } else {
                riskSized.riskSizedSol
            }
            min(candidate, min(spendable, exposureCap)).coerceIn(0.0, cfg.maxTradeSizeSol)
        } else {
            min(cfg.tradeSizeSol, spendable).coerceIn(0.0, cfg.maxTradeSizeSol)
        }

        if (orderSizeSol < 0.005) {
            repository.addLog("SNIPER", "WARN", "Skipped $symbol: sized order ${"%.4f".format(orderSizeSol)} SOL below 0.005 SOL floor", mint)
            return
        }

        val quote = AdaptiveExecutionPolicy.quote(
            configuredSlippagePct = cfg.slippagePct,
            configuredPriorityFeeSol = cfg.priorityFeeSol,
            orderSizeSol = orderSizeSol,
            liquidityUsd = market.liquidityUsd,
            volatilityPct = features.volatilityPct,
            urgency = 0.65
        )

        val gate = repository.evaluateTradeGate(
            isPaper = isPaper,
            requestedAmountSol = orderSizeSol,
            mint = mint,
            pool = pool,
            liquidityUsd = market.liquidityUsd,
            estimatedQuote = quote,
            config = cfg
        )
        if (!gate.approved) {
            repository.addLog("SNIPER", "WARN", "Blocked $symbol: ${gate.reason}", mint)
            return
        }

        if (isPaper) {
            val estTokens = if (market.priceUsd > 0.0) (orderSizeSol * cfg.solPriceUsd) / market.priceUsd else null
            val pos = repository.openPosition(
                contractAddress = mint,
                symbol = symbol,
                pool = pool,
                entryMarketCapUsd = market.marketCapUsd,
                investedSol = orderSizeSol,
                isPaper = true,
                entryFeeSol = quote.feeBudgetSol,
                predictionId = predictionId,
                tokenName = tokenName,
                initialTokenAmount = estTokens
            )
            if (pos != null) {
                repository.recordTradeExecution(
                    positionId = pos.id,
                    contractAddress = mint,
                    symbol = symbol,
                    side = "BUY",
                    mode = mode,
                    pool = pool,
                    status = "CONFIRMED",
                    requestedAmountSol = orderSizeSol,
                    requestedSlippagePct = quote.slippagePct,
                    requestedPriorityFeeSol = quote.priorityFeeSol,
                    estimatedPriceImpactPct = gate.estimatedPriceImpactPct,
                    liquiditySnapshotUsd = market.liquidityUsd,
                    notes = "Paper simulated fill"
                )
                repository.addLog("SNIPER", "EXEC", "[PAPER] Bought $symbol (${"%.3f".format(orderSizeSol)} SOL @ $${"%.0f".format(market.marketCapUsd)} MC)", mint)
            }
            return
        }

        // LIVE MODE via PumpPortal Lightning API
        if (!walletStore.isConfigured()) {
            repository.addLog("SNIPER", "ERROR", "Live Wallet / PumpPortal API key missing; skipping $symbol", mint)
            return
        }

        val reserveAmount = orderSizeSol + quote.priorityFeeSol + 0.002
        synchronized(liveEntryReservationLock) {
            val liveWallet = repository.getWallet(isPaper = false)
            if (liveWallet.solBalance - cfg.walletReserveSol - reservedLiveEntrySol < reserveAmount) {
                repository.addLog("SNIPER", "WARN", "Insufficient unreserved live SOL for $symbol", mint)
                return
            }
            reservedLiveEntrySol += reserveAmount
        }

        var released = false
        try {
            val tradeId = repository.recordTradeExecution(
                positionId = null,
                contractAddress = mint,
                symbol = symbol,
                side = "BUY",
                mode = "LIVE",
                pool = pool,
                status = "SUBMITTED",
                requestedAmountSol = orderSizeSol,
                requestedSlippagePct = quote.slippagePct,
                requestedPriorityFeeSol = quote.priorityFeeSol,
                estimatedPriceImpactPct = gate.estimatedPriceImpactPct,
                liquiditySnapshotUsd = market.liquidityUsd
            )

            val resp = pumpPortalTrade.executeTrade(
                apiKey = walletStore.getApiKey(),
                action = "buy",
                mint = mint,
                amount = "%.6f".format(orderSizeSol),
                denominatedInSol = true,
                slippagePct = quote.slippagePct.toInt(),
                priorityFeeSol = quote.priorityFeeSol,
                pool = "pump-amm"
            )

            val sig = resp.signature
            if (sig.isNullOrBlank()) {
                repository.patchTradeExecutionSettlement(
                    tradeId,
                    WalletSettlementPatch(status = "FAILED", parseStatus = "SUBMIT_ERROR", notes = resp.error)
                )
                repository.addLog("SNIPER", "ERROR", "PumpPortal BUY failed for $symbol: ${resp.error}", mint)
                return
            }

            val rpc = buildSolanaRpc()
            val confirmed = pumpPortalTrade.awaitConfirmation(sig, rpc, CONFIRM_TIMEOUT_MS)
            if (!confirmed) {
                // Upgrade 3: Reconcile timed-out buy before releasing reservation
                val reconciled = reconcileTimedOutBuyReservation(
                    signature = sig,
                    mint = mint,
                    symbol = symbol,
                    pool = pool,
                    market = market,
                    requestedSol = orderSizeSol,
                    feeBudgetSol = quote.feeBudgetSol,
                    predictionId = predictionId,
                    tokenName = tokenName,
                    tradeId = tradeId,
                    rpc = rpc
                )
                if (reconciled) {
                    repository.addLog("SNIPER", "EXEC", "[LIVE] Reconciled timed-out BUY $symbol ($sig)", mint)
                } else {
                    repository.addLog("SNIPER", "WARN", "Live BUY timed out & unconfirmed for $symbol ($sig)", mint)
                }
                return
            }

            finalizeConfirmedLiveBuy(
                sig = sig,
                mint = mint,
                symbol = symbol,
                pool = pool,
                market = market,
                requestedSol = orderSizeSol,
                feeBudgetSol = quote.feeBudgetSol,
                predictionId = predictionId,
                tokenName = tokenName,
                tradeId = tradeId,
                rpc = rpc
            )
        } finally {
            if (!released) {
                synchronized(liveEntryReservationLock) {
                    reservedLiveEntrySol = max(0.0, reservedLiveEntrySol - reserveAmount)
                }
                released = true
            }
        }
    }

    private suspend fun finalizeConfirmedLiveBuy(
        sig: String,
        mint: String,
        symbol: String,
        pool: String,
        market: GmgnMarketSnapshot,
        requestedSol: Double,
        feeBudgetSol: Double,
        predictionId: String?,
        tokenName: String?,
        tradeId: Long,
        rpc: SolanaRpcClient?
    ) {
        val pubAddr = walletStore.getPublicAddress()
        val settlement = pumpPortalTrade.getWalletSettlement(sig, pubAddr, mint, rpc)
        val tokenBal = pumpPortalTrade.getTokenBalance(pubAddr, mint, rpc)
        val actualSpent = settlement.walletDeltaSol?.let { kotlin.math.abs(it) }?.takeIf { it > 0.0 } ?: requestedSol
        val actualFee = settlement.networkFeeSol ?: feeBudgetSol
        val tokenAmt = settlement.tokenAmountDelta?.takeIf { it > 0.0 } ?: tokenBal

        val pos = repository.openPosition(
            contractAddress = mint,
            symbol = symbol,
            pool = pool,
            entryMarketCapUsd = market.marketCapUsd,
            investedSol = actualSpent,
            isPaper = false,
            entryFeeSol = actualFee,
            predictionId = predictionId,
            tokenName = tokenName,
            initialTokenAmount = tokenAmt
        )
        repository.patchTradeExecutionSettlement(
            tradeId,
            WalletSettlementPatch(
                status = "CONFIRMED",
                walletDeltaSol = settlement.walletDeltaSol,
                networkFeeSol = settlement.networkFeeSol,
                tokenAmountDelta = tokenAmt,
                effectivePriceSolPerToken = settlement.effectivePriceSolPerToken,
                parsedSlot = settlement.parsedSlot,
                parsedBlockTime = settlement.parsedBlockTime,
                parseStatus = settlement.parseStatus,
                notes = sig
            )
        )
        syncLiveBalanceInternal()
        repository.addLog("SNIPER", "EXEC", "[LIVE] Bought $symbol (${"%.3f".format(actualSpent)} SOL • ${sig.take(8)}...)", mint)
    }

    private suspend fun reconcileTimedOutBuyReservation(
        signature: String,
        mint: String,
        symbol: String,
        pool: String,
        market: GmgnMarketSnapshot,
        requestedSol: Double,
        feeBudgetSol: Double,
        predictionId: String?,
        tokenName: String?,
        tradeId: Long,
        rpc: SolanaRpcClient?
    ): Boolean {
        val status = rpc?.let { runCatching { it.getSignatureStatus(signature) }.getOrNull() }
        if (status != null && status.err == null &&
            (status.confirmationStatus == "confirmed" || status.confirmationStatus == "finalized")
        ) {
            finalizeConfirmedLiveBuy(signature, mint, symbol, pool, market, requestedSol, feeBudgetSol, predictionId, tokenName, tradeId, rpc)
            return true
        }
        val pubAddr = walletStore.getPublicAddress()
        val settlement = pumpPortalTrade.getWalletSettlement(signature, pubAddr, mint, rpc)
        if ((settlement.tokenAmountDelta ?: 0.0) > 0.0) {
            finalizeConfirmedLiveBuy(signature, mint, symbol, pool, market, requestedSol, feeBudgetSol, predictionId, tokenName, tradeId, rpc)
            return true
        }
        repository.patchTradeExecutionSettlement(
            tradeId,
            WalletSettlementPatch(status = "TIMEOUT", parseStatus = "UNCONFIRMED", notes = signature)
        )
        return false
    }

    private suspend fun evaluateActivePositions(cfg: AgentConfig) {
        val isPaper = !cfg.isLiveMode
        val active = repository.getOpenPositionsForMonitor(isPaper)
        if (active.isEmpty()) return

        val mints = active.map { it.contractAddress }.distinct()
        val rpc = buildSolanaRpc()

        val jupKey = walletStore.getJupiterApiKey()
        val jupMap = if (jupKey.isNotBlank()) {
            jupiterClient.fetchTokenPrices(mints, jupKey)
        } else emptyMap()

        for (pos in active) {
            if (!isRunning) break
            val mint = pos.contractAddress
            val jup = jupMap[mint]
            val currentMcap = jup?.marketCapUsd
            val currentLiq = jup?.liquidityUsd
            val currentPrice = jup?.priceUsd
            if (currentMcap == null || currentMcap <= 0.0) continue

            if (currentLiq != null) {
                latestRiskLiquidityByMint[mint] = currentLiq
                repository.recordMarketTick(mint, currentPrice, currentMcap, currentLiq)
            }
            val updatedPos = repository.updatePositionMarketCap(pos.id, currentMcap) ?: continue

            val tickEntities = repository.getMarketTicks(mint, 40)
            val recentLiqs = tickEntities.map { it.liquidityUsd }
            val liqAssess = LiquidityAwareExitEngine.assess(recentLiqs, currentLiq ?: recentLiqs.lastOrNull() ?: 0.0)
            val features = MarketIntelligenceEngine.analyze(
                tickEntities.map {
                    MarketTick(
                        timestampMillis = it.timestampMillis,
                        price = it.priceUsd ?: (it.marketCapUsd / 1_000_000_000.0),
                        liquidityUsd = it.liquidityUsd,
                        buyVolumeUsd = it.buyVolumeUsd,
                        sellVolumeUsd = it.sellVolumeUsd,
                        buyCount = it.buyCount,
                        sellCount = it.sellCount
                    )
                }
            )

            // Initialize token balance lazily on live positions if missing
            if (!isPaper && (updatedPos.initialTokenAmount == null || updatedPos.initialTokenAmount <= 0.0)) {
                val bal = pumpPortalTrade.getTokenBalance(walletStore.getPublicAddress(), mint, rpc)
                if (bal != null && bal > 0.0) {
                    repository.initializePositionHarvest(updatedPos.id, bal)
                }
            }

            val drawdownPct = if (updatedPos.peakMarketCapUsd > 0.0) {
                max(0.0, ((updatedPos.peakMarketCapUsd - currentMcap) / updatedPos.peakMarketCapUsd) * 100.0)
            } else 0.0

            val exitPlan = DynamicExitPolicy.evaluate(
                pnlPct = updatedPos.pnlPct,
                drawdownFromPeakPct = drawdownPct,
                peakAboveEntry = updatedPos.peakMarketCapUsd > updatedPos.entryMarketCapUsd * 1.05,
                liquidityCollapsed = cfg.emergencyExitEnabled && liqAssess.collapsed,
                stopLossPct = cfg.stopLossPct,
                maxDrawdownPct = cfg.maxDrawdownPct,
                trailingStopPct = cfg.trailingStopPct,
                takeProfitPct = cfg.takeProfitPct,
                takeProfitAlreadyTaken = updatedPos.cumulativeSoldPct >= 10.0,
                configuredTakeProfitSellPct = cfg.sellPercentagePerSignal,
                momentumPct = features.momentumPct,
                volatilityPct = features.volatilityPct,
                liquidityDropPct = liqAssess.dropPct,
                cumulativeSoldPct = updatedPos.cumulativeSoldPct
            )

            if (exitPlan != null) {
                val isEmergency = exitPlan.trigger == DynamicExitTrigger.LIQUIDITY_COLLAPSE ||
                    exitPlan.trigger == DynamicExitTrigger.STOP_LOSS ||
                    exitPlan.trigger == DynamicExitTrigger.MAX_DRAWDOWN
                executeSell(
                    pos = updatedPos,
                    sellPct = exitPlan.sellPercent.toDouble(),
                    reason = exitPlan.trigger.name,
                    isEmergency = isEmergency,
                    quantTargetPct = null,
                    liquidityUsd = currentLiq,
                    volatilityPct = features.volatilityPct
                )
                continue
            }

            // Dynamic Net Harvest check when in profit
            if (cfg.autoHarvestEnabled && updatedPos.pnlPct > 5.0 &&
                updatedPos.initialTokenAmount != null && updatedPos.remainingTokenAmount != null
            ) {
                val learnedBias = repository.getLearnedHarvestBiasPct(isPaper)
                val harvest = DynamicHarvestPolicy.evaluate(
                    pnlPct = updatedPos.pnlPct,
                    momentumPct = features.momentumPct,
                    volatilityPct = features.volatilityPct,
                    liquidityDropPct = liqAssess.dropPct,
                    initialTokenAmount = updatedPos.initialTokenAmount,
                    confirmedSoldTokenAmount = updatedPos.confirmedSoldTokenAmount,
                    remainingTokenAmount = updatedPos.remainingTokenAmount,
                    cumulativeSoldPct = updatedPos.cumulativeSoldPct,
                    lastQuantSellTargetPct = updatedPos.lastQuantSellTargetPct,
                    learnedHarvestBiasPct = learnedBias
                )
                if (harvest != null) {
                    val estExitFee = cfg.priorityFeeSol + 0.00001
                    val netPct = DynamicHarvestPolicy.netProfitPctAfterExitFee(
                        grossPnlSol = updatedPos.pnlSol,
                        estimatedExitFeeSol = estExitFee,
                        originalInvestedSol = updatedPos.originalInvestedSol
                    ) ?: 0.0
                    if (netPct > 1.0) {
                        executeSell(
                            pos = updatedPos,
                            sellPct = harvest.sellFractionOfRemaining * 100.0,
                            reason = "DYNAMIC_HARVEST",
                            isEmergency = false,
                            quantTargetPct = harvest.targetCumulativePct,
                            liquidityUsd = currentLiq,
                            volatilityPct = features.volatilityPct
                        )
                    }
                }
            }
        }
    }

    suspend fun manualSellPosition(positionId: Long, sellPercent: Double = 100.0) {
        val pos = repository.positionsFlow.value.firstOrNull { it.id == positionId } ?: return
        executeSell(
            pos = pos,
            sellPct = sellPercent,
            reason = "MANUAL_SELL",
            isEmergency = true,
            quantTargetPct = null,
            liquidityUsd = latestRiskLiquidityByMint[pos.contractAddress],
            volatilityPct = 20.0
        )
    }

    private suspend fun executeSell(
        pos: PositionEntity,
        sellPct: Double,
        reason: String,
        isEmergency: Boolean,
        quantTargetPct: Double?,
        liquidityUsd: Double?,
        volatilityPct: Double
    ) {
        if (!repository.claimPositionForSell(pos.id)) return
        val cfg = settingsStore.getConfig()
        val isPaper = pos.isPaper
        val mode = if (isPaper) "PAPER" else "LIVE"
        val fraction = (sellPct / 100.0).coerceIn(0.05, 1.0)
        val quote = AdaptiveExecutionPolicy.quote(
            configuredSlippagePct = cfg.slippagePct,
            configuredPriorityFeeSol = cfg.priorityFeeSol,
            orderSizeSol = max(0.05, pos.currentValueSol * fraction),
            liquidityUsd = liquidityUsd,
            volatilityPct = volatilityPct,
            urgency = if (isEmergency) 1.0 else 0.55
        )

        try {
            if (isPaper) {
                val soldTok = pos.remainingTokenAmount?.let { it * fraction }
                repository.closePosition(
                    positionId = pos.id,
                    reason = reason,
                    sellFraction = fraction,
                    estimatedFeeSol = quote.feeBudgetSol,
                    soldTokenAmount = soldTok,
                    quantTargetCumulativePct = quantTargetPct,
                    marketCapAtSellUsd = pos.currentMarketCapUsd
                )
                repository.recordTradeExecution(
                    positionId = pos.id,
                    contractAddress = pos.contractAddress,
                    symbol = pos.symbol,
                    side = "SELL",
                    mode = mode,
                    pool = pos.pool,
                    status = "CONFIRMED",
                    requestedAmountSol = pos.currentValueSol * fraction,
                    requestedSlippagePct = quote.slippagePct,
                    requestedPriorityFeeSol = quote.priorityFeeSol,
                    estimatedPriceImpactPct = 0.0,
                    liquiditySnapshotUsd = liquidityUsd,
                    notes = reason
                )
                repository.addLog("RISK", "EXEC", "[PAPER] Sold ${"%.0f".format(fraction * 100)}% ${pos.symbol} ($reason)", pos.contractAddress)
                return
            }

            if (!walletStore.isConfigured()) {
                repository.releasePositionSellClaim(pos.id)
                repository.addLog("RISK", "ERROR", "PumpPortal API key missing; cannot sell ${pos.symbol}", pos.contractAddress)
                return
            }

            val rpc = buildSolanaRpc()
            val amountStr = if (fraction >= 0.99) "100%" else "${(fraction * 100.0).toInt().coerceIn(5, 99)}%"
            val tradeId = repository.recordTradeExecution(
                positionId = pos.id,
                contractAddress = pos.contractAddress,
                symbol = pos.symbol,
                side = "SELL",
                mode = "LIVE",
                pool = pos.pool,
                status = "SUBMITTED",
                requestedAmountSol = pos.currentValueSol * fraction,
                requestedSlippagePct = quote.slippagePct,
                requestedPriorityFeeSol = quote.priorityFeeSol,
                estimatedPriceImpactPct = null,
                liquiditySnapshotUsd = liquidityUsd,
                notes = reason
            )

            var resp = pumpPortalTrade.executeTrade(
                apiKey = walletStore.getApiKey(),
                action = "sell",
                mint = pos.contractAddress,
                amount = amountStr,
                denominatedInSol = false,
                slippagePct = quote.slippagePct.toInt(),
                priorityFeeSol = quote.priorityFeeSol,
                pool = "pump-amm"
            )

            // Upgrade 4a: Emergency fast 1x retry with escalated slippage & priority fee after 250ms
            if (resp.signature.isNullOrBlank() && isEmergency) {
                delay(EMERGENCY_SELL_RETRY_DELAY_MS)
                val retrySlip = min(45, quote.slippagePct.toInt() + 10)
                val retryFee = min(0.05, quote.priorityFeeSol * 1.5)
                resp = pumpPortalTrade.executeTrade(
                    apiKey = walletStore.getApiKey(),
                    action = "sell",
                    mint = pos.contractAddress,
                    amount = amountStr,
                    denominatedInSol = false,
                    slippagePct = retrySlip,
                    priorityFeeSol = retryFee,
                    pool = "pump-amm"
                )
            }

            val sig = resp.signature
            if (sig.isNullOrBlank()) {
                repository.patchTradeExecutionSettlement(
                    tradeId,
                    WalletSettlementPatch(status = "FAILED", parseStatus = "SUBMIT_ERROR", notes = resp.error)
                )
                repository.releasePositionSellClaim(pos.id)
                repository.addLog("RISK", "ERROR", "Live SELL failed for ${pos.symbol}: ${resp.error}", pos.contractAddress)
                return
            }

            val confirmed = pumpPortalTrade.awaitConfirmation(sig, rpc, CONFIRM_TIMEOUT_MS)
            if (!confirmed) {
                // Upgrade 4b: Reconcile timed-out sell claim before releasing PENDING_SELL
                val reconciled = reconcileTimedOutSellClaim(
                    pos = pos,
                    sig = sig,
                    fraction = fraction,
                    reason = reason,
                    quantTargetPct = quantTargetPct,
                    feeBudgetSol = quote.feeBudgetSol,
                    tradeId = tradeId,
                    rpc = rpc
                )
                if (!reconciled) {
                    repository.releasePositionSellClaim(pos.id)
                    repository.addLog("RISK", "WARN", "Live SELL timed out & unconfirmed for ${pos.symbol} ($sig)", pos.contractAddress)
                }
                return
            }

            finalizeConfirmedLiveSell(pos, sig, fraction, reason, quantTargetPct, quote.feeBudgetSol, tradeId, rpc)
        } catch (e: Exception) {
            repository.releasePositionSellClaim(pos.id)
            repository.addLog("RISK", "ERROR", "Sell error on ${pos.symbol}: ${e.message}", pos.contractAddress)
        }
    }

    private suspend fun finalizeConfirmedLiveSell(
        pos: PositionEntity,
        sig: String,
        fraction: Double,
        reason: String,
        quantTargetPct: Double?,
        feeBudgetSol: Double,
        tradeId: Long,
        rpc: SolanaRpcClient?
    ) {
        val pubAddr = walletStore.getPublicAddress()
        val settlement = pumpPortalTrade.getWalletSettlement(sig, pubAddr, pos.contractAddress, rpc)
        val receivedSol = settlement.walletDeltaSol?.takeIf { it > 0.0 } ?: (pos.currentValueSol * fraction)
        val feeSol = settlement.networkFeeSol ?: feeBudgetSol
        val soldTokens = settlement.tokenAmountDelta?.let { kotlin.math.abs(it) }?.takeIf { it > 0.0 }
            ?: pos.remainingTokenAmount?.let { it * fraction }

        repository.closePosition(
            positionId = pos.id,
            reason = reason,
            sellFraction = fraction,
            estimatedFeeSol = feeSol,
            actualProceedsSol = receivedSol,
            actualFeeSol = feeSol,
            soldTokenAmount = soldTokens,
            quantTargetCumulativePct = quantTargetPct,
            marketCapAtSellUsd = pos.currentMarketCapUsd
        )
        repository.patchTradeExecutionSettlement(
            tradeId,
            WalletSettlementPatch(
                status = "CONFIRMED",
                walletDeltaSol = settlement.walletDeltaSol,
                networkFeeSol = feeSol,
                tokenAmountDelta = soldTokens,
                effectivePriceSolPerToken = settlement.effectivePriceSolPerToken,
                parsedSlot = settlement.parsedSlot,
                parsedBlockTime = settlement.parsedBlockTime,
                parseStatus = settlement.parseStatus,
                notes = sig
            )
        )
        syncLiveBalanceInternal()
        repository.addLog("RISK", "EXEC", "[LIVE] Sold ${pos.symbol} ($reason • ${sig.take(8)}...)", pos.contractAddress)
    }

    private suspend fun reconcileTimedOutSellClaim(
        pos: PositionEntity,
        sig: String,
        fraction: Double,
        reason: String,
        quantTargetPct: Double?,
        feeBudgetSol: Double,
        tradeId: Long,
        rpc: SolanaRpcClient?
    ): Boolean {
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < SELL_RECONCILE_TIMEOUT_MS) {
            val status = rpc?.let { runCatching { it.getSignatureStatus(sig) }.getOrNull() }
            if (status != null) {
                if (status.err != null) {
                    repository.patchTradeExecutionSettlement(
                        tradeId,
                        WalletSettlementPatch(status = "FAILED", parseStatus = "ONCHAIN_ERROR", notes = sig)
                    )
                    return false
                }
                if (status.confirmationStatus == "confirmed" || status.confirmationStatus == "finalized") {
                    finalizeConfirmedLiveSell(pos, sig, fraction, reason, quantTargetPct, feeBudgetSol, tradeId, rpc)
                    return true
                }
            }
            delay(1_200L)
        }
        repository.patchTradeExecutionSettlement(
            tradeId,
            WalletSettlementPatch(status = "TIMEOUT", parseStatus = "UNCONFIRMED", notes = sig)
        )
        return false
    }
}
