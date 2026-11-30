package com.aistudio.solbot.data

import android.content.Context
import android.content.SharedPreferences
import com.aistudio.solbot.engine.AdaptiveExecutionQuote
import com.aistudio.solbot.engine.DynamicHarvestPolicy
import com.aistudio.solbot.engine.ExecutionGateResult
import com.aistudio.solbot.engine.MarketFeatures
import com.aistudio.solbot.engine.MarketRegime
import com.aistudio.solbot.engine.PaperExecutionMath
import com.aistudio.solbot.engine.PeakCaptureLearning
import com.aistudio.solbot.engine.PositionPnlMath
import com.aistudio.solbot.engine.ProbabilityEstimate
import com.aistudio.solbot.engine.ProfitCaptureAnalytics
import com.aistudio.solbot.model.AgentConfig
import com.aistudio.solbot.model.AgentLogEntity
import com.aistudio.solbot.model.AnalystAuditRecord
import com.aistudio.solbot.model.AnalystDecision
import com.aistudio.solbot.model.KellyMode
import com.aistudio.solbot.model.PortfolioSnapshotEntity
import com.aistudio.solbot.model.PositionEntity
import com.aistudio.solbot.model.PositionStatus
import com.aistudio.solbot.model.TargetPool
import com.aistudio.solbot.model.TradeExecutionEntity
import com.aistudio.solbot.model.TradeLifecycleSnapshotEntity
import com.aistudio.solbot.model.TradePredictionEntity
import com.aistudio.solbot.model.TradeSnapshotInfo
import com.aistudio.solbot.model.WalletBalanceEntity
import com.aistudio.solbot.model.WalletSettlementPatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

class WalletCredentialsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("solbot_wallet_prefs", Context.MODE_PRIVATE)

    @Synchronized
    fun getPublicAddress(): String = prefs.getString("public_address", "").orEmpty()

    @Synchronized
    fun getApiKey(): String = prefs.getString("pumpportal_api_key", "").orEmpty()

    @Synchronized
    fun getJupiterApiKey(): String = prefs.getString("jupiter_api_key", "").orEmpty()

    @Synchronized
    fun getQuickNodeRpcUrl(): String = prefs.getString("quicknode_rpc_url", "").orEmpty()

    @Synchronized
    fun getQuickNodeAuthToken(): String = prefs.getString("quicknode_auth_token", "").orEmpty()

    @Synchronized
    fun getWithdrawalPrivateKey(): String = prefs.getString("withdrawal_private_key", "").orEmpty()

    @Synchronized
    fun getWithdrawalRecipient(): String = prefs.getString("withdrawal_recipient", "").orEmpty()

    @Synchronized
    fun setPublicAddress(value: String) = prefs.edit().putString("public_address", value.trim()).apply()

    @Synchronized
    fun setApiKey(value: String) = prefs.edit().putString("pumpportal_api_key", value.trim()).apply()

    @Synchronized
    fun setJupiterApiKey(value: String) = prefs.edit().putString("jupiter_api_key", value.trim()).apply()

    @Synchronized
    fun setQuickNodeRpcUrl(value: String) = prefs.edit().putString("quicknode_rpc_url", value.trim()).apply()

    @Synchronized
    fun setQuickNodeAuthToken(value: String) = prefs.edit().putString("quicknode_auth_token", value.trim()).apply()

    @Synchronized
    fun setWithdrawalPrivateKey(value: String) = prefs.edit().putString("withdrawal_private_key", value.trim()).apply()

    @Synchronized
    fun setWithdrawalRecipient(value: String) = prefs.edit().putString("withdrawal_recipient", value.trim()).apply()

    @Synchronized
    fun isConfigured(): Boolean = getPublicAddress().isNotBlank() && getApiKey().isNotBlank()

    @Synchronized
    fun isQuickNodeConfigured(): Boolean =
        getQuickNodeRpcUrl().trim().startsWith("https://") &&
            (getQuickNodeAuthToken().isNotBlank() || getQuickNodeRpcUrl().trim().removePrefix("https://").contains("/"))

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }
}

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("solbot_settings_prefs", Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<AgentConfig> = _config.asStateFlow()

    private fun loadConfig(): AgentConfig {
        val raw = prefs.getString("agent_config_json", null) ?: return AgentConfig()
        return runCatching {
            val o = JSONObject(raw)
            AgentConfig(
                isLiveMode = o.optBoolean("isLiveMode", false),
                engineEnabled = o.optBoolean("engineEnabled", false),
                fullAutoModeEnabled = o.optBoolean("fullAutoModeEnabled", false),
                solPriceUsd = o.optDouble("solPriceUsd", 144.78).takeIf { it.isFinite() && it > 0.0 } ?: 144.78,
                scoutAutoEnabled = o.optBoolean("scoutAutoEnabled", true),
                analystAutoEnabled = o.optBoolean("analystAutoEnabled", true),
                riskAutoEnabled = o.optBoolean("riskAutoEnabled", true),
                bankAutoEnabled = o.optBoolean("bankAutoEnabled", true),
                sniperAutoEnabled = o.optBoolean("sniperAutoEnabled", true),
                minLiquidityUsd = o.optDouble("minLiquidityUsd", 10_000.0),
                maxMarketCapUsd = o.optDouble("maxMarketCapUsd", 100_000.0),
                maxTop10HoldersPct = o.optDouble("maxTop10HoldersPct", 25.0),
                maxDevHoldingPct = o.optDouble("maxDevHoldingPct", 5.0),
                maxInsiderBundlePct = o.optDouble("maxInsiderBundlePct", 10.0),
                maxSnipersCount = o.optInt("maxSnipersCount", 5),
                requireMintDisabled = o.optBoolean("requireMintDisabled", true),
                requireFreezeDisabled = o.optBoolean("requireFreezeDisabled", true),
                tradeSizeSol = o.optDouble("tradeSizeSol", 0.5),
                autoSizingEnabled = o.optBoolean("autoSizingEnabled", true),
                walletReserveSol = o.optDouble("walletReserveSol", 0.05),
                maxTradeSizeSol = o.optDouble("maxTradeSizeSol", 100.0),
                riskPerTradePct = o.optDouble("riskPerTradePct", 1.0),
                kellyMode = KellyMode.entries.firstOrNull { it.name == o.optString("kellyMode") } ?: KellyMode.QUARTER,
                liquidityUsageCapPct = o.optDouble("liquidityUsageCapPct", 1.0),
                maxConcurrentPositions = o.optInt("maxConcurrentPositions", 3),
                autoMaxPositionsEnabled = o.optBoolean("autoMaxPositionsEnabled", true),
                maxPriceImpactPct = o.optDouble("maxPriceImpactPct", 3.0),
                maxEntriesPerMint = o.optInt("maxEntriesPerMint", 3),
                maxExposurePerMintSol = o.optDouble("maxExposurePerMintSol", 1.5),
                slippagePct = o.optDouble("slippagePct", 15.0),
                priorityFeeSol = o.optDouble("priorityFeeSol", 0.005),
                targetPool = TargetPool.entries.firstOrNull { it.name == o.optString("targetPool") } ?: TargetPool.PUMPSWAP,
                takeProfitPct = o.optDouble("takeProfitPct", 100.0),
                stopLossPct = o.optDouble("stopLossPct", 30.0),
                trailingStopPct = o.optDouble("trailingStopPct", 15.0),
                maxDrawdownPct = o.optDouble("maxDrawdownPct", 50.0),
                emergencyExitEnabled = o.optBoolean("emergencyExitEnabled", true),
                autoHarvestEnabled = o.optBoolean("autoHarvestEnabled", true),
                sellPercentagePerSignal = o.optDouble("sellPercentagePerSignal", 100.0),
                autoCompoundEnabled = o.optBoolean("autoCompoundEnabled", true),
                profitReinvestRatePct = o.optDouble("profitReinvestRatePct", 50.0)
            )
        }.getOrDefault(AgentConfig())
    }

    @Synchronized
    fun getConfig(): AgentConfig = _config.value

    @Synchronized
    fun updateConfig(transform: (AgentConfig) -> AgentConfig) {
        val updated = transform(_config.value)
        _config.value = updated
        val o = JSONObject()
            .put("isLiveMode", updated.isLiveMode)
            .put("engineEnabled", updated.engineEnabled)
            .put("fullAutoModeEnabled", updated.fullAutoModeEnabled)
            .put("solPriceUsd", updated.solPriceUsd)
            .put("scoutAutoEnabled", updated.scoutAutoEnabled)
            .put("analystAutoEnabled", updated.analystAutoEnabled)
            .put("riskAutoEnabled", updated.riskAutoEnabled)
            .put("bankAutoEnabled", updated.bankAutoEnabled)
            .put("sniperAutoEnabled", updated.sniperAutoEnabled)
            .put("minLiquidityUsd", updated.minLiquidityUsd)
            .put("maxMarketCapUsd", updated.maxMarketCapUsd)
            .put("maxTop10HoldersPct", updated.maxTop10HoldersPct)
            .put("maxDevHoldingPct", updated.maxDevHoldingPct)
            .put("maxInsiderBundlePct", updated.maxInsiderBundlePct)
            .put("maxSnipersCount", updated.maxSnipersCount)
            .put("requireMintDisabled", updated.requireMintDisabled)
            .put("requireFreezeDisabled", updated.requireFreezeDisabled)
            .put("tradeSizeSol", updated.tradeSizeSol)
            .put("autoSizingEnabled", updated.autoSizingEnabled)
            .put("walletReserveSol", updated.walletReserveSol)
            .put("maxTradeSizeSol", updated.maxTradeSizeSol)
            .put("riskPerTradePct", updated.riskPerTradePct)
            .put("kellyMode", updated.kellyMode.name)
            .put("liquidityUsageCapPct", updated.liquidityUsageCapPct)
            .put("maxConcurrentPositions", updated.maxConcurrentPositions)
            .put("autoMaxPositionsEnabled", updated.autoMaxPositionsEnabled)
            .put("maxPriceImpactPct", updated.maxPriceImpactPct)
            .put("maxEntriesPerMint", updated.maxEntriesPerMint)
            .put("maxExposurePerMintSol", updated.maxExposurePerMintSol)
            .put("slippagePct", updated.slippagePct)
            .put("priorityFeeSol", updated.priorityFeeSol)
            .put("targetPool", updated.targetPool.name)
            .put("takeProfitPct", updated.takeProfitPct)
            .put("stopLossPct", updated.stopLossPct)
            .put("trailingStopPct", updated.trailingStopPct)
            .put("maxDrawdownPct", updated.maxDrawdownPct)
            .put("emergencyExitEnabled", updated.emergencyExitEnabled)
            .put("autoHarvestEnabled", updated.autoHarvestEnabled)
            .put("sellPercentagePerSignal", updated.sellPercentagePerSignal)
            .put("autoCompoundEnabled", updated.autoCompoundEnabled)
            .put("profitReinvestRatePct", updated.profitReinvestRatePct)
        prefs.edit().putString("agent_config_json", o.toString()).apply()
    }
}

