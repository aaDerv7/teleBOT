package com.example.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class JupiterRiskSnapshot(
  val mint: String,
  val priceUsd: Double,
  val liquidityUsd: Double?,
  val blockId: Long?,
  val priceChange24hPct: Double?,
  val quoteCreatedAtMillis: Long?,
  val fetchedAtMillis: Long
)

data class JupiterBatchResponse(
  val snapshots: Map<String, JupiterRiskSnapshot> = emptyMap(),
  val httpCode: Int? = null,
  val missingApiKey: Boolean = false,
  val rateLimited: Boolean = false,
  val errorMessage: String? = null,
  val cfCacheStatus: String? = null,
  val cacheAgeSeconds: Long? = null,
  val responseDate: String? = null,
  val rateLimitRemaining: Int? = null,
  val rateLimitResetEpochSeconds: Long? = null
)

/**
 * Dedicated Jupiter Price API V3 lane for RISK.
 * Endpoint: https://api.jup.ag/price/v3?ids=<mints>
 * Free plan target: max 1 request per 1,050ms, capped at 50 mint addresses per batch.
 */
class JupiterRiskClient(private val apiKeyProvider: () -> String?) {
  companion object {
    const val MIN_REQUEST_INTERVAL_MS = 1_050L
    const val MAX_MINTS_PER_BATCH = 50
    private const val PRICE_V3_BASE_URL = "https://api.jup.ag/price/v3"
    private const val DEFAULT_429_COOLDOWN_MS = 2_100L
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .callTimeout(7, TimeUnit.SECONDS)
    .build()

  private val paceMutex = Mutex()
  @Volatile private var lastRequestAtMs = 0L
  @Volatile private var rateLimitedUntilMs = 0L

  private suspend fun paceRequest() = paceMutex.withLock {
    val now = System.currentTimeMillis()
    val intervalReadyAt = lastRequestAtMs + MIN_REQUEST_INTERVAL_MS
    val targetAt = maxOf(intervalReadyAt, rateLimitedUntilMs)
    val waitMs = (targetAt - now).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastRequestAtMs = System.currentTimeMillis()
  }

  suspend fun fetchMarketsBatch(mints: List<String>): JupiterBatchResponse =
    withContext(Dispatchers.IO) {
      val key = apiKeyProvider()?.trim()?.takeIf { it.isNotBlank() }
        ?: return@withContext JupiterBatchResponse(missingApiKey = true, errorMessage = "Missing Jupiter API key")
      val uniqueMints = mints.map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
      if (uniqueMints.isEmpty()) return@withContext JupiterBatchResponse()

      val batch = uniqueMints.take(MAX_MINTS_PER_BATCH)
      paceRequest()

      val requested = batch.associateBy { it.lowercase() }
      val encodedIds = URLEncoder.encode(batch.joinToString(","), Charsets.UTF_8.name())
      // Unique monotonic cache-buster: Cloudflare default cache keys include the query string.
      // Keep the request batched; only add a distinct URL key for each poll.
      val cacheBust = System.nanoTime() / 1_000_000L
      val request = Request.Builder()
        .url("$PRICE_V3_BASE_URL?ids=$encodedIds&_cb=$cacheBust")
        .header("Accept", "application/json")
        .header("x-api-key", key)
        .build()

      try {
        awaitCall(http.newCall(request)) { response ->
          val code = response.code
          if (code == 429) {
            val retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull()
            val cooldownMs = retryAfterSeconds?.times(1_000L)?.coerceIn(1_050L, 15_000L)
              ?: DEFAULT_429_COOLDOWN_MS
            rateLimitedUntilMs = System.currentTimeMillis() + cooldownMs
            return@awaitCall JupiterBatchResponse(
              httpCode = code,
              rateLimited = true,
              errorMessage = "HTTP 429 rate limited (cooldown ${cooldownMs}ms)"
            )
          }
          if (!response.isSuccessful) {
            return@awaitCall JupiterBatchResponse(
              httpCode = code,
              errorMessage = "HTTP $code from Jupiter Price V3"
            )
          }
          val body = response.body?.string().orEmpty()
          val fetchedAt = System.currentTimeMillis()
          val snapshots = parsePriceV3Response(
            rawJson = body,
            requestedByLowercase = requested,
            fetchedAtMillis = fetchedAt
          )
          JupiterBatchResponse(
            snapshots = snapshots,
            httpCode = code,
            cfCacheStatus = response.header("CF-Cache-Status"),
            cacheAgeSeconds = response.header("Age")?.toLongOrNull(),
            responseDate = response.header("Date"),
            rateLimitRemaining = response.header("x-ratelimit-remaining")?.toIntOrNull(),
            rateLimitResetEpochSeconds = response.header("x-ratelimit-reset")?.toLongOrNull()
          )
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (e: Exception) {
        JupiterBatchResponse(errorMessage = "${e.javaClass.simpleName}: ${e.message ?: "network error"}")
      }
    }

  private suspend fun <T> awaitCall(call: Call, transform: (Response) -> T): T =
    suspendCancellableCoroutine { cont ->
      cont.invokeOnCancellation { call.cancel() }
      call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (cont.isActive) cont.resumeWith(Result.failure(e))
        }

        override fun onResponse(call: Call, response: Response) {
          response.use { res ->
            val result = runCatching { transform(res) }
            if (cont.isActive) cont.resumeWith(result)
          }
        }
      })
    }

