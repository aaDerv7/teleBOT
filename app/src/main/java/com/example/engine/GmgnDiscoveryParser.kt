package com.example.engine

import com.example.domain.model.TargetPool
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class GmgnDiscoveredCandidate(
  val signal: NewPairSignal,
  val score: Double,
  val change1mPct: Double,
  val volumeUsd: Double,
  val swapsCount: Int
)

/**
 * Pure parser extracting valid Solana token candidates from intercepted GMGN
 * frontpage/ranking JSON responses (`trenches`, `rank`, `new_pair`, `hot_token`).
 */
object GmgnDiscoveryParser {
  private val BASE58_MINT_REGEX = Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$")
  private val IGNORED_MINTS = setOf(
    "So11111111111111111111111111111111111111112",
    "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", // USDC
    "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"  // USDT
  )

  fun isCandidateFeedUrl(url: String): Boolean {
    val lower = url.lowercase(Locale.US)
    return lower.contains("trenches") ||
      lower.contains("/rank/") ||
      lower.contains("/rank?") ||
      lower.contains("pump_rank") ||
      lower.contains("new_pair") ||
      lower.contains("new_creation") ||
      lower.contains("hot_token") ||
      lower.contains("trending") ||
      lower.contains("bluechip") ||
      lower.contains("swaps") ||
      lower.contains("/vas/") ||
      lower.contains("/sol/tokens") ||
      lower.contains("featured") ||
      lower.contains("/pairs") ||
      lower.contains("__next_data__")
  }

  fun parseCandidates(
    rawJson: String,
    targetPool: TargetPool,
    maxMarketCapUsd: Double,
    maxResults: Int = 5,
    nowMillis: Long = System.currentTimeMillis()
  ): List<GmgnDiscoveredCandidate> {
    val trimmed = rawJson.trim()
    if (trimmed.isEmpty()) return emptyList()

    val itemObjects = mutableListOf<JSONObject>()
    try {
      when {
        trimmed.startsWith("{") -> collectTokenArrays(JSONObject(trimmed), 0, itemObjects)
        trimmed.startsWith("[") -> collectFromArray(JSONArray(trimmed), 0, itemObjects)
        else -> return emptyList()
      }
    } catch (_: Exception) {
      return emptyList()
    }

    val byMint = LinkedHashMap<String, GmgnDiscoveredCandidate>()
    for (obj in itemObjects) {
      val mint = firstString(obj, "address", "token_address", "mint", "base_address", "contract_address")
      if (!BASE58_MINT_REGEX.matches(mint) || mint in IGNORED_MINTS) continue

      val symbol = firstString(obj, "symbol", "base_symbol", "ticker")
        .ifBlank { mint.take(4) }
        .uppercase(Locale.US)
      val rawPool = firstString(obj, "launchpad", "dex", "exchange", "pool_type", "pool_name")
      val normalizedPool = normalizePool(rawPool)
      if (!matchesTargetPool(normalizedPool, rawPool, targetPool)) continue

      // Skip explicit honeypots/rugs if frontpage payload already flags them.
      if (obj.optInt("is_honeypot", 0) == 1 || obj.optBoolean("is_honeypot", false)) continue

      val liquidity = firstPositiveDouble(obj, "liquidity", "liquidity_usd", "lp_usd", "pool_liquidity")
      if (liquidity <= 0.0) continue

      val marketCap = firstPositiveDouble(obj, "usd_market_cap", "market_cap", "mc", "fdv")
      if (marketCap > 0.0 && maxMarketCapUsd > 0.0 && marketCap > maxMarketCapUsd) continue

      val change1m = firstFiniteDouble(obj, "price_change_percent1m", "change_1m", "price_change_1m") ?: 0.0
      val change5m = firstFiniteDouble(obj, "price_change_percent5m", "change_5m", "price_change_5m") ?: change1m
      if (change1m <= -12.0) continue

      val buys = firstNonNegativeInt(obj, "buys_1m", "buys_5m", "buys", "buy_count")
      val sells = firstNonNegativeInt(obj, "sells_1m", "sells_5m", "sells", "sell_count")
      val swaps = firstNonNegativeInt(obj, "swaps_1m", "swaps_5m", "swaps").coerceAtLeast(buys + sells)
      if (swaps >= 20 && buys * 2 < sells && change1m <= 0.0) continue

      val volumeUsd = firstPositiveDouble(obj, "volume_1m", "volume_5m", "volume_24h", "volume")
      val smartMoneyCount = firstNonNegativeInt(obj, "smart_degen_count", "smart_buy_24h", "renounced_count")
      val buyRatio = if (buys + sells > 0) buys.toDouble() / (buys + sells).toDouble() else 0.5

      val score =
        (change1m.coerceIn(-10.0, 40.0) * 1.4) +
          (change5m.coerceIn(-10.0, 60.0) * 0.6) +
          ((buyRatio - 0.5) * 30.0) +
          kotlin.math.min(volumeUsd / 1_000.0, 20.0) +
          kotlin.math.min(swaps / 10.0, 15.0) +
          (smartMoneyCount * 3.0).coerceAtMost(12.0)

      val candidate = GmgnDiscoveredCandidate(
        signal = NewPairSignal(
          contractAddress = mint,
          symbol = symbol,
          liquidityUsd = liquidity,
          marketCapUsd = marketCap,
          pool = normalizedPool,
          migrationSignature = null,
          firstSeenAtMs = nowMillis,
          poolAddressHint = firstString(obj, "pool_address", "pair_address").takeIf { it.isNotBlank() }
        ),
        score = score,
        change1mPct = change1m,
        volumeUsd = volumeUsd,
        swapsCount = swaps
      )
      val existing = byMint[mint]
      if (existing == null || candidate.score > existing.score) {
        byMint[mint] = candidate
      }
    }

    return byMint.values
      .sortedByDescending { it.score }
      .take(maxResults.coerceIn(1, 20))
  }

