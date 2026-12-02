package com.example.engine

import com.example.SnapshotOutcome
import com.example.SnapshotStatus
import com.example.TokenAnalysisResult
import com.example.domain.model.AgentConfig
import com.example.domain.model.TargetPool
import java.util.Locale

data class GmgnMappedEvaluation(
  val market: AnalystMarketData,
  val security: AnalystSecurityData?,
  val marketFeatures: MarketFeatures,
  val decision: AnalystDecision,
  val signalAction: String,
  val compositeRiskScore: Double,
  val expectedEvPct: Double,
  val reasons: List<String>,
  val snapshotComplete: Boolean,
  val completedModules: Int,
  val totalModules: Int,
  val elapsedMs: Long,
  val snapshotStatusLabel: String,
  val completedModuleNames: Set<String>,
  val klineCandleCount: Int,
  val klineMomentumPct: Double?,
  val klineVolatilityPct: Double?,
  val topTradersCount: Int,
  val topTradersNetPnlUsd: Double?,
  val profitableTradersCount: Int,
  val smartMoneyTradersCount: Int,
  val gmgnSignalCount: Int
)

/**
 * Pure mapper converting a 5-module GMGN [SnapshotOutcome] (Token Info, Pool,
 * Security/Rug Ratio, 1m Kline, Holders Tag Sniper/Bundler/Insider, & Top Traders PnL)
 * into a unified [GmgnMappedEvaluation] with BUY/SKIP decision, risk score, and EV score
 * consumed by Risk Engine and Sniper.
 */
object GmgnSignalMapper {

