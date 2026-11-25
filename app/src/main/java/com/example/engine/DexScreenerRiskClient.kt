package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

data class DexScreenerRiskSnapshot(
  val mint: String,
  val pairAddress: String,
  val dexId: String,
  val priceUsd: Double,
  val marketCapUsd: Double,
  val liquidityUsd: Double,
  val volume5mUsd: Double,
  val buys5m: Int,
  val sells5m: Int,
  val priceChange5mPct: Double,
  val fetchedAtMillis: Long
)

/**
 * Batched DexScreener market monitor for open PumpSwap positions.
 * One request covers up to 30 mints; returned data is always checked for PumpSwap.
 */
class DexScreenerRiskClient {
  companion object {
    private const val MAX_MINTS_PER_REQUEST = 30
  }

  private val pinnedPairByMint = ConcurrentHashMap<String, String>()

  private val http = OkHttpClient.Builder()
    .connectTimeout(3, TimeUnit.SECONDS)
    .readTimeout(4, TimeUnit.SECONDS)
    .callTimeout(5, TimeUnit.SECONDS)
    .build()

  suspend fun fetchPumpSwapMarkets(mints: List<String>): Map<String, DexScreenerRiskSnapshot> =
    withContext(Dispatchers.IO) {
      val uniqueMints = mints.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_MINTS_PER_REQUEST)
      if (uniqueMints.isEmpty()) return@withContext emptyMap()

      val joined = uniqueMints.joinToString(",")
      val request = Request.Builder()
        .url("https://api.dexscreener.com/tokens/v1/solana/$joined")
        .header("Accept", "application/json")
        .build()

      runCatching {
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@use emptyMap()
          val body = response.body?.string().orEmpty()
          val pairs = JSONArray(body)
          val fetchedAt = System.currentTimeMillis()
          val candidates = mutableMapOf<String, MutableList<DexScreenerRiskSnapshot>>()
          for (i in 0 until pairs.length()) {
            val pair = pairs.optJSONObject(i) ?: continue
            val mint = pair.optJSONObject("baseToken")?.optString("address").orEmpty()
            if (mint.isBlank() || !uniqueMints.any { it.equals(mint, true) }) continue
            val dexId = pair.optString("dexId")
            if (!dexId.contains("pump", ignoreCase = true)) continue

            val price = pair.optString("priceUsd").toDoubleOrNull() ?: continue
            val liquidity = pair.optJSONObject("liquidity")?.optDouble("usd", 0.0) ?: 0.0
            val marketCap = pair.optDouble("marketCap", pair.optDouble("fdv", 0.0))
            if (!price.isFinite() || price <= 0.0 || !liquidity.isFinite() || liquidity <= 0.0 ||
              !marketCap.isFinite() || marketCap <= 0.0) continue

            val txns5m = pair.optJSONObject("txns")?.optJSONObject("m5") ?: JSONObject()
            val volume5m = pair.optJSONObject("volume")?.optDouble("m5", 0.0) ?: 0.0
            val change5m = pair.optJSONObject("priceChange")?.optDouble("m5", 0.0) ?: 0.0
            val pairAddress = pair.optString("pairAddress")
            if (pairAddress.isBlank()) continue
            val pinnedPair = pinnedPairByMint[mint.lowercase()]
            if (pinnedPair != null && !pairAddress.equals(pinnedPair, true)) continue
            val snapshot = DexScreenerRiskSnapshot(
              mint = mint,
              pairAddress = pairAddress,
              dexId = dexId,
              priceUsd = price,
              marketCapUsd = marketCap,
              liquidityUsd = liquidity,
              volume5mUsd = volume5m.coerceAtLeast(0.0),
              buys5m = txns5m.optJSONObject("buys")?.optInt("count", 0) ?: txns5m.optInt("buys", 0),
              sells5m = txns5m.optJSONObject("sells")?.optInt("count", 0) ?: txns5m.optInt("sells", 0),
              priceChange5mPct = change5m,
              fetchedAtMillis = fetchedAt
            )
            candidates.getOrPut(mint.lowercase()) { mutableListOf() }.add(snapshot)
          }

          candidates.mapNotNull { (mint, options) ->
            // Pin one PumpSwap pair for the life of this monitor instance; never hop
            // to a different pool just because another pair becomes deeper.
            val selected = options.maxByOrNull { it.liquidityUsd } ?: return@mapNotNull null
            val pair = pinnedPairByMint.putIfAbsent(mint, selected.pairAddress) ?: selected.pairAddress
            options.firstOrNull { it.pairAddress.equals(pair, true) }?.let { mint to it }
          }.toMap()
        }
      }.getOrElse { emptyMap() }
    }
}
