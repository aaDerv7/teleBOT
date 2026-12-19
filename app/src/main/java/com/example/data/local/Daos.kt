package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface PositionDao {
  @Query("SELECT * FROM positions WHERE isPaper = :isPaper AND status != 'CLOSED' ORDER BY openedAtMillis DESC")
  fun observeActivePositions(isPaper: Boolean): Flow<List<PositionEntity>>

  @Query("SELECT * FROM positions WHERE isPaper = :isPaper AND status != 'CLOSED' ORDER BY openedAtMillis DESC")
  suspend fun getActivePositionsOnce(isPaper: Boolean): List<PositionEntity>

  @Query("SELECT * FROM positions WHERE isPaper = :isPaper AND status = 'CLOSED' ORDER BY closedAtMillis DESC LIMIT 50")
  fun observeClosedPositions(isPaper: Boolean): Flow<List<PositionEntity>>

  @Query("SELECT * FROM positions WHERE isPaper = :isPaper AND status = 'CLOSED' ORDER BY closedAtMillis DESC LIMIT 500")
  suspend fun getClosedPositionsOnce(isPaper: Boolean): List<PositionEntity>

  @Query("SELECT * FROM positions WHERE contractAddress = :ca AND isPaper = :isPaper AND status != 'CLOSED' LIMIT 1")
  suspend fun findActiveByContract(ca: String, isPaper: Boolean): PositionEntity?

  @Query("SELECT COUNT(*) FROM positions WHERE contractAddress = :ca AND isPaper = :isPaper AND status != 'CLOSED'")
  suspend fun countActiveByContract(ca: String, isPaper: Boolean): Int

  @Query("SELECT COUNT(*) FROM positions WHERE contractAddress = :ca AND isPaper = :isPaper")
  suspend fun countAllByContract(ca: String, isPaper: Boolean): Int

  @Query("SELECT COUNT(*) FROM positions WHERE isPaper = :isPaper")
  suspend fun countAllForMode(isPaper: Boolean): Int

  @Query("SELECT * FROM positions WHERE contractAddress = :ca AND isPaper = :isPaper ORDER BY openedAtMillis DESC, id DESC LIMIT 1")
  suspend fun getLatestByContract(ca: String, isPaper: Boolean): PositionEntity?

  @Query("SELECT COUNT(*) FROM positions WHERE contractAddress = :ca AND isPaper = :isPaper AND UPPER(COALESCE(closeReason, '')) IN ('SL', 'STOP_LOSS', 'MAX_DRAWDOWN', 'LIQUIDITY_COLLAPSE', 'TIME_STOP', 'BREAKEVEN_STOP', 'PANIC_SELL', 'BOT_STOP')")
  suspend fun countTerminalExitByContract(ca: String, isPaper: Boolean): Int

  @Query("SELECT COALESCE(SUM(principalSol), 0) FROM positions WHERE contractAddress = :ca AND isPaper = :isPaper AND status != 'CLOSED'")
  suspend fun sumActiveExposureByContract(ca: String, isPaper: Boolean): Double

  @Query("SELECT * FROM positions WHERE id = :id LIMIT 1")
  suspend fun getById(id: Long): PositionEntity?

  @Query("UPDATE positions SET status = 'PENDING_SELL' WHERE id = :id AND status = 'OPEN'")
  suspend fun claimForSell(id: Long): Int

  @Query("UPDATE positions SET status = 'OPEN' WHERE id = :id AND status = 'PENDING_SELL'")
  suspend fun releaseSellClaim(id: Long): Int

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(position: PositionEntity): Long

  @Update
  suspend fun update(position: PositionEntity)
}

@Dao
interface PortfolioSnapshotDao {
  @Query("SELECT * FROM portfolio_snapshots WHERE isPaper = :isPaper ORDER BY timestampMillis ASC")
  fun observeSnapshots(isPaper: Boolean): Flow<List<PortfolioSnapshotEntity>>

  @Query("SELECT COUNT(*) FROM portfolio_snapshots WHERE isPaper = :isPaper")
  suspend fun countForMode(isPaper: Boolean): Int

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(snapshot: PortfolioSnapshotEntity)

  @Query("DELETE FROM portfolio_snapshots WHERE isPaper = :isPaper AND id NOT IN (SELECT id FROM portfolio_snapshots WHERE isPaper = :isPaper ORDER BY timestampMillis DESC, id DESC LIMIT :keepLimit)")
  suspend fun pruneOldForMode(isPaper: Boolean, keepLimit: Int = 720)

  @Query("DELETE FROM portfolio_snapshots WHERE isPaper = :isPaper")
  suspend fun deleteAllForMode(isPaper: Boolean)
}

@Dao
interface AgentLogDao {
  @Query("SELECT * FROM agent_logs ORDER BY timestampMillis DESC, id DESC LIMIT 50")
  fun observeLatestLogs(): Flow<List<AgentLogEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(log: AgentLogEntity)