  fun mapOutcome(
    mint: String,
    fallbackSymbol: String,
    fallbackPool: String,
    outcome: SnapshotOutcome,
    config: AgentConfig,
    persistedTicks: List<MarketTick> = emptyList(),
    securityJson: String = "",
    infoJson: String = "",
    holdersJson: String = ""
  ): GmgnMappedEvaluation {
    val result = outcome.result
    val endpointReady: (String) -> Boolean = { key ->
      outcome.endpointStatuses.any { it.key.equals(key, ignoreCase = true) && it.ok && it.hasData }
    }
    val infoReady = endpointReady("info") || result.info.price > 0.0 || result.info.liquidity > 0.0
    val securityReady = endpointReady("security") ||
      result.security.top10HolderPercent > 0.0 ||
      result.security.rugRatio > 0.0 ||
      result.security.devRiskStatus != "UNKNOWN" ||
      result.security.isLpBurned
    val holdersReady = endpointReady("holders") || result.holders.isNotEmpty()
    val tradersReady = endpointReady("traders") || result.traders.isNotEmpty()
    val klineReady = endpointReady("kline") || result.kline.candles.isNotEmpty()

    val snapshotComplete = outcome.completedModules >= outcome.totalModules &&
      !outcome.isTimeout && !outcome.didError

    val secJsonLower = securityJson.lowercase(Locale.US)
    val infoJsonLower = infoJson.lowercase(Locale.US)
    val holdersJsonLower = holdersJson.lowercase(Locale.US)
    fun hasAnyKey(json: String, keys: List<String>): Boolean =
      keys.any { key -> json.contains("\"" + key + "\"") }

    val price = result.info.price.takeIf { it.isFinite() && it > 0.0 }
      ?: result.kline.latestCandle()?.close?.takeIf { it.isFinite() && it > 0.0 }
      ?: 0.0
    val supply = result.info.totalSupply.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val marketCap = (price * supply).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val liquidity = maxOf(
      result.info.liquidity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
      result.pool.liquidityDepthUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    )
    val resolvedSymbol = result.info.symbol.ifBlank { fallbackSymbol }
    val resolvedPool = result.pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
      ?: fallbackPool

    val market = AnalystMarketData(
      mint = mint,
      symbol = resolvedSymbol,
      tokenName = result.info.name.takeIf { it.isNotBlank() },
      pool = resolvedPool,
      priceUsd = price,
      marketCapUsd = marketCap,
      liquidityUsd = liquidity,
      buysCount = result.info.buysCount,
      sellsCount = result.info.sellsCount,
      volume24hUsd = result.info.volume24h
    )

    val insiderPct = if (holdersReady) {
      result.holders.filter { it.isInsider }.sumOf { it.holdingPercent }.coerceIn(0.0, 100.0)
    } else null
    val bundlerPct = if (holdersReady) {
      result.holders.filter { it.isBundler }.sumOf { it.holdingPercent }.coerceIn(0.0, 100.0)
    } else null

    val security = if (securityReady) {
      val riskText = result.security.devRiskStatus.trim().ifBlank { "UNKNOWN" }
      val normalizedRisk = when {
        riskText.contains("DANGER", true) || riskText.contains("HIGH", true) -> "Danger"
        riskText.contains("WARN", true) || riskText.contains("MEDIUM", true) -> "Warn"
        riskText.contains("SAFE", true) || riskText.contains("LOW", true) -> "Safe"
        result.security.rugRatio >= 50.0 || result.security.isMintable || result.security.isFreezable -> "Danger"
        result.security.top10HolderPercent >= 35.0 || result.bundlerCount >= 3 || result.sniperCount > config.maxSnipersCount -> "Warn"
        result.security.isLpBurned || result.security.top10HolderPercent > 0.0 -> "Safe"
        else -> "Unknown"
      }
      val hasMintAuthority = secJsonLower.isBlank() ||
        hasAnyKey(secJsonLower, listOf("is_mintable", "mint_authority", "renounced_mint"))
      val hasFreezeAuthority = secJsonLower.isBlank() ||
        hasAnyKey(secJsonLower, listOf("is_freezable", "renounced_freeze_account"))
      val hasTop10Data = (secJsonLower.isBlank() && holdersJsonLower.isBlank() && result.security.top10HolderPercent > 0.0) ||
        hasAnyKey(secJsonLower + holdersJsonLower, listOf("top10_holder_percent", "top_10_holder_rate", "top_10_rate", "top10_rate"))
      val hasDevHoldingData = (infoJsonLower.isBlank() && result.info.devAddress.isNotBlank()) ||
        hasAnyKey(infoJsonLower, listOf("dev_holding_percent", "dev_hold_ratio", "creator_balance_rate", "dev_team_hold_rate", "dev_percent", "creator_token_balance_ratio"))

      AnalystSecurityData(
        name = result.info.name,
        symbol = resolvedSymbol,
        riskLevel = normalizedRisk,
        riskScore = result.security.rugRatio.takeIf { it.isFinite() && (secJsonLower.isNotBlank() || it > 0.0 || securityReady) },
        mintDisabled = if (hasMintAuthority) !result.security.isMintable else null,
        freezeDisabled = if (hasFreezeAuthority) !result.security.isFreezable else null,
        top10HoldersPct = result.security.top10HolderPercent.takeIf { hasTop10Data && it.isFinite() },
        devHoldingPct = result.info.devHoldingPercent.takeIf { hasDevHoldingData && infoReady && it.isFinite() },
        insiderPct = insiderPct,
        risks = buildList {
          if (result.security.isMintable) add("Mint authority active")
          if (result.security.isFreezable) add("Freeze authority active")
          if (result.security.rugRatio >= 50.0) add("GMGN rug ratio elevated (${String.format(Locale.US, "%.0f", result.security.rugRatio)}%)")
          if (result.sniperCount > config.maxSnipersCount) add("Sniper wallets ${result.sniperCount} > ${config.maxSnipersCount}")
          if (result.bundlerCount >= 3) add("Bundler wallets detected (${result.bundlerCount})")
          if (result.insiderCount > 0) add("Insider wallets detected (${result.insiderCount})")
          if (normalizedRisk == "Danger") add("GMGN security risk: $riskText")
        },
        source = "GMGN",
        isLpBurned = result.security.isLpBurned,
        sniperCount = result.sniperCount,
        bundlerCount = result.bundlerCount,
        insiderCount = result.insiderCount,
        smartMoneyHolderCount = result.smartMoneyHolderCount,
        bundlerPct = bundlerPct,
        rugRatioPct = result.security.rugRatio.takeIf { it.isFinite() }
      )
    } else null

    // 1m Kline -> MarketIntelligenceEngine features
    val klineCandles = result.kline.candles
    val klineMomentumPct = if (klineReady && klineCandles.size >= 2) {
      result.kline.calculateMomentumPercent(lookbackCount = 15)
    } else null
    val klineVolatilityPct = if (klineReady && klineCandles.isNotEmpty()) {
      result.kline.calculateVolatilityRangePercent(lookbackCount = 15)
    } else null

    val klineTicks = klineCandles.map { candle ->
      val totalFlow = candle.volume.coerceAtLeast(0.0)
      val buyFrac = if (candle.close >= candle.open) 0.65 else 0.35
      MarketTick(
        timestampMillis = candle.timestamp,
        price = candle.close,
        liquidityUsd = liquidity,
        buyVolumeUsd = totalFlow * buyFrac,
        sellVolumeUsd = totalFlow * (1.0 - buyFrac),
        buyCount = if (candle.close >= candle.open) 1 else 0,
        sellCount = if (candle.close < candle.open) 1 else 0
      )
    }

    val features = when {
      klineTicks.size >= 4 -> MarketIntelligenceEngine.analyze(
        ticks = klineTicks,
        windowMillis = 30L * 60_000L,
        minWindowMillis = 60_000L
      )
      persistedTicks.isNotEmpty() -> MarketIntelligenceEngine.analyze(persistedTicks)
      else -> MarketIntelligenceEngine.analyze(
        if (price > 0.0) listOf(MarketTick(System.currentTimeMillis(), price, liquidity, 0.0, 0.0, market.buysCount, market.sellsCount))
        else emptyList()
      )
    }

    // Top Traders PnL aggregation
    val topTradersCount = result.traders.size
    val topTradersNetPnlUsd = if (tradersReady) {
      result.traders.sumOf { it.realizedPnl + it.unrealizedPnl }
    } else null
    val profitableTradersCount = if (tradersReady) {
      result.traders.count { (it.realizedPnl + it.unrealizedPnl) > 0.0 }
    } else 0
    val smartMoneyTradersCount = if (tradersReady) {
      result.traders.count { it.isSmartMoney }
    } else 0

    // Composite Risk Score (0 = safest, 100 = extreme rug/concentration risk)
    val compositeRiskScore = computeCompositeRiskScore(
      result = result,
      security = security,
      insiderPct = insiderPct ?: 0.0,
      bundlerPct = bundlerPct ?: 0.0,
      liquidityUsd = liquidity
    )

    // Quantitative EV estimate combining 1m Kline momentum, order flow, Top Traders PnL, Signals & Risk drag
    val expectedEvPct = computeExpectedEvPct(
      result = result,
      klineMomentumPct = klineMomentumPct ?: features.momentumPct,
      klineVolatilityPct = klineVolatilityPct ?: features.volatilityPct,
      topTradersNetPnlUsd = topTradersNetPnlUsd ?: 0.0,
      profitableTradersCount = profitableTradersCount,
      topTradersCount = topTradersCount,
      compositeRiskScore = compositeRiskScore,
      snapshotComplete = snapshotComplete
    )

    // Evaluate all configured Analyst & GMGN gates
    val reasons = mutableListOf<String>()
    if (security == null) {
      reasons += if (!snapshotComplete) "GMGN snapshot incomplete • entry blocked"
      else "GMGN security data unavailable • entry blocked"
    } else {
      if (config.requireMintDisabled) {
        when (security.mintDisabled) {
          true -> Unit
          false -> reasons += "Mint authority active"
          null -> reasons += "Mint authority data unavailable"
        }
      }
      if (config.requireFreezeDisabled) {
        when (security.freezeDisabled) {
          true -> Unit
          false -> reasons += "Freeze authority active"
          null -> reasons += "Freeze authority data unavailable"
        }
      }
      if (security.top10HoldersPct == null) {
        reasons += "Top 10 holder data unavailable"
      } else if (security.top10HoldersPct > config.maxTop10HoldersPct) {
        reasons += "Top 10 holders ${formatPct(security.top10HoldersPct)}% > ${formatPct(config.maxTop10HoldersPct)}%"
      }
      if (security.devHoldingPct == null) {
        reasons += "Creator holding data unavailable"
      } else if (security.devHoldingPct > config.maxDevHoldingPct) {
        reasons += "Dev holding ${formatPct(security.devHoldingPct)}% > ${formatPct(config.maxDevHoldingPct)}%"
      }
      if (holdersReady) {
        if (result.sniperCount > config.maxSnipersCount) {
          reasons += "Snipers ${result.sniperCount} > max ${config.maxSnipersCount}"
        }
        val combinedInsiderBundlePct = (insiderPct ?: 0.0) + (bundlerPct ?: 0.0)
        if (combinedInsiderBundlePct > config.maxInsiderBundlePct) {
          reasons += "Insider+Bundler ${formatPct(combinedInsiderBundlePct)}% > ${formatPct(config.maxInsiderBundlePct)}%"
        }
        if (result.bundlerCount >= 5) {
          reasons += "High bundler count (${result.bundlerCount})"
        }
      }
      if (security.riskLevel.equals("Danger", true) || (security.riskScore ?: 0.0) >= 50.0) {
        reasons += "GMGN security level: Danger (risk ${String.format(Locale.US, "%.0f", compositeRiskScore)})"
      }
      if (security.riskLevel.equals("Warn", true)) {
        reasons += "GMGN security warning — manual review required"
      }
      if (security.riskLevel.equals("Unknown", true) || security.riskLevel.equals("Partial", true)) {
        reasons += "${security.source} security snapshot is partial • missing fields remain UNKNOWN"
      }
      if (config.targetPool != TargetPool.ALL) {
        val poolKnown = resolvedPool.isNotBlank() && !resolvedPool.equals("unknown", true)
        if (!poolKnown) {
          reasons += "Target pool unresolved; waiting for DEX metadata"
        } else {
          val matchesTarget = when (config.targetPool) {
            TargetPool.ALL -> true
            TargetPool.RAYDIUM -> resolvedPool.equals("Raydium", true)
            TargetPool.PUMPSWAP -> resolvedPool.equals("PumpSwap", true)
          }
          if (!matchesTarget) reasons += "Target pool mismatch: $resolvedPool != ${config.targetPool.label}"
        }
      }
      if (liquidity <= 0.0) reasons += "Liquidity data unavailable"
      if (marketCap <= 0.0) reasons += "Market cap / FDV unavailable"
      else if (marketCap > config.maxMarketCapUsd) {
        reasons += "Market cap $${formatCompact(marketCap)} > max $${formatCompact(config.maxMarketCapUsd)}"
      }
    }

    val hardFailure = reasons.any {
      it.contains("active", true) ||
        it.contains(" > ") ||
        it.contains("Danger", true) ||
        it.contains("High bundler", true) ||
        it.startsWith("Target pool mismatch")
    }

    val decision = when {
      security == null -> if (outcome.didError) AnalystDecision.SKIPPED else AnalystDecision.PENDING
      hardFailure -> AnalystDecision.REJECTED
      !snapshotComplete -> AnalystDecision.PENDING
      reasons.isEmpty() -> AnalystDecision.PASS
      else -> AnalystDecision.PENDING
    }

    val diagnostics = buildList {
      if (!snapshotComplete) add("GMGN snapshot incomplete • ${outcome.completedModules}/${outcome.totalModules} modules • entry blocked")
      outcome.endpointStatuses.filterNot { it.ok && it.hasData }.forEach { add(it.statusText) }
      if (outcome.isTimeout) add("GMGN hard deadline reached at ${outcome.elapsedMs}ms")
      if (outcome.didError) add("GMGN snapshot reported an error")
    }

    val signalAction = if (decision == AnalystDecision.PASS) "BUY" else "SKIP"

    return GmgnMappedEvaluation(
      market = market,
      security = security,
      marketFeatures = features,
      decision = decision,
      signalAction = signalAction,
      compositeRiskScore = compositeRiskScore,
      expectedEvPct = expectedEvPct,
      reasons = (reasons + diagnostics).distinct(),
      snapshotComplete = snapshotComplete,
      completedModules = outcome.completedModules,
      totalModules = outcome.totalModules,
      elapsedMs = outcome.elapsedMs,
      snapshotStatusLabel = result.snapshotStatus.name,
      completedModuleNames = result.completedModuleNames,
      klineCandleCount = klineCandles.size,
      klineMomentumPct = klineMomentumPct,
      klineVolatilityPct = klineVolatilityPct,
      topTradersCount = topTradersCount,
      topTradersNetPnlUsd = topTradersNetPnlUsd,
      profitableTradersCount = profitableTradersCount,
      smartMoneyTradersCount = smartMoneyTradersCount,
      gmgnSignalCount = result.signals.size
    )
  }

