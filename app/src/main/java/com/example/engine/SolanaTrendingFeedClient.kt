package com.example.engine

import com.example.domain.model.TargetPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GmgnDiscoveredCandidate(
  val signal: NewPairSignal,
  val score: Double,
  val change1mPct: Double,
  val volumeUsd: Double,
  val swapsCount: Int
)

data class TrendingFeedFetchResult(
  val candidates: List<GmgnDiscoveredCandidate> = emptyList(),
  val rateLimitedSources: List<String> = emptyList()
)

/**
 * High-speed public Solana discovery feed combining DexScreener (boosts, latest profiles,
 * community takeovers + live pair stats) and GeckoTerminal Solana trending pools.
 *
 * Strictly zero calls to `api.jup.ag` so the user's Jupiter Price V3 API key stays 100%
 * dedicated to RISK's 1,000ms (1 RPS) open-position monitoring loop without shared-IP contention.
 */
class SolanaTrendingFeedClient {
  companion object {
    private const val DEXSCREENER_BOOSTS_LATEST = "https://api.dexscreener.com/token-boosts/latest/v1"
    private const val DEXSCREENER_BOOSTS_TOP = "https://api.dexscreener.com/token-boosts/top/v1"
    private const val DEXSCREENER_PROFILES_LATEST = "https://api.dexscreener.com/token-profiles/latest/v1"
    private const val DEXSCREENER_CTO_LATEST = "https://api.dexscreener.com/community-takeovers/latest/v1"
    private const val DEXSCREENER_TOKENS_SOL = "https://api.dexscreener.com/tokens/v1/solana/"

    private const val GECKOTERMINAL_TRENDING_SOL = "https://api.geckoterminal.com/api/v2/networks/solana/trending_pools?page=1"
    private const val GECKOTERMINAL_NEW_POOLS_SOL = "https://api.geckoterminal.com/api/v2/networks/solana/new_pools?page=1"

    const val DEXSCREENER_MIN_INTERVAL_MS = 2_200L
    const val GECKOTERMINAL_MIN_INTERVAL_MS = 12_000L
    private const val DEFAULT_429_COOLDOWN_MS = 20_000L
    private val GECKO_BACKOFF_STEPS_MS = longArrayOf(20_000L, 40_000L, 80_000L, 120_000L)

    private val BASE58_MINT_REGEX = Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$")
    private val IGNORED_MINTS = setOf(
      "So11111111111111111111111111111111111111112",
      "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
      "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
    )

    fun parseDexScreenerBoostMints(rawJson: String, limit: Int = 30): List<String> {
      val trimmed = rawJson.trim()
      if (!trimmed.startsWith("[")) return emptyList()
      return try {
        val arr = JSONArray(trimmed)
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          if (!obj.optString("chainId").equals("solana", ignoreCase = true)) continue
          val mint = obj.optString("tokenAddress").trim()
          if (BASE58_MINT_REGEX.matches(mint) && mint !in IGNORED_MINTS) {
            out.add(mint)
            if (out.size >= limit) break
          }
        }
        out.toList()
      } catch (_: Exception) {
        emptyList()
      }
    }