class TradingRepository(
    context: Context,
    private val settingsStore: SettingsStore
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("solbot_trading_db", Context.MODE_PRIVATE)
    private val lock = Any()

    private val positions = mutableListOf<PositionEntity>()
    private val snapshots = mutableListOf<PortfolioSnapshotEntity>()
    private val logs = mutableListOf<AgentLogEntity>()
    private val wallets = linkedMapOf<String, WalletBalanceEntity>()
    private val executions = mutableListOf<TradeExecutionEntity>()
    private val ticks = mutableListOf<com.aistudio.solbot.model.MarketTickEntity>()
    private val predictions = mutableListOf<TradePredictionEntity>()
    private val lifecycles = mutableListOf<TradeLifecycleSnapshotEntity>()
    private val audits = mutableListOf<AnalystAuditRecord>()
    private val tradeSnapshotMap = linkedMapOf<Long, TradeSnapshotInfo>()

    private var nextId: Long = 1L

    private val _positionsFlow = MutableStateFlow<List<PositionEntity>>(emptyList())
    val positionsFlow: StateFlow<List<PositionEntity>> = _positionsFlow.asStateFlow()

    private val _snapshotsFlow = MutableStateFlow<List<PortfolioSnapshotEntity>>(emptyList())
    val snapshotsFlow: StateFlow<List<PortfolioSnapshotEntity>> = _snapshotsFlow.asStateFlow()

    private val _logsFlow = MutableStateFlow<List<AgentLogEntity>>(emptyList())
    val logsFlow: StateFlow<List<AgentLogEntity>> = _logsFlow.asStateFlow()

    private val _walletsFlow = MutableStateFlow<Map<String, WalletBalanceEntity>>(emptyMap())
    val walletsFlow: StateFlow<Map<String, WalletBalanceEntity>> = _walletsFlow.asStateFlow()

    private val _executionsFlow = MutableStateFlow<List<TradeExecutionEntity>>(emptyList())
    val executionsFlow: StateFlow<List<TradeExecutionEntity>> = _executionsFlow.asStateFlow()

    private val _auditsFlow = MutableStateFlow<List<AnalystAuditRecord>>(emptyList())
    val auditsFlow: StateFlow<List<AnalystAuditRecord>> = _auditsFlow.asStateFlow()

    init {
        loadFromPrefs()
        ensureWalletsInitialized()
        publishAll()
    }

    private fun allocateId(): Long {
        val id = nextId
        nextId += 1L
        return id
    }

    private fun ensureWalletsInitialized() {
        val now = System.currentTimeMillis()
        if (!wallets.containsKey("PAPER")) {
            wallets["PAPER"] = WalletBalanceEntity("PAPER", 10.0, 10.0, 0.0, now)
        }
        if (!wallets.containsKey("LIVE")) {
            wallets["LIVE"] = WalletBalanceEntity("LIVE", 0.0, 0.0, 0.0, now)
        }
        if (snapshots.none { it.isPaper }) {
            val cfg = settingsStore.getConfig()
            val paper = wallets.getValue("PAPER")
            snapshots.add(
                PortfolioSnapshotEntity(
                    id = allocateId(),
                    timestampMillis = now,
                    totalValueUsd = paper.solBalance * cfg.solPriceUsd,
                    totalValueSol = paper.solBalance,
                    pnlUsd = 0.0,
                    pnlPct = 0.0,
                    isPaper = true
                )
            )
        }
    }

    private fun publishAll() {
        _positionsFlow.value = positions.sortedByDescending { it.openedAtMillis }
        _snapshotsFlow.value = snapshots.sortedBy { it.timestampMillis }
        _logsFlow.value = logs.sortedByDescending { it.timestampMillis }.take(300)
        _walletsFlow.value = wallets.toMap()
        _executionsFlow.value = executions.sortedByDescending { it.timestampMillis }.take(200)
        _auditsFlow.value = audits.sortedByDescending { it.checkedAtMillis }.take(80)
    }

    private fun saveToPrefs() {
        runCatching {
            val root = JSONObject()
            root.put("nextId", nextId)

            val wArr = JSONArray()
            wallets.values.forEach { w ->
                wArr.put(
                    JSONObject()
                        .put("id", w.id)
                        .put("solBalance", w.solBalance)
                        .put("initialSolBalance", w.initialSolBalance)
                        .put("realizedPnlSol", w.realizedPnlSol)
                        .put("updatedAtMillis", w.updatedAtMillis)
                )
            }
            root.put("wallets", wArr)

            val pArr = JSONArray()
            positions.forEach { p ->
                pArr.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("contractAddress", p.contractAddress)
                        .put("symbol", p.symbol)
                        .put("pool", p.pool)
                        .put("entryMarketCapUsd", p.entryMarketCapUsd)
                        .put("currentMarketCapUsd", p.currentMarketCapUsd)
                        .put("peakMarketCapUsd", p.peakMarketCapUsd)
                        .put("investedSol", p.investedSol)
                        .put("originalInvestedSol", p.originalInvestedSol)
                        .put("principalSol", p.principalSol)
                        .put("realizedPnlSol", p.realizedPnlSol)
                        .put("currentValueSol", p.currentValueSol)
                        .put("pnlPct", p.pnlPct)
                        .put("pnlSol", p.pnlSol)
                        .put("maxFavorableExcursionPct", p.maxFavorableExcursionPct)
                        .put("maxAdverseExcursionPct", p.maxAdverseExcursionPct)
                        .put("initialTokenAmount", p.initialTokenAmount)
                        .put("confirmedSoldTokenAmount", p.confirmedSoldTokenAmount)
                        .put("remainingTokenAmount", p.remainingTokenAmount)
                        .put("cumulativeSoldPct", p.cumulativeSoldPct)
                        .put("remainingPct", p.remainingPct)
                        .put("lastQuantSellTargetPct", p.lastQuantSellTargetPct)
                        .put("lastSellMarketCapUsd", p.lastSellMarketCapUsd)
                        .put("profitCaptureEfficiencyPct", p.profitCaptureEfficiencyPct)
                        .put("missedUpsideSol", p.missedUpsideSol)
                        .put("isPaper", p.isPaper)
                        .put("status", p.status.name)
                        .put("openedAtMillis", p.openedAtMillis)
                        .put("closedAtMillis", p.closedAtMillis)
                        .put("closeReason", p.closeReason)
                        .put("predictionId", p.predictionId)
                        .put("tokenName", p.tokenName)
                        .put("tokenImageUrl", p.tokenImageUrl)
                )
            }
            root.put("positions", pArr)

            val sArr = JSONArray()
            snapshots.takeLast(500).forEach { s ->
                sArr.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("timestampMillis", s.timestampMillis)
                        .put("totalValueUsd", s.totalValueUsd)
                        .put("totalValueSol", s.totalValueSol)
                        .put("pnlUsd", s.pnlUsd)
                        .put("pnlPct", s.pnlPct)
                        .put("isPaper", s.isPaper)
                )
            }
            root.put("snapshots", sArr)

            val lArr = JSONArray()
            logs.takeLast(250).forEach { l ->
                lArr.put(
                    JSONObject()
                        .put("id", l.id)
                        .put("timestampMillis", l.timestampMillis)
                        .put("agentName", l.agentName)
                        .put("level", l.level)
                        .put("message", l.message)
                        .put("contractAddress", l.contractAddress)
                )
            }
            root.put("logs", lArr)

            val eArr = JSONArray()
            executions.takeLast(150).forEach { e ->
                eArr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("positionId", e.positionId)
                        .put("contractAddress", e.contractAddress)
                        .put("symbol", e.symbol)
                        .put("side", e.side)
                        .put("mode", e.mode)
                        .put("pool", e.pool)
                        .put("status", e.status)
                        .put("requestedAmountSol", e.requestedAmountSol)
                        .put("walletDeltaSol", e.walletDeltaSol)
                        .put("networkFeeSol", e.networkFeeSol)
                        .put("requestedSlippagePct", e.requestedSlippagePct)
                        .put("requestedPriorityFeeSol", e.requestedPriorityFeeSol)
                        .put("estimatedPriceImpactPct", e.estimatedPriceImpactPct)
                        .put("liquiditySnapshotUsd", e.liquiditySnapshotUsd)
                        .put("transactionSignature", e.transactionSignature)
                        .put("tokenAmountDelta", e.tokenAmountDelta)
                        .put("effectivePriceSolPerToken", e.effectivePriceSolPerToken)
                        .put("parsedSlot", e.parsedSlot)
                        .put("parsedBlockTime", e.parsedBlockTime)
                        .put("parseStatus", e.parseStatus)
                        .put("timestampMillis", e.timestampMillis)
                        .put("notes", e.notes)
                )
            }
            root.put("executions", eArr)

            val prArr = JSONArray()
            predictions.takeLast(150).forEach { pr ->
                prArr.put(
                    JSONObject()
                        .put("predictionId", pr.predictionId)
                        .put("mint", pr.mint)
                        .put("mode", pr.mode)
                        .put("createdAtMillis", pr.createdAtMillis)
                        .put("marketRegime", pr.marketRegime)
                        .put("momentumPct", pr.momentumPct)
                        .put("volatilityPct", pr.volatilityPct)
                        .put("liquidityChangePct", pr.liquidityChangePct)
                        .put("probabilityProfit", pr.probabilityProfit)
                        .put("probabilityLoss", pr.probabilityLoss)
                        .put("probabilityOther", pr.probabilityOther)
                        .put("confidence", pr.confidence)
                        .put("expectedNetReturnPct", pr.expectedNetReturnPct)
                        .put("positionId", pr.positionId)
                        .put("outcomeNetReturnPct", pr.outcomeNetReturnPct)
                        .put("resolvedAtMillis", pr.resolvedAtMillis)
                )
            }
            root.put("predictions", prArr)

            prefs.edit().putString("state_json", root.toString()).apply()
        }
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key).takeIf { it.isFinite() }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).ifBlank { null }

    private fun loadFromPrefs() {
        val raw = prefs.getString("state_json", null) ?: return
        runCatching {
            val root = JSONObject(raw)
            nextId = root.optLong("nextId", 1L).coerceAtLeast(1L)

            val wArr = root.optJSONArray("wallets") ?: JSONArray()
            for (i in 0 until wArr.length()) {
                val w = wArr.optJSONObject(i) ?: continue
                val id = w.optString("id")
                if (id.isNotBlank()) {
                    wallets[id] = WalletBalanceEntity(
                        id = id,
                        solBalance = w.optDouble("solBalance", 0.0),
                        initialSolBalance = w.optDouble("initialSolBalance", 0.0),
                        realizedPnlSol = w.optDouble("realizedPnlSol", 0.0),
                        updatedAtMillis = w.optLong("updatedAtMillis", System.currentTimeMillis())
                    )
                }
            }

            val pArr = root.optJSONArray("positions") ?: JSONArray()
            for (i in 0 until pArr.length()) {
                val p = pArr.optJSONObject(i) ?: continue
                val statusStr = p.optString("status", PositionStatus.CLOSED.name)
                val status = PositionStatus.entries.firstOrNull { it.name == statusStr } ?: PositionStatus.CLOSED
                positions.add(
                    PositionEntity(
                        id = p.optLong("id", allocateId()),
                        contractAddress = p.optString("contractAddress"),
                        symbol = p.optString("symbol"),
                        pool = p.optString("pool"),
                        entryMarketCapUsd = p.optDouble("entryMarketCapUsd", 0.0),
                        currentMarketCapUsd = p.optDouble("currentMarketCapUsd", 0.0),
                        peakMarketCapUsd = p.optDouble("peakMarketCapUsd", 0.0),
                        investedSol = p.optDouble("investedSol", 0.0),
                        originalInvestedSol = p.optDouble("originalInvestedSol", 0.0),
                        principalSol = p.optDouble("principalSol", 0.0),
                        realizedPnlSol = p.optDouble("realizedPnlSol", 0.0),
                        currentValueSol = p.optDouble("currentValueSol", 0.0),
                        pnlPct = p.optDouble("pnlPct", 0.0),
                        pnlSol = p.optDouble("pnlSol", 0.0),
                        maxFavorableExcursionPct = p.optDouble("maxFavorableExcursionPct", 0.0),
                        maxAdverseExcursionPct = p.optDouble("maxAdverseExcursionPct", 0.0),
                        initialTokenAmount = p.optDoubleOrNull("initialTokenAmount"),
                        confirmedSoldTokenAmount = p.optDouble("confirmedSoldTokenAmount", 0.0),
                        remainingTokenAmount = p.optDoubleOrNull("remainingTokenAmount"),
                        cumulativeSoldPct = p.optDouble("cumulativeSoldPct", 0.0),
                        remainingPct = p.optDouble("remainingPct", 100.0),
                        lastQuantSellTargetPct = p.optDouble("lastQuantSellTargetPct", 0.0),
                        lastSellMarketCapUsd = p.optDoubleOrNull("lastSellMarketCapUsd"),
                        profitCaptureEfficiencyPct = p.optDoubleOrNull("profitCaptureEfficiencyPct"),
                        missedUpsideSol = p.optDoubleOrNull("missedUpsideSol"),
                        isPaper = p.optBoolean("isPaper", true),
                        status = status,
                        openedAtMillis = p.optLong("openedAtMillis", System.currentTimeMillis()),
                        closedAtMillis = p.optLongOrNull("closedAtMillis"),
                        closeReason = p.optStringOrNull("closeReason"),
                        predictionId = p.optStringOrNull("predictionId"),
                        tokenName = p.optStringOrNull("tokenName"),
                        tokenImageUrl = p.optStringOrNull("tokenImageUrl")
                    )
                )
            }

            val sArr = root.optJSONArray("snapshots") ?: JSONArray()
            for (i in 0 until sArr.length()) {
                val s = sArr.optJSONObject(i) ?: continue
                snapshots.add(
                    PortfolioSnapshotEntity(
                        id = s.optLong("id", allocateId()),
                        timestampMillis = s.optLong("timestampMillis", 0L),
                        totalValueUsd = s.optDouble("totalValueUsd", 0.0),
                        totalValueSol = s.optDouble("totalValueSol", 0.0),
                        pnlUsd = s.optDouble("pnlUsd", 0.0),
                        pnlPct = s.optDouble("pnlPct", 0.0),
                        isPaper = s.optBoolean("isPaper", true)
                    )
                )
            }

            val lArr = root.optJSONArray("logs") ?: JSONArray()
            for (i in 0 until lArr.length()) {
                val l = lArr.optJSONObject(i) ?: continue
                logs.add(
                    AgentLogEntity(
                        id = l.optLong("id", allocateId()),
                        timestampMillis = l.optLong("timestampMillis", 0L),
                        agentName = l.optString("agentName"),
                        level = l.optString("level"),
                        message = l.optString("message"),
                        contractAddress = l.optStringOrNull("contractAddress")
                    )
                )
            }

            val eArr = root.optJSONArray("executions") ?: JSONArray()
            for (i in 0 until eArr.length()) {
                val e = eArr.optJSONObject(i) ?: continue
                executions.add(
                    TradeExecutionEntity(
                        id = e.optLong("id", allocateId()),
                        positionId = e.optLongOrNull("positionId"),
                        contractAddress = e.optString("contractAddress"),
                        symbol = e.optString("symbol"),
                        side = e.optString("side"),
                        mode = e.optString("mode"),
                        pool = e.optString("pool"),
                        status = e.optString("status"),
                        requestedAmountSol = e.optDouble("requestedAmountSol", 0.0),
                        walletDeltaSol = e.optDoubleOrNull("walletDeltaSol"),
                        networkFeeSol = e.optDoubleOrNull("networkFeeSol"),
                        requestedSlippagePct = e.optDouble("requestedSlippagePct", 0.0),
                        requestedPriorityFeeSol = e.optDoubleOrNull("requestedPriorityFeeSol"),
                        estimatedPriceImpactPct = e.optDoubleOrNull("estimatedPriceImpactPct"),
                        liquiditySnapshotUsd = e.optDoubleOrNull("liquiditySnapshotUsd"),
                        transactionSignature = e.optStringOrNull("transactionSignature"),
                        tokenAmountDelta = e.optDoubleOrNull("tokenAmountDelta"),
                        effectivePriceSolPerToken = e.optDoubleOrNull("effectivePriceSolPerToken"),
                        parsedSlot = e.optLongOrNull("parsedSlot"),
                        parsedBlockTime = e.optLongOrNull("parsedBlockTime"),
                        parseStatus = e.optStringOrNull("parseStatus"),
                        timestampMillis = e.optLong("timestampMillis", 0L),
                        notes = e.optStringOrNull("notes")
                    )
                )
            }

            val prArr = root.optJSONArray("predictions") ?: JSONArray()
            for (i in 0 until prArr.length()) {
                val pr = prArr.optJSONObject(i) ?: continue
                predictions.add(
                    TradePredictionEntity(
                        predictionId = pr.optString("predictionId"),
                        mint = pr.optString("mint"),
                        mode = pr.optString("mode"),
                        createdAtMillis = pr.optLong("createdAtMillis", 0L),
                        marketRegime = pr.optString("marketRegime"),
                        momentumPct = pr.optDouble("momentumPct", 0.0),
                        volatilityPct = pr.optDouble("volatilityPct", 0.0),
                        liquidityChangePct = pr.optDouble("liquidityChangePct", 0.0),
                        probabilityProfit = pr.optDouble("probabilityProfit", 0.5),
                        probabilityLoss = pr.optDouble("probabilityLoss", 0.5),
                        probabilityOther = pr.optDouble("probabilityOther", 0.0),
                        confidence = pr.optDouble("confidence", 0.0),
                        expectedNetReturnPct = pr.optDouble("expectedNetReturnPct", 0.0),
                        positionId = pr.optLongOrNull("positionId"),
                        outcomeNetReturnPct = pr.optDoubleOrNull("outcomeNetReturnPct"),
                        resolvedAtMillis = pr.optLongOrNull("resolvedAtMillis")
                    )
                )
            }
        }
    }

    fun getWallet(isPaper: Boolean): WalletBalanceEntity = synchronized(lock) {
        val id = if (isPaper) "PAPER" else "LIVE"
        wallets[id] ?: WalletBalanceEntity(id, 0.0, 0.0, 0.0, System.currentTimeMillis())
    }

    fun setLiveWalletBalance(solBalance: Double) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val prev = wallets["LIVE"]
        val initial = if (prev == null || prev.initialSolBalance <= 0.0) solBalance else prev.initialSolBalance
        wallets["LIVE"] = WalletBalanceEntity("LIVE", solBalance, initial, prev?.realizedPnlSol ?: 0.0, now)
        recordSnapshotLocked(isPaper = false, save = true)
        publishAll()
    }

    fun getActivePositions(isPaper: Boolean): List<PositionEntity> = synchronized(lock) {
        positions.filter { it.isPaper == isPaper && it.status != PositionStatus.CLOSED }
    }

    fun getOpenPositionsForMonitor(isPaper: Boolean): List<PositionEntity> = synchronized(lock) {
        positions.filter { it.isPaper == isPaper && it.status == PositionStatus.OPEN }
    }

    fun getClosedPositions(isPaper: Boolean): List<PositionEntity> = synchronized(lock) {
        positions.filter { it.isPaper == isPaper && it.status == PositionStatus.CLOSED }
    }

    fun getPositionsByMint(mint: String, isPaper: Boolean): List<PositionEntity> = synchronized(lock) {
        positions.filter { it.contractAddress == mint && it.isPaper == isPaper && it.status != PositionStatus.CLOSED }
    }

    fun getPendingAudits(): List<AnalystAuditRecord> = synchronized(lock) {
        audits.filter { it.decision == AnalystDecision.PENDING }
    }

    fun upsertAuditRecord(record: AnalystAuditRecord) = synchronized(lock) {
        audits.removeAll { it.mint == record.mint }
        audits.add(0, record)
        if (audits.size > 100) audits.subList(100, audits.size).clear()
        publishAll()
    }

    fun addLog(agentName: String, level: String, message: String, contractAddress: String? = null) = synchronized(lock) {
        logs.add(
            AgentLogEntity(
                id = allocateId(),
                timestampMillis = System.currentTimeMillis(),
                agentName = agentName,
                level = level,
                message = message,
                contractAddress = contractAddress
            )
        )
        if (logs.size > 300) logs.removeAt(0)
        saveToPrefs()
        publishAll()
    }

    fun clearLogs() = synchronized(lock) {
        logs.clear()
        saveToPrefs()
        publishAll()
    }

    fun recordMarketTick(
        mint: String,
        priceUsd: Double?,
        marketCapUsd: Double,
        liquidityUsd: Double,
        buyVolumeUsd: Double = 0.0,
        sellVolumeUsd: Double = 0.0,
        buyCount: Int = 0,
        sellCount: Int = 0
    ) = synchronized(lock) {
        ticks.add(
            com.aistudio.solbot.model.MarketTickEntity(
                id = allocateId(),
                mint = mint,
                timestampMillis = System.currentTimeMillis(),
                priceUsd = priceUsd,
                marketCapUsd = marketCapUsd,
                liquidityUsd = liquidityUsd,
                buyVolumeUsd = buyVolumeUsd,
                sellVolumeUsd = sellVolumeUsd,
                buyCount = buyCount,
                sellCount = sellCount
            )
        )
        if (ticks.size > 2000) ticks.subList(0, ticks.size - 2000).clear()
    }

    fun getMarketTicks(mint: String, limit: Int = 120): List<com.aistudio.solbot.model.MarketTickEntity> = synchronized(lock) {
        ticks.filter { it.mint == mint }.takeLast(limit)
    }

    fun createPrediction(
        predictionId: String,
        mint: String,
        mode: String,
        features: MarketFeatures,
        estimate: ProbabilityEstimate
    ) = synchronized(lock) {
        predictions.add(
            TradePredictionEntity(
                predictionId = predictionId,
                mint = mint,
                mode = mode,
                createdAtMillis = System.currentTimeMillis(),
                marketRegime = features.regime.name,
                momentumPct = features.momentumPct,
                volatilityPct = features.volatilityPct,
                liquidityChangePct = features.liquidityChangePct,
                probabilityProfit = estimate.probabilityProfit,
                probabilityLoss = estimate.probabilityLoss,
                probabilityOther = estimate.probabilityOther,
                confidence = estimate.confidence,
                expectedNetReturnPct = estimate.expectedNetReturnPct,
                positionId = null,
                outcomeNetReturnPct = null,
                resolvedAtMillis = null
            )
        )
        saveToPrefs()
    }

    fun getResolvedPredictions(mode: String): List<TradePredictionEntity> = synchronized(lock) {
        predictions.filter { it.mode == mode && it.outcomeNetReturnPct != null }
    }

    fun openPosition(
        contractAddress: String,
        symbol: String,
        pool: String,
        entryMarketCapUsd: Double,
        investedSol: Double,
        isPaper: Boolean,
        entryFeeSol: Double = 0.0,
        predictionId: String? = null,
        tokenName: String? = null,
        tokenImageUrl: String? = null,
        initialTokenAmount: Double? = null
    ): PositionEntity? = synchronized(lock) {
        if (investedSol <= 0.0 || !investedSol.isFinite()) return null
        val walletId = if (isPaper) "PAPER" else "LIVE"
        val wallet = wallets.getValue(walletId)
        val totalDebit = investedSol + max(0.0, entryFeeSol)
        if (isPaper && wallet.solBalance < totalDebit) return null

        val now = System.currentTimeMillis()
        val updatedBalance = if (isPaper) max(0.0, wallet.solBalance - totalDebit) else wallet.solBalance
        wallets[walletId] = wallet.copy(solBalance = updatedBalance, updatedAtMillis = now)

        val posId = allocateId()
        val position = PositionEntity(
            id = posId,
            contractAddress = contractAddress,
            symbol = symbol,
            pool = pool,
            entryMarketCapUsd = entryMarketCapUsd,
            currentMarketCapUsd = entryMarketCapUsd,
            peakMarketCapUsd = entryMarketCapUsd,
            investedSol = investedSol,
            originalInvestedSol = investedSol,
            principalSol = investedSol,
            realizedPnlSol = -max(0.0, entryFeeSol),
            currentValueSol = investedSol,
            pnlPct = PositionPnlMath.percent(-max(0.0, entryFeeSol), investedSol),
            pnlSol = -max(0.0, entryFeeSol),
            maxFavorableExcursionPct = 0.0,
            maxAdverseExcursionPct = 0.0,
            initialTokenAmount = initialTokenAmount,
            confirmedSoldTokenAmount = 0.0,
            remainingTokenAmount = initialTokenAmount,
            cumulativeSoldPct = 0.0,
            remainingPct = 100.0,
            lastQuantSellTargetPct = 0.0,
            lastSellMarketCapUsd = null,
            profitCaptureEfficiencyPct = null,
            missedUpsideSol = null,
            isPaper = isPaper,
            status = PositionStatus.OPEN,
            openedAtMillis = now,
            closedAtMillis = null,
            closeReason = null,
            predictionId = predictionId,
            tokenName = tokenName,
            tokenImageUrl = tokenImageUrl
        )
        positions.add(position)

        if (!predictionId.isNullOrBlank()) {
            val idx = predictions.indexOfLast { it.predictionId == predictionId }
            if (idx >= 0) predictions[idx].positionId = posId
        }

        recordSnapshotLocked(isPaper = isPaper, save = false)
        saveToPrefs()
        publishAll()
        return position
    }

    fun updatePositionMarketCap(positionId: Long, currentMcap: Double): PositionEntity? = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0 || !currentMcap.isFinite() || currentMcap <= 0.0) return null
        val cur = positions[idx]
        if (cur.status == PositionStatus.CLOSED) return cur
        val ratio = if (cur.entryMarketCapUsd > 0.0) currentMcap / cur.entryMarketCapUsd else 1.0
        val newPeak = max(cur.peakMarketCapUsd, currentMcap)
        val unrealizedValue = max(0.0, cur.investedSol * ratio)
        val unrealizedPnl = unrealizedValue - cur.investedSol
        val totalPnlSol = cur.realizedPnlSol + unrealizedPnl
        val totalPnlPct = PositionPnlMath.percent(totalPnlSol, cur.originalInvestedSol)
        val movePct = (ratio - 1.0) * 100.0
        val mfe = max(cur.maxFavorableExcursionPct, movePct)
        val mae = max(cur.maxAdverseExcursionPct, max(0.0, -movePct))

        val updated = cur.copy(
            currentMarketCapUsd = currentMcap,
            peakMarketCapUsd = newPeak,
            currentValueSol = unrealizedValue,
            pnlSol = totalPnlSol,
            pnlPct = totalPnlPct,
            maxFavorableExcursionPct = mfe,
            maxAdverseExcursionPct = mae
        )
        positions[idx] = updated
        saveToPrefs()
        publishAll()
        return updated
    }

    fun initializePositionHarvest(positionId: Long, initialTokenAmount: Double) = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0 || !initialTokenAmount.isFinite() || initialTokenAmount <= 0.0) return@synchronized
        val cur = positions[idx]
        if (cur.initialTokenAmount != null && cur.initialTokenAmount > 0.0) return@synchronized
        positions[idx] = cur.copy(
            initialTokenAmount = initialTokenAmount,
            remainingTokenAmount = initialTokenAmount,
            confirmedSoldTokenAmount = 0.0,
            cumulativeSoldPct = 0.0,
            remainingPct = 100.0
        )
        saveToPrefs()
        publishAll()
    }

    fun claimPositionForSell(positionId: Long): Boolean = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) return false
        val cur = positions[idx]
        if (cur.status != PositionStatus.OPEN) return false
        positions[idx] = cur.copy(status = PositionStatus.PENDING_SELL)
        publishAll()
        return true
    }

    fun releasePositionSellClaim(positionId: Long) = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) return@synchronized
        if (positions[idx].status == PositionStatus.PENDING_SELL) {
            positions[idx] = positions[idx].copy(status = PositionStatus.OPEN)
            publishAll()
        }
    }

    fun closePosition(
        positionId: Long,
        reason: String,
        sellFraction: Double = 1.0,
        estimatedFeeSol: Double = 0.0005,
        actualProceedsSol: Double? = null,
        actualFeeSol: Double? = null,
        soldTokenAmount: Double? = null,
        quantTargetCumulativePct: Double? = null,
        marketCapAtSellUsd: Double? = null
    ): PositionEntity? = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) return null
        val cur = positions[idx]
        val now = System.currentTimeMillis()
        val settlement = PaperExecutionMath.settleSell(
            currentValueSol = cur.currentValueSol,
            investedCostBasisSol = cur.investedSol,
            sellFraction = sellFraction,
            estimatedFeeSol = estimatedFeeSol
        )
        val fraction = settlement.sellFraction
        val costBasisSold = min(cur.investedSol, settlement.costBasisSoldSol)
        val netProceeds = actualProceedsSol ?: settlement.netProceedsSol
        val feeUsed = actualFeeSol ?: settlement.estimatedFeeSol
        val realizedSlicePnl = netProceeds - costBasisSold - (if (actualProceedsSol != null) max(0.0, feeUsed) else 0.0)
        val totalRealizedPnl = cur.realizedPnlSol + realizedSlicePnl

        val walletId = if (cur.isPaper) "PAPER" else "LIVE"
        val wallet = wallets.getValue(walletId)
        val newWalletBal = if (cur.isPaper) max(0.0, wallet.solBalance + netProceeds) else wallet.solBalance
        wallets[walletId] = wallet.copy(
            solBalance = newWalletBal,
            realizedPnlSol = wallet.realizedPnlSol + realizedSlicePnl,
            updatedAtMillis = now
        )

        val isFullClose = fraction >= 0.99 || (cur.investedSol - costBasisSold) <= 1e-6
        val remainingInvested = if (isFullClose) 0.0 else max(0.0, cur.investedSol - costBasisSold)
        val remainingValue = if (isFullClose) 0.0 else max(0.0, cur.currentValueSol * (1.0 - fraction))

        var initialTok = cur.initialTokenAmount
        var soldTok = cur.confirmedSoldTokenAmount
        var remainingTok = cur.remainingTokenAmount
        var cumSoldPct = cur.cumulativeSoldPct
        var remPct = cur.remainingPct

        if (initialTok != null && initialTok > 0.0 && soldTokenAmount != null && soldTokenAmount > 0.0) {
            val reconciled = DynamicHarvestPolicy.reconcile(initialTok, soldTok, soldTokenAmount)
            if (reconciled != null) {
                soldTok = reconciled.first
                remainingTok = reconciled.second
                cumSoldPct = ((soldTok / initialTok) * 100.0).coerceIn(0.0, 100.0)
                remPct = max(0.0, 100.0 - cumSoldPct)
            }
        } else {
            cumSoldPct = min(100.0, cur.cumulativeSoldPct + (100.0 - cur.cumulativeSoldPct) * fraction)
            remPct = max(0.0, 100.0 - cumSoldPct)
        }

        val sellMcap = marketCapAtSellUsd ?: cur.currentMarketCapUsd
        val analytics = ProfitCaptureAnalytics.calculate(
            originalInvestedSol = cur.originalInvestedSol,
            cumulativeRealizedPnlSol = totalRealizedPnl,
            entryMarketCapUsd = cur.entryMarketCapUsd,
            peakMarketCapUsd = cur.peakMarketCapUsd
        )

        val totalPnlPct = PositionPnlMath.percent(totalRealizedPnl + (remainingValue - remainingInvested), cur.originalInvestedSol)

        val updated = cur.copy(
            investedSol = remainingInvested,
            currentValueSol = remainingValue,
            realizedPnlSol = totalRealizedPnl,
            pnlSol = totalRealizedPnl + (remainingValue - remainingInvested),
            pnlPct = totalPnlPct,
            initialTokenAmount = initialTok,
            confirmedSoldTokenAmount = soldTok,
            remainingTokenAmount = remainingTok,
            cumulativeSoldPct = if (isFullClose) 100.0 else cumSoldPct,
            remainingPct = if (isFullClose) 0.0 else remPct,
            lastQuantSellTargetPct = max(cur.lastQuantSellTargetPct, quantTargetCumulativePct ?: cur.lastQuantSellTargetPct),
            lastSellMarketCapUsd = sellMcap,
            profitCaptureEfficiencyPct = analytics?.efficiencyPct,
            missedUpsideSol = analytics?.missedUpsideSol,
            status = if (isFullClose) PositionStatus.CLOSED else PositionStatus.OPEN,
            closedAtMillis = if (isFullClose) now else null,
            closeReason = if (isFullClose) reason else cur.closeReason
        )
        positions[idx] = updated

        if (isFullClose && !cur.predictionId.isNullOrBlank()) {
            val prIdx = predictions.indexOfLast { it.predictionId == cur.predictionId }
            if (prIdx >= 0) {
                predictions[prIdx].outcomeNetReturnPct = totalPnlPct
                predictions[prIdx].resolvedAtMillis = now
            }
        }

        recordSnapshotLocked(isPaper = cur.isPaper, save = false)
        saveToPrefs()
        publishAll()
        return updated
    }

    fun recordTradeExecution(
        positionId: Long?,
        contractAddress: String,
        symbol: String,
        side: String,
        mode: String,
        pool: String,
        status: String,
        requestedAmountSol: Double,
        requestedSlippagePct: Double,
        requestedPriorityFeeSol: Double?,
        estimatedPriceImpactPct: Double?,
        liquiditySnapshotUsd: Double?,
        transactionSignature: String? = null,
        notes: String? = null,
        snapshot: TradeSnapshotInfo? = null
    ): Long = synchronized(lock) {
        val id = allocateId()
        executions.add(
            TradeExecutionEntity(
                id = id,
                positionId = positionId,
                contractAddress = contractAddress,
                symbol = symbol,
                side = side,
                mode = mode,
                pool = pool,
                status = status,
                requestedAmountSol = requestedAmountSol,
                walletDeltaSol = null,
                networkFeeSol = null,
                requestedSlippagePct = requestedSlippagePct,
                requestedPriorityFeeSol = requestedPriorityFeeSol,
                estimatedPriceImpactPct = estimatedPriceImpactPct,
                liquiditySnapshotUsd = liquiditySnapshotUsd,
                transactionSignature = transactionSignature,
                tokenAmountDelta = null,
                effectivePriceSolPerToken = null,
                parsedSlot = null,
                parsedBlockTime = null,
                parseStatus = null,
                timestampMillis = System.currentTimeMillis(),
                notes = notes
            )
        )
        if (snapshot != null) {
            tradeSnapshotMap[id] = snapshot
        }
        saveToPrefs()
        publishAll()
        return id
    }

    fun patchTradeExecutionSettlement(tradeId: Long, patch: WalletSettlementPatch) = synchronized(lock) {
        val idx = executions.indexOfFirst { it.id == tradeId }
        if (idx < 0) return@synchronized
        val cur = executions[idx]
        executions[idx] = cur.copy(
            status = patch.status,
            walletDeltaSol = patch.walletDeltaSol,
            networkFeeSol = patch.networkFeeSol,
            tokenAmountDelta = patch.tokenAmountDelta,
            effectivePriceSolPerToken = patch.effectivePriceSolPerToken,
            parsedSlot = patch.parsedSlot,
            parsedBlockTime = patch.parsedBlockTime,
            parseStatus = patch.parseStatus,
            notes = patch.notes ?: cur.notes
        )
        saveToPrefs()
        publishAll()
    }

    fun recordLifecycleSnapshot(
        positionId: Long?,
        mint: String,
        symbol: String,
        mode: String,
        eventType: String,
        executionPriceSolPerToken: Double? = null,
        tokenAmountDelta: Double? = null,
        walletDeltaSol: Double? = null,
        networkFeeSol: Double? = null,
        netPnlSol: Double? = null,
        marketPriceUsd: Double? = null,
        marketCapUsd: Double? = null,
        liquidityUsd: Double? = null,
        features: MarketFeatures? = null,
        predictionId: String? = null,
        probabilityProfit: Double? = null,
        expectedNetReturnPct: Double? = null,
        transactionSignature: String? = null,
        snapshotJson: String = "{}"
    ) = synchronized(lock) {
        lifecycles.add(
            TradeLifecycleSnapshotEntity(
                id = allocateId(),
                positionId = positionId,
                mint = mint,
                symbol = symbol,
                mode = mode,
                eventType = eventType,
                timestampMillis = System.currentTimeMillis(),
                executionPriceSolPerToken = executionPriceSolPerToken,
                tokenAmountDelta = tokenAmountDelta,
                walletDeltaSol = walletDeltaSol,
                networkFeeSol = networkFeeSol,
                netPnlSol = netPnlSol,
                marketPriceUsd = marketPriceUsd,
                marketCapUsd = marketCapUsd,
                liquidityUsd = liquidityUsd,
                momentumPct = features?.momentumPct,
                volatilityPct = features?.volatilityPct,
                liquidityChangePct = features?.liquidityChangePct,
                probabilityProfit = probabilityProfit,
                expectedNetReturnPct = expectedNetReturnPct,
                predictionId = predictionId,
                transactionSignature = transactionSignature,
                snapshotJson = snapshotJson
            )
        )
        if (lifecycles.size > 400) lifecycles.subList(0, lifecycles.size - 400).clear()
    }

    fun recordPortfolioSnapshot(isPaper: Boolean) = synchronized(lock) {
        recordSnapshotLocked(isPaper, save = true)
        publishAll()
    }

    private fun recordSnapshotLocked(isPaper: Boolean, save: Boolean) {
        val cfg = settingsStore.getConfig()
        val wallet = wallets[if (isPaper) "PAPER" else "LIVE"] ?: return
        val activeValueSol = positions
            .filter { it.isPaper == isPaper && it.status != PositionStatus.CLOSED }
            .sumOf { max(0.0, it.currentValueSol) }
        val totalSol = max(0.0, wallet.solBalance + activeValueSol)
        val totalUsd = totalSol * cfg.solPriceUsd
        val baseSol = max(1e-9, wallet.initialSolBalance.takeIf { it > 0.0 } ?: totalSol.coerceAtLeast(1e-9))
        val pnlSol = totalSol - wallet.initialSolBalance
        val pnlUsd = pnlSol * cfg.solPriceUsd
        val pnlPct = if (wallet.initialSolBalance > 0.0) (pnlSol / baseSol) * 100.0 else 0.0

        snapshots.add(
            PortfolioSnapshotEntity(
                id = allocateId(),
                timestampMillis = System.currentTimeMillis(),
                totalValueUsd = totalUsd,
                totalValueSol = totalSol,
                pnlUsd = pnlUsd,
                pnlPct = pnlPct,
                isPaper = isPaper
            )
        )
        if (snapshots.size > 800) snapshots.subList(0, snapshots.size - 800).clear()
        if (save) saveToPrefs()
    }

    fun resetPaperAccount(initialBalanceSol: Double = 10.0) = synchronized(lock) {
        val now = System.currentTimeMillis()
        positions.removeAll { it.isPaper }
        snapshots.removeAll { it.isPaper }
        wallets["PAPER"] = WalletBalanceEntity("PAPER", initialBalanceSol, initialBalanceSol, 0.0, now)
        recordSnapshotLocked(isPaper = true, save = false)
        logs.add(
            AgentLogEntity(
                id = allocateId(),
                timestampMillis = now,
                agentName = "SYSTEM",
                level = "INFO",
                message = "Paper account reset to ${"%.2f".format(initialBalanceSol)} SOL",
                contractAddress = null
            )
        )
        saveToPrefs()
        publishAll()
    }

    fun evaluateTradeGate(
        isPaper: Boolean,
        requestedAmountSol: Double,
        mint: String,
        pool: String,
        liquidityUsd: Double,
        estimatedQuote: AdaptiveExecutionQuote,
        config: AgentConfig
    ): ExecutionGateResult = synchronized(lock) {
        val active = positions.filter { it.isPaper == isPaper && it.status != PositionStatus.CLOSED }
        val wallet = wallets.getValue(if (isPaper) "PAPER" else "LIVE")
        val maxConcurrent = if (config.autoMaxPositionsEnabled) {
            max(1, min(10, (wallet.solBalance / max(0.05, requestedAmountSol)).toInt()))
        } else {
            max(1, config.maxConcurrentPositions)
        }
        if (active.size >= maxConcurrent) {
            return ExecutionGateResult(false, "Max concurrent positions ($maxConcurrent) reached")
        }

        val mintPositions = active.filter { it.contractAddress == mint }
        if (mintPositions.size >= max(1, config.maxEntriesPerMint)) {
            return ExecutionGateResult(false, "Max entries per mint (${config.maxEntriesPerMint}) reached")
        }
        val mintExposure = mintPositions.sumOf { it.investedSol }
        if (mintExposure + requestedAmountSol > config.maxExposurePerMintSol) {
            return ExecutionGateResult(false, "Max exposure per mint (${config.maxExposurePerMintSol} SOL) exceeded")
        }

        val spendable = max(0.0, wallet.solBalance - config.walletReserveSol)
        if (requestedAmountSol > spendable) {
            return ExecutionGateResult(false, "Insufficient spendable SOL after ${config.walletReserveSol} SOL reserve")
        }

        val oneSideUsd = liquidityUsd / 2.0
        val orderUsd = requestedAmountSol * config.solPriceUsd
        val impactPct = if (oneSideUsd > 0.0) (orderUsd / (oneSideUsd + orderUsd)) * 100.0 else 100.0
        if (impactPct > config.maxPriceImpactPct) {
            return ExecutionGateResult(false, "Price impact ${"%.2f".format(impactPct)}% exceeds ${config.maxPriceImpactPct}%")
        }

        val normPool = pool.lowercase()
        val poolOk = when (config.targetPool) {
            TargetPool.ALL -> true
            TargetPool.PUMPSWAP -> normPool.contains("pump")
            TargetPool.RAYDIUM -> normPool.contains("raydium")
        }
        if (!poolOk) {
            return ExecutionGateResult(false, "Pool $pool does not match target ${config.targetPool.label}")
        }

        return ExecutionGateResult(true, "Approved", impactPct)
    }

    fun getLearnedHarvestBiasPct(isPaper: Boolean): Double = synchronized(lock) {
        val closed = positions.filter { it.isPaper == isPaper && it.status == PositionStatus.CLOSED }
        PeakCaptureLearning.calibrate(closed).harvestBiasPct
    }
}
