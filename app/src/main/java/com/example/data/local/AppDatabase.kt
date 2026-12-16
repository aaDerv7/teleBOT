package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
  entities = [
    PositionEntity::class,
    PortfolioSnapshotEntity::class,
    AgentLogEntity::class,
    WalletBalanceEntity::class,
    TradeExecutionEntity::class,
    MarketTickEntity::class,
    TradePredictionEntity::class,
    TradeLifecycleSnapshotEntity::class,
    AnalystAuditEntity::class,
  ],
  version = 18,
  exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
  abstract fun positionDao(): PositionDao
  abstract fun portfolioSnapshotDao(): PortfolioSnapshotDao
  abstract fun agentLogDao(): AgentLogDao
  abstract fun walletBalanceDao(): WalletBalanceDao
  abstract fun tradeExecutionDao(): TradeExecutionDao
  abstract fun marketTickDao(): MarketTickDao
  abstract fun tradePredictionDao(): TradePredictionDao
  abstract fun tradeLifecycleSnapshotDao(): TradeLifecycleSnapshotDao
  abstract fun analystAuditDao(): AnalystAuditDao

  companion object {
    private val MIGRATION_1_2 = object : Migration(1, 2) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN tokenName TEXT")
        db.execSQL("ALTER TABLE positions ADD COLUMN tokenImageUrl TEXT")
      }
    }
    private val MIGRATION_2_3 = object : Migration(2, 3) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN principalSol REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE positions ADD COLUMN realizedPnlSol REAL NOT NULL DEFAULT 0")
        db.execSQL("UPDATE positions SET principalSol = investedSol WHERE principalSol = 0")
      }
    }
    private val MIGRATION_3_4 = object : Migration(3, 4) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
          CREATE TABLE IF NOT EXISTS trade_executions (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            positionId INTEGER,
            contractAddress TEXT NOT NULL,
            symbol TEXT NOT NULL,
            side TEXT NOT NULL,
            mode TEXT NOT NULL,
            pool TEXT NOT NULL,
            status TEXT NOT NULL,
            requestedAmountSol REAL NOT NULL,
            walletDeltaSol REAL,
            networkFeeSol REAL,
            requestedSlippagePct REAL NOT NULL,
            estimatedPriceImpactPct REAL,
            liquiditySnapshotUsd REAL,
            transactionSignature TEXT,
            timestampMillis INTEGER NOT NULL,
            notes TEXT
          )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_trade_executions_contractAddress ON trade_executions(contractAddress)")
      }
    }
    private val MIGRATION_4_5 = object : Migration(4, 5) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_trade_executions_transactionSignature ON trade_executions(transactionSignature)")
      }
    }
    private val MIGRATION_5_6 = object : Migration(5, 6) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE trade_executions ADD COLUMN tokenAmountDelta REAL")
        db.execSQL("ALTER TABLE trade_executions ADD COLUMN effectivePriceSolPerToken REAL")
        db.execSQL("ALTER TABLE trade_executions ADD COLUMN parsedSlot INTEGER")
        db.execSQL("ALTER TABLE trade_executions ADD COLUMN parsedBlockTime INTEGER")
        db.execSQL("ALTER TABLE trade_executions ADD COLUMN parseStatus TEXT")
      }
    }
    private val MIGRATION_6_7 = object : Migration(6, 7) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE trade_executions ADD COLUMN requestedPriorityFeeSol REAL")
      }
    }
    private val MIGRATION_7_8 = object : Migration(7, 8) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
          CREATE TABLE IF NOT EXISTS market_ticks (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            mint TEXT NOT NULL,
            timestampMillis INTEGER NOT NULL,
            priceUsd REAL,
            marketCapUsd REAL NOT NULL,
            liquidityUsd REAL NOT NULL,
            buyVolumeUsd REAL NOT NULL,
            sellVolumeUsd REAL NOT NULL,
            buyCount INTEGER NOT NULL,
            sellCount INTEGER NOT NULL
          )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_market_ticks_mint_timestampMillis ON market_ticks(mint, timestampMillis)")
      }
    }
    private val MIGRATION_8_9 = object : Migration(8, 9) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN predictionId TEXT")
        db.execSQL("""
          CREATE TABLE IF NOT EXISTS prediction_records (
            predictionId TEXT NOT NULL PRIMARY KEY,
            mint TEXT NOT NULL,
            mode TEXT NOT NULL,
            createdAtMillis INTEGER NOT NULL,
            marketRegime TEXT NOT NULL,
            momentumPct REAL NOT NULL,
            volatilityPct REAL NOT NULL,
            liquidityChangePct REAL NOT NULL,
            probabilityProfit REAL NOT NULL,
            probabilityLoss REAL NOT NULL,
            probabilityOther REAL NOT NULL,
            confidence REAL NOT NULL,
            expectedNetReturnPct REAL NOT NULL,
            positionId INTEGER,
            outcomeNetReturnPct REAL,
            resolvedAtMillis INTEGER
          )
        """.trimIndent())
      }
    }
    private val MIGRATION_9_10 = object : Migration(9, 10) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
          CREATE TABLE IF NOT EXISTS trade_lifecycle_snapshots (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            positionId INTEGER,
            mint TEXT NOT NULL,
            symbol TEXT NOT NULL,
            mode TEXT NOT NULL,
            eventType TEXT NOT NULL,
            timestampMillis INTEGER NOT NULL,
            executionPriceSolPerToken REAL,
            tokenAmountDelta REAL,
            walletDeltaSol REAL,
            networkFeeSol REAL,
            netPnlSol REAL,
            marketPriceUsd REAL,
            marketCapUsd REAL,
            liquidityUsd REAL,
            momentumPct REAL,
            volatilityPct REAL,
            liquidityChangePct REAL,
            probabilityProfit REAL,
            expectedNetReturnPct REAL,
            predictionId TEXT,
            transactionSignature TEXT,
            snapshotJson TEXT NOT NULL
          )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_trade_lifecycle_snapshots_mint_mode_eventType_timestampMillis ON trade_lifecycle_snapshots(mint, mode, eventType, timestampMillis)")
      }
    }
    private val MIGRATION_10_11 = object : Migration(10, 11) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN maxFavorableExcursionPct REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE positions ADD COLUMN maxAdverseExcursionPct REAL NOT NULL DEFAULT 0")
      }
    }
    private val MIGRATION_11_12 = object : Migration(11, 12) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN originalInvestedSol REAL NOT NULL DEFAULT 0")
        db.execSQL("""
          UPDATE positions
          SET originalInvestedSol = CASE
            WHEN (
              SELECT COUNT(*) FROM trade_executions te
              WHERE te.positionId = positions.id AND UPPER(te.side) = 'SELL'
            ) > 1
            THEN investedSol + COALESCE((
              SELECT SUM(te.requestedAmountSol)
              FROM trade_executions te
              WHERE te.positionId = positions.id AND UPPER(te.side) = 'SELL'
            ), 0)
            ELSE investedSol
          END
        """.trimIndent())
      }
    }
    private val MIGRATION_12_13 = object : Migration(12, 13) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN initialTokenAmount REAL")
        db.execSQL("ALTER TABLE positions ADD COLUMN confirmedSoldTokenAmount REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE positions ADD COLUMN remainingTokenAmount REAL")
        db.execSQL("ALTER TABLE positions ADD COLUMN cumulativeSoldPct REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE positions ADD COLUMN remainingPct REAL NOT NULL DEFAULT 100")
        db.execSQL("ALTER TABLE positions ADD COLUMN lastQuantSellTargetPct REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE positions ADD COLUMN lastSellMarketCapUsd REAL")
      }
    }
    private val MIGRATION_13_14 = object : Migration(13, 14) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN profitCaptureEfficiencyPct REAL")
        db.execSQL("ALTER TABLE positions ADD COLUMN missedUpsideSol REAL")
      }
    }
    private val MIGRATION_14_15 = object : Migration(14, 15) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE positions ADD COLUMN totalSupply REAL")
      }
    }
    private val MIGRATION_15_16 = object : Migration(15, 16) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE market_ticks ADD COLUMN source TEXT NOT NULL DEFAULT 'GMGN'")
      }
    }
    private val MIGRATION_16_17 = object : Migration(16, 17) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS index_positions_isPaper_status_openedAtMillis ON positions(isPaper, status, openedAtMillis)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_positions_contractAddress_isPaper_status ON positions(contractAddress, isPaper, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_portfolio_snapshots_isPaper_timestampMillis ON portfolio_snapshots(isPaper, timestampMillis)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_trade_executions_contractAddress ON trade_executions(contractAddress)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_trade_executions_positionId_timestampMillis ON trade_executions(positionId, timestampMillis)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_prediction_records_createdAtMillis ON prediction_records(createdAtMillis)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_trade_lifecycle_snapshots_positionId_timestampMillis ON trade_lifecycle_snapshots(positionId, timestampMillis)")
      }
    }
    private val MIGRATION_17_18 = object : Migration(17, 18) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
          CREATE TABLE IF NOT EXISTS analyst_audits (
            mint TEXT NOT NULL PRIMARY KEY,
            checkedAtMillis INTEGER NOT NULL,
            payloadJson TEXT NOT NULL
          )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_analyst_audits_checkedAtMillis ON analyst_audits(checkedAtMillis)")
      }
    }
    @Volatile private var INSTANCE: AppDatabase? = null

    fun getInstance(context: Context): AppDatabase {
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: Room.databaseBuilder(
          context.applicationContext,
          AppDatabase::class.java,
          "solbot_terminal.db"
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18).build().also { INSTANCE = it }
      }
    }
  }
}
