package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Index

@Entity(
  tableName = "positions",
  indices = [
    Index(value = ["isPaper", "status", "openedAtMillis"]),
    Index(value = ["contractAddress", "isPaper", "status"])
  ]
)
data class PositionEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val contractAddress: String,
  val symbol: String,
  val pool: String = "Raydium",
  val entryMarketCapUsd: Double,
  val currentMarketCapUsd: Double,
  val peakMarketCapUsd: Double,
  val investedSol: Double,
  @ColumnInfo(defaultValue = "0") val originalInvestedSol: Double = investedSol,
  val principalSol: Double = investedSol,
  val realizedPnlSol: Double = 0.0,
  val currentValueSol: Double,
  val pnlPct: Double = 0.0,
  val pnlSol: Double = 0.0,
  val maxFavorableExcursionPct: Double = 0.0,
  val maxAdverseExcursionPct: Double = 0.0,
  // Harvest state is anchored to the original token quantity and updated only from confirmed settlement.
  val initialTokenAmount: Double? = null,
  val confirmedSoldTokenAmount: Double = 0.0,
  val remainingTokenAmount: Double? = null,
  val cumulativeSoldPct: Double = 0.0,
  val remainingPct: Double = 100.0,
  val lastQuantSellTargetPct: Double = 0.0,
  val lastSellMarketCapUsd: Double? = null,
  val profitCaptureEfficiencyPct: Double? = null,
  val missedUpsideSol: Double? = null,
  val isPaper: Boolean,
  val status: String, // OPEN, PENDING_SELL, CLOSED
  val openedAtMillis: Long = System.currentTimeMillis(),
  val closedAtMillis: Long? = null,
  val closeReason: String? = null,
  val predictionId: String? = null,
  val tokenName: String? = null,
  val tokenImageUrl: String? = null,
  val totalSupply: Double? = null
)

@Entity(
  tableName = "portfolio_snapshots",
  indices = [Index(value = ["isPaper", "timestampMillis"])]
)
data class PortfolioSnapshotEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val timestampMillis: Long,
  val totalValueUsd: Double,
  val totalValueSol: Double,
  val pnlUsd: Double,
  val pnlPct: Double,
  val isPaper: Boolean
)

@Entity(tableName = "agent_logs")
data class AgentLogEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val timestampMillis: Long = System.currentTimeMillis(),
  val agentName: String,
  val level: String,
  val message: String,
  val contractAddress: String? = null
)

@Entity(tableName = "wallet_balances")
data class WalletBalanceEntity(
  @PrimaryKey val id: String, // "paper" or "live"
  val solBalance: Double,
  val initialSolBalance: Double,
  val realizedPnlSol: Double = 0.0,
  val updatedAtMillis: Long = System.currentTimeMillis()
)

@Entity(
  tableName = "trade_executions",
  indices = [
    Index(value = ["transactionSignature"], unique = true),
    Index(value = ["contractAddress"]),
    Index(value = ["positionId", "timestampMillis"])
  ]
)
data class TradeExecutionEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val positionId: Long? = null,
  val contractAddress: String,
  val symbol: String,
  val side: String,
  val mode: String,
  val pool: String,
  val status: String,
  val requestedAmountSol: Double,
  val walletDeltaSol: Double? = null,
  val networkFeeSol: Double? = null,
  val requestedSlippagePct: Double,
  val requestedPriorityFeeSol: Double? = null,
  val estimatedPriceImpactPct: Double? = null,
  val liquiditySnapshotUsd: Double? = null,
  val transactionSignature: String? = null,
  val tokenAmountDelta: Double? = null,
  val effectivePriceSolPerToken: Double? = null,
  val parsedSlot: Long? = null,
  val parsedBlockTime: Long? = null,
  val parseStatus: String? = null,
  val timestampMillis: Long = System.currentTimeMillis(),
  val notes: String? = null
)


@Entity(tableName = "market_ticks", indices = [Index(value = ["mint", "timestampMillis"])])
data class MarketTickEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val mint: String,
  val timestampMillis: Long = System.currentTimeMillis(),
  val priceUsd: Double? = null,
  val marketCapUsd: Double,
  val liquidityUsd: Double,
  // Jupiter Price V3 does not provide live buy/sell order flow; these stay zero on V3 ticks.
  val buyVolumeUsd: Double = 0.0,
  val sellVolumeUsd: Double = 0.0,
  val buyCount: Int = 0,
  val sellCount: Int = 0,
  val source: String = "GMGN"
)


@Entity(
  tableName = "prediction_records",
  indices = [Index(value = ["createdAtMillis"])]
)
data class TradePredictionEntity(
  @PrimaryKey val predictionId: String,
  val mint: String,
  val mode: String,
  val createdAtMillis: Long = System.currentTimeMillis(),
  val marketRegime: String,
  val momentumPct: Double,
  val volatilityPct: Double,
  val liquidityChangePct: Double,
  val probabilityProfit: Double,
  val probabilityLoss: Double,
  val probabilityOther: Double,
  val confidence: Double,
  val expectedNetReturnPct: Double,
  val positionId: Long? = null,
  val outcomeNetReturnPct: Double? = null,
  val resolvedAtMillis: Long? = null
)


@Entity(
  tableName = "trade_lifecycle_snapshots",
  indices = [
    Index(value = ["mint", "mode", "eventType", "timestampMillis"]),
    Index(value = ["positionId", "timestampMillis"])
  ]
)
data class TradeLifecycleSnapshotEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val positionId: Long? = null,
  val mint: String,
  val symbol: String,
  val mode: String,
  val eventType: String,
  val timestampMillis: Long = System.currentTimeMillis(),
  val executionPriceSolPerToken: Double? = null,
  val tokenAmountDelta: Double? = null,
  val walletDeltaSol: Double? = null,
  val networkFeeSol: Double? = null,
  val netPnlSol: Double? = null,
  val marketPriceUsd: Double? = null,
  val marketCapUsd: Double? = null,
  val liquidityUsd: Double? = null,
  val momentumPct: Double? = null,
  val volatilityPct: Double? = null,
  val liquidityChangePct: Double? = null,
  val probabilityProfit: Double? = null,
  val expectedNetReturnPct: Double? = null,
  val predictionId: String? = null,
  val transactionSignature: String? = null,
  val snapshotJson: String
)


@Entity(
  tableName = "analyst_audits",
  indices = [Index(value = ["checkedAtMillis"])]
)
data class AnalystAuditEntity(
  @PrimaryKey val mint: String,
  val checkedAtMillis: Long,
  val payloadJson: String
)
