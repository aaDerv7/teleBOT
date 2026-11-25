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
 * Dedicated Jupiter API-key lane for RISK. Requests are serialized and paced at
 * a minimum 1,050 ms. All open mints are visited sequentially; there is no
 * artificial position-count cap and no overlapping requests.
 */
class JupiterRiskClient(private val apiKeyProvider: () -> String?) {
  companion object {
    private const val MIN_REQUEST_INTERVAL_MS = 1_050L
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(7, TimeUnit.SECONDS)
    .build()

  private var lastRequestAtMs = 0L

  @Synchronized
  private suspend fun paceRequest() {
    val waitMs = (MIN_REQUEST_INTERVAL_MS - (System.currentTimeMillis() - lastRequestAtMs))
      .coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastRequestAtMs = System.currentTimeMillis()
  }

  suspend fun fetchMarkets(mints: List<String>): Map<String, JupiterRiskSnapshot> =
    withContext(Dispatchers.IO) {
      val key = apiKeyProvider()?.takeIf { it.isNotBlank() } ?: return@withContext emptyMap()
      val uniqueMints = mints.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }
      val result = linkedMapOf<String, JupiterRiskSnapshot>()

      for (mint in uniqueMints) {
        paceRequest()
        val request = Request.Builder()
          .url("https://api.jup.ag/tokens/v2/search?query=$mint")
          .header("Accept", "application/json")
          .header("x-api-key", key)
          .build()

        val snapshot = runCatching {
          http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val tokens = JSONArray(response.body?.string().orEmpty())
            var token: JSONObject? = null
            for (i in 0 until tokens.length()) {
              val candidate = tokens.optJSONObject(i) ?: continue
              if (candidate.optString("id").equals(mint, ignoreCase = true)) {
                token = candidate
                break
              }
            }
            val data = token ?: return@use null
            val price = data.optDouble("usdPrice", Double.NaN)
            val marketCap = data.optDouble("mcap", Double.NaN)
            val liquidity = data.optDouble("liquidity", Double.NaN)
            // Missing/invalid fields remain unavailable. Do not substitute FDV for market cap.
            if (!price.isFinite() || price <= 0.0 ||
              !marketCap.isFinite() || marketCap <= 0.0 ||
              !liquidity.isFinite() || liquidity <= 0.0) return@use null

            val stats5m = data.optJSONObject("stats5m") ?: JSONObject()
            val volume5m = stats5m.optDouble("volume", 0.0).coerceAtLeast(0.0)
            val buys5m = stats5m.optInt("numBuys", stats5m.optInt("buys", 0)).coerceAtLeast(0)
            val sells5m = stats5m.optInt("numSells", stats5m.optInt("sells", 0)).coerceAtLeast(0)
            JupiterRiskSnapshot(
              mint = mint,
              priceUsd = price,
              marketCapUsd = marketCap,
              liquidityUsd = liquidity,
              volume5mUsd = volume5m,
              buys5m = buys5m,
              sells5m = sells5m,
              fetchedAtMillis = System.currentTimeMillis()
            )
          }
        }.getOrNull()
        if (snapshot != null) result[mint.lowercase()] = snapshot
      }
      result
    }
}
