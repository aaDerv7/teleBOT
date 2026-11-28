package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class JupiterRiskSnapshot(
  val mint: String,
  val priceUsd: Double,
  val marketCapUsd: Double,
  val liquidityUsd: Double,
  val volume5mUsd: Double,
  val buys5m: Int,
  val sells5m: Int,
  val fetchedAtMillis: Long
)

/**
 * Dedicated Jupiter API-key lane for RISK.
 * Tokens API V2 accepts comma-separated mint addresses in one request.
 * RISK sends exactly one request per cycle, capped at 50 mints.
 */
class JupiterRiskClient(private val apiKeyProvider: () -> String?) {
  companion object {
    private const val MIN_REQUEST_INTERVAL_MS = 1_050L
    private const val MAX_MINTS_PER_BATCH = 50
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(7, TimeUnit.SECONDS)
    .build()

  private var lastRequestAtMs = 0L

  private suspend fun paceRequest() {
    val waitMs = (MIN_REQUEST_INTERVAL_MS - (System.currentTimeMillis() - lastRequestAtMs))
      .coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastRequestAtMs = System.currentTimeMillis()
  }

  suspend fun fetchMarkets(mints: List<String>): Map<String, JupiterRiskSnapshot> =
    withContext(Dispatchers.IO) {
      val key = apiKeyProvider()?.takeIf { it.isNotBlank() } ?: return@withContext emptyMap()
      val uniqueMints = mints.map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
      if (uniqueMints.isEmpty()) return@withContext emptyMap()

      // One RISK request only. Excess mints are intentionally omitted for this cycle;
      // the orchestrator rebuilds the list from current OPEN positions on the next cycle.
      val batch = uniqueMints.take(MAX_MINTS_PER_BATCH)
      if (batch.isEmpty()) return@withContext emptyMap()

      paceRequest()
      val requested = batch.associateBy { it.lowercase() }
      val query = batch.joinToString(",")
      val request = Request.Builder()
        .url("https://api.jup.ag/tokens/v2/search?query=$query")
        .header("Accept", "application/json")
        .header("x-api-key", key)
        .build()

      val result = linkedMapOf<String, JupiterRiskSnapshot>()
      runCatching {
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@use
          val tokens = JSONArray(response.body?.string().orEmpty())
          val fetchedAt = System.currentTimeMillis()
          for (i in 0 until tokens.length()) {
            val data = tokens.optJSONObject(i) ?: continue
            val mint = data.optString("id").trim()
            val canonicalMint = requested[mint.lowercase()] ?: continue
            val price = data.optDouble("usdPrice", Double.NaN)
            val marketCap = data.optDouble("mcap", Double.NaN)
            val liquidity = data.optDouble("liquidity", Double.NaN)

            // Missing/invalid fields remain unavailable. Never substitute FDV for mcap.
            // Price and market cap drive position valuation. Liquidity is an independent
            // risk signal: a missing liquidity field must not freeze a valid price/MC update.
            if (!price.isFinite() || price <= 0.0 ||
              !marketCap.isFinite() || marketCap <= 0.0) continue

            val stats5m = data.optJSONObject("stats5m") ?: JSONObject()
            result[canonicalMint.lowercase()] = JupiterRiskSnapshot(
              mint = canonicalMint,
              priceUsd = price,
              marketCapUsd = marketCap,
              liquidityUsd = if (liquidity.isFinite() && liquidity > 0.0) liquidity else 0.0,
              volume5mUsd = stats5m.optDouble("volume", 0.0).coerceAtLeast(0.0),
              buys5m = stats5m.optInt("numBuys", stats5m.optInt("buys", 0)).coerceAtLeast(0),
              sells5m = stats5m.optInt("numSells", stats5m.optInt("sells", 0)).coerceAtLeast(0),
              fetchedAtMillis = fetchedAt
            )
          }
        }
      }
      result
    }
}
