package com.aistudio.solbot.model

enum class KellyMode(val label: String, val fraction: Double) {
    QUARTER("Quarter · 25%", 0.25),
    HALF("Half · 50%", 0.50),
    FULL("Full · 100%", 1.00)
}

enum class TargetPool(val label: String) {
    RAYDIUM("Raydium"),
    PUMPSWAP("PumpSwap"),
    ALL("All Pools")
}

enum class Timeframe(val label: String, val durationMillis: Long) {
    LIVE("• LIVE", 15L * 60L * 1000L),
    ONE_HOUR("1H", 60L * 60L * 1000L),
    FOUR_HOURS("4H", 4L * 60L * 60L * 1000L),
    ONE_DAY("1D", 24L * 60L * 60L * 1000L),
    ONE_WEEK("1W", 7L * 24L * 60L * 60L * 1000L),
    ALL("ALL", Long.MAX_VALUE)
}

enum class AgentStatus(val label: String) {
    WATCHING("watching"),
    READY("ready"),
    ARMED("armed"),
    IDLE("idle")
}

enum class PositionStatus {
    OPEN,
    PENDING_SELL,
    CLOSED
}

enum class AgentType {
    SCOUT,
    ANALYST,
    SNIPER,
    RISK,
    BANK,
    SYSTEM
}

enum class LogLevel {
    INFO,
    PASS,
    WARN,
    EXEC,
    ERROR
}

enum class AnalystDecision {
    PASS,
    REJECTED,
    PENDING,
    SKIPPED
}

enum class AppRoute {
    DASHBOARD,
    ANALYST,
    SETTINGS,
    POSITIONS,
    WALLET
}

data class AgentConfig(
    val isLiveMode: Boolean = false,
    val engineEnabled: Boolean = false,
    val fullAutoModeEnabled: Boolean = false,
    val solPriceUsd: Double = 144.78,

    val scoutAutoEnabled: Boolean = true,
    val analystAutoEnabled: Boolean = true,
    val riskAutoEnabled: Boolean = true,
    val bankAutoEnabled: Boolean = true,
    val sniperAutoEnabled: Boolean = true,

    val minLiquidityUsd: Double = 10_000.0,
    val maxMarketCapUsd: Double = 100_000.0,

    val maxTop10HoldersPct: Double = 25.0,
    val maxDevHoldingPct: Double = 5.0,
    val maxInsiderBundlePct: Double = 10.0,
    val maxSnipersCount: Int = 5,
    val requireMintDisabled: Boolean = true,
    val requireFreezeDisabled: Boolean = true,

    val tradeSizeSol: Double = 0.5,
    val autoSizingEnabled: Boolean = true,
    val walletReserveSol: Double = 0.05,
    val maxTradeSizeSol: Double = 100.0,
    val riskPerTradePct: Double = 1.0,
    val kellyMode: KellyMode = KellyMode.QUARTER,
    val liquidityUsageCapPct: Double = 1.0,
    val maxConcurrentPositions: Int = 3,
    val autoMaxPositionsEnabled: Boolean = true,
    val maxPriceImpactPct: Double = 3.0,
    val maxEntriesPerMint: Int = 3,
    val maxExposurePerMintSol: Double = 1.5,
    val slippagePct: Double = 15.0,
    val priorityFeeSol: Double = 0.005,
    val targetPool: TargetPool = TargetPool.PUMPSWAP,

    val takeProfitPct: Double = 100.0,
    val stopLossPct: Double = 30.0,
    val trailingStopPct: Double = 15.0,
    val maxDrawdownPct: Double = 50.0,
    val emergencyExitEnabled: Boolean = true,

    val autoHarvestEnabled: Boolean = true,
    val sellPercentagePerSignal: Double = 100.0,
    val autoCompoundEnabled: Boolean = true,
    val profitReinvestRatePct: Double = 50.0
)

