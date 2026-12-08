package com.example.engine

import com.example.domain.model.TargetPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TrendingFeedFetchResult(
  val candidates: List<GmgnDiscoveredCandidate> = emptyList(),
  val rateLimitedSources: List<String> = emptyList()
)

/**
 * High-speed public Solana discovery feed combining DexScreener (latest/top boosts +
 * live pair stats) and Jupiter Tokens API V2 keyless (`toptrending/5m` + `toporganicscore/5m`).
 *
 * Safeguards for Jupiter keyless (0.5 RPS = 30 req / 60s sliding window):
 * - Strictly keyless (no `x-api-key` header) so the user's Risk `price/v3` key quota stays untouched.
 * - Minimum 2,500ms gap measured AFTER each HTTP response (~24 req/min max, 20% jitter margin).
 * - Automatically yields (skips Jupiter calls) while open/pending positions exist so RISK owns `api.jup.ag`.
 * - Exponential 429 backoff (15s -> 30s -> 60s -> 120s) + `x-ratelimit-remaining` / `x-ratelimit-reset` sync.
 */
class SolanaTrendingFeedClient {
  companion object {
    private const val DEXSCREENER_BOOSTS_LATEST = "https://api.dexscreener.com/token-boosts/latest/v1"
    private const val DEXSCREENER_BOOSTS_TOP = "https://api.dexscreener.com/token-boosts/top/v1"
    private const val DEXSCREENER_TOKENS_SOL = "https://api.dexscreener.com/tokens/v1/solana/"
    private const val JUPITER_TOP_TRENDING_5M = "https://api.jup.ag/tokens/v2/toptrending/5m"
    private const val JUPITER_TOP_ORGANIC_5M = "https://api.jup.ag/tokens/v2/toporganicscore/5m"

    const val JUPITER_KEYLESS_MIN_INTERVAL_MS = 2_500L
    private const val DEFAULT_429_COOLDOWN_MS = 20_000L
    private val JUPITER_BACKOFF_STEPS_MS = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L)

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
      nowMillis: Long = System.currentTimeMillis()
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

      val byMint = LinkedHashMap<String, GmgnDiscoveredCandidate>()
      for (i in 0 until pairsArray.length()) {
        val pair = pairsArray.optJSONObject(i) ?: continue
        if (!pair.optString("chainId").equals("solana", ignoreCase = true)) continue

        val baseToken = pair.optJSONObject("baseToken") ?: continue
        val mint = baseToken.optString("address").trim()
        if (!BASE58_MINT_REGEX.matches(mint) || mint in IGNORED_MINTS) continue

        val dexId = pair.optString("dexId").trim()
        val normalizedPool = normalizePool(dexId, targetPool)
        if (!matchesTargetPool(normalizedPool, dexId, targetPool)) continue

        val liquidityUsd = pair.optJSONObject("liquidity")?.optDouble("usd", 0.0)
          ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        if (liquidityUsd < 500.0) continue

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
            poolAddressHint = poolAddress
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
      return byMint.values.sortedByDescending { it.score }.take(maxResults.coerceIn(1, 20))
    }

