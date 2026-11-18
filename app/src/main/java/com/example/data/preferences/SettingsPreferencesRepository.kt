package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.AgentConfig
import com.example.domain.model.TargetPool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "solbot_settings")

class SettingsPreferencesRepository(private val context: Context) {

  private object Keys {
    val IS_LIVE_MODE = booleanPreferencesKey("is_live_mode")
    val ENGINE_ENABLED = booleanPreferencesKey("engine_enabled")
    val SOL_PRICE_USD = doublePreferencesKey("sol_price_usd")

    val API_ID = intPreferencesKey("telegram_api_id")
    val API_HASH = stringPreferencesKey("telegram_api_hash")
    val PHONE_NUMBER = stringPreferencesKey("telegram_phone_number")

    // Scout
    val MIN_LIQUIDITY_USD = doublePreferencesKey("scout_min_liquidity_usd")
    val MAX_MARKET_CAP_USD = doublePreferencesKey("scout_max_market_cap_usd")
    val SOURCE_BOT_USERNAME = stringPreferencesKey("scout_source_bot_username")

    // Analyst
    val MAX_TOP10_HOLDERS_PCT = doublePreferencesKey("analyst_max_top10_pct")
    val MAX_DEV_HOLDING_PCT = doublePreferencesKey("analyst_max_dev_pct")
    val MAX_INSIDER_BUNDLE_PCT = doublePreferencesKey("analyst_max_bundle_pct")
    val MAX_SNIPERS_COUNT = intPreferencesKey("analyst_max_snipers_count")
    val REQUIRE_MINT_DISABLED = booleanPreferencesKey("analyst_require_mint_disabled")
    val REQUIRE_FREEZE_DISABLED = booleanPreferencesKey("analyst_require_freeze_disabled")

    // Sniper
    val TRADE_SIZE_SOL = doublePreferencesKey("sniper_trade_size_sol")
    val MAX_CONCURRENT_POSITIONS = intPreferencesKey("sniper_max_concurrent_positions")
    val SLIPPAGE_PCT = doublePreferencesKey("sniper_slippage_pct")
    val PRIORITY_FEE_SOL = doublePreferencesKey("sniper_priority_fee_sol")
    val TARGET_POOL = stringPreferencesKey("sniper_target_pool")

    // Risk
    val TAKE_PROFIT_PCT = doublePreferencesKey("risk_take_profit_pct")
    val STOP_LOSS_PCT = doublePreferencesKey("risk_stop_loss_pct")
    val TRAILING_STOP_PCT = doublePreferencesKey("risk_trailing_stop_pct")

    // Bank
    val SELL_PERCENTAGE_PER_SIGNAL = doublePreferencesKey("bank_sell_pct_per_signal")
    val AUTO_COMPOUND_ENABLED = booleanPreferencesKey("bank_auto_compound_enabled")
    val PROFIT_REINVEST_RATE_PCT = doublePreferencesKey("bank_profit_reinvest_rate_pct")
  }

  val agentConfigFlow: Flow<AgentConfig> = context.dataStore.data.map { prefs ->
    val poolStr = prefs[Keys.TARGET_POOL] ?: TargetPool.ALL.name
    val pool = runCatching { TargetPool.valueOf(poolStr) }.getOrDefault(TargetPool.ALL)
    val savedScoutSource = prefs[Keys.SOURCE_BOT_USERNAME]
    val scoutSource = if (savedScoutSource.isNullOrBlank() ||
      savedScoutSource.equals("@DefinedBot", ignoreCase = true) ||
      savedScoutSource.equals("DefinedBot", ignoreCase = true)
    ) "@gmgnsignals" else savedScoutSource

    AgentConfig(
      isLiveMode = prefs[Keys.IS_LIVE_MODE] ?: false,
      engineEnabled = prefs[Keys.ENGINE_ENABLED] ?: false,
      solPriceUsd = prefs[Keys.SOL_PRICE_USD] ?: 144.78,
      apiId = prefs[Keys.API_ID] ?: 0,
      apiHash = prefs[Keys.API_HASH] ?: "",
      phoneNumber = prefs[Keys.PHONE_NUMBER] ?: "",
      minLiquidityUsd = prefs[Keys.MIN_LIQUIDITY_USD] ?: 10_000.0,
      maxMarketCapUsd = prefs[Keys.MAX_MARKET_CAP_USD] ?: 100_000.0,
      sourceBotUsername = scoutSource,
      maxTop10HoldersPct = prefs[Keys.MAX_TOP10_HOLDERS_PCT] ?: 25.0,
      maxDevHoldingPct = prefs[Keys.MAX_DEV_HOLDING_PCT] ?: 5.0,
      maxInsiderBundlePct = prefs[Keys.MAX_INSIDER_BUNDLE_PCT] ?: 10.0,
      maxSnipersCount = prefs[Keys.MAX_SNIPERS_COUNT] ?: 5,
      requireMintDisabled = prefs[Keys.REQUIRE_MINT_DISABLED] ?: true,
      requireFreezeDisabled = prefs[Keys.REQUIRE_FREEZE_DISABLED] ?: true,
      tradeSizeSol = prefs[Keys.TRADE_SIZE_SOL] ?: 0.5,
      maxConcurrentPositions = prefs[Keys.MAX_CONCURRENT_POSITIONS] ?: 3,
      slippagePct = prefs[Keys.SLIPPAGE_PCT] ?: 15.0,
      priorityFeeSol = prefs[Keys.PRIORITY_FEE_SOL] ?: 0.005,
      targetPool = pool,
      takeProfitPct = prefs[Keys.TAKE_PROFIT_PCT] ?: 100.0,
      stopLossPct = prefs[Keys.STOP_LOSS_PCT] ?: 30.0,
      trailingStopPct = prefs[Keys.TRAILING_STOP_PCT] ?: 15.0,
      sellPercentagePerSignal = prefs[Keys.SELL_PERCENTAGE_PER_SIGNAL] ?: 100.0,
      autoCompoundEnabled = prefs[Keys.AUTO_COMPOUND_ENABLED] ?: true,
      profitReinvestRatePct = prefs[Keys.PROFIT_REINVEST_RATE_PCT] ?: 50.0,
    )
  }