  @Query("DELETE FROM agent_logs WHERE id NOT IN (SELECT id FROM agent_logs ORDER BY timestampMillis DESC, id DESC LIMIT 200)")
  suspend fun pruneOldLogs()

  @Query("DELETE FROM agent_logs")
  suspend fun clearAll()
}

@Dao
interface WalletBalanceDao {
  @Query("SELECT * FROM wallet_balances WHERE id = :id LIMIT 1")
  fun observeWallet(id: String): Flow<WalletBalanceEntity?>

  @Query("SELECT * FROM wallet_balances WHERE id = :id LIMIT 1")
  suspend fun getWalletOnce(id: String): WalletBalanceEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(wallet: WalletBalanceEntity)
}

@Dao
interface TradeExecutionDao {
  @Query("SELECT * FROM trade_executions ORDER BY timestampMillis DESC, id DESC LIMIT 250")
  fun observeAll(): Flow<List<TradeExecutionEntity>>

  @Query("SELECT * FROM trade_executions WHERE positionId = :positionId AND side = 'SELL' AND status = 'SUBMITTED' ORDER BY timestampMillis DESC, id DESC LIMIT 1")
  suspend fun findPendingSell(positionId: Long): TradeExecutionEntity?

  @Query("SELECT COUNT(*) FROM trade_executions WHERE mode = :mode")
  suspend fun countForMode(mode: String): Int

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insert(execution: TradeExecutionEntity): Long

  @Update
  suspend fun update(execution: TradeExecutionEntity)
}


@Dao
interface MarketTickDao {
  @Query("SELECT * FROM market_ticks WHERE mint = :mint ORDER BY timestampMillis DESC LIMIT :limit")
  suspend fun recent(mint: String, limit: Int): List<MarketTickEntity>

  @Query("SELECT * FROM market_ticks ORDER BY timestampMillis DESC LIMIT :limit")
  suspend fun recentAll(limit: Int): List<MarketTickEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(tick: MarketTickEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertAll(ticks: List<MarketTickEntity>)

  @Query("DELETE FROM market_ticks WHERE timestampMillis < :cutoffMillis AND mint NOT IN (SELECT contractAddress FROM positions WHERE status != 'CLOSED')")
  suspend fun pruneBefore(cutoffMillis: Long)
}


@Dao
interface TradePredictionDao {
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insert(prediction: TradePredictionEntity)

  @Query("UPDATE prediction_records SET positionId = :positionId WHERE predictionId = :predictionId")
  suspend fun attachPosition(predictionId: String, positionId: Long)

  @Query("UPDATE prediction_records SET outcomeNetReturnPct = :outcomePct, resolvedAtMillis = :resolvedAtMillis WHERE predictionId = :predictionId")
  suspend fun resolve(predictionId: String, outcomePct: Double, resolvedAtMillis: Long)

  @Query("DELETE FROM prediction_records WHERE predictionId = :predictionId AND positionId IS NULL")
  suspend fun deleteUnattached(predictionId: String)

  @Query("SELECT * FROM prediction_records ORDER BY createdAtMillis DESC LIMIT :limit")
  suspend fun recent(limit: Int): List<TradePredictionEntity>
}


@Dao
interface TradeLifecycleSnapshotDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(snapshot: TradeLifecycleSnapshotEntity): Long

  @Query("SELECT * FROM trade_lifecycle_snapshots WHERE mint = :mint AND mode = :mode AND eventType = :eventType ORDER BY timestampMillis DESC, id DESC LIMIT 1")
  suspend fun latest(mint: String, mode: String, eventType: String): TradeLifecycleSnapshotEntity?

  @Query("SELECT * FROM trade_lifecycle_snapshots WHERE positionId IN (:positionIds) ORDER BY timestampMillis DESC, id DESC")
  suspend fun latestForPositions(positionIds: List<Long>): List<TradeLifecycleSnapshotEntity>

  @Query("SELECT * FROM trade_lifecycle_snapshots WHERE mint = :mint AND mode = :mode ORDER BY timestampMillis DESC, id DESC LIMIT :limit")
  suspend fun history(mint: String, mode: String, limit: Int): List<TradeLifecycleSnapshotEntity>

  @Query("SELECT COALESCE(MAX(id), 0) FROM trade_lifecycle_snapshots")
  fun observeLatestSnapshotId(): Flow<Long>
}


@Dao
interface AnalystAuditDao {
  @Query("SELECT * FROM analyst_audits ORDER BY checkedAtMillis DESC LIMIT :limit")
  suspend fun getRecent(limit: Int = 50): List<AnalystAuditEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(audit: AnalystAuditEntity)

  @Query("DELETE FROM analyst_audits WHERE mint NOT IN (SELECT mint FROM analyst_audits ORDER BY checkedAtMillis DESC LIMIT :keepLimit)")
  suspend fun pruneOld(keepLimit: Int = 50)

  @Query("DELETE FROM analyst_audits")
  suspend fun clearAll()
}
