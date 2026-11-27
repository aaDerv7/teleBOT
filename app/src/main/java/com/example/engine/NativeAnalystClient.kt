package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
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
  val risks: List<String>
)

data class PumpApiMarketData(
  val symbol: String,
  val tokenName: String? = null,
  val imageUrl: String? = null,
  val liquidityUsd: Double,
  val liquidityKnown: Boolean,
  val marketCapUsd: Double,
  val priceUsd: Double?,
  val pool: String,
  val fetchedAtMillis: Long
)

/** Native market/security data client. Missing fields remain unknown; they are never treated as safe. */
class NativeAnalystClient(private val pumpApi: PumpApiStreamClient) {

  private val http = OkHttpClient.Builder()
    .connectTimeout(7, TimeUnit.SECONDS)
    .readTimeout(9, TimeUnit.SECONDS)
    .callTimeout(10, TimeUnit.SECONDS)
    .build()

  suspend fun fetchRugCheck(mint: String): RugCheckData? = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url("https://api.rugcheck.xyz/v1/tokens/$mint/report")
      .header("Accept", "application/json")
      .build()
    runCatching {
      http.newCall(request).execute().use { response ->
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

  fun cachedPumpApiMarket(mint: String, maxAgeMs: Long): PumpApiMarketData? =
    pumpApi.cachedMarket(mint, maxAgeMs)

  suspend fun fetchPumpApiMarket(
    mint: String,
    fallbackPool: String
  ): PumpApiMarketData? {
    val market = pumpApi.cachedMarket(mint, 5_000L) ?: return null
    return if (market.pool.isBlank() || market.pool.equals("Unknown", true)) {
      market.copy(pool = fallbackPool.ifBlank { "Unknown" })
    } else market
  }

  suspend fun fetchPumpApiMarketPublic(
    mint: String,
    fallbackPool: String
  ): PumpApiMarketData? = fetchPumpApiMarket(mint, fallbackPool)

}
