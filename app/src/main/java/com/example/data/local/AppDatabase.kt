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
  version = 2,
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
    @Volatile private var INSTANCE: AppDatabase? = null

    fun getInstance(context: Context): AppDatabase {
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: Room.databaseBuilder(
          context.applicationContext,
          AppDatabase::class.java,
          "solbot_terminal.db"
        ).addMigrations(MIGRATION_1_2).build().also { INSTANCE = it }
      }
    }
  }
}
