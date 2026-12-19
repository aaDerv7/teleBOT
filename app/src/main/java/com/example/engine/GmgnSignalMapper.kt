package com.example.engine

import com.example.GmgnJsonAnalystParser
import com.example.SnapshotOutcome
import com.example.TokenAnalysisResult
import com.example.domain.model.AgentConfig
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
  val priceChange1mPct: Double?,
  val topTradersCount: Int,
  val topTradersNetPnlUsd: Double?,
  val profitableTradersCount: Int,
  val smartMoneyTradersCount: Int,
  val gmgnSignalCount: Int,
  val marketMomentumPct: Double? = priceChange1mPct
)

/**
 * Pure mapper converting a 2-module GMGN [SnapshotOutcome] (TokenInfo/Pool + Security,
 * with `price_change_percent1m` short-term momentum) into a unified [GmgnMappedEvaluation]
 * with BUY/SKIP decision, composite risk score, and EV score consumed by Sniper & Risk.
 */
object GmgnSignalMapper {
  const val MAX_FIRST_ENTRY_DUMP_PCT = -12.0
  const val MIN_ENTRY_TOTAL_TX = 12
  const val MIN_ENTRY_BUYS = 5
  const val MIN_ENTRY_ABS_CHANGE_1M_PCT = 1.0
  const val MIN_ENTRY_VOLUME_USD = 500.0

  fun mapOutcome(
    mint: String,
    fallbackSymbol: String,
    fallbackPool: String,
    outcome: SnapshotOutcome,
    config: AgentConfig,
    persistedTicks: List<MarketTick> = emptyList(),
    securityJson: String = "",
    infoJson: String = "",
  ): GmgnMappedEvaluation {
    val result = outcome.result
    val payloadJson = (infoJson.ifBlank { securityJson }.ifBlank { outcome.rawPayloadJson }).lowercase(Locale.US)
    val endpointReady: (String) -> Boolean = { key ->
      outcome.endpointStatuses.any { it.key.equals(key, ignoreCase = true) && it.ok && it.hasData }
    }
    val infoReady = endpointReady("info") || (result.info.price > 0.0 && result.info.liquidity > 0.0)
    val securityReady = endpointReady("security") ||
      result.security.top10DataAvailable ||
      result.security.mintAuthorityChecked ||
      result.security.freezeAuthorityChecked ||
      result.security.top10HolderPercent > 0.0 ||
      result.security.rugRatio > 0.0 ||
      result.security.devRiskStatus != "UNKNOWN" ||
      result.security.isLpBurned ||
      result.security.isMintable ||
      result.security.isFreezable

    val isEmpty200 = outcome.isEmpty200 ||
      (outcome.endpointStatuses.any { it.httpStatus == 200 && !it.hasData } && !infoReady && !securityReady) ||
      (payloadJson.isNotBlank() && GmgnJsonAnalystParser.isEmptyOrNullGmgnPayload(payloadJson))

    val snapshotComplete = !isEmpty200 &&
      outcome.totalModules >= 2 &&
      outcome.completedModules >= outcome.totalModules &&
      !outcome.isTimeout &&
      !outcome.didError
    val fastInfoSecurityReady = config.fastScalpEnabled &&
      !isEmpty200 &&
      infoReady && securityReady && !outcome.didError &&
      result.info.buysCount > result.info.sellsCount &&
      result.info.buysCount >= MIN_ENTRY_BUYS &&
      (result.info.buysCount + result.info.sellsCount) >= MIN_ENTRY_TOTAL_TX

    val secJsonLower = securityJson.lowercase(Locale.US).ifBlank { payloadJson }
    val infoJsonLower = infoJson.lowercase(Locale.US).ifBlank { payloadJson }
    fun hasAnyKey(json: String, keys: List<String>): Boolean =
      keys.any { key -> json.contains("\"" + key + "\"") }

    val price = result.info.price.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val supply = result.info.totalSupply.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val marketCap = (price * supply).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val liquidity = maxOf(
      result.info.liquidity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
      result.pool.liquidityDepthUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    )
    val resolvedSymbol = result.info.symbol.ifBlank { fallbackSymbol }
    val resolvedPool = result.pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
      ?: fallbackPool.ifBlank { "Unknown" }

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
      volume24hUsd = result.info.volume24h,
      totalSupply = supply.takeIf { it > 0.0 }
    )