data class PositionEntity(
    val id: Long,
    val contractAddress: String,
    val symbol: String,
    val pool: String,
    val entryMarketCapUsd: Double,
    val currentMarketCapUsd: Double,
    val peakMarketCapUsd: Double,
    val investedSol: Double,
    val originalInvestedSol: Double,
    val principalSol: Double,
    val realizedPnlSol: Double,
    val currentValueSol: Double,
    val pnlPct: Double,
    val pnlSol: Double,
    val maxFavorableExcursionPct: Double,
    val maxAdverseExcursionPct: Double,
    val initialTokenAmount: Double?,
    val confirmedSoldTokenAmount: Double,
    val remainingTokenAmount: Double?,
    val cumulativeSoldPct: Double,
    val remainingPct: Double,
    val lastQuantSellTargetPct: Double,
    val lastSellMarketCapUsd: Double?,
    val profitCaptureEfficiencyPct: Double?,
    val missedUpsideSol: Double?,
    val isPaper: Boolean,
    val status: PositionStatus,
    val openedAtMillis: Long,
    val closedAtMillis: Long?,
    val closeReason: String?,
    val predictionId: String?,
    val tokenName: String?,
    val tokenImageUrl: String?
)

data class PortfolioSnapshotEntity(
    val id: Long,
    val timestampMillis: Long,
    val totalValueUsd: Double,
    val totalValueSol: Double,
    val pnlUsd: Double,
    val pnlPct: Double,
    val isPaper: Boolean
)

data class AgentLogEntity(
    val id: Long,
    val timestampMillis: Long,
    val agentName: String,
    val level: String,
    val message: String,
    val contractAddress: String?
)

data class WalletBalanceEntity(
    val id: String,
    val solBalance: Double,
    val initialSolBalance: Double,
    val realizedPnlSol: Double,
    val updatedAtMillis: Long
)

data class TradeExecutionEntity(
    val id: Long,
    val positionId: Long?,
    val contractAddress: String,
    val symbol: String,
    val side: String,
    val mode: String,
    val pool: String,
    val status: String,
    val requestedAmountSol: Double,
    val walletDeltaSol: Double?,
    val networkFeeSol: Double?,
    val requestedSlippagePct: Double,
    val requestedPriorityFeeSol: Double?,
    val estimatedPriceImpactPct: Double?,
    val liquiditySnapshotUsd: Double?,
    val transactionSignature: String?,
    val tokenAmountDelta: Double?,
    val effectivePriceSolPerToken: Double?,
    val parsedSlot: Long?,
    val parsedBlockTime: Long?,
    val parseStatus: String?,
    val timestampMillis: Long,
    val notes: String?
)

data class MarketTickEntity(
    val id: Long,
    val mint: String,
    val timestampMillis: Long,
    val priceUsd: Double?,
    val marketCapUsd: Double,
    val liquidityUsd: Double,
    val buyVolumeUsd: Double,
    val sellVolumeUsd: Double,
    val buyCount: Int,
    val sellCount: Int
)

data class TradePredictionEntity(
    val predictionId: String,
    val mint: String,
    val mode: String,
    val createdAtMillis: Long,
    val marketRegime: String,
    val momentumPct: Double,
    val volatilityPct: Double,
    val liquidityChangePct: Double,
    val probabilityProfit: Double,
    val probabilityLoss: Double,
    val probabilityOther: Double,
    val confidence: Double,
    val expectedNetReturnPct: Double,
    var positionId: Long?,
    var outcomeNetReturnPct: Double?,
    var resolvedAtMillis: Long?
)

data class TradeLifecycleSnapshotEntity(
    val id: Long,
    val positionId: Long?,
    val mint: String,
    val symbol: String,
    val mode: String,
    val eventType: String,
    val timestampMillis: Long,
    val executionPriceSolPerToken: Double?,
    val tokenAmountDelta: Double?,
    val walletDeltaSol: Double?,
    val networkFeeSol: Double?,
    val netPnlSol: Double?,
    val marketPriceUsd: Double?,
    val marketCapUsd: Double?,
    val liquidityUsd: Double?,
    val momentumPct: Double?,
    val volatilityPct: Double?,
    val liquidityChangePct: Double?,
    val probabilityProfit: Double?,
    val expectedNetReturnPct: Double?,
    val predictionId: String?,
    val transactionSignature: String?,
    val snapshotJson: String
)

