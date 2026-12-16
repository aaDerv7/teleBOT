package com.example.engine

import com.example.EndpointFetchStatus
import com.example.GmgnJsonAnalystParser
import com.example.SnapshotOutcome
import com.example.SnapshotStatus
import com.example.TokenAnalysisResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * GMGN Direct HTTPS / Idle-WebView Analyst Client (1 Coin = 1 GMGN Request in steady state).
 *
 * - Runs on-chain Solana SPL / Token-2022 `getAccountInfo` (`jsonParsed`, `processed` commitment)
 *   in parallel at `t = 0ms` with the single GMGN WebView `window.fetch()` call so both
 *   Mint Authority and Freeze Authority are resolved authoritatively without extra latency or
 *   extra GMGN requests.
 * - On cold start, probes `/defi/quotation/v1/tokens/sol/{mint}` and
 *   `/api/v1/mutil_window_token_info` in parallel (1 RTT) and locks [preferredLane] to the richer
 *   route so every subsequent token executes strictly 1 GMGN request.
 * - Never seeds Scout/DexScreener fallback price or liquidity before checking GMGN parsing,
 *   preventing empty/error GMGN responses from appearing as `1/2 modules` TokenInfo snapshots.
 */
class FastRestAnalystClient(
  private val sessionManagerProvider: () -> GmgnSessionManager? = { null },
  private val customTransport: GmgnTokenTransport? = null,
  private val httpClient: OkHttpClient = defaultOkHttpClient(),
  private val onChainAuthorityLookup: (suspend (String) -> OnChainAuthorityInfo?)? = null
) {
  interface GmgnTokenTransport {
    suspend fun fetchTokenInfo(mint: String, url: String, headers: Map<String, String>): HttpOutcome
    suspend fun refreshSession() {}
  }

  data class HttpOutcome(
    val body: String? = null,
    val httpCode: Int = 0,
    val cooldownMs: Long = 0L,
    val viaWebView: Boolean = false
  )

  data class OnChainAuthorityInfo(
    val isMintable: Boolean,
    val isFreezable: Boolean,
    val totalSupply: Double? = null
  )

  private enum class GmgnEndpointLane {
    TOKEN_INFO,
    QUOTATION_TOKENS,
    MUTIL_WINDOW
  }

  private data class EndpointSpec(
    val lane: GmgnEndpointLane,
    val apiPath: String,
    val fullUrl: String,
    val method: String = "GET",
    val jsonBody: String? = null
  )

  private data class LaneAttempt(
    val lane: GmgnEndpointLane,
    val spec: EndpointSpec,
    val response: HttpOutcome
  )

  private data class CachedAuthority(
    val info: OnChainAuthorityInfo,
    val expiresAtMs: Long
  )

  companion object {
    const val GMGN_BASE_URL = "https://gmgn.ai"
    const val GMGN_TOKEN_INFO_PATH_PREFIX = "/api/v1/token_info/sol/"
    const val GMGN_TOKEN_INFO_URL_PREFIX = "$GMGN_BASE_URL$GMGN_TOKEN_INFO_PATH_PREFIX"
    const val GMGN_QUOTATION_TOKENS_PATH_PREFIX = "/defi/quotation/v1/tokens/sol/"
    const val GMGN_MUTIL_WINDOW_PATH = "/api/v1/mutil_window_token_info?from_app=gmgn&app_lang=en"
    const val RATE_LIMIT_429_COOLDOWN_MS = 12_000L
    const val MIN_PACING_DELAY_MS = 220L
    const val MAX_PACING_DELAY_MS = 330L

    private const val IMMUTABLE_AUTHORITY_CACHE_MS = 300_000L
    private const val ACTIVE_AUTHORITY_CACHE_MS = 20_000L
    private const val MAX_AUTHORITY_CACHE_ENTRIES = 500
    private const val TOTAL_AUTHORITY_WAIT_BUDGET_MS = 180L
    private const val MIN_RPC_TAIL_WAIT_MS = 60L

    private val SOLANA_RPC_URLS = listOf(
      "https://solana-rpc.publicnode.com",
      "https://api.mainnet-beta.solana.com"
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun tokenInfoUrl(mint: String): String = "$GMGN_TOKEN_INFO_URL_PREFIX${mint.trim()}"
    fun tokenInfoPath(mint: String): String = "$GMGN_TOKEN_INFO_PATH_PREFIX${mint.trim()}"

    private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
      .connectTimeout(2_000, TimeUnit.MILLISECONDS)
      .readTimeout(3_000, TimeUnit.MILLISECONDS)
      .callTimeout(4_000, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()

    private fun defaultRpcHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
      .connectTimeout(1_000, TimeUnit.MILLISECONDS)
      .readTimeout(1_200, TimeUnit.MILLISECONDS)
      .callTimeout(1_800, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()
  }

  private val rpcHttpClient: OkHttpClient by lazy { defaultRpcHttpClient() }
  private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val rpcWarmStarted = AtomicBoolean(false)
  private val rpcIndex = AtomicInteger(0)
  private val rpcEndpointCooldownUntilMs = ConcurrentHashMap<String, Long>()
  private val authorityCache = ConcurrentHashMap<String, CachedAuthority>()

  private val inFlightMutex = Mutex()
  private val inFlightAnalyses = HashMap<String, CompletableDeferred<SnapshotOutcome>>()

  @Volatile private var rateLimitCooldownUntilMs = 0L
  @Volatile private var preferredLane: GmgnEndpointLane = GmgnEndpointLane.QUOTATION_TOKENS
  @Volatile private var laneLocked: Boolean = false

  fun currentCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (rateLimitCooldownUntilMs - nowMs).coerceAtLeast(0L)

  fun currentRugCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    currentCooldownRemainingMs(nowMs)

  /**
   * Pre-warms the HTTP/2 TLS socket to Solana RPC so the very first token analysis avoids a
   * cold TLS handshake while resolving Mint/Freeze authority in parallel with GMGN.
   */
  fun warmUpConnections() {
    if (!rpcWarmStarted.compareAndSet(false, true)) return
    warmScope.launch {
      runCatching {
        val body = """{"jsonrpc":"2.0","id":1,"method":"getHealth"}"""
          .toRequestBody(JSON_MEDIA_TYPE)
        val req = Request.Builder()
          .url(SOLANA_RPC_URLS.first())
          .post(body)
          .build()
        rpcHttpClient.newCall(req).execute().close()
      }
    }
  }

  suspend fun analyzeToken(
    mint: String,
    fallbackSymbol: String = "",
    fallbackPool: String = "PumpSwap",
    poolAddressHint: String? = null,
    fallbackPriceUsd: Double = 0.0,
    fallbackLiquidityUsd: Double = 0.0,
    fallbackMarketCapUsd: Double = 0.0,
    fallbackBuysCount: Int = 0,
    fallbackSellsCount: Int = 0,
    fallbackPriceChange1mPct: Double? = null,
    fallbackVolumeUsd: Double = 0.0
  ): SnapshotOutcome = withContext(Dispatchers.IO) {
    val cleanMint = mint.trim()
    var isOwner = false
    val deferred = inFlightMutex.withLock {
      inFlightAnalyses[cleanMint] ?: CompletableDeferred<SnapshotOutcome>().also { created ->
        inFlightAnalyses[cleanMint] = created
        isOwner = true
      }
    }
    if (!isOwner) return@withContext deferred.await()

    var rpcDeferred: Deferred<OnChainAuthorityInfo?>? = null
    try {
      val startMs = System.currentTimeMillis()
      val useOnChainLookup = (customTransport == null || onChainAuthorityLookup != null)
      val cachedAuthority = if (useOnChainLookup) getCachedAuthority(cleanMint, startMs) else null
      if (useOnChainLookup && cachedAuthority == null) {
        rpcDeferred = async { resolveAuthorityWithCache(cleanMint) }
      }

      var mergedGmgn = TokenAnalysisResult(contractAddress = cleanMint)
      var finalResponse = HttpOutcome()
      var finalUrl = tokenInfoUrl(cleanMint)
      var winningResponse: HttpOutcome? = null
      var winningUrl: String? = null
      var saw2xxResponse = false
      var sawUsableGmgnPayload = false
      var winningBody = ""
      var saw429Response = false

      fun processAttempt(attempt: LaneAttempt): GmgnReadiness {
        val resp = attempt.response
        if (winningResponse == null) {
          finalResponse = resp
          finalUrl = attempt.spec.fullUrl
        }

        if (resp.httpCode == 429) {
          saw429Response = true
          val cooldown = maxOf(resp.cooldownMs, RATE_LIMIT_429_COOLDOWN_MS)
          rateLimitCooldownUntilMs = maxOf(rateLimitCooldownUntilMs, System.currentTimeMillis() + cooldown)
          return evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
        }

        val body = resp.body.orEmpty()
        val isHttpSuccess = resp.httpCode in 200..299
        if (isHttpSuccess) saw2xxResponse = true
        val isCloudflareHtml = !isHttpSuccess || GmgnSessionManager.isCloudflareChallengeBody(body)
        val (isEmptyParsed, nextMerged) = if (isHttpSuccess && !isCloudflareHtml) {
          GmgnJsonAnalystParser.parseIfNonEmpty(
            current = mergedGmgn,
            url = attempt.spec.fullUrl,
            rawJson = body,
            previousPrice = mergedGmgn.info.price
          )
        } else {
          true to mergedGmgn
        }
        val isEmptyPayload = !isHttpSuccess || isCloudflareHtml || isEmptyParsed
        if (!isEmptyPayload) {
          sawUsableGmgnPayload = true
          winningBody = body
          winningResponse = resp
          winningUrl = attempt.spec.fullUrl
          finalResponse = resp
          finalUrl = attempt.spec.fullUrl
          mergedGmgn = nextMerged
        }
        return evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
      }

      if (customTransport != null) {
        val spec = endpointSpec(GmgnEndpointLane.TOKEN_INFO, cleanMint)
        processAttempt(LaneAttempt(GmgnEndpointLane.TOKEN_INFO, spec, fetchEndpoint(spec, cleanMint)))
      } else if (!laneLocked) {
        // Cold start: probe primary web endpoints concurrently in 1 RTT and lock the richer lane.
        val parallelAttempts = coroutineScope {
          val qSpec = endpointSpec(GmgnEndpointLane.QUOTATION_TOKENS, cleanMint)
          val mSpec = endpointSpec(GmgnEndpointLane.MUTIL_WINDOW, cleanMint)
          val qAsync = async { LaneAttempt(qSpec.lane, qSpec, fetchEndpoint(qSpec, cleanMint)) }
          val mAsync = async { LaneAttempt(mSpec.lane, mSpec, fetchEndpoint(mSpec, cleanMint)) }
          listOf(qAsync.await(), mAsync.await())
        }
        var bestLane: GmgnEndpointLane? = null
        var bestLaneScore = -1
        for (attempt in parallelAttempts) {
          val singleReadiness = if (attempt.response.httpCode in 200..299 &&
            !GmgnSessionManager.isCloudflareChallengeBody(attempt.response.body)
          ) {
            val (emptySingle, singleParsed) = GmgnJsonAnalystParser.parseIfNonEmpty(
              current = TokenAnalysisResult(contractAddress = cleanMint),
              url = attempt.spec.fullUrl,
              rawJson = attempt.response.body.orEmpty(),
              previousPrice = 0.0
            )
            if (!emptySingle) evaluateReadiness(singleParsed, fallbackMarketCapUsd) else null
          } else null
          processAttempt(attempt)
          if (singleReadiness != null) {
            val score = (if (singleReadiness.infoReady) 2 else 0) +
              (if (singleReadiness.securityReady) 2 else 0) +
              (if (singleReadiness.authorityReady) 1 else 0)
            if (score > bestLaneScore) {
              bestLaneScore = score
              bestLane = attempt.lane
            }
          }
        }
        val combinedReadiness = evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
        if (combinedReadiness.infoReady && combinedReadiness.securityReady && bestLane != null) {
          preferredLane = bestLane
          laneLocked = true
        } else if (!saw429Response && (!combinedReadiness.infoReady || !combinedReadiness.securityReady)) {
          val fallbackSpec = endpointSpec(GmgnEndpointLane.TOKEN_INFO, cleanMint)
          val afterFallback = processAttempt(
            LaneAttempt(fallbackSpec.lane, fallbackSpec, fetchEndpoint(fallbackSpec, cleanMint))
          )
          if (afterFallback.infoReady && afterFallback.securityReady) {
            preferredLane = GmgnEndpointLane.TOKEN_INFO
            laneLocked = true
          }
        }
      } else {
        // Warm steady state: strictly 1 GMGN Request to the locked lane.
        val primaryLane = preferredLane
        val primarySpec = endpointSpec(primaryLane, cleanMint)
        val afterPrimary = processAttempt(
          LaneAttempt(primaryLane, primarySpec, fetchEndpoint(primarySpec, cleanMint))
        )

        val needFallback = !saw429Response && (!sawUsableGmgnPayload || !afterPrimary.infoReady)
        if (needFallback) {
          laneLocked = false
          val remainingLanes = listOf(
            GmgnEndpointLane.QUOTATION_TOKENS,
            GmgnEndpointLane.MUTIL_WINDOW,
            GmgnEndpointLane.TOKEN_INFO
          ).filter { it != primaryLane }
          for (lane in remainingLanes) {
            val spec = endpointSpec(lane, cleanMint)
            val readiness = processAttempt(LaneAttempt(lane, spec, fetchEndpoint(spec, cleanMint)))
            if (saw429Response) break
            if (readiness.infoReady && readiness.securityReady) {
              preferredLane = lane
              laneLocked = true
              break
            }
          }
        }
      }

      // Merge Mint & Freeze Authority from Solana RPC if GMGN omitted or nulled authority keys.
      val needAuthorityMerge = sawUsableGmgnPayload && (
        !mergedGmgn.security.mintAuthorityChecked ||
          !mergedGmgn.security.freezeAuthorityChecked ||
          mergedGmgn.info.totalSupply <= 0.0
        )
      if (needAuthorityMerge && (cachedAuthority != null || rpcDeferred != null)) {
        val authInfo = cachedAuthority ?: run {
          val elapsedSoFar = System.currentTimeMillis() - startMs
          val tailWaitMs = (TOTAL_AUTHORITY_WAIT_BUDGET_MS - elapsedSoFar)
            .coerceIn(MIN_RPC_TAIL_WAIT_MS, TOTAL_AUTHORITY_WAIT_BUDGET_MS)
          withTimeoutOrNull(tailWaitMs) { rpcDeferred?.await() }
        }
        if (authInfo != null) {
          val sec = mergedGmgn.security
          val nextMintable = if (sec.mintAuthorityChecked) sec.isMintable else authInfo.isMintable
          val nextFreezable = if (sec.freezeAuthorityChecked) sec.isFreezable else authInfo.isFreezable
          val nextRiskStatus = when {
            nextMintable || nextFreezable -> "DANGER"
            sec.devRiskStatus == "UNKNOWN" -> "SAFE"
            else -> sec.devRiskStatus
          }
          val nextSupply = if (mergedGmgn.info.totalSupply > 0.0) {
            mergedGmgn.info.totalSupply
          } else {
            authInfo.totalSupply ?: 0.0
          }
          mergedGmgn = mergedGmgn.copy(
            info = mergedGmgn.info.copy(totalSupply = nextSupply),
            security = sec.copy(
              isMintable = nextMintable,
              isFreezable = nextFreezable,
              mintAuthorityChecked = true,
              freezeAuthorityChecked = true,
              devRiskStatus = nextRiskStatus
            )
          )
        }
      } else {
        rpcDeferred?.cancel()
      }

      val readiness = evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
      val infoReady = sawUsableGmgnPayload && readiness.infoReady
      val securityReady = sawUsableGmgnPayload && readiness.securityReady
      val anyGmgnDataReady = infoReady || securityReady

      val isRateLimited = !sawUsableGmgnPayload && (saw429Response || finalResponse.httpCode == 429)
      val isHttpError = !isRateLimited && !saw2xxResponse
      val isEmpty200 = !isRateLimited && saw2xxResponse && !anyGmgnDataReady

      val resolvedInfo = mergedGmgn.info.copy(
        symbol = mergedGmgn.info.symbol.ifBlank { fallbackSymbol },
        totalSupply = if (anyGmgnDataReady) readiness.resolvedSupply else 0.0
      )
      val resolvedPool = mergedGmgn.pool.copy(
        poolAddress = mergedGmgn.pool.poolAddress.ifBlank { poolAddressHint?.trim().orEmpty() },
        dexName = mergedGmgn.pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
          ?: fallbackPool.ifBlank { "PumpSwap" },
        liquidityDepthUsd = if (anyGmgnDataReady) {
          mergedGmgn.pool.liquidityDepthUsd.takeIf { it > 0.0 } ?: resolvedInfo.liquidity
        } else {
          0.0
        }
      )

      val completedNames = linkedSetOf<String>().apply {
        if (infoReady) add("TokenInfo & Pool")
        if (securityReady) add("Security")
      }
      val effectiveHttpStatus = when {
        isRateLimited -> 429
        anyGmgnDataReady || saw2xxResponse -> 200
        else -> finalResponse.httpCode
      }
      val previewBody = winningBody.ifBlank { finalResponse.body.orEmpty() }.take(1_200)
      val statuses = listOf(
        EndpointFetchStatus(
          key = "info",
          label = "GMGN Info & Pool",
          url = finalUrl,
          httpStatus = effectiveHttpStatus,
          ok = infoReady,
          hasData = infoReady,
          responsePreview = previewBody,
          contractAddress = cleanMint
        ),
        EndpointFetchStatus(
          key = "security",
          label = "GMGN Security",
          url = finalUrl,
          httpStatus = effectiveHttpStatus,
          ok = securityReady,
          hasData = securityReady,
          responsePreview = previewBody,
          contractAddress = cleanMint
        )
      )

      val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
      val sourceTag = if (finalResponse.viaWebView) "GMGN_WEBVIEW_FETCH" else "GMGN_DIRECT"
      val didError = isRateLimited || isHttpError || isEmpty200
      val finalStatus = when {
        completedNames.size >= 2 -> SnapshotStatus.DONE
        didError -> SnapshotStatus.ERROR
        else -> SnapshotStatus.TIMEOUT_PARTIAL
      }

      val finalResult = mergedGmgn.copy(
        contractAddress = cleanMint,
        info = resolvedInfo,
        pool = resolvedPool,
        isAnalyzing = false,
        lastUpdatedAt = System.currentTimeMillis(),
        analysisSource = sourceTag,
        snapshotStatus = finalStatus,
        snapshotCompletedModules = completedNames.size,
        snapshotTotalModules = 2,
        snapshotElapsedMs = elapsedMs,
        completedModuleNames = completedNames,
        endpointStatuses = statuses
      )

      val outcome = SnapshotOutcome(
        mint = cleanMint,
        result = finalResult,
        isTimeout = false,
        didError = didError,
        elapsedMs = elapsedMs,
        completedModules = completedNames.size,
        totalModules = 2,
        endpointStatuses = statuses,
        rawPayloadJson = winningBody.ifBlank { finalResponse.body.orEmpty() },
        isEmpty200 = isEmpty200
      )
      deferred.complete(outcome)
      outcome
    } catch (t: Throwable) {
      rpcDeferred?.cancel()
      deferred.completeExceptionally(t)
      throw t
    } finally {
      inFlightMutex.withLock {
        if (inFlightAnalyses[cleanMint] === deferred) {
          inFlightAnalyses.remove(cleanMint)
        }
      }
    }
  }

  private fun getCachedAuthority(mint: String, nowMs: Long = System.currentTimeMillis()): OnChainAuthorityInfo? {
    val cached = authorityCache[mint] ?: return null
    if (nowMs >= cached.expiresAtMs) {
      authorityCache.remove(mint, cached)
      return null
    }
    return cached.info
  }

  private suspend fun resolveAuthorityWithCache(mint: String): OnChainAuthorityInfo? {
    val info = try {
      onChainAuthorityLookup?.invoke(mint) ?: fetchSolanaMintAuthorityViaRpc(mint)
    } catch (_: Exception) {
      null
    } ?: return null

    val now = System.currentTimeMillis()
    if (authorityCache.size >= MAX_AUTHORITY_CACHE_ENTRIES) {
      authorityCache.entries.removeIf { it.value.expiresAtMs <= now }
      if (authorityCache.size >= MAX_AUTHORITY_CACHE_ENTRIES) {
        authorityCache.clear()
      }
    }
    val ttl = if (!info.isMintable && !info.isFreezable) {
      IMMUTABLE_AUTHORITY_CACHE_MS
    } else {
      ACTIVE_AUTHORITY_CACHE_MS
    }
    authorityCache[mint] = CachedAuthority(info = info, expiresAtMs = now + ttl)
    return info
  }

  private fun fetchSolanaMintAuthorityViaRpc(mint: String): OnChainAuthorityInfo? {
    val rpcPayload = JSONObject().apply {
      put("jsonrpc", "2.0")
      put("id", 1)
      put("method", "getAccountInfo")
      put("params", JSONArray().apply {
        put(mint)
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
      val cooldownUntil = rpcEndpointCooldownUntilMs[rpcUrl] ?: 0L
      if (now < cooldownUntil && offset < SOLANA_RPC_URLS.lastIndex) continue

      val body = try {
        val req = Request.Builder()
          .url(rpcUrl)
          .post(rpcPayload.toRequestBody(JSON_MEDIA_TYPE))
          .build()
        rpcHttpClient.newCall(req).execute().use { resp ->
          if (resp.code == 429) {
            rpcEndpointCooldownUntilMs[rpcUrl] = System.currentTimeMillis() + 10_000L
            null
          } else if (resp.code in 200..299) {
            resp.body?.string()
          } else {
            null
          }
        }
      } catch (_: Exception) {
        null
      } ?: continue

      val parsed = parseSolanaMintAccountRpc(body)
      if (parsed != null) return parsed
    }
    return null
  }

  private fun parseSolanaMintAccountRpc(rawJson: String): OnChainAuthorityInfo? = try {
    val root = JSONObject(rawJson)
    if (root.has("error") && !root.isNull("error")) return null
    val valueObj = root.optJSONObject("result")?.optJSONObject("value") ?: return null
    val parsedObj = valueObj.optJSONObject("data")?.optJSONObject("parsed") ?: return null
    if (!parsedObj.optString("type", "").equals("mint", ignoreCase = true)) return null
    val infoObj = parsedObj.optJSONObject("info") ?: return null
    if (infoObj.has("isInitialized") && !infoObj.optBoolean("isInitialized", true)) return null

    val mintAuthActive = !infoObj.isNull("mintAuthority") &&
      infoObj.optString("mintAuthority", "").trim().let {
        it.isNotEmpty() && !it.equals("null", ignoreCase = true)
      }
    val freezeAuthActive = !infoObj.isNull("freezeAuthority") &&
      infoObj.optString("freezeAuthority", "").trim().let {
        it.isNotEmpty() && !it.equals("null", ignoreCase = true)
      }
    val supplyRaw = infoObj.optString("supply", "").trim().toDoubleOrNull()
    val decimals = infoObj.optInt("decimals", -1)
    val totalSupply = if (supplyRaw != null && supplyRaw > 0.0 && decimals in 0..18) {
      supplyRaw / 10.0.pow(decimals.toDouble())
    } else null

    OnChainAuthorityInfo(
      isMintable = mintAuthActive,
      isFreezable = freezeAuthActive,
      totalSupply = totalSupply
    )
  } catch (_: Exception) {
    null
  }

  private data class GmgnReadiness(
    val infoReady: Boolean,
    val securityReady: Boolean,
    val authorityReady: Boolean,
    val resolvedSupply: Double
  )

  private fun evaluateReadiness(
    parsed: TokenAnalysisResult,
    fallbackMarketCapUsd: Double
  ): GmgnReadiness {
    val gmgnPrice = parsed.info.price.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val gmgnLiquidity = maxOf(
      parsed.info.liquidity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
      parsed.pool.liquidityDepthUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    )
    val gmgnCoreInfoReady = gmgnPrice > 0.0 && gmgnLiquidity > 0.0
    val resolvedSupply = parsed.info.totalSupply.takeIf { it.isFinite() && it > 0.0 }
      ?: if (gmgnCoreInfoReady && fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0) {
        fallbackMarketCapUsd / gmgnPrice
      } else {
        0.0
      }

    val infoReady = gmgnCoreInfoReady && resolvedSupply > 0.0
    val securityReady = parsed.security.top10DataAvailable ||
      parsed.security.mintAuthorityChecked ||
      parsed.security.freezeAuthorityChecked ||
      parsed.security.top10HolderPercent > 0.0 ||
      parsed.security.rugRatio > 0.0 ||
      parsed.security.devRiskStatus != "UNKNOWN" ||
      parsed.security.isLpBurned ||
      parsed.security.isMintable ||
      parsed.security.isFreezable
    val authorityReady = parsed.security.mintAuthorityChecked && parsed.security.freezeAuthorityChecked

    return GmgnReadiness(
      infoReady = infoReady,
      securityReady = securityReady,
      authorityReady = authorityReady,
      resolvedSupply = resolvedSupply
    )
  }

  private fun endpointSpec(lane: GmgnEndpointLane, cleanMint: String): EndpointSpec = when (lane) {
    GmgnEndpointLane.TOKEN_INFO -> EndpointSpec(
      lane = lane,
      apiPath = tokenInfoPath(cleanMint),
      fullUrl = tokenInfoUrl(cleanMint),
      method = "GET"
    )
    GmgnEndpointLane.QUOTATION_TOKENS -> EndpointSpec(
      lane = lane,
      apiPath = "$GMGN_QUOTATION_TOKENS_PATH_PREFIX$cleanMint",
      fullUrl = "$GMGN_BASE_URL$GMGN_QUOTATION_TOKENS_PATH_PREFIX$cleanMint",
      method = "GET"
    )
    GmgnEndpointLane.MUTIL_WINDOW -> EndpointSpec(
      lane = lane,
      apiPath = GMGN_MUTIL_WINDOW_PATH,
      fullUrl = "$GMGN_BASE_URL$GMGN_MUTIL_WINDOW_PATH",
      method = "POST",
      jsonBody = JSONObject().apply {
        put("chain", "sol")
        put("addresses", JSONArray().put(cleanMint))
      }.toString()
    )
  }

  private suspend fun fetchEndpoint(spec: EndpointSpec, cleanMint: String): HttpOutcome {
    val sessionMgr = sessionManagerProvider()

    if (customTransport != null) {
      val headers = sessionMgr?.buildDirectHeaders(cleanMint) ?: defaultDirectHeaders(cleanMint)
      val first = customTransport.fetchTokenInfo(cleanMint, spec.fullUrl, headers)
      if (first.httpCode == 403 || (first.httpCode in 200..299 && GmgnSessionManager.isCloudflareChallengeBody(first.body))) {
        customTransport.refreshSession()
        val refreshedHeaders = sessionMgr?.buildDirectHeaders(cleanMint) ?: headers
        return customTransport.fetchTokenInfo(cleanMint, spec.fullUrl, refreshedHeaders)
      }
      return first
    }

    // 1. Primary Anti-Bot lane: 1 idle gmgn.ai WebView window.fetch() (genuine Chrome TLS + cf_clearance)
    if (sessionMgr != null) {
      val webFetch = sessionMgr.fetchViaIdleWebView(spec.apiPath, spec.method, spec.jsonBody)
      if (webFetch != null && webFetch.httpCode > 0) {
        return HttpOutcome(
          body = webFetch.body,
          httpCode = webFetch.httpCode,
          cooldownMs = if (webFetch.httpCode == 429) RATE_LIMIT_429_COOLDOWN_MS else 0L,
          viaWebView = true
        )
      }
    }

    // 2. Direct HTTPS OkHttp fallback with Cookie, User-Agent, Referer, and Origin from GmgnSessionManager
    val initialHeaders = sessionMgr?.buildDirectHeaders(cleanMint) ?: defaultDirectHeaders(cleanMint)
    val first = executeOkHttpRequest(spec.fullUrl, initialHeaders, spec.method, spec.jsonBody)
    if (first.httpCode == 403 || (first.httpCode in 200..299 && GmgnSessionManager.isCloudflareChallengeBody(first.body))) {
      if (sessionMgr != null) {
        sessionMgr.refreshSession(forceReload = true)
        val refreshedWebFetch = sessionMgr.fetchViaIdleWebView(spec.apiPath, spec.method, spec.jsonBody)
        if (refreshedWebFetch != null && refreshedWebFetch.httpCode > 0) {
          return HttpOutcome(
            body = refreshedWebFetch.body,
            httpCode = refreshedWebFetch.httpCode,
            cooldownMs = if (refreshedWebFetch.httpCode == 429) RATE_LIMIT_429_COOLDOWN_MS else 0L,
            viaWebView = true
          )
        }
        val refreshedHeaders = sessionMgr.buildDirectHeaders(cleanMint)
        return executeOkHttpRequest(spec.fullUrl, refreshedHeaders, spec.method, spec.jsonBody)
      }
    }
    return first
  }

  private fun defaultDirectHeaders(mint: String): Map<String, String> = mapOf(
    "Accept" to "application/json, text/plain, */*",
    "Accept-Language" to "en-US,en;q=0.9",
    "User-Agent" to GmgnSessionManager.DESKTOP_CHROME_UA,
    "Origin" to GMGN_BASE_URL,
    "Referer" to "$GMGN_BASE_URL/sol/token/$mint"
  )

  private fun executeOkHttpRequest(
    url: String,
    headers: Map<String, String>,
    method: String = "GET",
    jsonBody: String? = null
  ): HttpOutcome = try {
    val builder = Request.Builder().url(url)
    headers.forEach { (k, v) -> builder.header(k, v) }
    if (method.equals("POST", ignoreCase = true) && jsonBody != null) {
      builder.post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
    }
    httpClient.newCall(builder.build()).execute().use { resp ->
      val code = resp.code
      val body = resp.body?.string()
      if (code == 429) {
        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
        val cooldown = maxOf(
          retrySec?.times(1_000L)?.coerceIn(RATE_LIMIT_429_COOLDOWN_MS, 60_000L) ?: RATE_LIMIT_429_COOLDOWN_MS,
          RATE_LIMIT_429_COOLDOWN_MS
        )
        HttpOutcome(body = body, httpCode = code, cooldownMs = cooldown, viaWebView = false)
      } else {
        HttpOutcome(body = body, httpCode = code, viaWebView = false)
      }
    }
  } catch (_: Exception) {
    HttpOutcome()
  }
}
