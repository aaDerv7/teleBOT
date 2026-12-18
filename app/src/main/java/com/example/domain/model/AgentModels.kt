package com.example.domain.model

enum class KellyMode(val label: String, val fraction: Double) {
  QUARTER("Quarter · 25%", 0.25),
  HALF("Half · 50%", 0.50),
  FULL("Full · 100%", 1.0)
}

enum class TargetPool(val label: String) {
  PUMPSWAP("PumpSwap"),
  PUMPFUN("Pump.fun"),
  RAYDIUM("Raydium"),
  ALL("All Pools")
}

enum class ScoutDiscoveryMode(val label: String) {
  MIGRATION_ONLY("Migrated"),
  GMGN_TRENDING("Trending"),
  HYBRID("Hybrid")
}

enum class Timeframe(val label: String, val durationMillis: Long) {
  LIVE("• LIVE", 15L * 60L * 1000L),
  ONE_HOUR("1H", 60L * 60L * 1000L),
  FOUR_HOURS("4H", 4L * 60L * 60L * 1000L),
  ONE_DAY("1D", 24L * 60L * 60L * 1000L),
  ONE_WEEK("1W", 7L * 24L * 60L * 60L * 1000L),
  ALL("ALL", Long.MAX_VALUE)
}

enum class AgentStatus(val label: String) {
  WATCHING("watching"),
  READY("ready"),
  ARMED("armed"),
  IDLE("idle")
}

enum class HarvestProfile(val label: String, val description: String) {
  FAST_SCALP("Fast Scalp", "Tighter breakeven and trailing protection; manual TP and sell size stay unchanged."),
  MOMENTUM("Momentum", "Widens protection in strong momentum and tightens it when momentum weakens."),
  TREND_RIDE("Trend Ride", "Allows more room for strong trends before protective trailing exits."),
  ADAPTIVE("Adaptive", "Balances volatility, momentum and liquidity when managing protective exits.")
}

enum class PositionStatus {
  OPEN,
  PENDING_SELL,
  CLOSED
}

enum class AgentType {
  SCOUT,
  ANALYST,
  SNIPER,
  RISK,
  BANK,
  SYSTEM
}

enum class LogLevel {
  INFO,
  PASS,
  WARN,
  EXEC,
  ERROR
}

data class AgentConfig(
  // Mode & Engine
  val isLiveMode: Boolean = false,
  val engineEnabled: Boolean = false,
  val fullAutoModeEnabled: Boolean = false,
  val solPriceUsd: Double = 144.78,

  // Agent automation modes
  val scoutAutoEnabled: Boolean = true,
  val analystAutoEnabled: Boolean = true,
  val riskAutoEnabled: Boolean = true,
  val bankAutoEnabled: Boolean = true,
  val sniperAutoEnabled: Boolean = true,

  // 1. Scout
  val scoutDiscoveryMode: ScoutDiscoveryMode = ScoutDiscoveryMode.HYBRID,
  val maxMarketCapUsd: Double = 100_000.0,

  // 2. Analyst
  val maxTop10HoldersPct: Double = 25.0,
  val maxDevHoldingPct: Double = 5.0,
  val maxInsiderBundlePct: Double = 10.0,
  val maxSnipersCount: Int = 5,
  val requireMintDisabled: Boolean = true,
  val requireFreezeDisabled: Boolean = true,

  // 3. Sniper
  val tradeSizeSol: Double = 0.5,
  val autoSizingEnabled: Boolean = true,
  val walletReserveSol: Double = 0.05,
  val maxTradeSizeSol: Double = 100.0,
  val riskPerTradePct: Double = 1.0,
  val kellyMode: KellyMode = KellyMode.QUARTER,
  val maxConcurrentPositions: Int = 3,
  val autoMaxPositionsEnabled: Boolean = true,
  val maxPriceImpactPct: Double = 3.0,
  val maxEntriesPerMint: Int = 3,
  val maxExposurePerMintSol: Double = 1.5,
  val slippagePct: Double = 15.0,
  val priorityFeeSol: Double = 0.005,
  val targetPool: TargetPool = TargetPool.PUMPSWAP,
  val allowedPools: Set<TargetPool> = emptySet(),

  // 4. Risk
  val takeProfitPct: Double = 100.0,
  val stopLossPct: Double = 30.0,
  val trailingStopPct: Double = 15.0,
  val maxDrawdownPct: Double = 50.0,
  val emergencyExitEnabled: Boolean = true,

  // 5. Bank
  val autoHarvestEnabled: Boolean = true,
  val harvestProfile: HarvestProfile = HarvestProfile.ADAPTIVE,
  // Legacy compatibility for old saved Analyst fast-snapshot preference; not an exit-profile toggle.
  val fastScalpEnabled: Boolean = false,
  val sellPercentagePerSignal: Double = 100.0,
  val autoCompoundEnabled: Boolean = true,
  val profitReinvestRatePct: Double = 50.0,
  // Automatic rotation is opt-in; the orchestrator must still enforce RISK and mode gates.
  val automaticCapitalRotationEnabled: Boolean = false,
) {
  /** Whether Scout may submit new discovery candidates. */
  fun canDiscoverCandidates(): Boolean = scoutAutoEnabled

  /** Whether new discovery candidates may enter the Analyst audit lane. */
  fun canAuditCandidates(): Boolean = scoutAutoEnabled && analystAutoEnabled

  /** Re-entry is a Sniper decision and does not require a fresh Scout/Analyst pass. */
  fun canOpenPosition(isReentry: Boolean = false): Boolean =
    sniperAutoEnabled && (isReentry || (scoutAutoEnabled && analystAutoEnabled))

  /** Bank automation never overrides the mandatory RISK exit protections. */
  fun canAutoHarvest(): Boolean = bankAutoEnabled && autoHarvestEnabled

  fun canAutoCompound(): Boolean = bankAutoEnabled && autoCompoundEnabled

  fun effectiveAllowedPools(): Set<TargetPool> {
    val active = allowedPools.ifEmpty { setOf(targetPool) }
    return if (TargetPool.ALL in active) {
      setOf(TargetPool.ALL)
    } else {
      active
    }
  }

  fun allowsAllPools(): Boolean =
    TargetPool.ALL in effectiveAllowedPools()

  fun matchesAllowedPool(rawOrNormalizedPool: String): Boolean {
    if (allowsAllPools()) return true
    val lower = rawOrNormalizedPool.trim().lowercase()
    if (lower.isBlank() || lower == "unknown") return false
    val active = effectiveAllowedPools()
    val isPumpSwap = lower.contains("pumpswap") || lower.contains("pump_swap") || lower.contains("pump_amm") || lower.contains("pump-amm")
    val isPumpFun = !isPumpSwap && (lower.contains("pump.fun") || lower.contains("pumpfun") || lower == "pump")
    val isRaydium = lower.contains("raydium")
    return when {
      isPumpSwap -> TargetPool.PUMPSWAP in active
      isPumpFun -> TargetPool.PUMPFUN in active
      isRaydium -> TargetPool.RAYDIUM in active
      else -> false
    }
  }

  fun allowedPoolsSummary(): String {
    if (allowsAllPools()) return TargetPool.ALL.label
    return effectiveAllowedPools()
      .filter { it != TargetPool.ALL }
      .joinToString(" + ") { it.label }
      .ifBlank { targetPool.label }
  }
}

