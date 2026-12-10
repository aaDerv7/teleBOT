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
import com.example.domain.model.KellyMode
import com.example.domain.model.HarvestProfile
import com.example.domain.model.ScoutDiscoveryMode
import com.example.domain.model.TargetPool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "solbot_settings")

class SettingsPreferencesRepository(private val context: Context) {

  private object Keys {
    val IS_LIVE_MODE = booleanPreferencesKey("is_live_mode")
    val ENGINE_ENABLED = booleanPreferencesKey("engine_enabled")
    val FULL_AUTO_MODE_ENABLED = booleanPreferencesKey("full_auto_mode_enabled")
    val SOL_PRICE_USD = doublePreferencesKey("sol_price_usd")

    // Agent automation modes
    val SCOUT_AUTO_ENABLED = booleanPreferencesKey("scout_auto_enabled")
    val ANALYST_AUTO_ENABLED = booleanPreferencesKey("analyst_auto_enabled")
    val RISK_AUTO_ENABLED = booleanPreferencesKey("risk_auto_enabled")
    val BANK_AUTO_ENABLED = booleanPreferencesKey("bank_auto_enabled")
    val SNIPER_AUTO_ENABLED = booleanPreferencesKey("sniper_auto_enabled")

    // Scout
    val SCOUT_DISCOVERY_MODE = stringPreferencesKey("scout_discovery_mode")
    val MAX_MARKET_CAP_USD = doublePreferencesKey("scout_max_market_cap_usd")

    // Analyst
    val MAX_TOP10_HOLDERS_PCT = doublePreferencesKey("analyst_max_top10_pct")
    val MAX_DEV_HOLDING_PCT = doublePreferencesKey("analyst_max_dev_pct")
    val MAX_INSIDER_BUNDLE_PCT = doublePreferencesKey("analyst_max_bundle_pct")
    val MAX_SNIPERS_COUNT = intPreferencesKey("analyst_max_snipers_count")
    val REQUIRE_MINT_DISABLED = booleanPreferencesKey("analyst_require_mint_disabled")
    val REQUIRE_FREEZE_DISABLED = booleanPreferencesKey("analyst_require_freeze_disabled")

    // Sniper
    val TRADE_SIZE_SOL = doublePreferencesKey("sniper_trade_size_sol")
    val AUTO_SIZING_ENABLED = booleanPreferencesKey("sniper_auto_sizing_enabled")
    val WALLET_RESERVE_SOL = doublePreferencesKey("sniper_wallet_reserve_sol")
    val MAX_TRADE_SIZE_SOL = doublePreferencesKey("sniper_max_trade_size_sol")
    val RISK_PER_TRADE_PCT = doublePreferencesKey("sniper_risk_per_trade_pct")
    val KELLY_MODE = stringPreferencesKey("sniper_kelly_mode")
    val MAX_CONCURRENT_POSITIONS = intPreferencesKey("sniper_max_concurrent_positions")
    val AUTO_MAX_POSITIONS_ENABLED = booleanPreferencesKey("sniper_auto_max_positions_enabled")
    val MAX_PRICE_IMPACT_PCT = doublePreferencesKey("sniper_max_price_impact_pct")
    val MAX_ENTRIES_PER_MINT = intPreferencesKey("sniper_max_entries_per_mint")
    val MAX_EXPOSURE_PER_MINT_SOL = doublePreferencesKey("sniper_max_exposure_per_mint_sol")
    val SLIPPAGE_PCT = doublePreferencesKey("sniper_slippage_pct")
    val PRIORITY_FEE_SOL = doublePreferencesKey("sniper_priority_fee_sol")
    val TARGET_POOL = stringPreferencesKey("sniper_target_pool")
    val ALLOWED_POOLS = stringPreferencesKey("sniper_allowed_pools")

    // Risk
    val TAKE_PROFIT_PCT = doublePreferencesKey("risk_take_profit_pct")
    val STOP_LOSS_PCT = doublePreferencesKey("risk_stop_loss_pct")
    val TRAILING_STOP_PCT = doublePreferencesKey("risk_trailing_stop_pct")
    val MAX_DRAWDOWN_PCT = doublePreferencesKey("risk_max_drawdown_pct")
    val EMERGENCY_EXIT_ENABLED = booleanPreferencesKey("risk_emergency_exit_enabled")

