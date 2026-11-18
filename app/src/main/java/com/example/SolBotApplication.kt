package com.example

import android.app.Application
import com.example.data.local.AppDatabase
import com.example.data.preferences.SettingsPreferencesRepository
import com.example.data.repository.TradingRepository
import com.example.engine.AgentOrchestrator
import com.example.engine.PumpPortalWebSocketClient
import com.example.telegram.TelegramClientManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class SolBotApplication : Application() {

  private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
  val preferences: SettingsPreferencesRepository by lazy { SettingsPreferencesRepository(this) }
  val repository: TradingRepository by lazy { TradingRepository(database) }
  val telegramClientManager: TelegramClientManager by lazy { TelegramClientManager(this) }
  val pumpPortalClient: PumpPortalWebSocketClient by lazy { PumpPortalWebSocketClient.getInstance() }
  val orchestrator: AgentOrchestrator by lazy {
    AgentOrchestrator(
      telegramGateway = telegramClientManager,
      repository = repository,
      preferences = preferences,
      pumpPortal = pumpPortalClient
    )
  }

  override fun onCreate() {
    super.onCreate()
    appScope.launch {
      val config = preferences.agentConfigFlow.first()
      repository.ensureInitialized(config.solPriceUsd)
      if (config.apiId > 0 && config.apiHash.isNotBlank()) {
        telegramClientManager.initializeClient(config.apiId, config.apiHash)
      }
    }
  }
}