    fun parseJupiterTrendingTokens(
      rawJson: String,
      targetPool: TargetPool,
      maxMarketCapUsd: Double,
      maxResults: Int = 6,
      nowMillis: Long = System.currentTimeMillis()
    ): List<GmgnDiscoveredCandidate> {
      val trimmed = rawJson.trim()
      if (!trimmed.startsWith("[")) return emptyList()
      return try {
        val arr = JSONArray(trimmed)
        val byMint = LinkedHashMap<String, GmgnDiscoveredCandidate>()
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val mint = obj.optString("id").trim()
          if (!BASE58_MINT_REGEX.matches(mint) || mint in IGNORED_MINTS) continue

          val liquidityUsd = obj.optDouble("liquidity", Double.NaN)
            .takeIf { it.isFinite() && it > 0.0 } ?: 0.0
          if (liquidityUsd < 500.0) continue

          val mcUsd = obj.optDouble("mcap", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: obj.optDouble("fdv", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
          if (mcUsd > 0.0 && maxMarketCapUsd > 0.0 && mcUsd > maxMarketCapUsd) continue

          val stats5m = obj.optJSONObject("stats5m")
          val stats1h = obj.optJSONObject("stats1h")
          val change5m = stats5m?.optDouble("priceChange", Double.NaN)
            ?.takeIf { it.isFinite() } ?: 0.0
          val change1h = stats1h?.optDouble("priceChange", Double.NaN)
            ?.takeIf { it.isFinite() } ?: change5m
          if (change5m <= -12.0) continue

          val buys = stats5m?.optInt("numBuys", 0)?.coerceAtLeast(0) ?: 0
          val sells = stats5m?.optInt("numSells", 0)?.coerceAtLeast(0) ?: 0
          val swaps = buys + sells
          if (swaps >= 20 && buys * 2 < sells && change5m <= 0.0) continue

          val buyVol = stats5m?.optDouble("buyVolume", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
          val sellVol = stats5m?.optDouble("sellVolume", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
          val organicBuy = stats5m?.optDouble("buyOrganicVolume", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
          val organicSell = stats5m?.optDouble("sellOrganicVolume", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
          val volume5m = when {
            buyVol + sellVol > 0.0 -> buyVol + sellVol
            organicBuy + organicSell > 0.0 -> organicBuy + organicSell
            else -> 0.0
          }
          val organicScore = obj.optDouble("organicScore", Double.NaN)
            .takeIf { it.isFinite() && it > 0.0 } ?: 0.0

          val buyRatio = if (swaps > 0) buys.toDouble() / swaps.toDouble() else 0.5
          val score =
            (change5m.coerceIn(-10.0, 40.0) * 1.3) +
              (change1h.coerceIn(-10.0, 60.0) * 0.4) +
              ((buyRatio - 0.5) * 32.0) +
              kotlin.math.min(volume5m / 1_000.0, 20.0) +
              kotlin.math.min(swaps / 8.0, 18.0) +
              kotlin.math.min(organicScore / 10.0, 10.0)

          val symbol = obj.optString("symbol").trim().ifBlank { mint.take(4) }.uppercase(Locale.US)
          val launchpad = obj.optString("launchpad").trim()
          val rawDexHint = when {
            launchpad.contains("raydium", ignoreCase = true) -> "raydium"
            launchpad.contains("pumpswap", ignoreCase = true) -> "pumpswap"
            else -> ""
          }
          val normalizedPool = normalizePool(
            rawDex = if (rawDexHint.isNotBlank()) rawDexHint else launchpad,
            fallbackTargetPool = targetPool
          )
          if (!matchesTargetPool(normalizedPool, rawDexHint, targetPool)) continue

          val graduatedPoolAddr = obj.optString("graduatedPool").trim()
            .takeIf { BASE58_MINT_REGEX.matches(it) }
          val firstPoolAddr = obj.optJSONObject("firstPool")?.optString("id")?.trim()
            ?.takeIf { BASE58_MINT_REGEX.matches(it) }
          val poolAddr = graduatedPoolAddr ?: firstPoolAddr

          val candidate = GmgnDiscoveredCandidate(
            signal = NewPairSignal(
              contractAddress = mint,
              symbol = symbol,
              liquidityUsd = liquidityUsd,
              marketCapUsd = mcUsd,
              pool = normalizedPool,
              migrationSignature = null,
              firstSeenAtMs = nowMillis,
              poolAddressHint = poolAddr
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
        byMint.values.sortedByDescending { it.score }.take(maxResults.coerceIn(1, 20))
      } catch (_: Exception) {
        emptyList()
      }
    }

    private fun normalizePool(rawDex: String, fallbackTargetPool: TargetPool = TargetPool.ALL): String {
      val lower = rawDex.lowercase(Locale.US)
      return when {
        lower.contains("raydium") -> "Raydium"
        lower.contains("pump") -> "PumpSwap"
        rawDex.isBlank() -> if (fallbackTargetPool == TargetPool.RAYDIUM) "Raydium" else "PumpSwap"
        else -> rawDex
      }
    }

    private fun matchesTargetPool(normalizedPool: String, rawDex: String, targetPool: TargetPool): Boolean {
      if (targetPool == TargetPool.ALL) return true
      if (rawDex.isBlank()) return true
      return when (targetPool) {
        TargetPool.PUMPSWAP -> normalizedPool.contains("pump", ignoreCase = true)
        TargetPool.RAYDIUM -> normalizedPool.contains("raydium", ignoreCase = true)
        TargetPool.ALL -> true
      }
    }
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(7, TimeUnit.SECONDS)
    .build()

  @Volatile private var jupiterCooldownUntilMs = 0L
  @Volatile private var lastJupiterResponseAtMs = 0L
  @Volatile private var jupiterConsecutive429s = 0
  @Volatile private var dexCooldownUntilMs = 0L

  /**
   * Emergency pause triggered if the RISK lane (`price/v3`) encounters a 429 or shared-IP throttle,
   * immediately yielding all `api.jup.ag` capacity to active open-position monitoring.
   */
  fun notifyExternalJupiterRateLimit(cooldownMs: Long = 30_000L) {
    val targetUntil = System.currentTimeMillis() + cooldownMs.coerceIn(10_000L, 120_000L)
    if (targetUntil > jupiterCooldownUntilMs) {
      jupiterCooldownUntilMs = targetUntil
    }
  }

  suspend fun fetchTrendingCandidates(
    targetPool: TargetPool,
    maxMarketCapUsd: Double,
    maxResults: Int = 6,
    cycle: Int = 0,
    yieldToRisk: Boolean = false
  ): TrendingFeedFetchResult = withContext(Dispatchers.IO) {
    val merged = LinkedHashMap<String, GmgnDiscoveredCandidate>()
    val rateLimited = mutableListOf<String>()
    val nowMs = System.currentTimeMillis()

    // Yield Jupiter API completely when RISK has active open/pending positions.
    // Enforce >= 2,500ms gap measured AFTER the previous Jupiter response completes.
    val shouldQueryJupiter = !yieldToRisk &&
      nowMs >= jupiterCooldownUntilMs &&
      (nowMs - lastJupiterResponseAtMs >= JUPITER_KEYLESS_MIN_INTERVAL_MS)
    if (shouldQueryJupiter) {
      val jupiterUrl = if (cycle % 2 == 0) JUPITER_TOP_TRENDING_5M else JUPITER_TOP_ORGANIC_5M
      val jupResp = fetchGet(jupiterUrl)
      val finishedAt = System.currentTimeMillis()
      lastJupiterResponseAtMs = finishedAt
      if (jupResp.rateLimited) {
        val stepIndex = jupiterConsecutive429s.coerceAtMost(JUPITER_BACKOFF_STEPS_MS.lastIndex)
        jupiterConsecutive429s = (jupiterConsecutive429s + 1).coerceAtMost(JUPITER_BACKOFF_STEPS_MS.size)
        val backoffMs = maxOf(JUPITER_BACKOFF_STEPS_MS[stepIndex], jupResp.cooldownMs)
        jupiterCooldownUntilMs = finishedAt + backoffMs
        rateLimited += "Jupiter V2"
      } else {
        if (jupResp.headerCooldownMs > 0L) {
          jupiterCooldownUntilMs = maxOf(jupiterCooldownUntilMs, finishedAt + jupResp.headerCooldownMs)
        }
        if (jupResp.httpCode in 200..299) {
          jupiterConsecutive429s = 0
        } else if (jupResp.httpCode == 401 || jupResp.httpCode == 403) {
          jupiterCooldownUntilMs = maxOf(jupiterCooldownUntilMs, finishedAt + 60_000L)
        }
        if (!jupResp.body.isNullOrBlank()) {
          for (c in parseJupiterTrendingTokens(jupResp.body, targetPool, maxMarketCapUsd, maxResults * 2)) {
            val prev = merged[c.signal.contractAddress]
            if (prev == null || c.score > prev.score) merged[c.signal.contractAddress] = c
          }
        }
      }
    }

    // Alternate DexScreener latest vs top boosts (60/min limit -> ~10-20/min effective).
    val dexNowMs = System.currentTimeMillis()
    if (dexNowMs >= dexCooldownUntilMs) {
      val boostUrl = if (cycle % 2 == 0) DEXSCREENER_BOOSTS_LATEST else DEXSCREENER_BOOSTS_TOP
      val boostResp = fetchGet(boostUrl)
      if (boostResp.rateLimited) {
        dexCooldownUntilMs = System.currentTimeMillis() + boostResp.cooldownMs
        rateLimited += "DexScreener"
      } else if (!boostResp.body.isNullOrBlank()) {
        val boostMints = parseDexScreenerBoostMints(boostResp.body, 30)
        if (boostMints.isNotEmpty()) {
          val pairsResp = fetchGet("$DEXSCREENER_TOKENS_SOL${boostMints.joinToString(",")}")
          if (pairsResp.rateLimited) {
            dexCooldownUntilMs = System.currentTimeMillis() + pairsResp.cooldownMs
            rateLimited += "DexScreener"
          } else if (!pairsResp.body.isNullOrBlank()) {
            for (c in parseDexScreenerPairs(pairsResp.body, targetPool, maxMarketCapUsd, maxResults * 2)) {
              val prev = merged[c.signal.contractAddress]
              if (prev == null || c.score > prev.score) merged[c.signal.contractAddress] = c
            }
          }
        }
      }
    }

    TrendingFeedFetchResult(
      candidates = merged.values.sortedByDescending { it.score }.take(maxResults.coerceIn(1, 20)),
      rateLimitedSources = rateLimited
    )
  }

  private data class HttpFetchOutcome(
    val body: String? = null,
    val httpCode: Int = 0,
    val rateLimited: Boolean = false,
    val cooldownMs: Long = 0L,
    val headerCooldownMs: Long = 0L
  )

  private fun fetchGet(url: String): HttpFetchOutcome = try {
    // Strictly keyless GET (never attach x-api-key so Risk API quota stays isolated).
    val req = Request.Builder()
      .url(url)
      .header("Accept", "application/json")
      .header("User-Agent", "SolBot/1.14")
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
        HttpFetchOutcome(httpCode = resp.code, headerCooldownMs = headerResetWaitMs)
      }
    }
  } catch (_: Exception) {
    HttpFetchOutcome()
  }
}