    val security = if (securityReady && !isEmpty200) {
      val riskText = result.security.devRiskStatus.trim().ifBlank { "UNKNOWN" }
      val normalizedRisk = when {
        riskText.contains("DANGER", true) || riskText.contains("HIGH", true) -> "Danger"
        riskText.contains("WARN", true) || riskText.contains("MEDIUM", true) -> "Warn"
        riskText.contains("SAFE", true) || riskText.contains("LOW", true) -> "Safe"
        result.security.rugRatio >= 50.0 || result.security.isMintable || result.security.isFreezable -> "Danger"
        result.security.top10HolderPercent >= 35.0 -> "Warn"
        result.security.isLpBurned || result.security.top10HolderPercent > 0.0 -> "Safe"
        else -> "Unknown"
      }
      fun hasNonNullKey(json: String, keys: List<String>): Boolean = keys.any { key ->
        val quoted = "\"$key\""
        json.contains(quoted) && !json.contains("$quoted:null") && !json.contains("$quoted: null")
      }
      val hasMintAuthority = result.security.mintAuthorityChecked ||
        secJsonLower.isBlank() ||
        secJsonLower.contains("\"mint_authority\"") ||
        hasNonNullKey(
          secJsonLower,
          listOf(
            "is_mintable", "mintable", "can_mint",
            "renounced_mint", "mint_renounced", "is_mint_renounced", "mint_authority_renounced",
            "disable_mint", "mint_authority_disabled", "mint_disabled", "is_renounced", "renounced"
          )
        )
      val hasFreezeAuthority = result.security.freezeAuthorityChecked ||
        secJsonLower.isBlank() ||
        secJsonLower.contains("\"freeze_authority\"") ||
        hasNonNullKey(
          secJsonLower,
          listOf(
            "is_freezable", "freezable", "can_freeze",
            "renounced_freeze_account", "renounced_freeze", "freeze_renounced", "is_freeze_renounced",
            "freeze_authority_renounced", "disable_freeze", "freeze_authority_disabled", "freeze_disabled",
            "is_renounced", "renounced"
          )
        )
      val hasTop10Data = securityReady && (
        result.security.top10DataAvailable ||
          result.security.top10HolderPercent > 0.0 ||
          secJsonLower.isBlank() ||
          GmgnJsonAnalystParser.TOP10_HOLDER_KEYS.any { key ->
            val quoted = "\"$key\""
            secJsonLower.contains(quoted) &&
              !secJsonLower.contains("$quoted:null") &&
              !secJsonLower.contains("$quoted: null")
          }
        )
      val hasDevHoldingData = (
        infoJsonLower.isBlank() ||
          result.info.devAddress.isNotBlank() ||
          hasAnyKey(
            infoJsonLower,
            listOf(
              "dev_holding_percent",
              "dev_hold_ratio",
              "creator_balance_rate",
              "dev_team_hold_rate",
              "dev_percent",
              "creator_token_balance_ratio",
              "creator_token_balance",
              "creator_token_status"
            )
          )
        )
      val securitySource = "GMGN"

      AnalystSecurityData(
        name = result.info.name,
        symbol = resolvedSymbol,
        riskLevel = normalizedRisk,
        riskScore = result.security.rugRatio.takeIf { it.isFinite() && (secJsonLower.isNotBlank() || it > 0.0 || securityReady) },
        mintDisabled = if (hasMintAuthority) !result.security.isMintable else null,
        freezeDisabled = if (hasFreezeAuthority) !result.security.isFreezable else null,
        top10HoldersPct = result.security.top10HolderPercent.takeIf { hasTop10Data && it.isFinite() },
        devHoldingPct = result.info.devHoldingPercent.takeIf { hasDevHoldingData && infoReady && it.isFinite() },
        insiderPct = null,
        risks = buildList {
          if (result.security.isMintable) add("Mint authority active")
          if (result.security.isFreezable) add("Freeze authority active")
          if (result.security.rugRatio >= 50.0) add("$securitySource rug ratio elevated (${String.format(Locale.US, "%.0f", result.security.rugRatio)}%)")
          if (normalizedRisk == "Danger") add("$securitySource security risk: $riskText")
        },
        source = securitySource,
        isLpBurned = result.security.isLpBurned,
        rugRatioPct = result.security.rugRatio.takeIf { it.isFinite() }
      )
    } else null

    val priceChange1mPct = result.info.priceChange1mPct?.takeIf { it.isFinite() }

    val features = MarketIntelligenceEngine.analyzeWith1mChange(
      ticks = persistedTicks,
      currentPrice = price,
      liquidityUsd = liquidity,
      buysCount = market.buysCount,
      sellsCount = market.sellsCount,
      priceChange1mPct = priceChange1mPct
    )

    val effectiveMomentumPct = priceChange1mPct

    // Composite Risk Score (0 = safest, 100 = extreme rug/concentration risk)
    val compositeRiskScore = computeCompositeRiskScore(
      result = result,
      security = security,
      liquidityUsd = liquidity
    )

    // Quantitative EV estimate combining 1m price change, order flow, Signals & Risk drag
    val expectedEvPct = computeExpectedEvPct(
      result = result,
      change1mPct = effectiveMomentumPct ?: features.momentumPct,
      volatilityPct = features.volatilityPct,
      compositeRiskScore = compositeRiskScore,
      snapshotComplete = snapshotComplete,
      has1mChange = effectiveMomentumPct != null
    )