    // Bank
    val AUTO_HARVEST_ENABLED = booleanPreferencesKey("bank_auto_harvest_enabled")
    val FAST_SCALP_ENABLED = booleanPreferencesKey("bank_fast_scalp_enabled")
    val HARVEST_PROFILE = stringPreferencesKey("bank_harvest_profile")
    val SELL_PERCENTAGE_PER_SIGNAL = doublePreferencesKey("bank_sell_pct_per_signal")
    val AUTO_COMPOUND_ENABLED = booleanPreferencesKey("bank_auto_compound_enabled")
    val PROFIT_REINVEST_RATE_PCT = doublePreferencesKey("bank_profit_reinvest_rate_pct")
    val AUTOMATIC_CAPITAL_ROTATION_ENABLED = booleanPreferencesKey("bank_automatic_capital_rotation_enabled")
  }

  val agentConfigFlow: Flow<AgentConfig> = context.dataStore.data.map { prefs ->
    val poolStr = prefs[Keys.TARGET_POOL] ?: TargetPool.PUMPSWAP.name
    val pool = runCatching { TargetPool.valueOf(poolStr) }.getOrDefault(TargetPool.PUMPSWAP)
    val parsedAllowedPools = prefs[Keys.ALLOWED_POOLS]
      ?.split(',')
      ?.mapNotNull { token -> runCatching { TargetPool.valueOf(token.trim()) }.getOrNull() }
      ?.toSet()
      ?.takeIf { it.isNotEmpty() }
      ?: if (pool == TargetPool.ALL) {
        setOf(TargetPool.ALL)
      } else {
        setOf(pool)
      }
    val fullAuto = prefs[Keys.FULL_AUTO_MODE_ENABLED] ?: false
    val scoutMode = runCatching {
      ScoutDiscoveryMode.valueOf(prefs[Keys.SCOUT_DISCOVERY_MODE] ?: ScoutDiscoveryMode.HYBRID.name)
    }.getOrDefault(ScoutDiscoveryMode.HYBRID)
    AgentConfig(
      scoutAutoEnabled = prefs[Keys.SCOUT_AUTO_ENABLED] ?: true,
      analystAutoEnabled = prefs[Keys.ANALYST_AUTO_ENABLED] ?: true,
      // RISK is a mandatory guardian for every open position; it is never user-disableable.
      riskAutoEnabled = true,
      bankAutoEnabled = prefs[Keys.BANK_AUTO_ENABLED] ?: true,
      sniperAutoEnabled = prefs[Keys.SNIPER_AUTO_ENABLED] ?: true,
      isLiveMode = prefs[Keys.IS_LIVE_MODE] ?: false,
      engineEnabled = prefs[Keys.ENGINE_ENABLED] ?: false,
      fullAutoModeEnabled = fullAuto,
      solPriceUsd = prefs[Keys.SOL_PRICE_USD] ?: 144.78,
      scoutDiscoveryMode = scoutMode,
      maxMarketCapUsd = prefs[Keys.MAX_MARKET_CAP_USD] ?: 100_000.0,
      maxTop10HoldersPct = prefs[Keys.MAX_TOP10_HOLDERS_PCT] ?: 25.0,
      maxDevHoldingPct = prefs[Keys.MAX_DEV_HOLDING_PCT] ?: 5.0,
      maxInsiderBundlePct = prefs[Keys.MAX_INSIDER_BUNDLE_PCT] ?: 10.0,
      maxSnipersCount = prefs[Keys.MAX_SNIPERS_COUNT] ?: 5,
      requireMintDisabled = prefs[Keys.REQUIRE_MINT_DISABLED] ?: true,
      requireFreezeDisabled = prefs[Keys.REQUIRE_FREEZE_DISABLED] ?: true,
      tradeSizeSol = prefs[Keys.TRADE_SIZE_SOL] ?: 0.5,
      autoSizingEnabled = fullAuto || (prefs[Keys.AUTO_SIZING_ENABLED] ?: true),
      walletReserveSol = prefs[Keys.WALLET_RESERVE_SOL] ?: 0.05,
      maxTradeSizeSol = prefs[Keys.MAX_TRADE_SIZE_SOL] ?: 100.0,
      riskPerTradePct = prefs[Keys.RISK_PER_TRADE_PCT] ?: 1.0,
      kellyMode = runCatching { KellyMode.valueOf(prefs[Keys.KELLY_MODE] ?: KellyMode.QUARTER.name) }.getOrDefault(KellyMode.QUARTER),
      maxConcurrentPositions = prefs[Keys.MAX_CONCURRENT_POSITIONS] ?: 3,
      autoMaxPositionsEnabled = fullAuto || (prefs[Keys.AUTO_MAX_POSITIONS_ENABLED] ?: true),
      maxPriceImpactPct = prefs[Keys.MAX_PRICE_IMPACT_PCT] ?: 3.0,
      maxEntriesPerMint = prefs[Keys.MAX_ENTRIES_PER_MINT] ?: 3,
      maxExposurePerMintSol = prefs[Keys.MAX_EXPOSURE_PER_MINT_SOL] ?: 1.5,
      slippagePct = prefs[Keys.SLIPPAGE_PCT] ?: 15.0,
      priorityFeeSol = prefs[Keys.PRIORITY_FEE_SOL] ?: 0.005,
      targetPool = pool,
      allowedPools = parsedAllowedPools,
      takeProfitPct = prefs[Keys.TAKE_PROFIT_PCT] ?: 100.0,
      stopLossPct = prefs[Keys.STOP_LOSS_PCT] ?: 30.0,
      trailingStopPct = prefs[Keys.TRAILING_STOP_PCT] ?: 15.0,
      maxDrawdownPct = prefs[Keys.MAX_DRAWDOWN_PCT] ?: 50.0,
      emergencyExitEnabled = fullAuto || (prefs[Keys.EMERGENCY_EXIT_ENABLED] ?: true),
      autoHarvestEnabled = prefs[Keys.AUTO_HARVEST_ENABLED] ?: true,
      harvestProfile = runCatching {
        HarvestProfile.valueOf(
          prefs[Keys.HARVEST_PROFILE]
            ?: if (prefs[Keys.FAST_SCALP_ENABLED] == true) HarvestProfile.FAST_SCALP.name else HarvestProfile.ADAPTIVE.name
        )
      }.getOrDefault(HarvestProfile.ADAPTIVE),
      fastScalpEnabled = prefs[Keys.FAST_SCALP_ENABLED] ?: false,
      sellPercentagePerSignal = prefs[Keys.SELL_PERCENTAGE_PER_SIGNAL] ?: 100.0,
      autoCompoundEnabled = prefs[Keys.AUTO_COMPOUND_ENABLED] ?: true,
      profitReinvestRatePct = prefs[Keys.PROFIT_REINVEST_RATE_PCT] ?: 50.0,
      automaticCapitalRotationEnabled = prefs[Keys.AUTOMATIC_CAPITAL_ROTATION_ENABLED] ?: false,
    )
  }

