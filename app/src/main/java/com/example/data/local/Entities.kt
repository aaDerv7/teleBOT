package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "positions")
data class PositionEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val contractAddress: String,
  val symbol: String,
  val pool: String = "Raydium",
  val entryMarketCapUsd: Double,
  val currentMarketCapUsd: Double,
  val peakMarketCapUsd: Double,
  val investedSol: Double,
  val principalSol: Double = investedSol,
  val realizedPnlSol: Double = 0.0,
  val currentValueSol: Double,
  val pnlPct: Double = 0.0,
  val pnlSol: Double = 0.0,
  val isPaper: Boolean,
  val status: String, // OPEN, PENDING_SELL, CLOSED
  val openedAtMillis: Long = System.currentTimeMillis(),
  val closedAtMillis: Long? = null,
  val closeReason: String? = null,
  val tokenName: String? = null,
  val tokenImageUrl: String? = null
)

@Entity(tableName = "portfolio_snapshots")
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
