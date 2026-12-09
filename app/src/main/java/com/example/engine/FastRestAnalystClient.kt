package com.example.engine

import com.example.EndpointFetchStatus
import com.example.SnapshotOutcome
import com.example.SnapshotStatus
import com.example.TokenAnalysisResult
import com.example.TokenInfo
import com.example.TokenPool
import com.example.TokenSecurity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/**
 * Zero-WebView, zero-Kline REST Analyst combining two parallel calls:
 * 1) DexScreener (`/tokens/v1/solana/{mint}` — 300/min free, ~5 RPS) for price, liquidity, MC, DEX pool, m5 buys/sells & 5m momentum
 * 2) RugCheck (`/v1/tokens/{mint}/report` — optional `X-API-KEY` for 3 RPS) for Mint/Freeze authority, Top-10 holders, Dev balance, LP lock & risk score
 *
 * Produces a 2-module [SnapshotOutcome] (`TokenInfo & Pool` + `Security`) consumed directly by [GmgnSignalMapper],
 * keeping discovery and Risk lanes independent while reserving GMGN WebView exclusively for PumpPortal migrations.
 */
class FastRestAnalystClient(
  private val rugCheckApiKeyProvider: () -> String? = { null }
) {
  companion object {
    private const val DEXSCREENER_TOKEN_URL = "https://api.dexscreener.com/tokens/v1/solana/"
    private const val RUGCHECK_REPORT_URL = "https://api.rugcheck.xyz/v1/tokens/"
    // Keep ~10% headroom under 3 RPS (333ms) and 5 RPS (200ms) so parallel bursts don't hit 429 cooldowns.
    const val RUGCHECK_KEYED_MIN_INTERVAL_MS = 360L
    const val RUGCHECK_PUBLIC_MIN_INTERVAL_MS = 850L
    const val DEXSCREENER_MIN_INTERVAL_MS = 220L
    private const val DEFAULT_429_COOLDOWN_MS = 10_000L

    data class DexMarketParsed(
      val info: TokenInfo,
      val pool: TokenPool,
      val marketCapUsd: Double,
      val change5mPct: Double
    )

    data class RugCheckParsed(
      val security: TokenSecurity,
      val totalSupply: Double,
      val devAddress: String,
      val devHoldingPercent: Double,
      val hasSecurityFields: Boolean,
      val priceUsd: Double = 0.0,
      val totalMarketLiquidityUsd: Double = 0.0
    )

    fun parseDexScreenerTokenSnapshot(rawJson: String, mint: String): DexMarketParsed? {
      val trimmed = rawJson.trim()
      if (trimmed.isEmpty()) return null
      val pairsArray = try {
        when {
          trimmed.startsWith("[") -> JSONArray(trimmed)
          trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("pairs") ?: return null
          else -> return null
        }
      } catch (_: Exception) {
        return null
      }

      var bestPair: JSONObject? = null
      var bestLiquidity = -1.0
      for (i in 0 until pairsArray.length()) {
        val pair = pairsArray.optJSONObject(i) ?: continue
        if (!pair.optString("chainId").equals("solana", ignoreCase = true)) continue
        val baseAddr = pair.optJSONObject("baseToken")?.optString("address").orEmpty().trim()
        if (!baseAddr.equals(mint, ignoreCase = true)) continue
        val liq = pair.optJSONObject("liquidity")?.optDouble("usd", 0.0)?.takeIf { it.isFinite() } ?: 0.0
        val dexId = pair.optString("dexId").lowercase(Locale.US)
        val priorityBoost = if (dexId.contains("pump") || dexId.contains("raydium")) 1.05 else 1.0
        if (liq * priorityBoost > bestLiquidity) {
          bestLiquidity = liq * priorityBoost
          bestPair = pair
        }
      }
      val pair = bestPair ?: return null
      val baseToken = pair.optJSONObject("baseToken") ?: return null

      val price = pair.optString("priceUsd").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        ?: pair.optDouble("priceUsd", 0.0).takeIf { it.isFinite() && it > 0.0 }
        ?: 0.0
      val liquidityUsd = pair.optJSONObject("liquidity")?.optDouble("usd", 0.0)
        ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
      val marketCapUsd = pair.optDouble("marketCap", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        ?: pair.optDouble("fdv", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        ?: 0.0
      val estimatedSupply = if (price > 0.0 && marketCapUsd > 0.0) marketCapUsd / price else 0.0

      val txnsObj = pair.optJSONObject("txns")
      val m5Txns = txnsObj?.optJSONObject("m5")
      val h1Txns = txnsObj?.optJSONObject("h1")
      val m5Buys = m5Txns?.optInt("buys", 0)?.coerceAtLeast(0) ?: 0
      val m5Sells = m5Txns?.optInt("sells", 0)?.coerceAtLeast(0) ?: 0
      val h1Buys = h1Txns?.optInt("buys", 0)?.coerceAtLeast(0) ?: 0
      val h1Sells = h1Txns?.optInt("sells", 0)?.coerceAtLeast(0) ?: 0
      // Prefer active 5m order flow; fall back to 1h if 5m window has low sample count.
      val buys = if (m5Buys + m5Sells >= 5) m5Buys else h1Buys
      val sells = if (m5Buys + m5Sells >= 5) m5Sells else h1Sells

      val vol24h = pair.optJSONObject("volume")?.optDouble("h24", 0.0)?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
      val change5m = pair.optJSONObject("priceChange")?.optDouble("m5", 0.0)?.takeIf { it.isFinite() } ?: 0.0

      val rawDex = pair.optString("dexId").trim()
      val rawLower = rawDex.lowercase(Locale.US)
      val normalizedDex = when {
        rawLower.contains("raydium") -> "Raydium"
        rawLower.contains("pumpswap") || rawLower.contains("pump_swap") || rawLower.contains("pump-amm") -> "PumpSwap"
        rawLower.contains("pump") -> "Pump.fun"
        rawDex.isNotBlank() -> rawDex
        else -> "PumpSwap"
      }
      val poolAddress = pair.optString("pairAddress").trim()

      return DexMarketParsed(
        info = TokenInfo(
          symbol = baseToken.optString("symbol").trim().uppercase(Locale.US),
          name = baseToken.optString("name").trim(),
          price = price,
          liquidity = liquidityUsd,
          totalSupply = estimatedSupply,
          volume24h = vol24h,
          buysCount = buys,
          sellsCount = sells,
          priceChange5mPct = change5m
        ),
        pool = TokenPool(
          poolAddress = poolAddress,
          dexName = normalizedDex,
          liquidityDepthUsd = liquidityUsd
        ),
        marketCapUsd = marketCapUsd,
        change5mPct = change5m
      )
    }

    fun parseRugCheckReport(rawJson: String, excludePoolAddress: String? = null): RugCheckParsed? {
      val trimmed = rawJson.trim()
      if (!trimmed.startsWith("{")) return null
      return try {
        val root = JSONObject(trimmed)
        val tokenObj = root.optJSONObject("token")

        val hasMintField = root.has("mintAuthority") || (tokenObj?.has("mintAuthority") == true)
        val hasFreezeField = root.has("freezeAuthority") || (tokenObj?.has("freezeAuthority") == true)
        val topHoldersArr = root.optJSONArray("topHolders")

        val mintAuthority = optNonNullString(root, "mintAuthority") ?: optNonNullString(tokenObj, "mintAuthority")
        val freezeAuthority = optNonNullString(root, "freezeAuthority") ?: optNonNullString(tokenObj, "freezeAuthority")
        val isMintable = mintAuthority != null
        val isFreezable = freezeAuthority != null

        val decimals = tokenObj?.optInt("decimals", 6)?.coerceIn(0, 18) ?: 6
        val rawSupply = tokenObj?.optDouble("supply", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val uiSupply = if (rawSupply > 0.0) rawSupply / 10.0.pow(decimals.toDouble()) else 0.0

        val creator = optNonNullString(root, "creator").orEmpty()
        val creatorBalanceRaw = root.optDouble("creatorBalance", Double.NaN).takeIf { it.isFinite() && it >= 0.0 }
        val devHoldingPct = when {
          creatorBalanceRaw != null && rawSupply > 0.0 -> ((creatorBalanceRaw / rawSupply) * 100.0).coerceIn(0.0, 100.0)
          creatorBalanceRaw == 0.0 -> 0.0
          else -> 0.0
        }

        // Sum top-10 holder percentages excluding explicit pool address if present.
        var top10Pct = 0.0
        var counted = 0
        if (topHoldersArr != null) {
          for (i in 0 until topHoldersArr.length()) {
            if (counted >= 10) break
            val h = topHoldersArr.optJSONObject(i) ?: continue
            val addr = h.optString("address").trim()
            if (!excludePoolAddress.isNullOrBlank() && addr.equals(excludePoolAddress, ignoreCase = true)) continue
            val pct = h.optDouble("pct", Double.NaN).takeIf { it.isFinite() && it >= 0.0 } ?: continue
            top10Pct += pct
            counted++
          }
        }
        top10Pct = top10Pct.coerceIn(0.0, 100.0)

        var maxLpLockedPct = root.optDouble("lpLockedPct", Double.NaN).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val marketsArr = root.optJSONArray("markets")
        if (marketsArr != null) {
          for (i in 0 until marketsArr.length()) {
            val lpObj = marketsArr.optJSONObject(i)?.optJSONObject("lp") ?: continue
            val locked = lpObj.optDouble("lpLockedPct", Double.NaN).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            if (locked > maxLpLockedPct) maxLpLockedPct = locked
          }
        }
        val isLpBurned = maxLpLockedPct >= 80.0

        var hasDangerRisk = false
        var hasWarnRisk = false
        val risksArr = root.optJSONArray("risks")
        if (risksArr != null) {
          for (i in 0 until risksArr.length()) {
            val riskObj = risksArr.optJSONObject(i) ?: continue
            val level = riskObj.optString("level").trim().lowercase(Locale.US)
            if (level == "danger" || level == "critical" || level == "high") hasDangerRisk = true
            else if (level == "warn" || level == "warning" || level == "medium") hasWarnRisk = true
          }
        }

        val normalizedScore = root.optDouble("score_normalised", Double.NaN)
          .takeIf { it.isFinite() && it >= 0.0 }
          ?.coerceIn(0.0, 100.0)
          ?: root.optDouble("score", Double.NaN)
            .takeIf { it.isFinite() && it >= 0.0 }
            ?.let { (it / 40.0).coerceIn(0.0, 100.0) }
          ?: 0.0

        val rugRatio = if (hasDangerRisk) maxOf(normalizedScore, 60.0) else normalizedScore
        val devRiskStatus = when {
          isMintable || isFreezable || hasDangerRisk || rugRatio >= 50.0 -> "DANGER"
          hasWarnRisk || rugRatio >= 20.0 || top10Pct >= 35.0 -> "WARN"
          hasMintField && hasFreezeField && topHoldersArr != null -> "SAFE"
          else -> "UNKNOWN"
        }

        val rugPriceUsd = root.optDouble("price", Double.NaN).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val rugTotalLiqUsd = root.optDouble("totalMarketLiquidity", Double.NaN).takeIf { it.isFinite() && it > 0.0 } ?: 0.0

        RugCheckParsed(
          security = TokenSecurity(
            rugRatio = rugRatio,
            top10HolderPercent = top10Pct,
            devRiskStatus = devRiskStatus,
            isMintable = isMintable,
            isFreezable = isFreezable,
            isLpBurned = isLpBurned
          ),
          totalSupply = uiSupply,
          devAddress = creator,
          devHoldingPercent = devHoldingPct,
          hasSecurityFields = hasMintField && hasFreezeField && topHoldersArr != null,
          priceUsd = rugPriceUsd,
          totalMarketLiquidityUsd = rugTotalLiqUsd
        )
      } catch (_: Exception) {
        null
      }
    }

    private fun optNonNullString(obj: JSONObject?, key: String): String? {
      if (obj == null || !obj.has(key) || obj.isNull(key)) return null
      val value = obj.optString(key).trim()
      return value.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(6, TimeUnit.SECONDS)
    .build()

  private data class CachedRugEntry(val outcome: HttpOutcome, val cachedAtMs: Long)

  private val dexPaceMutex = Mutex()
  private val rugPaceMutex = Mutex()
  private val cacheMutex = Mutex()
  private val inFlightMutex = Mutex()
  private val inFlightAnalyses = HashMap<String, CompletableDeferred<SnapshotOutcome>>()
  private val rugCache = object : LinkedHashMap<String, CachedRugEntry>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRugEntry>?): Boolean = size > 200
  }
  @Volatile private var lastDexRequestAtMs = 0L
  @Volatile private var dexCooldownUntilMs = 0L
  @Volatile private var lastRugRequestAtMs = 0L
  @Volatile private var rugCooldownUntilMs = 0L

  fun currentRugCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (rugCooldownUntilMs - nowMs).coerceAtLeast(0L)

  private suspend fun paceDexScreener(): Boolean = dexPaceMutex.withLock {
    val now = System.currentTimeMillis()
    if (now < dexCooldownUntilMs) return false
    val waitMs = ((lastDexRequestAtMs + DEXSCREENER_MIN_INTERVAL_MS) - now).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    val afterDelay = System.currentTimeMillis()
    if (afterDelay < dexCooldownUntilMs) return false
    lastDexRequestAtMs = afterDelay
    true
  }

  private suspend fun paceRugCheck(hasApiKey: Boolean): Boolean = rugPaceMutex.withLock {
    val now = System.currentTimeMillis()
    if (now < rugCooldownUntilMs) return false
    val minInterval = if (hasApiKey) RUGCHECK_KEYED_MIN_INTERVAL_MS else RUGCHECK_PUBLIC_MIN_INTERVAL_MS
    val waitMs = ((lastRugRequestAtMs + minInterval) - now).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    val afterDelay = System.currentTimeMillis()
    if (afterDelay < rugCooldownUntilMs) return false
    lastRugRequestAtMs = afterDelay
    true
  }

  private suspend fun fetchDexScreenerWithPacing(cleanMint: String): HttpOutcome {
    if (!paceDexScreener()) return HttpOutcome(httpCode = 429)
    val resp = fetchGet("$DEXSCREENER_TOKEN_URL$cleanMint")
    if (resp.httpCode == 429) {
      dexCooldownUntilMs = maxOf(dexCooldownUntilMs, System.currentTimeMillis() + resp.cooldownMs)
    }
    return resp
  }

  private suspend fun fetchRugCheckWithPacing(cleanMint: String, rugApiKey: String?): HttpOutcome {
    val now = System.currentTimeMillis()
    val cached = cacheMutex.withLock {
      val entry = rugCache[cleanMint]
      if (entry != null && (now - entry.cachedAtMs) <= 60_000L) entry.outcome else null
    }
    if (cached != null) return cached
    if (!paceRugCheck(hasApiKey = rugApiKey != null)) return HttpOutcome(httpCode = 429)
    val headers = if (rugApiKey != null) mapOf("X-API-KEY" to rugApiKey) else emptyMap()
    val resp = fetchGet("$RUGCHECK_REPORT_URL$cleanMint/report", headers)
    if (resp.httpCode == 429) {
      rugCooldownUntilMs = maxOf(rugCooldownUntilMs, System.currentTimeMillis() + resp.cooldownMs)
    } else if (resp.httpCode in 200..299 && !resp.body.isNullOrBlank()) {
      cacheMutex.withLock {
        rugCache[cleanMint] = CachedRugEntry(resp, System.currentTimeMillis())
      }
    }
    return resp
  }

  suspend fun analyzeToken(
    mint: String,
    fallbackSymbol: String = "",
    fallbackPool: String = "PumpSwap",
    poolAddressHint: String? = null,
    fallbackPriceUsd: Double = 0.0,
    fallbackLiquidityUsd: Double = 0.0,
    fallbackMarketCapUsd: Double = 0.0,
    fallbackBuysCount: Int = 0,
    fallbackSellsCount: Int = 0,
    fallbackPriceChange5mPct: Double = 0.0,
    fallbackVolumeUsd: Double = 0.0
  ): SnapshotOutcome = withContext(Dispatchers.IO) {
    val cleanMint = mint.trim()
    var isOwner = false
    val deferred = inFlightMutex.withLock {
      inFlightAnalyses[cleanMint] ?: CompletableDeferred<SnapshotOutcome>().also { created ->
        inFlightAnalyses[cleanMint] = created
        isOwner = true
      }
    }
    if (!isOwner) return@withContext deferred.await()
    try {
      val startMs = System.currentTimeMillis()
      val rugApiKey = rugCheckApiKeyProvider()?.trim()?.takeIf { it.isNotBlank() }
      val cleanPoolHint = poolAddressHint?.trim()?.takeIf { it.isNotBlank() }

      val hasScoutMarketBaseline = fallbackLiquidityUsd.isFinite() && fallbackLiquidityUsd > 0.0 &&
        fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0

    // Primary lane: RugCheck security + supply report.
    // DexScreener is skipped when Scout (GeckoTerminal/DexScreener feed) already supplied
    // liquidity + MC, and checked FIRST when baseline is missing so we don't burn scarce
    // 3 RPS RugCheck quota on unindexed or non-viable pairs.
    var dexOutcome = HttpOutcome()
    val rugOutcome: HttpOutcome

    if (hasScoutMarketBaseline) {
      rugOutcome = fetchRugCheckWithPacing(cleanMint, rugApiKey)
    } else {
      dexOutcome = fetchDexScreenerWithPacing(cleanMint)
      val earlyDexParsed = dexOutcome.body?.let { parseDexScreenerTokenSnapshot(it, cleanMint) }
      val hasDexMarket = earlyDexParsed != null && earlyDexParsed.info.price > 0.0 && earlyDexParsed.info.liquidity > 0.0
      rugOutcome = if (hasDexMarket) {
        fetchRugCheckWithPacing(cleanMint, rugApiKey)
      } else {
        HttpOutcome(httpCode = if (dexOutcome.httpCode == 429) 429 else 0)
      }
    }

    var dexParsed = dexOutcome.body?.let { parseDexScreenerTokenSnapshot(it, cleanMint) }
    val resolvedPoolAddress = dexParsed?.pool?.poolAddress?.takeIf { it.isNotBlank() } ?: cleanPoolHint
    val rugParsed = rugOutcome.body?.let { parseRugCheckReport(it, resolvedPoolAddress) }

    val preliminarySupply = rugParsed?.totalSupply?.takeIf { it > 0.0 }
      ?: dexParsed?.info?.totalSupply?.takeIf { it > 0.0 }
      ?: if (fallbackPriceUsd.isFinite() && fallbackPriceUsd > 0.0 && fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0) {
        fallbackMarketCapUsd / fallbackPriceUsd
      } else {
        0.0
      }
    val preliminaryPrice = when {
      dexParsed != null && dexParsed.info.price > 0.0 -> dexParsed.info.price
      fallbackPriceUsd.isFinite() && fallbackPriceUsd > 0.0 -> fallbackPriceUsd
      rugParsed != null && rugParsed.priceUsd > 0.0 -> rugParsed.priceUsd
      preliminarySupply > 0.0 && fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0 ->
        fallbackMarketCapUsd / preliminarySupply
      else -> 0.0
    }
    val preliminaryLiq = dexParsed?.info?.liquidity?.takeIf { it > 0.0 }
      ?: fallbackLiquidityUsd.takeIf { it.isFinite() && it > 0.0 }
      ?: rugParsed?.totalMarketLiquidityUsd?.takeIf { it > 0.0 }
      ?: 0.0

    if (hasScoutMarketBaseline && (preliminarySupply <= 0.0 || preliminaryPrice <= 0.0 || preliminaryLiq <= 0.0)) {
      dexOutcome = fetchDexScreenerWithPacing(cleanMint)
      dexParsed = dexOutcome.body?.let { parseDexScreenerTokenSnapshot(it, cleanMint) }
    }

    val resolvedSupply = rugParsed?.totalSupply?.takeIf { it > 0.0 }
      ?: dexParsed?.info?.totalSupply?.takeIf { it > 0.0 }
      ?: if (fallbackPriceUsd.isFinite() && fallbackPriceUsd > 0.0 && fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0) {
        fallbackMarketCapUsd / fallbackPriceUsd
      } else {
        0.0
      }
    val resolvedFallbackLiq = fallbackLiquidityUsd.takeIf { it.isFinite() && it > 0.0 }
      ?: rugParsed?.totalMarketLiquidityUsd?.takeIf { it > 0.0 }
      ?: 0.0
    val resolvedFallbackPrice = when {
      fallbackPriceUsd.isFinite() && fallbackPriceUsd > 0.0 -> fallbackPriceUsd
      rugParsed != null && rugParsed.priceUsd > 0.0 -> rugParsed.priceUsd
      resolvedSupply > 0.0 && fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0 ->
        fallbackMarketCapUsd / resolvedSupply
      else -> 0.0
    }
    val baseInfo = dexParsed?.info ?: TokenInfo(
      symbol = fallbackSymbol,
      price = resolvedFallbackPrice,
      liquidity = resolvedFallbackLiq,
      totalSupply = resolvedSupply,
      volume24h = fallbackVolumeUsd.coerceAtLeast(0.0),
      buysCount = fallbackBuysCount.coerceAtLeast(0),
      sellsCount = fallbackSellsCount.coerceAtLeast(0),
      priceChange5mPct = fallbackPriceChange5mPct.takeIf { it.isFinite() } ?: 0.0
    )
    val mergedInfo = baseInfo.copy(
      symbol = baseInfo.symbol.ifBlank { fallbackSymbol },
      totalSupply = resolvedSupply,
      devAddress = rugParsed?.devAddress ?: "",
      devHoldingPercent = rugParsed?.devHoldingPercent ?: 0.0
    )
    val mergedPool = dexParsed?.pool ?: TokenPool(
      poolAddress = resolvedPoolAddress.orEmpty(),
      dexName = fallbackPool,
      liquidityDepthUsd = resolvedFallbackLiq
    )
    val mergedSecurity = rugParsed?.security ?: TokenSecurity()

    val infoReady = mergedInfo.price > 0.0 && mergedInfo.liquidity > 0.0 && resolvedSupply > 0.0
    val securityReady = rugParsed?.hasSecurityFields == true
    val usedScoutMarket = dexParsed == null && infoReady

    val completedNames = linkedSetOf<String>().apply {
      if (infoReady) add("TokenInfo & Pool")
      if (securityReady) add("Security")
    }
    val statuses = listOf(
      EndpointFetchStatus(
        key = "info",
        label = "TokenInfo & Pool",
        url = if (usedScoutMarket) "scout://market-cache/$cleanMint" else "$DEXSCREENER_TOKEN_URL$cleanMint",
        httpStatus = if (usedScoutMarket) 200 else dexOutcome.httpCode,
        ok = (usedScoutMarket || dexOutcome.httpCode in 200..299) && infoReady,
        hasData = infoReady,
        contractAddress = cleanMint
      ),
      EndpointFetchStatus(
        key = "security",
        label = "Security",
        url = "$RUGCHECK_REPORT_URL$cleanMint/report",
        httpStatus = rugOutcome.httpCode,
        ok = rugOutcome.httpCode in 200..299 && securityReady,
        hasData = securityReady,
        contractAddress = cleanMint
      )
    )

    val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
    val finalStatus = if (completedNames.size >= 2) SnapshotStatus.DONE else SnapshotStatus.TIMEOUT_PARTIAL
    val result = TokenAnalysisResult(
      contractAddress = cleanMint,
      info = mergedInfo,
      pool = mergedPool,
      security = mergedSecurity,
      isAnalyzing = false,
      lastUpdatedAt = System.currentTimeMillis(),
      analysisSource = "FAST_REST",
      snapshotStatus = finalStatus,
      snapshotCompletedModules = completedNames.size,
      snapshotTotalModules = 2,
      snapshotElapsedMs = elapsedMs,
      completedModuleNames = completedNames,
      endpointStatuses = statuses
    )

      val outcome = SnapshotOutcome(
        mint = cleanMint,
        result = result,
        isTimeout = false,
        didError = false,
        elapsedMs = elapsedMs,
        completedModules = completedNames.size,
        totalModules = 2,
        endpointStatuses = statuses
      )
      deferred.complete(outcome)
      outcome
    } catch (t: Throwable) {
      deferred.completeExceptionally(t)
      throw t
    } finally {
      inFlightMutex.withLock {
        if (inFlightAnalyses[cleanMint] === deferred) {
          inFlightAnalyses.remove(cleanMint)
        }
      }
    }
  }

  private data class HttpOutcome(
    val body: String? = null,
    val httpCode: Int = 0,
    val cooldownMs: Long = 0L
  )

  private fun fetchGet(url: String, extraHeaders: Map<String, String> = emptyMap()): HttpOutcome = try {
    val builder = Request.Builder()
      .url(url)
      .header("Accept", "application/json")
      .header("User-Agent", "SolBot/1.14")
    extraHeaders.forEach { (k, v) -> builder.header(k, v) }
    http.newCall(builder.build()).execute().use { resp ->
      val code = resp.code
      if (code == 429) {
        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
        val cooldown = retrySec?.times(1_000L)?.coerceIn(3_000L, 60_000L) ?: DEFAULT_429_COOLDOWN_MS
        HttpOutcome(httpCode = code, cooldownMs = cooldown)
      } else if (resp.isSuccessful) {
        HttpOutcome(body = resp.body?.string(), httpCode = code)
      } else {
        HttpOutcome(httpCode = code)
      }
    }
  } catch (_: Exception) {
    HttpOutcome()
  }
}