  suspend fun setLiveMode(isLive: Boolean) {
    context.dataStore.edit { it[Keys.IS_LIVE_MODE] = isLive }
  }

  suspend fun setEngineEnabled(enabled: Boolean) {
    context.dataStore.edit { it[Keys.ENGINE_ENABLED] = enabled }
  }

  suspend fun saveTelegramCredentials(apiId: Int, apiHash: String, phoneNumber: String) {
    context.dataStore.edit {
      it[Keys.API_ID] = apiId
      it[Keys.API_HASH] = apiHash
      if (phoneNumber.isNotBlank()) {
        it[Keys.PHONE_NUMBER] = phoneNumber
      }
    }
  }

  suspend fun updateTradeSizeSol(newSizeSol: Double) {
    context.dataStore.edit {
      it[Keys.TRADE_SIZE_SOL] = newSizeSol.coerceAtLeast(0.01)
    }
  }

  suspend fun updateSolPriceUsd(priceUsd: Double) {
    if (priceUsd > 1.0) {
      context.dataStore.edit { it[Keys.SOL_PRICE_USD] = priceUsd }
    }
  }

  suspend fun updateAllAgentSettings(config: AgentConfig) {
    context.dataStore.edit { prefs ->
      prefs[Keys.MIN_LIQUIDITY_USD] = config.minLiquidityUsd
      prefs[Keys.MAX_MARKET_CAP_USD] = config.maxMarketCapUsd
      prefs[Keys.SOURCE_BOT_USERNAME] = normalizeBotUsername(config.sourceBotUsername)

      prefs[Keys.MAX_TOP10_HOLDERS_PCT] = config.maxTop10HoldersPct
      prefs[Keys.MAX_DEV_HOLDING_PCT] = config.maxDevHoldingPct
      prefs[Keys.MAX_INSIDER_BUNDLE_PCT] = config.maxInsiderBundlePct
      prefs[Keys.MAX_SNIPERS_COUNT] = config.maxSnipersCount
      prefs[Keys.REQUIRE_MINT_DISABLED] = config.requireMintDisabled
      prefs[Keys.REQUIRE_FREEZE_DISABLED] = config.requireFreezeDisabled

      prefs[Keys.TRADE_SIZE_SOL] = config.tradeSizeSol
      prefs[Keys.MAX_CONCURRENT_POSITIONS] = config.maxConcurrentPositions
      prefs[Keys.SLIPPAGE_PCT] = config.slippagePct
      prefs[Keys.PRIORITY_FEE_SOL] = config.priorityFeeSol
      prefs[Keys.TARGET_POOL] = config.targetPool.name

      prefs[Keys.TAKE_PROFIT_PCT] = config.takeProfitPct
      prefs[Keys.STOP_LOSS_PCT] = config.stopLossPct
      prefs[Keys.TRAILING_STOP_PCT] = config.trailingStopPct

      prefs[Keys.SELL_PERCENTAGE_PER_SIGNAL] = config.sellPercentagePerSignal
      prefs[Keys.AUTO_COMPOUND_ENABLED] = config.autoCompoundEnabled
      prefs[Keys.PROFIT_REINVEST_RATE_PCT] = config.profitReinvestRatePct
    }
  }

  private fun normalizeBotUsername(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.isEmpty()) "@gmgnsignals" else if (trimmed.startsWith("@")) trimmed else "@$trimmed"
  }
}
