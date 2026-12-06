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
 * live pair stats) and GeckoTerminal trending Solana pools.
 *
 * Uses staggered polling and automatic HTTP 429 backoff per provider so Scout can
 * cycle every 3 seconds without hitting GeckoTerminal (30/min) or DexScreener (60/min)
 * rate limits. Every candidate is still audited by GMGN Analyst & Jupiter Price V3.
 */
class SolanaTrendingFeedClient {
  companion object {
    private const val DEXSCREENER_BOOSTS_LATEST = "https://api.dexscreener.com/token-boosts/latest/v1"
    private const val DEXSCREENER_BOOSTS_TOP = "https://api.dexscreener.com/token-boosts/top/v1"
    private const val DEXSCREENER_TOKENS_SOL = "https://api.dexscreener.com/tokens/v1/solana/"
    private const val GECKOTERMINAL_TRENDING = "https://api.geckoterminal.com/api/v2/networks/solana/trending_pools?include=base_token,dex"
    private const val DEFAULT_429_COOLDOWN_MS = 20_000L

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
        val normalizedPool = normalizePool(dexId)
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

    fun parseGeckoTerminalPools(
      rawJson: String,
      targetPool: TargetPool,
      maxMarketCapUsd: Double,
      maxResults: Int = 6,
      nowMillis: Long = System.currentTimeMillis()
    ): List<GmgnDiscoveredCandidate> {
      val trimmed = rawJson.trim()
      if (!trimmed.startsWith("{")) return emptyList()
      return try {
        val root = JSONObject(trimmed)
        val data = root.optJSONArray("data") ?: return emptyList()
        val included = root.optJSONArray("included")
        val tokenSymbolsById = HashMap<String, String>()
        if (included != null) {
          for (i in 0 until included.length()) {
            val inc = included.optJSONObject(i) ?: continue
            if (inc.optString("type") == "token") {
              val id = inc.optString("id").trim()
              val symbol = inc.optJSONObject("attributes")?.optString("symbol").orEmpty().trim()
              if (id.isNotBlank() && symbol.isNotBlank()) tokenSymbolsById[id] = symbol
            }
          }
        }

        val byMint = LinkedHashMap<String, GmgnDiscoveredCandidate>()
        for (i in 0 until data.length()) {
          val poolObj = data.optJSONObject(i) ?: continue
          val attrs = poolObj.optJSONObject("attributes") ?: continue
          val rels = poolObj.optJSONObject("relationships")

          val baseTokenId = rels?.optJSONObject("base_token")?.optJSONObject("data")?.optString("id").orEmpty()
          val mint = baseTokenId.substringAfter("solana_").trim()
          if (!BASE58_MINT_REGEX.matches(mint) || mint in IGNORED_MINTS) continue

          val dexId = rels?.optJSONObject("dex")?.optJSONObject("data")?.optString("id").orEmpty()
          val normalizedPool = normalizePool(dexId)
          if (!matchesTargetPool(normalizedPool, dexId, targetPool)) continue

          val liquidityUsd = attrs.optString("reserve_in_usd").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optDouble("reserve_in_usd", 0.0).takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
          if (liquidityUsd < 500.0) continue

          val mcUsd = attrs.optString("market_cap_usd").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: attrs.optString("fdv_usd").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
          if (mcUsd > 0.0 && maxMarketCapUsd > 0.0 && mcUsd > maxMarketCapUsd) continue

          val pctObj = attrs.optJSONObject("price_change_percentage")
          val change5m = pctObj?.optString("m5")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
          val change1h = pctObj?.optString("h1")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: change5m
          if (change5m <= -12.0) continue

          val txObj = attrs.optJSONObject("transactions")?.optJSONObject("m5")
          val buys = txObj?.optInt("buys", 0)?.coerceAtLeast(0) ?: 0
          val sells = txObj?.optInt("sells", 0)?.coerceAtLeast(0) ?: 0
          val swaps = buys + sells
          if (swaps >= 20 && buys * 2 < sells && change5m <= 0.0) continue

          val volume5m = attrs.optJSONObject("volume_usd")?.optString("m5")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
          val buyRatio = if (swaps > 0) buys.toDouble() / swaps.toDouble() else 0.5
          val score =
            (change5m.coerceIn(-10.0, 40.0) * 1.3) +
              (change1h.coerceIn(-10.0, 60.0) * 0.4) +
              ((buyRatio - 0.5) * 32.0) +
              kotlin.math.min(volume5m / 1_000.0, 20.0) +
              kotlin.math.min(swaps / 8.0, 18.0)

          val poolName = attrs.optString("name").trim()
          val rawSymbol = tokenSymbolsById[baseTokenId]
            ?: poolName.substringBefore(" / ").trim()
          val symbol = rawSymbol.ifBlank { mint.take(4) }.uppercase(Locale.US)
          val poolAddr = attrs.optString("address").trim().takeIf { it.isNotBlank() }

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

    private fun normalizePool(rawDex: String): String {
      val lower = rawDex.lowercase(Locale.US)
      return when {
        lower.contains("raydium") -> "Raydium"
        lower.contains("pump") -> "PumpSwap"
        rawDex.isBlank() -> "PumpSwap"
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

  @Volatile private var geckoCooldownUntilMs = 0L
  @Volatile private var lastGeckoQueryAtMs = 0L
  @Volatile private var dexCooldownUntilMs = 0L

  suspend fun fetchTrendingCandidates(
    targetPool: TargetPool,
    maxMarketCapUsd: Double,
    maxResults: Int = 6,
    cycle: Int = 0
  ): TrendingFeedFetchResult = withContext(Dispatchers.IO) {
    val merged = LinkedHashMap<String, GmgnDiscoveredCandidate>()
    val rateLimited = mutableListOf<String>()
    val nowMs = System.currentTimeMillis()

    // Analyst no longer calls GeckoTerminal OHLCV, so Scout owns the full 30/min budget (~2.3s cap => ~26/min).
    val shouldQueryGecko = nowMs >= geckoCooldownUntilMs && (nowMs - lastGeckoQueryAtMs >= 2_300L)
    if (shouldQueryGecko) {
      lastGeckoQueryAtMs = nowMs
      val geckoResp = fetchGet(GECKOTERMINAL_TRENDING)
      if (geckoResp.rateLimited) {
        geckoCooldownUntilMs = System.currentTimeMillis() + geckoResp.cooldownMs
        rateLimited += "GeckoTerminal"
      } else if (!geckoResp.body.isNullOrBlank()) {
        for (c in parseGeckoTerminalPools(geckoResp.body, targetPool, maxMarketCapUsd, maxResults * 2)) {
          val prev = merged[c.signal.contractAddress]
          if (prev == null || c.score > prev.score) merged[c.signal.contractAddress] = c
        }
      }
    }

    // Alternate DexScreener latest vs top boosts (60/min limit -> ~10-20/min effective).
    if (nowMs >= dexCooldownUntilMs) {
      val boostUrl = if (cycle % 2 == 0) DEXSCREENER_BOOSTS_LATEST else DEXSCREENER_BOOSTS_TOP
      val boostResp = fetchGet(boostUrl)
      if (boostResp.rateLimited) {
        dexCooldownUntilMs = nowMs + boostResp.cooldownMs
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
    val rateLimited: Boolean = false,
    val cooldownMs: Long = 0L
  )

  private fun fetchGet(url: String): HttpFetchOutcome = try {
    val req = Request.Builder()
      .url(url)
      .header("Accept", "application/json")
      .header("User-Agent", "SolBot/1.14")
      .build()
    http.newCall(req).execute().use { resp ->
      if (resp.code == 429) {
        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
        val cooldown = retrySec?.times(1_000L)?.coerceIn(5_000L, 60_000L) ?: DEFAULT_429_COOLDOWN_MS
        HttpFetchOutcome(rateLimited = true, cooldownMs = cooldown)
      } else if (resp.isSuccessful) {
        HttpFetchOutcome(body = resp.body?.string())
      } else {
        HttpFetchOutcome()
      }
    }
  } catch (_: Exception) {
    HttpFetchOutcome()
  }
}