    fun parseDexScreenerPairs(
      rawJson: String,
      targetPool: TargetPool,
      maxMarketCapUsd: Double,
      maxResults: Int = 6,
      nowMillis: Long = System.currentTimeMillis(),
      allowedPools: Set<TargetPool> = emptySet()
    ): List<GmgnDiscoveredCandidate> {
      val trimmed = rawJson.trim()
      if (trimmed.isEmpty()) return emptyList()
      val pairsArray = try {
        when {
          trimmed.startsWith("[") -> JSONArray(trimmed)
          trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("pairs") ?: return emptyList()
          else -> return emptyList()
        }
      } catch (_: Exception) {
        return emptyList()
      }

      val effectivePools = resolveEffectivePools(targetPool, allowedPools)
      val byMint = LinkedHashMap<String, GmgnDiscoveredCandidate>()
      for (i in 0 until pairsArray.length()) {
        val pair = pairsArray.optJSONObject(i) ?: continue
        if (!pair.optString("chainId").equals("solana", ignoreCase = true)) continue

        val baseToken = pair.optJSONObject("baseToken") ?: continue
        val mint = baseToken.optString("address").trim()
        if (!BASE58_MINT_REGEX.matches(mint) || mint in IGNORED_MINTS) continue

        val dexId = pair.optString("dexId").trim()
        val normalizedPool = normalizePool(dexId, targetPool, effectivePools)
        if (!matchesAllowedPools(normalizedPool, dexId, effectivePools)) continue

        val liquidityUsd = pair.optJSONObject("liquidity")?.optDouble("usd", 0.0)
          ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        if (liquidityUsd < 500.0) continue

        val priceUsd = pair.optString("priceUsd").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
          ?: pair.optDouble("priceUsd", 0.0).takeIf { it.isFinite() && it > 0.0 }
          ?: 0.0

        val marketCapUsd = pair.optDouble("marketCap", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
          ?: pair.optDouble("fdv", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
          ?: 0.0
        if (marketCapUsd > 0.0 && maxMarketCapUsd > 0.0 && marketCapUsd > maxMarketCapUsd) continue

        val priceChangeObj = pair.optJSONObject("priceChange")
        val change5m = priceChangeObj?.optDouble("m5", 0.0)?.takeIf { it.isFinite() } ?: 0.0
        val change1h = priceChangeObj?.optDouble("h1", change5m)?.takeIf { it.isFinite() } ?: change5m
        if (change5m <= -12.0) continue

        val m5Txns = pair.optJSONObject("txns")?.optJSONObject("m5")
        val buys = m5Txns?.optInt("buys", 0)?.coerceAtLeast(0) ?: 0
        val sells = m5Txns?.optInt("sells", 0)?.coerceAtLeast(0) ?: 0
        val swaps = buys + sells
        if (swaps >= 20 && buys * 2 < sells && change5m <= 0.0) continue

        val volObj = pair.optJSONObject("volume")
        val volume5m = volObj?.optDouble("m5", 0.0)?.takeIf { it.isFinite() && it > 0.0 }
          ?: volObj?.optDouble("h1", 0.0)?.takeIf { it.isFinite() && it > 0.0 }?.div(6.0)
          ?: 0.0
        val buyRatio = if (swaps > 0) buys.toDouble() / swaps.toDouble() else 0.5
        val score =
          (change5m.coerceIn(-10.0, 40.0) * 1.3) +
            (change1h.coerceIn(-10.0, 60.0) * 0.4) +
            ((buyRatio - 0.5) * 32.0) +
            kotlin.math.min(volume5m / 1_000.0, 20.0) +
            kotlin.math.min(swaps / 8.0, 18.0)

        val symbol = baseToken.optString("symbol").trim().ifBlank { mint.take(4) }.uppercase(Locale.US)
        val poolAddress = pair.optString("pairAddress").trim().takeIf { it.isNotBlank() }

        val candidate = GmgnDiscoveredCandidate(
          signal = NewPairSignal(
            contractAddress = mint,
            symbol = symbol,
            liquidityUsd = liquidityUsd,
            marketCapUsd = marketCapUsd,
            pool = normalizedPool,
            migrationSignature = null,
            firstSeenAtMs = nowMillis,
            poolAddressHint = poolAddress,
            priceUsd = priceUsd,
            buysCount = buys,
            sellsCount = sells,
            priceChange5mPct = change5m,
            volumeUsd = volume5m
          ),
          score = score,
          change1mPct = change5m,
          volumeUsd = volume5m,
          swapsCount = swaps
        )
        val prev = byMint[mint]
        if (prev == null || candidate.score > prev.score) {
          byMint[mint] = candidate
        }
      }
      return byMint.values.sortedByDescending { it.score }.take(maxResults.coerceIn(1, 30))
    }

    fun parseGeckoTrendingPools(
      rawJson: String,
      targetPool: TargetPool,
      maxMarketCapUsd: Double,
      maxResults: Int = 6,
      nowMillis: Long = System.currentTimeMillis(),
      allowedPools: Set<TargetPool> = emptySet()
    ): List<GmgnDiscoveredCandidate> {
      val trimmed = rawJson.trim()
      if (!trimmed.startsWith("{")) return emptyList()
      val effectivePools = resolveEffectivePools(targetPool, allowedPools)
      return try {
        val data = JSONObject(trimmed).optJSONArray("data") ?: return emptyList()
        val byMint = LinkedHashMap<String, GmgnDiscoveredCandidate>()
        for (i in 0 until data.length()) {
          val poolObj = data.optJSONObject(i) ?: continue
          val attrs = poolObj.optJSONObject("attributes") ?: continue
          val rels = poolObj.optJSONObject("relationships")

          val baseTokenId = rels?.optJSONObject("base_token")?.optJSONObject("data")?.optString("id").orEmpty()
          val mint = baseTokenId.removePrefix("solana_").trim()
          if (!BASE58_MINT_REGEX.matches(mint) || mint in IGNORED_MINTS) continue

          val dexId = rels?.optJSONObject("dex")?.optJSONObject("data")?.optString("id").orEmpty().trim()
          val normalizedPool = normalizePool(dexId, targetPool, effectivePools)
          if (!matchesAllowedPools(normalizedPool, dexId, effectivePools)) continue

          val liquidityUsd = attrs.optString("reserve_in_usd", "").toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optDouble("reserve_in_usd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
          if (liquidityUsd < 500.0) continue

          val priceUsd = attrs.optString("base_token_price_usd", "").toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optDouble("base_token_price_usd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0

          val marketCapUsd = attrs.optString("market_cap_usd", "").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optDouble("market_cap_usd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optString("fdv_usd", "").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optDouble("fdv_usd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
          if (marketCapUsd > 0.0 && maxMarketCapUsd > 0.0 && marketCapUsd > maxMarketCapUsd) continue

          val priceChangeObj = attrs.optJSONObject("price_change_percentage")
          val change5m = priceChangeObj?.optString("m5", "")?.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: priceChangeObj?.optDouble("m5", Double.NaN)?.takeIf { it.isFinite() }
            ?: 0.0
          val change1h = priceChangeObj?.optString("h1", "")?.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: priceChangeObj?.optDouble("h1", Double.NaN)?.takeIf { it.isFinite() }
            ?: change5m
          if (change5m <= -12.0) continue

          val m5Txns = attrs.optJSONObject("transactions")?.optJSONObject("m5")
          val buys = m5Txns?.optInt("buys", 0)?.coerceAtLeast(0) ?: 0
          val sells = m5Txns?.optInt("sells", 0)?.coerceAtLeast(0) ?: 0
          val swaps = buys + sells
          if (swaps >= 20 && buys * 2 < sells && change5m <= 0.0) continue

          val volObj = attrs.optJSONObject("volume_usd")
          val volume5m = volObj?.optString("m5", "")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: volObj?.optDouble("m5", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 }
            ?: volObj?.optString("h1", "")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.div(6.0)
            ?: 0.0
          val buyRatio = if (swaps > 0) buys.toDouble() / swaps.toDouble() else 0.5
          val score =
            (change5m.coerceIn(-10.0, 40.0) * 1.3) +
              (change1h.coerceIn(-10.0, 60.0) * 0.4) +
              ((buyRatio - 0.5) * 32.0) +
              kotlin.math.min(volume5m / 1_000.0, 20.0) +
              kotlin.math.min(swaps / 8.0, 18.0)

          val rawPoolName = attrs.optString("name", "").trim()
          val parsedSymbol = rawPoolName.substringBefore('/').trim()
            .removePrefix("$")
            .trim()
            .ifBlank { mint.take(4) }
            .uppercase(Locale.US)
          val poolAddress = attrs.optString("address").trim()
            .takeIf { BASE58_MINT_REGEX.matches(it) }

          val candidate = GmgnDiscoveredCandidate(
            signal = NewPairSignal(
              contractAddress = mint,
              symbol = parsedSymbol,
              liquidityUsd = liquidityUsd,
              marketCapUsd = marketCapUsd,
              pool = normalizedPool,
              migrationSignature = null,
              firstSeenAtMs = nowMillis,
              poolAddressHint = poolAddress,
              priceUsd = priceUsd,
              buysCount = buys,
              sellsCount = sells,
              priceChange5mPct = change5m,
              volumeUsd = volume5m
            ),
            score = score,
            change1mPct = change5m,
            volumeUsd = volume5m,
            swapsCount = swaps
          )
          val prev = byMint[mint]
          if (prev == null || candidate.score > prev.score) {
            byMint[mint] = candidate
          }
        }
        byMint.values.sortedByDescending { it.score }.take(maxResults.coerceIn(1, 30))
      } catch (_: Exception) {
        emptyList()
      }
    }

    private fun resolveEffectivePools(targetPool: TargetPool, allowedPools: Set<TargetPool>): Set<TargetPool> {
      val base = allowedPools.ifEmpty { setOf(targetPool) }
      return if (TargetPool.ALL in base) {
        setOf(TargetPool.ALL)
      } else {
        base
      }
    }

    private fun normalizePool(
      rawDex: String,
      fallbackTargetPool: TargetPool = TargetPool.ALL,
      effectivePools: Set<TargetPool> = setOf(fallbackTargetPool)
    ): String {
      val lower = rawDex.lowercase(Locale.US)
      return when {
        lower.contains("raydium") -> "Raydium"
        lower.contains("pumpswap") || lower.contains("pump_swap") || lower.contains("pump_amm") || lower.contains("pump-amm") -> "PumpSwap"
        lower.contains("meteora") || lower.contains("dlmm") || lower.contains("damm") ||
          lower == "dbc" || lower.contains("_dbc") || lower.contains("-dbc") -> "Meteora"
        lower.contains("orca") || lower.contains("whirlpool") -> "Orca"
        lower.contains("pump") -> "Pump.fun"
        rawDex.isBlank() -> "Unknown"
        else -> rawDex
      }
    }

    private fun matchesAllowedPools(
      normalizedPool: String,
      rawDex: String,
      allowedPools: Set<TargetPool>
    ): Boolean {
      if (TargetPool.ALL in allowedPools || allowedPools.isEmpty()) return true
      if (rawDex.isBlank()) return false
      val isPumpSwap = normalizedPool.equals("PumpSwap", ignoreCase = true) ||
        rawDex.contains("pumpswap", true) || rawDex.contains("pump_swap", true) || rawDex.contains("pump-amm", true)
      val isPumpFun = !isPumpSwap && (normalizedPool.equals("Pump.fun", ignoreCase = true) || rawDex.contains("pump", true))
      val isRaydium = normalizedPool.contains("raydium", ignoreCase = true) || rawDex.contains("raydium", true)
      return when {
        isPumpSwap -> TargetPool.PUMPSWAP in allowedPools
        isPumpFun -> TargetPool.PUMPFUN in allowedPools
        isRaydium -> TargetPool.RAYDIUM in allowedPools
        else -> false
      }
    }
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(7, TimeUnit.SECONDS)
    .build()

  private val fetchMutex = Mutex()
  @Volatile private var geckoCooldownUntilMs = 0L
  @Volatile private var lastGeckoResponseAtMs = 0L
  @Volatile private var geckoConsecutive429s = 0
  @Volatile private var dexCooldownUntilMs = 0L
  @Volatile private var lastDexResponseAtMs = 0L

  fun currentGeckoCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (geckoCooldownUntilMs - nowMs).coerceAtLeast(0L)

  fun currentDexCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (dexCooldownUntilMs - nowMs).coerceAtLeast(0L)

  suspend fun fetchTrendingCandidates(
    targetPool: TargetPool,
    maxMarketCapUsd: Double,
    maxResults: Int = 6,
    cycle: Int = 0,
    allowedPools: Set<TargetPool> = emptySet()
  ): TrendingFeedFetchResult = withContext(Dispatchers.IO) {
    fetchMutex.withLock {
      val merged = LinkedHashMap<String, GmgnDiscoveredCandidate>()
      val rateLimited = mutableListOf<String>()
      val nowMs = System.currentTimeMillis()

      // 1. DexScreener discovery rotation (boosts latest, boosts top, profiles latest, CTO latest)
      // followed by single batch resolution on /tokens/v1/solana/ (300/min quota, completely independent of Jupiter).
      if (nowMs >= dexCooldownUntilMs && (nowMs - lastDexResponseAtMs >= DEXSCREENER_MIN_INTERVAL_MS)) {
        val discoveryUrl = when (cycle % 4) {
          0 -> DEXSCREENER_BOOSTS_LATEST
          1 -> DEXSCREENER_BOOSTS_TOP
          2 -> DEXSCREENER_PROFILES_LATEST
          else -> DEXSCREENER_CTO_LATEST
        }
        val discoveryResp = fetchGet(discoveryUrl)
        lastDexResponseAtMs = System.currentTimeMillis()
        if (discoveryResp.rateLimited) {
          dexCooldownUntilMs = maxOf(dexCooldownUntilMs, lastDexResponseAtMs + discoveryResp.cooldownMs)
          rateLimited += "DexScreener"
        } else if (!discoveryResp.body.isNullOrBlank()) {
          val boostMints = parseDexScreenerBoostMints(discoveryResp.body, 30)
          if (boostMints.isNotEmpty()) {
            val pairsResp = fetchGet("$DEXSCREENER_TOKENS_SOL${boostMints.joinToString(",")}")
            lastDexResponseAtMs = System.currentTimeMillis()
            if (pairsResp.rateLimited) {
              dexCooldownUntilMs = maxOf(dexCooldownUntilMs, lastDexResponseAtMs + pairsResp.cooldownMs)
              rateLimited += "DexScreener"
            } else if (!pairsResp.body.isNullOrBlank()) {
              for (c in parseDexScreenerPairs(pairsResp.body, targetPool, maxMarketCapUsd, maxResults * 2, allowedPools = allowedPools)) {
                val prev = merged[c.signal.contractAddress]
                if (prev == null || c.score > prev.score) merged[c.signal.contractAddress] = c
              }
            }
          }
        }
      }

      // 2. GeckoTerminal Solana trending/new pools (completely independent of api.jup.ag, paced at >=12s / 5 RPM).
      val geckoNowMs = System.currentTimeMillis()
      if (geckoNowMs >= geckoCooldownUntilMs && (geckoNowMs - lastGeckoResponseAtMs >= GECKOTERMINAL_MIN_INTERVAL_MS)) {
        val geckoUrl = if ((cycle / 4) % 2 == 0) GECKOTERMINAL_TRENDING_SOL else GECKOTERMINAL_NEW_POOLS_SOL
        val geckoResp = fetchGet(geckoUrl, acceptHeader = "application/json;version=20230302")
        val finishedAt = System.currentTimeMillis()
        lastGeckoResponseAtMs = finishedAt
        if (geckoResp.rateLimited) {
          val stepIndex = geckoConsecutive429s.coerceAtMost(GECKO_BACKOFF_STEPS_MS.lastIndex)
          geckoConsecutive429s = (geckoConsecutive429s + 1).coerceAtMost(GECKO_BACKOFF_STEPS_MS.size)
          val backoffMs = maxOf(GECKO_BACKOFF_STEPS_MS[stepIndex], geckoResp.cooldownMs)
          geckoCooldownUntilMs = maxOf(geckoCooldownUntilMs, finishedAt + backoffMs)
          rateLimited += "GeckoTerminal"
        } else {
          if (geckoResp.headerCooldownMs > 0L) {
            geckoCooldownUntilMs = maxOf(geckoCooldownUntilMs, finishedAt + geckoResp.headerCooldownMs)
          }
          if (geckoResp.httpCode in 200..299) {
            geckoConsecutive429s = 0
          }
          if (!geckoResp.body.isNullOrBlank()) {
            for (c in parseGeckoTrendingPools(geckoResp.body, targetPool, maxMarketCapUsd, maxResults * 2, allowedPools = allowedPools)) {
              val prev = merged[c.signal.contractAddress]
              if (prev == null || c.score > prev.score) merged[c.signal.contractAddress] = c
            }
          }
        }
      }

      TrendingFeedFetchResult(
        candidates = merged.values.sortedByDescending { it.score }.take(maxResults.coerceIn(1, 30)),
        rateLimitedSources = rateLimited
      )
    }
  }

  private data class HttpFetchOutcome(
    val body: String? = null,
    val httpCode: Int = 0,
    val rateLimited: Boolean = false,
    val cooldownMs: Long = 0L,
    val headerCooldownMs: Long = 0L
  )

  private fun fetchGet(url: String, acceptHeader: String = "application/json"): HttpFetchOutcome = try {
    val req = Request.Builder()
      .url(url)
      .header("Accept", acceptHeader)
      .header("User-Agent", "SolBot/1.15")
      .build()
    http.newCall(req).execute().use { resp ->
      val nowMs = System.currentTimeMillis()
      val remaining = resp.header("x-ratelimit-remaining")?.trim()?.toLongOrNull()
      val resetEpochSec = resp.header("x-ratelimit-reset")?.trim()?.toLongOrNull()
      val headerResetWaitMs = if (remaining != null && remaining <= 0L && resetEpochSec != null) {
        ((resetEpochSec * 1_000L) - nowMs + 500L).coerceIn(0L, 120_000L)
      } else {
        0L
      }
      if (resp.code == 429) {
        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
        val retryAfterMs = retrySec?.times(1_000L)?.coerceIn(5_000L, 120_000L) ?: 0L
        val cooldown = maxOf(retryAfterMs, headerResetWaitMs, DEFAULT_429_COOLDOWN_MS)
        HttpFetchOutcome(httpCode = resp.code, rateLimited = true, cooldownMs = cooldown)
      } else if (resp.isSuccessful) {
        HttpFetchOutcome(
          body = resp.body?.string(),
          httpCode = resp.code,
          headerCooldownMs = headerResetWaitMs
        )
      } else {
        HttpFetchOutcome(httpCode = resp.code)
      }
    }
  } catch (_: Exception) {
    HttpFetchOutcome()
  }
}
