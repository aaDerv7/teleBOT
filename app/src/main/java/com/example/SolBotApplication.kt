package com.example

import android.app.Application
import com.example.data.local.AppDatabase
import com.example.data.preferences.SettingsPreferencesRepository
import com.example.data.repository.TradingRepository
import com.example.engine.AgentOrchestrator
import com.example.engine.LightningWalletStore
import com.example.engine.PumpPortalLightningClient
import com.example.engine.PumpApiStreamClient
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
  val lightningWalletStore: LightningWalletStore by lazy { LightningWalletStore(this) }
  val lightningClient: PumpPortalLightningClient by lazy { PumpPortalLightningClient() }
  val pumpApiClient: PumpApiStreamClient by lazy { PumpApiStreamClient.getInstance() }
  val orchestrator: AgentOrchestrator by lazy {
    AgentOrchestrator(
      lightningClient = lightningClient,
      walletStore = lightningWalletStore,
      repository = repository,
      preferences = preferences,
      pumpApi = pumpApiClient
    )
  }

  override fun onCreate() {
    super.onCreate()
    lightningWalletStore.clearLegacyHeliusCredentials()
    appScope.launch {
      val config = preferences.agentConfigFlow.first()
      repository.ensureInitialized(config.solPriceUsd)
    }
  }
}
