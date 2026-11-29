package com.example.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit

enum class AnalystDecision { PASS, REJECTED, PENDING, SKIPPED }

data class AnalystAuditRecord(
  val mint: String,
  val symbol: String,
  val pool: String,
  val decision: AnalystDecision,
  val riskLevel: String,
  val riskScore: Double?,
  val top10HoldersPct: Double?,
  val devHoldingPct: Double?,
  val insiderPct: Double?,
  val liquidityUsd: Double?,
  val marketCapUsd: Double?,
  val reasons: List<String>,
  val tokenName: String? = null,
  val imageUrl: String? = null,
  val predictionId: String? = null,
  val isReentryQuant: Boolean = false,
  val momentumPct: Double? = null,
  val volatilityPct: Double? = null,
  val liquidityChangePct: Double? = null,
  val marketRegime: String? = null,
  val probabilityProfit: Double? = null,
  val probabilityLoss: Double? = null,
  val expectedNetReturnPct: Double? = null,
  val quantConfidence: Double? = null,
  val orderFlowAvailable: Boolean = false,
  val checkedAtMillis: Long = System.currentTimeMillis()
)

data class RugCheckData(
  val name: String,
  val symbol: String,
  val riskLevel: String,
  val riskScore: Double?,
  val mintDisabled: Boolean?,
  val freezeDisabled: Boolean?,
  val top10HoldersPct: Double?,
  val devHoldingPct: Double?,
  val insiderPct: Double?,
  val risks: List<String>,
  val source: String = "RugCheck"
)

data class JupiterMarketData(
  val symbol: String,
  val tokenName: String? = null,
  val imageUrl: String? = null,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val priceUsd: Double?,
  val pool: String
)

enum class JupiterRequestPriority(val rank: Int) {
  NEW_MIGRATION(0),
  REENTRY(1),
  BACKGROUND(2)
}

/** A serialized, priority-aware Jupiter request lane with a configurable minimum interval. */
private class JupiterPriorityScheduler(private val minIntervalMs: Long = 1_050L) {
  private data class Waiter(
    val priority: JupiterRequestPriority,
    val sequence: Long,
    val ready: CompletableDeferred<Unit>
  )

  private val lock = Any()
  private val sequence = AtomicLong(0L)
  private val queue = PriorityQueue<Waiter>(
    compareBy<Waiter> { it.priority.rank }.thenBy { it.sequence }
  )
  private var running = false
  private var lastRequestAtMs = 0L

  suspend fun <T> execute(priority: JupiterRequestPriority, block: suspend () -> T): T {
    val waiter = Waiter(priority, sequence.incrementAndGet(), CompletableDeferred())
    synchronized(lock) {
      queue.add(waiter)
      if (!running) {
        running = true
        queue.poll()?.ready?.complete(Unit)
      }
    }
    var acquired = false
    try {
      waiter.ready.await()
      acquired = true
      val waitMs = (minIntervalMs - (System.currentTimeMillis() - lastRequestAtMs)).coerceAtLeast(0L)
      if (waitMs > 0L) kotlinx.coroutines.delay(waitMs)
      lastRequestAtMs = System.currentTimeMillis()
      return block()
    } finally {
      synchronized(lock) {
        if (!acquired && !waiter.ready.isCompleted) {
          queue.remove(waiter)
        } else {
          val next = queue.poll()
          if (next == null) running = false else next.ready.complete(Unit)
        }
      }
    }
  }
}

