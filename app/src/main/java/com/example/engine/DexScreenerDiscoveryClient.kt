package com.example.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedHashSet
import java.util.concurrent.TimeUnit

/**
 * DexScreener REST-polling discovery fallback.
 *
 * DexScreener does not expose a public all-new-pairs migration stream. This client
 * polls its latest token-profile and boost lists, then verifies recent PumpSwap
 * pairs through token-pairs. It is intentionally treated as a delayed/indexed
 * fallback, never as a complete real-time migration feed.
 */
class DexScreenerDiscoveryClient {
  companion object {
    private const val BASE_URL = "https://api.dexscreener.com"
    private const val POLL_INTERVAL_MS = 25_000L
    private const val MAX_PAIR_LOOKUPS_PER_CYCLE = 12
    private const val MAX_PAIR_AGE_MS = 15 * 60_000L
    private const val MAX_SEEN = 5_000
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .callTimeout(12, TimeUnit.SECONDS)
    .build()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _newPairs = MutableSharedFlow<PumpPortalNewPair>(replay = 0, extraBufferCapacity = 128)
  val newPairs = _newPairs.asSharedFlow()
  private val _status = MutableStateFlow("STOPPED")
  val status = _status.asStateFlow()
  private val seen = LinkedHashSet<String>()
  @Volatile private var running = false
  private var pollingJob: Job? = null

  @Synchronized
  fun start() {
    if (running) return
    running = true
    _status.value = "STARTING • REST POLLING"
    pollingJob = scope.launch {
      while (isActive && running) {
        try {
          val discovered = pollOnce()
          _status.value = "ACTIVE • indexed PumpSwap pairs • checked $discovered tokens"
          delay(POLL_INTERVAL_MS)
        } catch (error: Throwable) {
          _status.value = "DEGRADED • ${error.message ?: "request failed"}"
          delay(45_000L)
        }
      }
    }
  }

  @Synchronized
  fun stop() {
    running = false
    pollingJob?.cancel()
    pollingJob = null
    _status.value = "STOPPED"
  }

  private suspend fun pollOnce(): Int {
    val profileSeeds = LinkedHashMap<String, JSONObject>()
    val boostedSeeds = LinkedHashMap<String, JSONObject>()
    readSeedList("$BASE_URL/token-profiles/latest/v1", profileSeeds)
    readSeedList("$BASE_URL/token-boosts/latest/v1", boostedSeeds)
    val orderedMints = buildList {
      val profileKeys = profileSeeds.keys.toList()
      val boostedKeys = boostedSeeds.keys.toList()
      val maxSize = maxOf(profileKeys.size, boostedKeys.size)
      for (index in 0 until maxSize) {
        profileKeys.getOrNull(index)?.let { add(it) }
        boostedKeys.getOrNull(index)?.let { add(it) }
      }
    }.distinct()
    val candidates = orderedMints.take(MAX_PAIR_LOOKUPS_PER_CYCLE)
      .mapNotNull { mint -> (profileSeeds[mint] ?: boostedSeeds[mint])?.let { mint to it } }
    var checked = 0
    var forwarded = 0
    val now = System.currentTimeMillis()

    for ((mint, seed) in candidates) {
      if (!running) break
      checked++
      val pairs = getJsonArray("$BASE_URL/token-pairs/v1/solana/$mint") ?: continue
      for (index in 0 until pairs.length()) {
        val pair = pairs.optJSONObject(index) ?: continue
        val dexId = pair.optString("dexId").lowercase()
        if (!dexId.contains("pumpswap")) continue

        val createdAtRaw = pair.optLong("pairCreatedAt", 0L)
        val createdAt = if (createdAtRaw in 1 until 1_000_000_000_000L) createdAtRaw * 1000L else createdAtRaw
        if (createdAt <= 0L || now - createdAt !in 0L..MAX_PAIR_AGE_MS) continue

        val pairAddress = pair.optString("pairAddress").takeIf { it.isNotBlank() } ?: continue
        val dedupeKey = "$mint:$pairAddress"
        val alreadySeen = synchronized(seen) {
          if (!seen.add(dedupeKey)) {
            true
          } else {
            if (seen.size > MAX_SEEN) seen.remove(seen.first())
            false
          }
        }
        if (alreadySeen) continue

        val base = pair.optJSONObject("baseToken")
        val quote = pair.optJSONObject("quoteToken")
        val token = when {
          base?.optString("address") == mint -> base
          quote?.optString("address") == mint -> quote
          else -> base ?: seed
        }
        val name = token?.optString("name")?.takeIf { it.isNotBlank() }
        val symbol = token?.optString("symbol")?.takeIf { it.isNotBlank() }
        _newPairs.emit(
          PumpPortalNewPair(
            mint = mint,
            pool = "PumpSwap",
            signature = "dexscreener:$pairAddress",
            cachedName = name,
            cachedSymbol = symbol
          )
        )
        forwarded++
      }
    }
    return checked
  }

  private suspend fun readSeedList(url: String, into: LinkedHashMap<String, JSONObject>) {
    val array = getJsonArray(url) ?: return
    for (index in 0 until array.length()) {
      val item = array.optJSONObject(index) ?: continue
      if (!item.optString("chainId").equals("solana", ignoreCase = true)) continue
      val mint = item.optString("tokenAddress").trim()
      if (mint.isNotBlank() && !into.containsKey(mint)) into[mint] = item
    }
  }

  private suspend fun getJsonArray(url: String): JSONArray? = withContext(Dispatchers.IO) {
    val request = Request.Builder().url(url).get().header("Accept", "application/json").build()
    http.newCall(request).execute().use { response ->
      if (!response.isSuccessful) {
        if (response.code == 429) throw IllegalStateException("HTTP 429 rate limited")
        throw IllegalStateException("HTTP ${response.code}")
      }
      val raw = response.body?.string().orEmpty()
      runCatching { JSONArray(raw) }.getOrNull()
    }
  }
}
