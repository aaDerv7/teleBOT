package com.example.engine

enum class AnalystDecision { PASS, REJECTED, PENDING, SKIPPED }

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
  val tokenName: String? = null,
  val imageUrl: String? = null,
  val predictionId: String? = null,
  val isReentryQuant: Boolean = false,
  val momentumPct: Double? = null,
  val volatilityPct: Double? = null,
  val liquidityChangePct: Double? = null,
  val marketRegime: String? = null,
  val probabilityProfit: Double? = null,
  val probabilityLoss: Double? = null,
  val expectedNetReturnPct: Double? = null,
  val quantConfidence: Double? = null,
  val orderFlowAvailable: Boolean = false,
  val checkedAtMillis: Long = System.currentTimeMillis(),
  // GMGN 3-module snapshot telemetry
  val signalAction: String = when (decision) {
    AnalystDecision.PASS -> "BUY"
    else -> "SKIP"
  },
  val completedModules: Int = 0,
  val totalModules: Int = 3,
  val snapshotElapsedMs: Long = 0L,
  val snapshotStatusLabel: String = "IDLE",
  val completedModuleNames: Set<String> = emptySet(),
  val sniperCount: Int = 0,
  val bundlerCount: Int = 0,
  val insiderCount: Int = 0,
  val smartMoneyHolderCount: Int = 0,
  val bundlerPct: Double? = null,
  val isLpBurned: Boolean? = null,
  val rugRatioPct: Double? = null,
  val klineCandleCount: Int = 0,
  val klineMomentumPct: Double? = null,
  val klineVolatilityPct: Double? = null,
  val topTradersCount: Int = 0,
  val topTradersNetPnlUsd: Double? = null,
  val profitableTradersCount: Int = 0,
  val smartMoneyTradersCount: Int = 0,
  val gmgnSignalCount: Int = 0,
  val totalSupply: Double? = null,
  val analysisSource: String = "GMGN"
)

/** Normalized security fields mapped from the on-demand GMGN token snapshot. */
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
  val source: String = "GMGN",
  val isLpBurned: Boolean? = null,
  val sniperCount: Int = 0,
  val bundlerCount: Int = 0,
  val insiderCount: Int = 0,
  val smartMoneyHolderCount: Int = 0,
  val bundlerPct: Double? = null,
  val rugRatioPct: Double? = null
)

/** Market fields required by the existing Analyst/QUANT pipeline. */
data class AnalystMarketData(
  val mint: String,
  val symbol: String,
  val tokenName: String?,
  val imageUrl: String? = null,
  val pool: String,
  val priceUsd: Double,
  val marketCapUsd: Double,
  val liquidityUsd: Double,
  val buysCount: Int = 0,
  val sellsCount: Int = 0,
  val volume24hUsd: Double = 0.0,
  val totalSupply: Double? = null
)
