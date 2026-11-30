package com.aistudio.solbot.engine

import com.aistudio.solbot.data.SettingsStore
import com.aistudio.solbot.data.TradingRepository
import com.aistudio.solbot.data.WalletCredentialsStore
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

data class ExecutionGateResult(
    val approved: Boolean,
    val reason: String,
    val estimatedPriceImpactPct: Double = 0.0
)

private data class PendingPairEntry(
    val signal: NewPairSignal,
    val poolLabel: String,
    val enqueuedAtMs: Long,
    var attempts: Int = 0
)

class AgentOrchestrator(
    private val settingsStore: SettingsStore,
    private val repository: TradingRepository,
    private val walletStore: WalletCredentialsStore
) {
    companion object {
        const val RISK_POLL_INTERVAL_MS = 1_050L
        const val PENDING_MARKET_TTL_MS = 20_000L
        const val MIN_POOL_LIQUIDITY_USD = 2_000.0
        const val MIN_WSOL_POOL_RESERVE = 5.0
        const val CONFIRM_TIMEOUT_MS = 20_000L
        const val SELL_RECONCILE_TIMEOUT_MS = 15_000L
        const val EMERGENCY_SELL_RETRY_DELAY_MS = 250L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pumpPortalTrade = PumpPortalLightningClient()
    private val jupiterClient = JupiterRiskClient()

    private val _status = MutableStateFlow(OrchestratorStatus())
    val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

    private val processedMints = ConcurrentHashMap<String, Long>()
    private val pendingPairs = ConcurrentHashMap<String, PendingPairEntry>()
    private val liveEntryReservationLock = Any()
    private var reservedLiveEntrySol: Double = 0.0
    private val latestMarketByMint = ConcurrentHashMap<String, QuickNodeMarketData>()

    private var riskJob: Job? = null
    private var pendingRetryJob: Job? = null
    private var balanceSyncJob: Job? = null
    private var statusJob: Job? = null

    private val wsClient = PumpPortalWebSocketClient(scope) { signal ->
        handleIncomingSignal(signal)
    }

    val wsStatus: StateFlow<PumpPortalConnectionStatus> = wsClient.status

    @Volatile
    private var isRunning = false

    private fun buildQuickNodeRpc(): QuickNodeRpcClient? {
        if (!walletStore.isQuickNodeConfigured()) return null
        return QuickNodeRpcClient(walletStore.getQuickNodeRpcUrl(), walletStore.getQuickNodeAuthToken())
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        settingsStore.updateConfig { it.copy(engineEnabled = true) }
        repository.addLog("SYSTEM", "INFO", "SolBot engine started")

        wsClient.start()

        pendingRetryJob = scope.launch {
            while (isActive && isRunning) {
                processPendingQueue()
                delay(1_500L)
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
        pendingRetryJob?.cancel()
        riskJob?.cancel()
        balanceSyncJob?.cancel()
        statusJob?.cancel()
        pendingRetryJob = null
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

    private fun syncSolPriceFromMarket(market: QuickNodeMarketData) {
        if (!market.solPriceUsd.isFinite() || market.solPriceUsd <= 5.0) return
        val current = settingsStore.getConfig().solPriceUsd
        if (kotlin.math.abs(current - market.solPriceUsd) / max(1.0, current) > 0.002) {
            settingsStore.updateConfig { it.copy(solPriceUsd = market.solPriceUsd) }
        }
    }

    suspend fun syncLiveBalanceInternal() {
        val address = walletStore.getPublicAddress()
        if (address.isBlank()) return
        val rpc = buildQuickNodeRpc()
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

        evaluateSignalWithQuickNode(normalizedSignal, poolLabel, isRetry = false)
    }

    private suspend fun evaluateSignalWithQuickNode(
        signal: NewPairSignal,
        poolLabel: String,
        isRetry: Boolean
    ) {
        val cfg = settingsStore.getConfig()
        val mint = signal.contractAddress
        val rpc = buildQuickNodeRpc()

        if (rpc == null) {
            processedMints[mint] = System.currentTimeMillis()
            pendingPairs.remove(mint)
            repository.upsertAuditRecord(
                AnalystAuditRecord(
                    mint = mint,
                    symbol = signal.symbol,
                    pool = poolLabel,
                    decision = AnalystDecision.REJECTED,
                    riskLevel = "Danger",
                    riskScore = 100.0,
                    top10HoldersPct = null,
                    devHoldingPct = null,
                    insiderPct = null,
                    liquidityUsd = null,
                    marketCapUsd = null,
                    reasons = listOf("QuickNode RPC credentials are missing or invalid — configure Endpoint & Token in Settings"),
                    tokenName = signal.symbol,
                    imageUrl = null,
                    predictionId = null,
                    isReentryQuant = false,
                    momentumPct = null,
                    volatilityPct = null,
                    liquidityChangePct = null,
                    marketRegime = null,
                    probabilityProfit = null,
                    probabilityLoss = null,
                    expectedNetReturnPct = null,
                    quantConfidence = null,
                    orderFlowAvailable = false,
                    checkedAtMillis = System.currentTimeMillis()
                )
            )
            repository.addLog("ANALYST", "ERROR", "QuickNode RPC unconfigured; cannot audit ${signal.symbol}", mint)
            return
        }

        val marketEngine = QuickNodeMarketEngine(rpc)
        val securityEngine = QuickNodeSecurityEngine(rpc)
        val marketResult = marketEngine.resolveMarketData(
            mint = mint,
            poolAddressHint = signal.poolAddressHint,
            migrationSignature = signal.migrationSignature
        )

        val market = marketResult.data
        if (market == null) {
            val diag = marketResult.diagnosticCode ?: "POOL_ACCOUNT_NOT_FOUND"
            val now = System.currentTimeMillis()
            val retryable = diag == "POOL_ACCOUNT_NOT_FOUND" ||
                diag == "POOL_VAULT_UNAVAILABLE" ||
                diag == "POOL_RESERVE_ZERO" ||
                diag == "MINT_ACCOUNT_UNAVAILABLE" ||
                diag.contains("RPC_ERROR")
            val entry = pendingPairs[mint]
            val ageMs = now - (entry?.enqueuedAtMs ?: signal.firstSeenAtMs)

            if (retryable && ageMs < PENDING_MARKET_TTL_MS) {
                pendingPairs[mint] = (entry ?: PendingPairEntry(signal, poolLabel, signal.firstSeenAtMs)).also {
                    it.attempts += 1
                }
                repository.upsertAuditRecord(
                    AnalystAuditRecord(
                        mint = mint,
                        symbol = signal.symbol,
                        pool = poolLabel,
                        decision = AnalystDecision.PENDING,
                        riskLevel = "Warn",
                        riskScore = null,
                        top10HoldersPct = null,
                        devHoldingPct = null,
                        insiderPct = null,
                        liquidityUsd = null,
                        marketCapUsd = null,
                        reasons = listOf("Waiting for validated PumpSwap pool • background retry"),
                        tokenName = signal.symbol,
                        imageUrl = null,
                        predictionId = null,
                        isReentryQuant = false,
                        momentumPct = null,
                        volatilityPct = null,
                        liquidityChangePct = null,
                        marketRegime = null,
                        probabilityProfit = null,
                        probabilityLoss = null,
                        expectedNetReturnPct = null,
                        quantConfidence = null,
                        orderFlowAvailable = false,
                        checkedAtMillis = now
                    )
                )
                return
            }

            pendingPairs.remove(mint)
            processedMints[mint] = now
            val cleanReason = when (diag) {
                "QUOTE_MINT_UNSUPPORTED" -> "Rejected: pool quote mint is not WSOL, USDC, or USDT"
                "QUICKNODE_UNCONFIGURED" -> "QuickNode RPC credentials are missing or invalid — configure Endpoint & Token in Settings"
                else -> "QuickNode PumpSwap pool could not be validated within 20 seconds"
            }
            repository.upsertAuditRecord(
                AnalystAuditRecord(
                    mint = mint,
                    symbol = signal.symbol,
                    pool = poolLabel,
                    decision = AnalystDecision.REJECTED,
                    riskLevel = "Danger",
                    riskScore = 90.0,
                    top10HoldersPct = null,
                    devHoldingPct = null,
                    insiderPct = null,
                    liquidityUsd = null,
                    marketCapUsd = null,
                    reasons = listOf(cleanReason),
                    tokenName = signal.symbol,
                    imageUrl = null,
                    predictionId = null,
                    isReentryQuant = false,
                    momentumPct = null,
                    volatilityPct = null,
                    liquidityChangePct = null,
                    marketRegime = null,
                    probabilityProfit = null,
                    probabilityLoss = null,
                    expectedNetReturnPct = null,
                    quantConfidence = null,
                    orderFlowAvailable = false,
                    checkedAtMillis = now
                )
            )
            repository.addLog("ANALYST", "WARN", "${signal.symbol} failed market resolution ($diag)", mint)
            return
        }

        // Upgrade 1: Sync live Pyth SOL/USD price
        syncSolPriceFromMarket(market)
        pendingPairs.remove(mint)
        processedMints[mint] = System.currentTimeMillis()
        latestMarketByMint[mint] = market
        repository.recordMarketTick(mint, market.priceUsd, market.marketCapUsd, market.liquidityUsd)

        // Upgrade 5: Reuse mint metadata/supply/extensions inside QuickNodeSecurityEngine
        val sec = securityEngine.auditWithRetry(mint, market)
        val reasons = mutableListOf<String>()

        // Upgrade 2: Hard anti-rug liquidity & WSOL reserve floor
        if (market.liquidityUsd < MIN_POOL_LIQUIDITY_USD) {
            reasons.add("Anti-rug floor: pool liquidity $${"%.0f".format(market.liquidityUsd)} < $2,000")
        }
        if (market.poolType == "PumpSwap" && market.quoteReserve < MIN_WSOL_POOL_RESERVE) {
            reasons.add("Anti-rug floor: WSOL pool reserve ${"%.2f".format(market.quoteReserve)} < 5.0 SOL")
        }
        if (market.liquidityUsd < cfg.minLiquidityUsd) {
            reasons.add("Liquidity $${"%.0f".format(market.liquidityUsd)} below minimum $${"%.0f".format(cfg.minLiquidityUsd)}")
        }
        if (cfg.maxMarketCapUsd > 0.0 && market.marketCapUsd > cfg.maxMarketCapUsd) {
            reasons.add("Market Cap $${"%.0f".format(market.marketCapUsd)} exceeds ceiling $${"%.0f".format(cfg.maxMarketCapUsd)}")
        }
        if (cfg.requireMintDisabled && sec.mintDisabled == false) {
            reasons.add("Mint authority is still active")
        }
        if (cfg.requireFreezeDisabled && sec.freezeDisabled == false) {
            reasons.add("Freeze authority is still active")
        }
        if (market.transferFeeBps > 0 || market.transferFeeAuthorityActive) {
            reasons.add("Token-2022 transfer fee active (${market.transferFeeBps} bps)")
        }
        if (market.permanentDelegateActive) {
            reasons.add("Token-2022 permanent delegate extension detected")
        }
        if (market.transferHookActive) {
            reasons.add("Token-2022 transfer hook extension detected")
        }
        if (sec.top10HoldersPct != null && sec.top10HoldersPct > cfg.maxTop10HoldersPct) {
            reasons.add("Top 10 holders ${"%.1f".format(sec.top10HoldersPct)}% > ${cfg.maxTop10HoldersPct}%")
        }
        if (sec.devHoldingPct != null && sec.devHoldingPct > cfg.maxDevHoldingPct) {
            reasons.add("Dev/Top1 holder ${"%.1f".format(sec.devHoldingPct)}% > ${cfg.maxDevHoldingPct}%")
        }
        if (sec.insiderPct != null && sec.insiderPct > cfg.maxInsiderBundlePct) {
            reasons.add("Insider concentration ${"%.1f".format(sec.insiderPct)}% > ${cfg.maxInsiderBundlePct}%")
        }

        val resolvedSymbol = market.tokenSymbol ?: signal.symbol
        val resolvedName = market.tokenName ?: sec.name
        val passed = reasons.isEmpty()

        // Quant feature check & calibrated prediction on re-entry ticks
        val ticks = repository.getMarketTicks(mint).map {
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
        val features = MarketIntelligenceEngine.analyze(ticks)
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
            base = baseProb,
            resolved = resolvedPreds,
            mint = mint,
            regime = features.regime,
            momentumPct = features.momentumPct,
            volatilityPct = features.volatilityPct,
            liquidityChangePct = features.liquidityChangePct
        )
        val existingForMint = repository.getPositionsByMint(mint, isPaper).isNotEmpty()
        val predId = if (passed) UUID.randomUUID().toString() else null

        if (passed && predId != null) {
            repository.createPrediction(predId, mint, mode, features, prob)
        }

        repository.upsertAuditRecord(
            AnalystAuditRecord(
                mint = mint,
                symbol = resolvedSymbol,
                pool = market.poolType,
                decision = if (passed) AnalystDecision.PASS else AnalystDecision.REJECTED,
                riskLevel = sec.riskLevel,
                riskScore = sec.riskScore,
                top10HoldersPct = sec.top10HoldersPct,
                devHoldingPct = sec.devHoldingPct,
                insiderPct = sec.insiderPct,
                liquidityUsd = market.liquidityUsd,
                marketCapUsd = market.marketCapUsd,
                reasons = if (passed) listOf("Security & PumpSwap pool checks passed") else reasons,
                tokenName = resolvedName,
                imageUrl = null,
                predictionId = predId,
                isReentryQuant = existingForMint,
                momentumPct = features.momentumPct,
                volatilityPct = features.volatilityPct,
                liquidityChangePct = features.liquidityChangePct,
                marketRegime = features.regime.name,
                probabilityProfit = prob.probabilityProfit,
                probabilityLoss = prob.probabilityLoss,
                expectedNetReturnPct = prob.expectedNetReturnPct,
                quantConfidence = prob.confidence,
                orderFlowAvailable = features.orderFlowAvailable,
                checkedAtMillis = System.currentTimeMillis()
            )
        )

        if (!passed) {
            repository.addLog("ANALYST", "WARN", "Rejected $resolvedSymbol: ${reasons.first()}", mint)
            return
        }

        repository.addLog("ANALYST", "PASS", "$resolvedSymbol passed audit (${market.poolType}, Liq $${"%.0f".format(market.liquidityUsd)})", mint)

        if (cfg.sniperAutoEnabled) {
            executeBuy(
                mint = mint,
                symbol = resolvedSymbol,
                pool = market.poolType,
                market = market,
                features = features,
                prob = prob,
                predictionId = predId,
                tokenName = resolvedName
            )
        }
    }

    private suspend fun processPendingQueue() {
        val entries = pendingPairs.values.toList()
        if (entries.isEmpty()) return
        coroutineScope {
            entries.take(6).map { entry ->
                async(Dispatchers.IO) {
                    if (isRunning) {
                        evaluateSignalWithQuickNode(entry.signal, entry.poolLabel, isRetry = true)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun executeBuy(
        mint: String,
        symbol: String,
        pool: String,
        market: QuickNodeMarketData,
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

            val rpc = buildQuickNodeRpc()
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
        market: QuickNodeMarketData,
        requestedSol: Double,
        feeBudgetSol: Double,
        predictionId: String?,
        tokenName: String?,
        tradeId: Long,
        rpc: QuickNodeRpcClient?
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
        market: QuickNodeMarketData,
        requestedSol: Double,
        feeBudgetSol: Double,
        predictionId: String?,
        tokenName: String?,
        tradeId: Long,
        rpc: QuickNodeRpcClient?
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
        val rpc = buildQuickNodeRpc()
        val marketEngine = rpc?.let { QuickNodeMarketEngine(it) }

        val jupKey = walletStore.getJupiterApiKey()
        val jupMap = if (jupKey.isNotBlank()) {
            jupiterClient.fetchTokenPrices(mints, jupKey)
        } else emptyMap()

        for (pos in active) {
            if (!isRunning) break
            val mint = pos.contractAddress
            val qnMarket = if (jupMap[mint]?.marketCapUsd == null && marketEngine != null) {
                marketEngine.resolveMarketData(mint).data?.also { latestMarketByMint[mint] = it }
            } else {
                latestMarketByMint[mint]
            }

            val jup = jupMap[mint]
            val currentMcap = jup?.marketCapUsd ?: qnMarket?.marketCapUsd
            val currentLiq = jup?.liquidityUsd ?: qnMarket?.liquidityUsd
            val currentPrice = jup?.priceUsd ?: qnMarket?.priceUsd

            if (qnMarket != null) syncSolPriceFromMarket(qnMarket)
            if (currentMcap == null || currentMcap <= 0.0) continue

            if (currentLiq != null) {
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
            liquidityUsd = latestMarketByMint[pos.contractAddress]?.liquidityUsd,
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

            val rpc = buildQuickNodeRpc()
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
        rpc: QuickNodeRpcClient?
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
        rpc: QuickNodeRpcClient?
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