  suspend fun setLiveMode(isLive: Boolean) {
    context.dataStore.edit { it[Keys.IS_LIVE_MODE] = isLive }
  }

  suspend fun setEngineEnabled(enabled: Boolean) {
    context.dataStore.edit { it[Keys.ENGINE_ENABLED] = enabled }
  }


  suspend fun updateTradeSizeSol(newSizeSol: Double) {
    context.dataStore.edit {
      it[Keys.TRADE_SIZE_SOL] = newSizeSol.coerceAtLeast(0.001)
    }
  }

  suspend fun updateSolPriceUsd(priceUsd: Double) {
    if (priceUsd > 1.0) {
      context.dataStore.edit { it[Keys.SOL_PRICE_USD] = priceUsd }
    }
  }

  suspend fun updateAllAgentSettings(config: AgentConfig) {
    context.dataStore.edit { prefs ->
      prefs[Keys.FULL_AUTO_MODE_ENABLED] = config.fullAutoModeEnabled
      prefs[Keys.SCOUT_AUTO_ENABLED] = config.scoutAutoEnabled
      prefs[Keys.ANALYST_AUTO_ENABLED] = config.analystAutoEnabled
      prefs[Keys.RISK_AUTO_ENABLED] = config.riskAutoEnabled
      prefs[Keys.BANK_AUTO_ENABLED] = config.bankAutoEnabled
      prefs[Keys.SNIPER_AUTO_ENABLED] = config.sniperAutoEnabled
      prefs[Keys.SCOUT_DISCOVERY_MODE] = config.scoutDiscoveryMode.name
      prefs[Keys.MAX_MARKET_CAP_USD] = config.maxMarketCapUsd

      prefs[Keys.MAX_TOP10_HOLDERS_PCT] = config.maxTop10HoldersPct
      prefs[Keys.MAX_DEV_HOLDING_PCT] = config.maxDevHoldingPct
      prefs[Keys.MAX_INSIDER_BUNDLE_PCT] = config.maxInsiderBundlePct
      prefs[Keys.MAX_SNIPERS_COUNT] = config.maxSnipersCount
      prefs[Keys.REQUIRE_MINT_DISABLED] = config.requireMintDisabled
      prefs[Keys.REQUIRE_FREEZE_DISABLED] = config.requireFreezeDisabled

      prefs[Keys.TRADE_SIZE_SOL] = config.tradeSizeSol
      prefs[Keys.AUTO_SIZING_ENABLED] = config.autoSizingEnabled
      prefs[Keys.WALLET_RESERVE_SOL] = config.walletReserveSol
      prefs[Keys.MAX_TRADE_SIZE_SOL] = config.maxTradeSizeSol
      prefs[Keys.RISK_PER_TRADE_PCT] = config.riskPerTradePct
      prefs[Keys.KELLY_MODE] = config.kellyMode.name
      prefs[Keys.MAX_CONCURRENT_POSITIONS] = config.maxConcurrentPositions
      prefs[Keys.AUTO_MAX_POSITIONS_ENABLED] = config.autoMaxPositionsEnabled
      prefs[Keys.MAX_PRICE_IMPACT_PCT] = config.maxPriceImpactPct.coerceIn(0.5, 20.0)
      prefs[Keys.MAX_ENTRIES_PER_MINT] = config.maxEntriesPerMint.coerceIn(1, 20)
      prefs[Keys.MAX_EXPOSURE_PER_MINT_SOL] = config.maxExposurePerMintSol.coerceIn(0.001, 100.0)
      prefs[Keys.SLIPPAGE_PCT] = config.slippagePct
      prefs[Keys.PRIORITY_FEE_SOL] = config.priorityFeeSol
      prefs[Keys.TARGET_POOL] = config.targetPool.name
      val normalizedAllowed = config.effectiveAllowedPools()
      prefs[Keys.ALLOWED_POOLS] = normalizedAllowed.joinToString(",") { it.name }

      prefs[Keys.TAKE_PROFIT_PCT] = config.takeProfitPct
      prefs[Keys.STOP_LOSS_PCT] = config.stopLossPct
      prefs[Keys.TRAILING_STOP_PCT] = config.trailingStopPct
      prefs[Keys.MAX_DRAWDOWN_PCT] = config.maxDrawdownPct
      prefs[Keys.EMERGENCY_EXIT_ENABLED] = config.emergencyExitEnabled

      prefs[Keys.AUTO_HARVEST_ENABLED] = config.autoHarvestEnabled
      prefs[Keys.FAST_SCALP_ENABLED] = config.fastScalpEnabled
      prefs[Keys.HARVEST_PROFILE] = config.harvestProfile.name
      prefs[Keys.SELL_PERCENTAGE_PER_SIGNAL] = config.sellPercentagePerSignal
      prefs[Keys.AUTO_COMPOUND_ENABLED] = config.autoCompoundEnabled
      prefs[Keys.PROFIT_REINVEST_RATE_PCT] = config.profitReinvestRatePct
      prefs[Keys.AUTOMATIC_CAPITAL_ROTATION_ENABLED] = config.automaticCapitalRotationEnabled
    }
  }

}