data class TradeSnapshotInfo(
    val eventType: String,
    val capturedAtMillis: Long,
    val marketTimestampMillis: Long?,
    val marketPriceUsd: Double?,
    val marketCapUsd: Double?,
    val liquidityUsd: Double?,
    val dataStatus: String
)

data class AnalystAuditRecord(
    val mint: String,
    val symbol: String,
    val pool: String,
    val decision: AnalystDecision,
    val riskLevel: String,
    val riskScore: Double?,
    val top10HoldersPct: Double?,
    val devHoldingPct: Double?,
    val insiderPct: Double?,
    val liquidityUsd: Double?,
    val marketCapUsd: Double?,
    val reasons: List<String>,
    val tokenName: String?,
    val imageUrl: String?,
    val predictionId: String?,
    val isReentryQuant: Boolean,
    val momentumPct: Double?,
    val volatilityPct: Double?,
    val liquidityChangePct: Double?,
    val marketRegime: String?,
    val probabilityProfit: Double?,
    val probabilityLoss: Double?,
    val expectedNetReturnPct: Double?,
    val quantConfidence: Double?,
    val orderFlowAvailable: Boolean,
    val checkedAtMillis: Long
)

data class AnalystSecurityData(
    val name: String,
    val symbol: String,
    val riskLevel: String,
    val riskScore: Double?,
    val mintDisabled: Boolean?,
    val freezeDisabled: Boolean?,
    val top10HoldersPct: Double?,
    val devHoldingPct: Double?,
    val insiderPct: Double?,
    val risks: List<String>,
    val source: String
)

data class NewPairSignal(
    val contractAddress: String,
    val symbol: String,
    val liquidityUsd: Double,
    val marketCapUsd: Double,
    val pool: String,
    val migrationSignature: String?,
    val firstSeenAtMs: Long,
    val poolAddressHint: String?
)

data class OrchestratorStatus(
    val isRunning: Boolean = false,
    val scoutStatus: AgentStatus = AgentStatus.IDLE,
    val analystStatus: AgentStatus = AgentStatus.IDLE,
    val sniperStatus: AgentStatus = AgentStatus.IDLE,
    val riskStatus: AgentStatus = AgentStatus.IDLE,
    val bankStatus: AgentStatus = AgentStatus.IDLE,
    val pendingAudits: Int = 0
)

data class WalletUiState(
    val publicAddress: String = "",
    val apiKeySaved: Boolean = false,
    val balanceSol: Double? = null,
    val isRefreshing: Boolean = false,
    val recipientAddress: String = "",
    val withdrawalKeySaved: Boolean = false,
    val withdrawalBusy: Boolean = false,
    val withdrawalSignature: String = "",
    val withdrawalError: String = "",
    val withdrawalFeeSol: Double? = null,
    val withdrawalMaxSendableSol: Double? = null
)

data class DashboardUiState(
    val config: AgentConfig,
    val wallet: WalletBalanceEntity,
    val activePositions: List<PositionEntity>,
    val closedPositions: List<PositionEntity>,
    val chartPoints: List<PortfolioSnapshotEntity>,
    val selectedTimeframe: Timeframe,
    val orchestratorStatus: OrchestratorStatus,
    val totalBalanceUsd: Double,
    val totalPnlUsd: Double,
    val totalPnlPct: Double,
    val multiplier: Double,
    val isServiceRunning: Boolean
)

data class WalletSettlementPatch(
    val status: String,
    val walletDeltaSol: Double? = null,
    val networkFeeSol: Double? = null,
    val tokenAmountDelta: Double? = null,
    val effectivePriceSolPerToken: Double? = null,
    val parsedSlot: Long? = null,
    val parsedBlockTime: Long? = null,
    val parseStatus: String? = null,
    val notes: String? = null
)