/** Native market/security data client. Missing fields remain unknown; they are never treated as safe. */
class NativeAnalystClient(
  private val jupiterApiKeyProvider: () -> String? = { null },
  private val rugCheckApiKeyProvider: () -> String? = { null }
) {
  private data class CachedMarket(val data: JupiterMarketData, val fetchedAtMs: Long)

  // All Analyst discovery, pending-index retries and re-entry refreshes share one
  // serialized keyless lane, paced at a minimum 2.050 seconds between requests.
  private val publicJupiterScheduler = JupiterPriorityScheduler(2_050L)
  private val marketSnapshots = ConcurrentHashMap<String, CachedMarket>()
  private val securitySnapshots = ConcurrentHashMap<String, Pair<RugCheckData, Long>>()
  private val securityLocks = ConcurrentHashMap<String, Mutex>()
  // Independent serialized audit lane; never shares Jupiter's request scheduler.
  private val securityAuditSemaphore = Semaphore(permits = 1)
  private val SECURITY_CACHE_TTL_MS = 10 * 60_000L

  /** Returns a recent Jupiter snapshot without consuming an API request slot. */
  fun cachedJupiterMarket(mint: String, maxAgeMs: Long): JupiterMarketData? {
    val cached = marketSnapshots[mint] ?: return null
    val ageMs = System.currentTimeMillis() - cached.fetchedAtMs
    return cached.data.takeIf { ageMs in 0..maxAgeMs }
  }

  // Market traffic and security audits must not share an OkHttp dispatcher/pool.
  private val http = OkHttpClient.Builder()
    .connectTimeout(7, TimeUnit.SECONDS)
    .readTimeout(9, TimeUnit.SECONDS)
    .callTimeout(10, TimeUnit.SECONDS)
    .build()

  private val securityHttp = OkHttpClient.Builder()
    .connectTimeout(3, TimeUnit.SECONDS)
    .readTimeout(4, TimeUnit.SECONDS)
    .callTimeout(5, TimeUnit.SECONDS)
    .build()

  private val lastRugCheckKeyRequestAtMs = AtomicLong(0L)
  private val rugCheckRetryIntervalMs = 1_050L
  private val rugCheckPerCoinTimeoutMs = 15_000L
  private val rugCheckKeyCooldownMs = 1_050L

  private suspend fun fetchRugCheckRequest(mint: String, apiKey: String?): RugCheckData? = withContext(Dispatchers.IO) {
    val requestBuilder = Request.Builder()
      .url("https://api.rugcheck.xyz/v1/tokens/$mint/report")
      .header("Accept", "application/json")
    apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let {
      requestBuilder.header("X-API-KEY", it)
    }
    val request = requestBuilder.build()
    runCatching {
      securityHttp.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@use null
        val root = JSONObject(response.body?.string().orEmpty())
        val token = root.optJSONObject("token") ?: JSONObject()
        val meta = root.optJSONObject("tokenMeta") ?: JSONObject()
        val holders = root.optJSONArray("topHolders") ?: JSONArray()
        val topTen = if (holders.length() == 0) null else {
          (0 until minOf(10, holders.length())).sumOf { i ->
            holders.optJSONObject(i)?.optDouble("pct", 0.0) ?: 0.0
          }
        }
        val supply = token.optDouble("supply", 0.0)
        val creatorBalance = root.optDouble("creatorBalance", Double.NaN)
        val devPct = if (supply > 0.0 && creatorBalance.isFinite()) {
          (creatorBalance / supply) * 100.0
        } else null
        val hasInsiderFlags = (0 until holders.length()).any { i ->
          holders.optJSONObject(i)?.has("insider") == true
        }
        val insiderPct = if (holders.length() == 0 || !hasInsiderFlags) null else {
          (0 until holders.length()).sumOf { i ->
            val holder = holders.optJSONObject(i) ?: JSONObject()
            if (holder.optBoolean("insider", false)) holder.optDouble("pct", 0.0) else 0.0
          }
        }
        val mintAuthority = token.opt("mintAuthority")?.toString()
          ?: root.opt("mintAuthority")?.toString()
        val freezeAuthority = token.opt("freezeAuthority")?.toString()
          ?: root.opt("freezeAuthority")?.toString()
        // Missing authority fields are UNKNOWN, not proof that authorities are disabled.
        val mintDisabled = mintAuthority?.let { it.isBlank() || it == "null" }
        val freezeDisabled = freezeAuthority?.let { it.isBlank() || it == "null" }
        val normalized = when {
          root.has("score_normalised") -> root.optDouble("score_normalised")
          root.has("scoreNormalised") -> root.optDouble("scoreNormalised")
          else -> Double.NaN
        }
        val risksArray = root.optJSONArray("risks") ?: JSONArray()
        val risks = (0 until risksArray.length()).mapNotNull { i ->
          val risk = risksArray.optJSONObject(i) ?: return@mapNotNull null
          val level = risk.optString("level").uppercase(Locale.US)
          val name = risk.optString("name").ifBlank { "Risk flag" }
          val value = risk.optString("value")
          if (value.isBlank()) "$level: $name" else "$level: $name ($value)"
        }
        val riskLevelRaw = root.optString("riskLevel").ifBlank {
          when {
            !normalized.isNaN() && normalized <= 30.0 -> "Good"
            !normalized.isNaN() && normalized <= 60.0 -> "Warn"
            !normalized.isNaN() -> "Danger"
            risksArray.length() == 0 -> "Unknown"
            (0 until risksArray.length()).any { risksArray.optJSONObject(it)?.optString("level")?.equals("danger", true) == true } -> "Danger"
            (0 until risksArray.length()).any { risksArray.optJSONObject(it)?.optString("level")?.equals("warn", true) == true } -> "Warn"
            else -> "Unknown"
          }
        }
        val parsed = RugCheckData(
          name = meta.optString("name"),
          symbol = meta.optString("symbol"),
          riskLevel = riskLevelRaw,
          riskScore = normalized.takeIf { it.isFinite() },
          mintDisabled = mintDisabled,
          freezeDisabled = freezeDisabled,
          top10HoldersPct = topTen,
          devHoldingPct = devPct,
          insiderPct = insiderPct,
          risks = risks
        )
        val hasUsableAuditData = meta.optString("name").isNotBlank() ||
          meta.optString("symbol").isNotBlank() ||
          normalized.isFinite() ||
          mintDisabled != null ||
          freezeDisabled != null ||
          topTen != null ||
          devPct != null ||
          insiderPct != null ||
          risks.isNotEmpty()
        if (hasUsableAuditData) parsed else null
      }
    }.getOrNull()
  }

  /**
   * RugCheck API-key primary with keyless fallback.
   * Keyed requests are paced at >= 1 second; one keyless fallback is attempted
   * only when the keyed request fails or returns no usable audit data.
   * Missing individual fields remain UNKNOWN and never become PASS.
   */
  suspend fun fetchRugCheck(mint: String): RugCheckData? {
    // Primary: keyless RugCheck. Keep the API-key quota for fallback only.
    val keylessResult = runCatching { fetchRugCheckRequest(mint, null) }.getOrNull()
    if (keylessResult != null) return keylessResult

    // Fallback: API key, globally paced to at most 1 request per second.
    val apiKey = rugCheckApiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val now = System.currentTimeMillis()
    val waitMs = (rugCheckKeyCooldownMs - (now - lastRugCheckKeyRequestAtMs.get())).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastRugCheckKeyRequestAtMs.set(System.currentTimeMillis())
    return runCatching { fetchRugCheckRequest(mint, apiKey) }.getOrNull()
  }

  /**
   * Independent RugCheck retry loop. Each cycle tries keyless first and uses
   * the API key only as fallback. It exits on a usable audit or cancellation.
   * This loop does not consume or wait for Jupiter market scheduler slots.
   */
  suspend fun fetchSecurityAuditWithRetry(mint: String): RugCheckData? {
    val deadline = System.currentTimeMillis() + rugCheckPerCoinTimeoutMs
    while (true) {
      currentCoroutineContext().ensureActive()
      val audit = fetchSecurityAudit(mint)
      if (audit != null) return audit
      val remainingMs = deadline - System.currentTimeMillis()
      if (remainingMs <= 0L) return null
      delay(minOf(rugCheckRetryIntervalMs, remainingMs))
    }
  }

  /**
   * Audits are cached per mint and serialized so concurrent Analyst paths
   * cannot duplicate provider calls. RugCheck is the only security provider.
   */
  suspend fun fetchSecurityAudit(mint: String): RugCheckData? {
    val now = System.currentTimeMillis()
    securitySnapshots[mint]?.let { (data, fetchedAt) ->
      if (now - fetchedAt in 0..SECURITY_CACHE_TTL_MS) return data
    }
    val lock = securityLocks.getOrPut(mint) { Mutex() }
    return lock.withLock {
      val checkedAt = System.currentTimeMillis()
      securitySnapshots[mint]?.let { (data, fetchedAt) ->
        if (checkedAt - fetchedAt in 0..SECURITY_CACHE_TTL_MS) return@withLock data
      }
      securityAuditSemaphore.withPermit {
        val result = runCatching { fetchRugCheck(mint) }.getOrNull()
        if (result != null) securitySnapshots[mint] = result to System.currentTimeMillis()
        result
      }
    }
  }

  suspend fun fetchJupiterMarket(
    mint: String,
    fallbackPool: String,
    priority: JupiterRequestPriority = JupiterRequestPriority.NEW_MIGRATION
  ): JupiterMarketData? = fetchJupiterMarketPublic(mint, fallbackPool, priority)

  /** Keyless Jupiter lane reserved for retrying tokens that are still pending indexing. */
  suspend fun fetchJupiterMarketPublic(
    mint: String,
    fallbackPool: String,
    priority: JupiterRequestPriority = JupiterRequestPriority.BACKGROUND
  ): JupiterMarketData? = withContext(Dispatchers.IO) {
    val market = publicJupiterScheduler.execute(priority) {
      val request = Request.Builder()
        .url("https://api.jup.ag/tokens/v2/search?query=$mint")
        .header("Accept", "application/json")
        .build()
      runCatching {
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@use null
          val tokens = JSONArray(response.body?.string().orEmpty())
          var token: JSONObject? = null
          for (i in 0 until tokens.length()) {
            val item = tokens.optJSONObject(i) ?: continue
            if (item.optString("id").equals(mint, true)) {
              token = item
              break
            }
          }
          val data = token ?: return@use null
          val liquidity = data.optDouble("liquidity", 0.0).coerceAtLeast(0.0)
          val marketCap = data.optDouble("mcap", Double.NaN)
          if (liquidity <= 0.0 || !marketCap.isFinite() || marketCap <= 0.0) return@use null
          JupiterMarketData(
            symbol = data.optString("symbol"),
            tokenName = data.optString("name").takeIf { it.isNotBlank() },
            imageUrl = data.optString("icon").takeIf { it.startsWith("https://") || it.startsWith("http://") },
            liquidityUsd = liquidity,
            marketCapUsd = marketCap,
            priceUsd = data.optDouble("usdPrice", Double.NaN).takeIf { it.isFinite() },
            pool = fallbackPool.ifBlank { "Unknown" }
          )
        }
      }.getOrNull()
    }
    if (market != null) marketSnapshots[mint] = CachedMarket(market, System.currentTimeMillis())
    market
  }


}
