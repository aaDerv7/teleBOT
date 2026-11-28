package com.example.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
  val pool: String,
  val securityFallback: RugCheckData? = null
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
class NativeAnalystClient(private val jupiterApiKeyProvider: () -> String? = { null }) {
  private data class CachedMarket(val data: JupiterMarketData, val fetchedAtMs: Long)

  // All Analyst discovery, pending-index retries and re-entry refreshes share one
  // serialized keyless lane, paced at a minimum 2.050 seconds between requests.
  private val publicJupiterScheduler = JupiterPriorityScheduler(2_050L)
  private val marketSnapshots = ConcurrentHashMap<String, CachedMarket>()
  private val securitySnapshots = ConcurrentHashMap<String, Pair<RugCheckData, Long>>()
  private val securityLocks = ConcurrentHashMap<String, Mutex>()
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

  suspend fun fetchRugCheck(mint: String): RugCheckData? = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url("https://api.rugcheck.xyz/v1/tokens/$mint/report")
      .header("Accept", "application/json")
      .build()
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
        RugCheckData(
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
      }
    }.getOrNull()
  }

  /**
   * RugCheck primary with GoPlus public/keyless fallback. Audits are cached per mint
   * and serialized per mint so concurrent Analyst paths never duplicate provider calls.
   * Any provider failure remains UNKNOWN; it is never interpreted as a clean audit.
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
      val primary = runCatching { fetchRugCheck(mint) }.getOrNull()
      val result = primary ?: runCatching { fetchGoPlusPublic(mint) }.getOrNull()
      if (result != null) securitySnapshots[mint] = result to System.currentTimeMillis()
      result
    }
  }

  private suspend fun fetchGoPlusPublic(mint: String): RugCheckData? = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url("https://api.gopluslabs.io/api/v1/solana/token_security?contract_addresses=$mint")
      .header("Accept", "application/json")
      .build()
    runCatching {
      securityHttp.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@use null
        val envelope = JSONObject(response.body?.string().orEmpty())
        if (envelope.optString("code") != "1") return@use null
        val result = envelope.optJSONObject("result") ?: return@use null
        val token = result.optJSONObject(mint) ?: result.optJSONObject(mint.lowercase(Locale.US))
          ?: if (result.length() == 1) result.optJSONObject(result.keys().next()) else null
          ?: return@use null

        fun status(name: String): String? {
          val item = token.optJSONObject(name) ?: return null
          return item.optString("status").takeIf { it == "0" || it == "1" }
        }
        fun enabled(name: String): Boolean? = status(name)?.let { it == "1" }

        val mintable = enabled("mintable")
        val freezable = enabled("freezable")
        val closable = enabled("closable")
        val balanceMutable = enabled("balance_mutable_authority")
        val metadataMutable = enabled("metadata_mutable")
        val defaultState = token.optString("default_account_state").takeIf { it.isNotBlank() }
        val holders = token.optJSONArray("holders")
        val topTen = holders?.let { array ->
          if (array.length() == 0) null else (0 until minOf(10, array.length())).sumOf { i ->
            val pct = array.optJSONObject(i)?.optString("percent")?.toDoubleOrNull()
            pct?.coerceAtLeast(0.0) ?: 0.0
          } * 100.0
        }
        val recognized = listOf(mintable, freezable, closable, balanceMutable, metadataMutable)
          .any { it != null } || defaultState != null || topTen != null
        if (!recognized) return@use null

        val risks = buildList {
          if (mintable == true) add("GoPlus: mint authority/function active")
          if (freezable == true) add("GoPlus: freeze authority/function active")
          if (closable == true) add("GoPlus: token close function active")
          if (balanceMutable == true) add("GoPlus: holder balance may be mutable")
          if (metadataMutable == true) add("GoPlus: metadata is mutable")
          if (defaultState == "2") add("GoPlus: default account state is frozen")
        }
        val metadata = token.optJSONObject("metadata")
        RugCheckData(
          name = metadata?.optString("name").orEmpty(),
          symbol = metadata?.optString("symbol").orEmpty(),
          riskLevel = if (risks.isNotEmpty()) "Danger" else "Partial",
          riskScore = null,
          mintDisabled = mintable?.not(),
          freezeDisabled = freezable?.not(),
          top10HoldersPct = topTen,
          devHoldingPct = token.optString("owner_percent").toDoubleOrNull()?.times(100.0),
          insiderPct = null,
          risks = risks,
          source = "GoPlus"
        )
      }
    }.getOrNull()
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
          val audit = data.optJSONObject("audit")
          val mintDisabled = audit?.takeIf { it.has("mintAuthorityDisabled") && !it.isNull("mintAuthorityDisabled") }
            ?.optBoolean("mintAuthorityDisabled")
          val freezeDisabled = audit?.takeIf { it.has("freezeAuthorityDisabled") && !it.isNull("freezeAuthorityDisabled") }
            ?.optBoolean("freezeAuthorityDisabled")
          val topHoldersPct = audit?.optDouble("topHoldersPercentage", Double.NaN)
            ?.takeIf { it.isFinite() && it >= 0.0 }
          val devHoldingPct = audit?.optDouble("devBalancePercentage", Double.NaN)
            ?.takeIf { it.isFinite() && it >= 0.0 }
          val isSus = audit?.optBoolean("isSus", false) == true
          val hasJupiterAudit = audit != null && (
            isSus || mintDisabled != null || freezeDisabled != null ||
              topHoldersPct != null || devHoldingPct != null
          )
          val securityFallback = if (hasJupiterAudit) {
            val auditRisks = buildList {
              if (isSus) add("Jupiter flagged token as suspicious")
              if (mintDisabled == false) add("Mint authority active")
              if (freezeDisabled == false) add("Freeze authority active")
            }
            RugCheckData(
              name = data.optString("name"),
              symbol = data.optString("symbol"),
              riskLevel = if (auditRisks.isNotEmpty()) "Danger" else "Partial",
              riskScore = null,
              mintDisabled = mintDisabled,
              freezeDisabled = freezeDisabled,
              top10HoldersPct = topHoldersPct,
              devHoldingPct = devHoldingPct,
              insiderPct = null,
              risks = auditRisks,
              source = "Jupiter"
            )
          } else null
          JupiterMarketData(
            symbol = data.optString("symbol"),
            tokenName = data.optString("name").takeIf { it.isNotBlank() },
            imageUrl = data.optString("icon").takeIf { it.startsWith("https://") || it.startsWith("http://") },
            liquidityUsd = liquidity,
            marketCapUsd = marketCap,
            priceUsd = data.optDouble("usdPrice", Double.NaN).takeIf { it.isFinite() },
            pool = fallbackPool.ifBlank { "Unknown" },
            securityFallback = securityFallback
          )
        }
      }.getOrNull()
    }
    if (market != null) marketSnapshots[mint] = CachedMarket(market, System.currentTimeMillis())
    market
  }


}