    // Evaluate all configured Analyst & Security gates
    val sourceLabel = "GMGN"
    val reasons = mutableListOf<String>()
    if (isEmpty200) {
      reasons += "GMGN: 200 EMPTY — data token kosong atau belum terindeks"
    } else if (security == null) {
      reasons += if (!snapshotComplete) "$sourceLabel snapshot incomplete • entry blocked"
      else "$sourceLabel security data unavailable • entry blocked"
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
      if (security.top10HoldersPct != null && security.top10HoldersPct > config.maxTop10HoldersPct) {
        reasons += "Top 10 holders ${formatPct(security.top10HoldersPct)}% > ${formatPct(config.maxTop10HoldersPct)}%"
      }
      if (security.devHoldingPct == null) {
        reasons += "Creator holding data unavailable"
      } else if (security.devHoldingPct > config.maxDevHoldingPct) {
        reasons += "Dev holding ${formatPct(security.devHoldingPct)}% > ${formatPct(config.maxDevHoldingPct)}%"
      }
      if (security.riskLevel.equals("Danger", true) || (security.riskScore ?: 0.0) >= 50.0) {
        reasons += "${security.source} security level: Danger (risk ${String.format(Locale.US, "%.0f", compositeRiskScore)})"
      }
      val warnWithNonPositiveEv = security.riskLevel.equals("Warn", true) &&
        (expectedEvPct <= 0.0 || (security.riskScore ?: 0.0) >= 50.0)
      if (warnWithNonPositiveEv) {
        reasons += "${security.source} security warning with EV ${formatPct(expectedEvPct)}% — manual review required"
      }
      if (security.riskLevel.equals("Unknown", true) || security.riskLevel.equals("Partial", true)) {
        reasons += "${security.source} security snapshot is partial • missing fields remain UNKNOWN"
      }
      if (!config.matchesAllowedPool(resolvedPool)) {
        reasons += "Pool $resolvedPool excluded by filter (${config.allowedPoolsSummary()})"
      }
      if (liquidity <= 0.0) {
        reasons += "Liquidity data unavailable"
      }
      if (marketCap <= 0.0) reasons += "Market cap / FDV unavailable"
      else if (marketCap > config.maxMarketCapUsd) {
        reasons += "Market cap $${formatCompact(marketCap)} > max $${formatCompact(config.maxMarketCapUsd)}"
      }
      if (effectiveMomentumPct != null && effectiveMomentumPct <= MAX_FIRST_ENTRY_DUMP_PCT) {
        reasons += "1m change ${formatPct(effectiveMomentumPct)}% <= ${formatPct(MAX_FIRST_ENTRY_DUMP_PCT)}% (active dump)"
      }
      val totalOrderCount = market.buysCount + market.sellsCount
      if (totalOrderCount < MIN_ENTRY_TOTAL_TX) {
        reasons += "Low tx activity ($totalOrderCount tx < min $MIN_ENTRY_TOTAL_TX)"
      }
      if (market.buysCount < MIN_ENTRY_BUYS) {
        reasons += "Low buy activity (${market.buysCount} buys < min $MIN_ENTRY_BUYS)"
      }
      val hasActiveMove = (effectiveMomentumPct != null && kotlin.math.abs(effectiveMomentumPct) >= MIN_ENTRY_ABS_CHANGE_1M_PCT) ||
        (features.volatilityPct.isFinite() && features.volatilityPct >= MIN_ENTRY_ABS_CHANGE_1M_PCT)
      val hasActiveVolume = market.volume24hUsd.isFinite() && market.volume24hUsd >= MIN_ENTRY_VOLUME_USD
      if (!hasActiveMove && !hasActiveVolume) {
        reasons += "Flat tape (vol $${formatCompact(market.volume24hUsd)} < $${formatCompact(MIN_ENTRY_VOLUME_USD)} & move < ${formatPct(MIN_ENTRY_ABS_CHANGE_1M_PCT)}%)"
      }
      if (totalOrderCount >= 20 &&
        market.buysCount * 2 < market.sellsCount &&
        (effectiveMomentumPct ?: 0.0) <= 0.0
      ) {
        reasons += "Sell pressure dominates (${market.buysCount} buys vs ${market.sellsCount} sells)"
      }
      if ((snapshotComplete || fastInfoSecurityReady) && expectedEvPct < 0.0) {
        reasons += "Negative $sourceLabel expected EV (${formatPct(expectedEvPct)}%)"
      }
    }

    val hardFailure = reasons.any {
      it.contains("active", true) ||
        it.contains("excluded by", true) ||
        it.contains(" > ") ||
        it.contains(" < ") ||
        it.contains(" <= ") ||
        it.contains("Danger", true) ||
        it.contains("High bundler", true) ||
        it.contains("Sell pressure", true) ||
        it.contains("Negative ", true)
    }