  private fun computeCompositeRiskScore(
    result: TokenAnalysisResult,
    security: AnalystSecurityData?,
    insiderPct: Double,
    bundlerPct: Double,
    liquidityUsd: Double
  ): Double {
    var score = (result.security.rugRatio.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0) * 0.50
    if (result.security.isMintable) score += 25.0
    if (result.security.isFreezable) score += 25.0
    val top10 = security?.top10HoldersPct ?: result.security.top10HolderPercent
    if (top10 > 20.0) score += ((top10 - 20.0) * 0.6).coerceAtMost(20.0)
    val devPct = security?.devHoldingPct ?: result.info.devHoldingPercent
    if (devPct > 3.0) score += ((devPct - 3.0) * 1.2).coerceAtMost(15.0)
    score += (result.sniperCount * 2.0).coerceAtMost(12.0)
    score += (result.bundlerCount * 3.0).coerceAtMost(15.0)
    score += ((insiderPct + bundlerPct) * 0.5).coerceAtMost(15.0)
    if (result.security.isLpBurned) score -= 8.0
    if (liquidityUsd in 0.01..2000.0) score += 10.0
    if (result.smartMoneyHolderCount > 0) score -= (result.smartMoneyHolderCount * 2.0).coerceAtMost(6.0)
    return score.coerceIn(0.0, 100.0)
  }