  internal fun parsePriceV3Response(
    rawJson: String,
    requestedByLowercase: Map<String, String>,
    fetchedAtMillis: Long
  ): Map<String, JupiterRiskSnapshot> {
    if (rawJson.isBlank()) return emptyMap()
    val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyMap()
    // Price V3 returns mint keys at the top level: { "<mint>": { usdPrice, liquidity, blockId, ... } }.
    // Also tolerate a "data" envelope if a proxy/gateway wraps the payload.
    val entriesObj = if (root.has("data") && root.optJSONObject("data") != null &&
      requestedByLowercase.keys.none { key ->
        root.keys().asSequence().any { it.equals(key, ignoreCase = true) }
      }
    ) {
      root.optJSONObject("data") ?: root
    } else {
      root
    }

    val result = linkedMapOf<String, JupiterRiskSnapshot>()
    val keys = entriesObj.keys()
    while (keys.hasNext()) {
      val responseKey = keys.next()
      val canonicalMint = requestedByLowercase[responseKey.lowercase()] ?: continue
      val entry = entriesObj.optJSONObject(responseKey) ?: continue
      val price = entry.optDouble("usdPrice", Double.NaN)
      if (!price.isFinite() || price <= 0.0) continue

      val rawLiquidity = entry.optDouble("liquidity", Double.NaN)
      val liquidity = if (rawLiquidity.isFinite() && rawLiquidity > 0.0) rawLiquidity else null

      val blockId = if (entry.has("blockId") && !entry.isNull("blockId")) {
        entry.optLong("blockId", -1L).takeIf { it > 0L }
      } else null

      val rawChange24h = entry.optDouble("priceChange24h", Double.NaN)
      val priceChange24h = if (rawChange24h.isFinite()) rawChange24h else null

      val quoteCreatedAt = entry.optString("createdAt", "").trim()
        .takeIf { it.isNotBlank() }
        ?.let { iso -> runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() }

      result[canonicalMint.lowercase()] = JupiterRiskSnapshot(
        mint = canonicalMint,
        priceUsd = price,
        liquidityUsd = liquidity,
        blockId = blockId,
        priceChange24hPct = priceChange24h,
        quoteCreatedAtMillis = quoteCreatedAt,
        fetchedAtMillis = fetchedAtMillis
      )
    }
    return result
  }
}