    val decision = when {
      isEmpty200 -> AnalystDecision.SKIPPED
      security == null -> if (outcome.didError) AnalystDecision.SKIPPED else AnalystDecision.PENDING
      hardFailure -> AnalystDecision.REJECTED
      !snapshotComplete && !fastInfoSecurityReady -> AnalystDecision.PENDING
      reasons.isEmpty() -> AnalystDecision.PASS
      else -> AnalystDecision.PENDING
    }

    val diagnostics = buildList {
      if (!snapshotComplete && !isEmpty200) {
        add(
          if (fastInfoSecurityReady && reasons.isEmpty()) "Fast Scalp entry qualified on Info + Security (${outcome.completedModules}/${outcome.totalModules} modules)"
          else "$sourceLabel snapshot incomplete • ${outcome.completedModules}/${outcome.totalModules} modules • entry blocked"
        )
      }
      if (security != null && security.top10HoldersPct == null && !isEmpty200) {
        add("$sourceLabel Top 10 holder belum terindeks (dilewati)")
      }
      outcome.endpointStatuses.filterNot { it.ok && it.hasData }.forEach { add(it.statusText) }
      if (outcome.isTimeout) add("$sourceLabel hard deadline reached at ${outcome.elapsedMs}ms")
      if (outcome.didError && !isEmpty200) add("$sourceLabel snapshot reported an error")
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
      snapshotStatusLabel = if (isEmpty200) "200_EMPTY" else result.snapshotStatus.name,
      completedModuleNames = result.completedModuleNames,
      priceChange1mPct = priceChange1mPct,
      topTradersCount = 0,
      topTradersNetPnlUsd = null,
      profitableTradersCount = 0,
      smartMoneyTradersCount = 0,
      gmgnSignalCount = result.signals.size,
      marketMomentumPct = effectiveMomentumPct
    )
  }

  private fun computeCompositeRiskScore(
    result: TokenAnalysisResult,
    security: AnalystSecurityData?,
    liquidityUsd: Double
  ): Double {
    var score = (result.security.rugRatio.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0) * 0.50
    if (result.security.isMintable) score += 25.0
    if (result.security.isFreezable) score += 25.0
    val top10 = security?.top10HoldersPct ?: result.security.top10HolderPercent
    if (top10 > 20.0) score += ((top10 - 20.0) * 0.6).coerceAtMost(20.0)
    val devPct = security?.devHoldingPct ?: result.info.devHoldingPercent
    if (devPct > 3.0) score += ((devPct - 3.0) * 1.2).coerceAtMost(15.0)
    if (result.security.isLpBurned) score -= 8.0
    if (liquidityUsd in 0.01..2000.0) score += 10.0
    else if (liquidityUsd in 2000.01..5000.0) score += 5.0
    return score.coerceIn(0.0, 100.0)
  }

  private fun computeExpectedEvPct(
    result: TokenAnalysisResult,
    change1mPct: Double,
    volatilityPct: Double,
    compositeRiskScore: Double,
    snapshotComplete: Boolean,
    has1mChange: Boolean
  ): Double {
    // Base fee/slippage round-trip cost on PumpPortal Lightning + DEX (~2.5%)
    var ev = -2.5
    // 1m price change contribution (clamped to avoid outlier blowups)
    if (change1mPct.isFinite()) {
      ev += (change1mPct * 0.25).coerceIn(-12.0, 18.0)
    }
    // Buy/sell pressure from GMGN token info
    val totalTx = result.info.buysCount + result.info.sellsCount
    if (totalTx > 0) {
      val buyRatio = result.info.buysCount.toDouble() / totalTx.toDouble()
      ev += ((buyRatio - 0.5) * 20.0).coerceIn(-8.0, 8.0)
    }
    // Smart money & signal boost
    val smartSignals = result.signals.count { it.type == com.example.SignalType.SMART_MONEY_BUY }
    ev += (smartSignals * 1.5).coerceAtMost(6.0)
    // Risk & volatility penalty
    ev -= (compositeRiskScore * 0.22)
    if (volatilityPct.isFinite() && volatilityPct > 35.0) {
      ev -= ((volatilityPct - 35.0) * 0.08).coerceAtMost(6.0)
    }
    if (!snapshotComplete && !has1mChange) ev -= 1.0
    else if (!snapshotComplete) ev -= 5.0
    return ev.coerceIn(-50.0, 50.0)
  }

  private fun formatPct(value: Double): String = String.format(Locale.US, "%.1f", value)

  private fun formatCompact(value: Double): String = when {
    value >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
    value >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
    else -> String.format(Locale.US, "%.0f", value)
  }
}
