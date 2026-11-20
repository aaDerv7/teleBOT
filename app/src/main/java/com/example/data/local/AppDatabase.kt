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
  ],
  version = 3,
  exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
  abstract fun positionDao(): PositionDao
  abstract fun portfolioSnapshotDao(): PortfolioSnapshotDao
  abstract fun agentLogDao(): AgentLogDao
  abstract fun walletBalanceDao(): WalletBalanceDao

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
    @Volatile private var INSTANCE: AppDatabase? = null

    fun getInstance(context: Context): AppDatabase {
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: Room.databaseBuilder(
          context.applicationContext,
          AppDatabase::class.java,
          "solbot_terminal.db"
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { INSTANCE = it }
      }
    }
  }
}
