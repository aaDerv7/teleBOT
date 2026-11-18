package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
  entities = [
    PositionEntity::class,
    PortfolioSnapshotEntity::class,
    AgentLogEntity::class,
    WalletBalanceEntity::class,
  ],
  version = 1,
  exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
  abstract fun positionDao(): PositionDao
  abstract fun portfolioSnapshotDao(): PortfolioSnapshotDao
  abstract fun agentLogDao(): AgentLogDao
  abstract fun walletBalanceDao(): WalletBalanceDao

  companion object {
    @Volatile private var INSTANCE: AppDatabase? = null

    fun getInstance(context: Context): AppDatabase {
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: Room.databaseBuilder(
          context.applicationContext,
          AppDatabase::class.java,
          "solbot_terminal.db"
        ).build().also { INSTANCE = it }
      }
    }
  }
}