  private fun collectTokenArrays(obj: JSONObject, depth: Int, out: MutableList<JSONObject>) {
    if (depth > 5) return
    val keys = obj.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val value = obj.opt(key) ?: continue
      when (value) {
        is JSONArray -> collectFromArray(value, depth + 1, out)
        is JSONObject -> collectTokenArrays(value, depth + 1, out)
      }
    }
  }

  private fun collectFromArray(arr: JSONArray, depth: Int, out: MutableList<JSONObject>) {
    if (depth > 5) return
    val limit = minOf(arr.length(), 100)
    for (i in 0 until limit) {
      val item = arr.opt(i) ?: continue
      if (item is JSONObject) {
        if (hasMintField(item)) {
          out.add(item)
        } else {
          collectTokenArrays(item, depth + 1, out)
        }
      }
    }
  }

  private fun hasMintField(obj: JSONObject): Boolean =
    obj.has("address") || obj.has("token_address") || obj.has("mint") || obj.has("base_address")

  private fun normalizePool(rawPool: String): String {
    val lower = rawPool.lowercase(Locale.US)
    return when {
      lower.contains("raydium") -> "Raydium"
      lower.contains("pumpswap") || lower.contains("pump_swap") || lower.contains("pump-amm") -> "PumpSwap"
      lower.contains("pump") -> "Pump.fun"
      rawPool.isBlank() -> "PumpSwap"
      else -> rawPool
    }
  }

  private fun matchesTargetPool(normalizedPool: String, rawPool: String, targetPool: TargetPool): Boolean {
    if (targetPool == TargetPool.ALL) return true
    if (rawPool.isBlank()) return true
    return when (targetPool) {
      TargetPool.PUMPSWAP -> normalizedPool.equals("PumpSwap", ignoreCase = true)
      TargetPool.PUMPFUN -> normalizedPool.equals("Pump.fun", ignoreCase = true)
      TargetPool.RAYDIUM -> normalizedPool.contains("raydium", ignoreCase = true)
      TargetPool.ALL -> true
    }
  }

  private fun firstString(obj: JSONObject, vararg keys: String): String {
    for (key in keys) {
      val value = obj.optString(key).trim()
      if (value.isNotBlank() && value != "null") return value
    }
    return ""
  }

  private fun firstPositiveDouble(obj: JSONObject, vararg keys: String): Double {
    for (key in keys) {
      val value = obj.optDouble(key, Double.NaN)
      if (value.isFinite() && value > 0.0) return value
    }
    return 0.0
  }

  private fun firstFiniteDouble(obj: JSONObject, vararg keys: String): Double? {
    for (key in keys) {
      val value = obj.optDouble(key, Double.NaN)
      if (value.isFinite()) return value
    }
    return null
  }

  private fun firstNonNegativeInt(obj: JSONObject, vararg keys: String): Int {
    for (key in keys) {
      if (!obj.has(key) || obj.isNull(key)) continue
      val value = obj.optInt(key, -1)
      if (value >= 0) return value
    }
    return 0
  }
}