  private fun computeExpectedEvPct(
    result: TokenAnalysisResult,
    klineMomentumPct: Double,
    klineVolatilityPct: Double,
    topTradersNetPnlUsd: Double,
    profitableTradersCount: Int,
    topTradersCount: Int,
    compositeRiskScore: Double,
    snapshotComplete: Boolean
  ): Double {
    // Base fee/slippage round-trip cost on PumpPortal Lightning + DEX (~2.5%)
    var ev = -2.5
    // 1m Kline momentum contribution (clamped to avoid outlier blowups)
    if (klineMomentumPct.isFinite()) {
      ev += (klineMomentumPct * 0.25).coerceIn(-12.0, 18.0)
    }
    // Buy/sell pressure from GMGN token info
    val totalTx = result.info.buysCount + result.info.sellsCount
    if (totalTx > 0) {
      val buyRatio = result.info.buysCount.toDouble() / totalTx.toDouble()
      ev += ((buyRatio - 0.5) * 20.0).coerceIn(-8.0, 8.0)
    }
    // Top Traders PnL signal
    if (topTradersCount > 0) {
      val winShare = profitableTradersCount.toDouble() / topTradersCount.toDouble()
      ev += ((winShare - 0.45) * 12.0).coerceIn(-6.0, 8.0)
      if (topTradersNetPnlUsd > 0.0) ev += 2.5
      else if (topTradersNetPnlUsd < -1_000.0) ev -= 3.5
    }
    // Smart money & signal boost
    val smartSignals = result.signals.count { it.type == com.example.SignalType.SMART_MONEY_BUY }
    ev += (smartSignals * 1.5).coerceAtMost(6.0)
    ev += (result.smartMoneyHolderCount * 1.0).coerceAtMost(4.0)
    // Risk & volatility penalty
    ev -= (compositeRiskScore * 0.22)
    if (klineVolatilityPct.isFinite() && klineVolatilityPct > 35.0) {
      ev -= ((klineVolatilityPct - 35.0) * 0.08).coerceAtMost(6.0)
    }
    if (!snapshotComplete) ev -= 5.0
    return ev.coerceIn(-50.0, 50.0)
  }

  private fun formatPct(value: Double): String = String.format(Locale.US, "%.1f", value)

  private fun formatCompact(value: Double): String = when {
    value >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
    value >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
    else -> String.format(Locale.US, "%.0f", value)
  }
}
