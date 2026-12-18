package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.pow

data class FreeRiskSnapshot(
  val mint: String,
  val priceUsd: Double,
  val marketCapUsd: Double?,
  val liquidityUsd: Double?,
  val dexName: String,
  val pairAddress: String? = null,
  val totalSupply: Double? = null,
  val fetchedAtMillis: Long = System.currentTimeMillis()
)

data class FreeRiskBatchResponse(
  val snapshots: Map<String, FreeRiskSnapshot> = emptyMap(),
  val httpCode: Int? = null,
  val rateLimited: Boolean = false,
  val errorMessage: String? = null
)

/**
 * 100% Free Batch-30 Risk Market & Supply Client (no API key required).
 *
 * - Runs on a fixed **1 RPS (1,000ms)** schedule and supports up to **30 mints per batch**
 *   on DexScreener `/tokens/v1/solana/{mints}`, prioritizing **PumpSwap** and **Pump.fun**
 *   pools first so tokens unindexed or missing Market Cap on Jupiter Price V3 stay tracked.
 * - Also batches SPL Token / Token-2022 `getMultipleAccounts` (`jsonParsed`) on free Solana
 *   Public RPC nodes to resolve exact `totalSupply` for up to 30 mints in 1 call.
 */
class FreeRiskMarketClient(
  private val http: OkHttpClient = defaultHttpClient()
) {
  companion object {
    const val MIN_REQUEST_INTERVAL_MS = 1_000L
    const val MAX_MINTS_PER_BATCH = 30
    private const val DEXSCREENER_TOKENS_SOL_URL = "https://api.dexscreener.com/tokens/v1/solana/"
    private const val DEFAULT_429_COOLDOWN_MS = 5_000L
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val SOLANA_RPC_URLS = listOf(
      "https://solana-rpc.publicnode.com",
      "https://api.mainnet-beta.solana.com"
    )

    private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
      .connectTimeout(2_500, TimeUnit.MILLISECONDS)
      .readTimeout(3_500, TimeUnit.MILLISECONDS)
      .callTimeout(5_000, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()
  }

  private val paceMutex = Mutex()
  @Volatile private var lastRequestAtMs = 0L
  @Volatile private var rateLimitedUntilMs = 0L

  private val rpcPaceMutex = Mutex()
  @Volatile private var lastRpcRequestAtMs = 0L
  private val rpcIndex = AtomicInteger(0)
  private val rpcCooldownUntilMs = ConcurrentHashMap<String, Long>()

  private suspend fun paceDexRequest() = paceMutex.withLock {
    val now = System.currentTimeMillis()
    val intervalReadyAt = lastRequestAtMs + MIN_REQUEST_INTERVAL_MS
    val targetAt = maxOf(intervalReadyAt, rateLimitedUntilMs)
    val waitMs = (targetAt - now).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastRequestAtMs = System.currentTimeMillis()
  }

  private suspend fun paceRpcRequest() = rpcPaceMutex.withLock {
    val now = System.currentTimeMillis()
    val waitMs = ((lastRpcRequestAtMs + MIN_REQUEST_INTERVAL_MS) - now).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastRpcRequestAtMs = System.currentTimeMillis()
  }

  suspend fun fetchMarketsBatch(
    mints: List<String>,
    preferredPoolByMint: Map<String, String> = emptyMap()
  ): FreeRiskBatchResponse = withContext(Dispatchers.IO) {
    val uniqueMints = mints.map { it.trim() }
      .filter { it.isNotBlank() }
      .distinctBy { it.lowercase(Locale.US) }
      .take(MAX_MINTS_PER_BATCH)
    if (uniqueMints.isEmpty()) return@withContext FreeRiskBatchResponse()

    paceDexRequest()

    val requested = uniqueMints.associateBy { it.lowercase(Locale.US) }
    val encodedMints = uniqueMints.joinToString(",") { URLEncoder.encode(it, Charsets.UTF_8.name()) }
    val request = Request.Builder()
      .url("$DEXSCREENER_TOKENS_SOL_URL$encodedMints")
      .header("Accept", "application/json")
      .header("User-Agent", "SolBot/1.15")
      .build()

    try {
      awaitCall(http.newCall(request)) { response ->
        val code = response.code
        if (code == 429) {
          val retrySec = response.header("Retry-After")?.trim()?.toLongOrNull()
          val cooldownMs = retrySec?.times(1_000L)?.coerceIn(2_000L, 30_000L)
            ?: DEFAULT_429_COOLDOWN_MS
          rateLimitedUntilMs = System.currentTimeMillis() + cooldownMs
          return@awaitCall FreeRiskBatchResponse(
            httpCode = code,
            rateLimited = true,
            errorMessage = "Free DexScreener HTTP 429 (${cooldownMs / 1000L}s cooldown)"
          )
        }
        val bodyStr = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
          return@awaitCall FreeRiskBatchResponse(
            httpCode = code,
            errorMessage = "HTTP $code from DexScreener"
          )
        }
        val fetchedAt = System.currentTimeMillis()
        val parsed = parseDexScreenerBatchResponse(
          rawJson = bodyStr,
          requestedByLowercase = requested,
          preferredPoolByMint = preferredPoolByMint,
          fetchedAtMillis = fetchedAt
        )
        FreeRiskBatchResponse(snapshots = parsed, httpCode = code)
      }
    } catch (e: Exception) {
      FreeRiskBatchResponse(errorMessage = "${e.javaClass.simpleName}: ${e.message ?: "network error"}")
    }
  }

  /**
   * Resolves exact on-chain `totalSupply` for up to 30 Solana SPL / Token-2022 mints in
   * 1 free JSON-RPC `getMultipleAccounts` (`jsonParsed`, `processed` commitment) batch call.
   */
  suspend fun fetchBatchSupplies(mints: List<String>): Map<String, Double> =
    withContext(Dispatchers.IO) {
      val uniqueMints = mints.map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase(Locale.US) }
        .take(MAX_MINTS_PER_BATCH)
      if (uniqueMints.isEmpty()) return@withContext emptyMap()

      paceRpcRequest()

      val payload = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "getMultipleAccounts")
        put("params", JSONArray().apply {
          put(JSONArray(uniqueMints))
          put(JSONObject().apply {
            put("encoding", "jsonParsed")
            put("commitment", "processed")
          })
        })
      }.toString()

      val startIdx = rpcIndex.getAndIncrement() and Int.MAX_VALUE
      val now = System.currentTimeMillis()
      for (offset in SOLANA_RPC_URLS.indices) {
        val rpcUrl = SOLANA_RPC_URLS[(startIdx + offset) % SOLANA_RPC_URLS.size]
        val cooldown = rpcCooldownUntilMs[rpcUrl] ?: 0L
        if (now < cooldown && offset < SOLANA_RPC_URLS.lastIndex) continue

        val body = try {
          val req = Request.Builder()
            .url(rpcUrl)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
          awaitCall(http.newCall(req)) { resp ->
            if (resp.code == 429) {
              rpcCooldownUntilMs[rpcUrl] = System.currentTimeMillis() + 10_000L
              null
            } else if (resp.isSuccessful) {
              resp.body?.string()
            } else {
              null
            }
          }
        } catch (_: Exception) {
          null
        } ?: continue

        val parsed = parseMultipleMintSuppliesRpc(body, uniqueMints)
        if (parsed.isNotEmpty()) return@withContext parsed
      }
      emptyMap()
    }

  internal fun parseMultipleMintSuppliesRpc(
    rawJson: String,
    requestedMints: List<String>
  ): Map<String, Double> {
    if (rawJson.isBlank() || requestedMints.isEmpty()) return emptyMap()
    return try {
      val root = JSONObject(rawJson)
      if (root.has("error") && !root.isNull("error")) return emptyMap()
      val values = root.optJSONObject("result")?.optJSONArray("value") ?: return emptyMap()
      val result = linkedMapOf<String, Double>()
      val count = minOf(values.length(), requestedMints.size)
      for (i in 0 until count) {
        val accountObj = values.optJSONObject(i) ?: continue
        val parsedObj = accountObj.optJSONObject("data")?.optJSONObject("parsed") ?: continue
        if (!parsedObj.optString("type", "").equals("mint", ignoreCase = true)) continue
        val infoObj = parsedObj.optJSONObject("info") ?: continue
        val supplyRaw = infoObj.optString("supply", "").trim().toDoubleOrNull() ?: continue
        val decimals = infoObj.optInt("decimals", -1)
        if (supplyRaw > 0.0 && decimals in 0..18) {
          val humanSupply = supplyRaw / 10.0.pow(decimals.toDouble())
          if (humanSupply.isFinite() && humanSupply > 0.0) {
            result[requestedMints[i].lowercase(Locale.US)] = humanSupply
          }
        }
      }
      result
    } catch (_: Exception) {
      emptyMap()
    }
  }

  internal fun parseDexScreenerBatchResponse(
    rawJson: String,
    requestedByLowercase: Map<String, String>,
    preferredPoolByMint: Map<String, String> = emptyMap(),
    fetchedAtMillis: Long = System.currentTimeMillis()
  ): Map<String, FreeRiskSnapshot> {
    val trimmed = rawJson.trim()
    if (trimmed.isEmpty()) return emptyMap()
    val pairsArray = try {
      when {
        trimmed.startsWith("[") -> JSONArray(trimmed)
        trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("pairs") ?: return emptyMap()
        else -> return emptyMap()
      }
    } catch (_: Exception) {
      return emptyMap()
    }

    val bestScoreByMint = HashMap<String, Double>()
    val result = linkedMapOf<String, FreeRiskSnapshot>()

    for (i in 0 until pairsArray.length()) {
      val pair = pairsArray.optJSONObject(i) ?: continue
      if (!pair.optString("chainId").equals("solana", ignoreCase = true)) continue
      val baseToken = pair.optJSONObject("baseToken") ?: continue
      val rawMint = baseToken.optString("address").trim()
      val mintKey = rawMint.lowercase(Locale.US)
      val canonicalMint = requestedByLowercase[mintKey] ?: continue

      val priceUsd = pair.optString("priceUsd", "").trim().toDoubleOrNull()
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?: pair.optDouble("priceUsd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        ?: continue

      val liquidityUsd = pair.optJSONObject("liquidity")?.optDouble("usd", Double.NaN)
        ?.takeIf { it.isFinite() && it > 0.0 }
      val marketCapUsd = pair.optDouble("marketCap", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        ?: pair.optDouble("fdv", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
      val derivedSupply = if (marketCapUsd != null && marketCapUsd > 0.0) {
        (marketCapUsd / priceUsd).takeIf { it.isFinite() && it > 0.0 }
      } else null

      val rawDex = pair.optString("dexId", "").trim()
      val dexName = normalizeDexName(rawDex)
      val preferred = preferredPoolByMint[mintKey]?.trim().orEmpty()
      val score = pairPriorityScore(
        dexName = dexName,
        preferredPool = preferred,
        liquidityUsd = liquidityUsd ?: 0.0,
        hasMarketCap = marketCapUsd != null
      )

      val prevScore = bestScoreByMint[mintKey]
      if (prevScore == null || score > prevScore) {
        bestScoreByMint[mintKey] = score
        result[mintKey] = FreeRiskSnapshot(
          mint = canonicalMint,
          priceUsd = priceUsd,
          marketCapUsd = marketCapUsd,
          liquidityUsd = liquidityUsd,
          dexName = dexName,
          pairAddress = pair.optString("pairAddress").trim().takeIf { it.isNotBlank() },
          totalSupply = derivedSupply,
          fetchedAtMillis = fetchedAtMillis
        )
      }
    }
    return result
  }

  private fun normalizeDexName(rawDex: String): String {
    val lower = rawDex.lowercase(Locale.US)
    return when {
      lower.contains("pumpswap") || lower.contains("pump_swap") || lower.contains("pump_amm") || lower.contains("pump-amm") -> "PumpSwap"
      lower.contains("raydium") -> "Raydium"
      lower.contains("meteora") || lower.contains("dlmm") || lower.contains("damm") ||
        lower == "dbc" || lower.contains("_dbc") || lower.contains("-dbc") -> "Meteora"
      lower.contains("orca") || lower.contains("whirlpool") -> "Orca"
      lower.contains("pump") -> "Pump.fun"
      rawDex.isNotBlank() -> rawDex
      else -> "Unknown"
    }
  }

  private fun pairPriorityScore(
    dexName: String,
    preferredPool: String,
    liquidityUsd: Double,
    hasMarketCap: Boolean
  ): Double {
    var score = kotlin.math.log10((liquidityUsd + 10.0).coerceAtLeast(10.0))
    if (hasMarketCap) score += 2.0
    if (preferredPool.isNotBlank() && dexName.equals(preferredPool, ignoreCase = true)) {
      score += 100.0
    }
    when {
      dexName.equals("PumpSwap", ignoreCase = true) -> score += 50.0
      dexName.equals("Pump.fun", ignoreCase = true) -> score += 35.0
    }
    return score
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
}
