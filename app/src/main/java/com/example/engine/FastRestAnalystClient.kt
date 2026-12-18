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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.pow
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * GMGN Direct HTTPS / Idle-WebView Analyst Client (1 Coin = 1 GMGN Request in steady state)
 * paired with parallel `api.mainnet-beta.solana.com` Mint/Freeze Authority & totalSupply lookup.
 *
 * - Runs `api.mainnet-beta.solana.com` concurrently with (or slightly ahead of) GMGN at up to
 *   5 RPS (`200ms` spacing) with in-memory caching so authority checks add zero latency.
 * - Makes zero Solana PublicNode RPC requests so PublicNode rate-limit quota remains 100%
 *   dedicated to RISK monitoring.
 * - On cold start, probes `/defi/quotation/v1/tokens/sol/{mint}` and
 *   `/api/v1/mutil_window_token_info` (or `token_info`) and locks [preferredLane] to the richer
 *   route so every subsequent token executes strictly 1 GMGN request.
 * - Never seeds Scout/DexScreener fallback price or liquidity before checking GMGN parsing,
 *   preventing empty/error GMGN responses from appearing as `1/2 modules` TokenInfo snapshots.
 */
class FastRestAnalystClient(
  private val sessionManagerProvider: () -> GmgnSessionManager? = { null },
  private val customTransport: GmgnTokenTransport? = null,
  private val httpClient: OkHttpClient = defaultOkHttpClient(),
  private val rpcHttpClient: OkHttpClient = defaultRpcOkHttpClient(),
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

  data class BatchTokenRequest(
    val mint: String,
    val fallbackSymbol: String = "",
    val fallbackPool: String = "",
    val poolAddressHint: String? = null,
    val fallbackPriceUsd: Double = 0.0,
    val fallbackLiquidityUsd: Double = 0.0,
    val fallbackMarketCapUsd: Double = 0.0,
    val fallbackBuysCount: Int = 0,
    val fallbackSellsCount: Int = 0,
    val fallbackVolumeUsd: Double = 0.0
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
    const val MIN_PACING_DELAY_MS = 380L
    const val MAX_PACING_DELAY_MS = 520L
    const val ADAPTIVE_PENALTY_STEP_MS = 250L
    const val ADAPTIVE_MAX_PENALTY_LEVEL = 4
    const val ADAPTIVE_RECOVERY_SUCCESS_COUNT = 6
    const val MAX_MUTIL_WINDOW_BATCH_SIZE = 8
    const val SOLANA_MAINNET_BETA_RPC_URL = "https://api.mainnet-beta.solana.com"
    const val RPC_MIN_INTERVAL_MS = 200L // 5 RPS cap for mainnet-beta authority lookups
    const val RPC_429_COOLDOWN_MS = 10_000L

    private const val RPC_MAX_COOLDOWN_MS = 30_000L
    private const val IMMUTABLE_AUTHORITY_CACHE_MS = 300_000L
    private const val ACTIVE_AUTHORITY_CACHE_MS = 20_000L
    private const val MAX_AUTHORITY_CACHE_ENTRIES = 500
    private const val TOTAL_AUTHORITY_WAIT_BUDGET_MS = 180L
    private const val MIN_RPC_TAIL_WAIT_MS = 60L

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun tokenInfoUrl(mint: String): String = "$GMGN_TOKEN_INFO_URL_PREFIX${mint.trim()}"
    fun tokenInfoPath(mint: String): String = "$GMGN_TOKEN_INFO_PATH_PREFIX${mint.trim()}"

    internal fun parseSolanaMintAccountValue(value: JSONObject?): OnChainAuthorityInfo? {
      return try {
        val info = value?.optJSONObject("data")
          ?.optJSONObject("parsed")
          ?.optJSONObject("info")
          ?: return null

        val mintAuthority = info.opt("mintAuthority")
          ?.takeUnless { it === JSONObject.NULL }
          ?.toString()
          ?.trim()
          ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val freezeAuthority = info.opt("freezeAuthority")
          ?.takeUnless { it === JSONObject.NULL }
          ?.toString()
          ?.trim()
          ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

        val rawSupply = info.optString("supply", "").trim().toDoubleOrNull()
        val decimals = info.optInt("decimals", -1)
        val totalSupply = if (rawSupply != null && rawSupply > 0.0 && decimals in 0..18) {
          rawSupply / 10.0.pow(decimals)
        } else {
          null
        }

        OnChainAuthorityInfo(
          isMintable = mintAuthority != null,
          isFreezable = freezeAuthority != null,
          totalSupply = totalSupply
        )
      } catch (_: Exception) {
        null
      }
    }

    internal fun parseSolanaMintAccountRpc(body: String): OnChainAuthorityInfo? {
      if (body.isBlank()) return null
      return try {
        val root = JSONObject(body)
        if (root.optJSONObject("error") != null) return null
        val value = root.optJSONObject("result")?.optJSONObject("value") ?: return null
        parseSolanaMintAccountValue(value)
      } catch (_: Exception) {
        null
      }
    }

    internal fun parseSolanaMintsBatchRpc(body: String, mints: List<String>): Map<String, OnChainAuthorityInfo> {
      if (body.isBlank() || mints.isEmpty()) return emptyMap()
      return try {
        val root = JSONObject(body)
        if (root.optJSONObject("error") != null) return emptyMap()
        val values = root.optJSONObject("result")?.optJSONArray("value") ?: return emptyMap()
        val out = linkedMapOf<String, OnChainAuthorityInfo>()
        val count = minOf(values.length(), mints.size)
        for (i in 0 until count) {
          val info = parseSolanaMintAccountValue(values.optJSONObject(i)) ?: continue
          out[mints[i]] = info
        }
        out
      } catch (_: Exception) {
        emptyMap()
      }
    }

    private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
      .connectTimeout(2_000, TimeUnit.MILLISECONDS)
      .readTimeout(3_000, TimeUnit.MILLISECONDS)
      .callTimeout(4_000, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()

    private fun defaultRpcOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
      .connectTimeout(1_200, TimeUnit.MILLISECONDS)
      .readTimeout(1_600, TimeUnit.MILLISECONDS)
      .callTimeout(2_000, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()
  }

  private val authorityCache = ConcurrentHashMap<String, CachedAuthority>()
  private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private val inFlightMutex = Mutex()
  private val inFlightAnalyses = HashMap<String, CompletableDeferred<SnapshotOutcome>>()
  private val gmgnRequestPaceMutex = Mutex()
  @Volatile private var lastGmgnOutboundAtMs = 0L
  private val rpcPaceMutex = Mutex()
  @Volatile private var lastRpcOutboundAtMs = 0L
  @Volatile private var rpcCooldownUntilMs = 0L
  @Volatile private var rpcWarmStarted = false

  @Volatile private var rateLimitCooldownUntilMs = 0L
  @Volatile private var consecutive429Count = 0
  @Volatile private var adaptivePenaltyLevel = 0
  @Volatile private var consecutiveSuccessForRecovery = 0
  @Volatile private var preferredLane: GmgnEndpointLane = GmgnEndpointLane.QUOTATION_TOKENS
  @Volatile private var laneLocked: Boolean = false

  fun currentCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (rateLimitCooldownUntilMs - nowMs).coerceAtLeast(0L)

  fun currentRugCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    currentCooldownRemainingMs(nowMs)

  internal fun currentAdaptivePenaltyLevel(): Int = adaptivePenaltyLevel

  fun currentMinPacingIntervalMs(): Long =
    MIN_PACING_DELAY_MS + (adaptivePenaltyLevel * ADAPTIVE_PENALTY_STEP_MS)

  fun recommendedPacingDelayMs(): Long {
    val penaltyMs = adaptivePenaltyLevel * ADAPTIVE_PENALTY_STEP_MS
    val minDelay = MIN_PACING_DELAY_MS + penaltyMs
    val maxDelay = MAX_PACING_DELAY_MS + penaltyMs
    return kotlin.random.Random.nextLong(minDelay, maxDelay + 1L)
  }

  /**
   * Pre-warms TLS/HTTP2 socket to `api.mainnet-beta.solana.com` once.
   * Never touches Solana PublicNode so RISK RPC quota stays 100% isolated.
   */
  fun warmUpConnections() {
    if (customTransport != null || rpcWarmStarted) return
    rpcWarmStarted = true
    warmScope.launch {
      runCatching {
        val payload = """{"jsonrpc":"2.0","id":1,"method":"getHealth"}"""
        val req = Request.Builder()
          .url(SOLANA_MAINNET_BETA_RPC_URL)
          .post(payload.toRequestBody(JSON_MEDIA_TYPE))
          .build()
        rpcHttpClient.newCall(req).execute().use { /* warm socket only */ }
      }
    }
  }

  suspend fun analyzeToken(
    mint: String,
    fallbackSymbol: String = "",
    fallbackPool: String = "",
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
      val useOnChainLookup = (customTransport == null) || (onChainAuthorityLookup != null)
      val cachedAuthority = if (useOnChainLookup) getCachedAuthority(cleanMint, startMs) else null
      if (useOnChainLookup && cachedAuthority == null) {
        // Launch mainnet-beta RPC immediately so it runs concurrently with (or slightly ahead of) GMGN.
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
          consecutive429Count = (consecutive429Count + 1).coerceAtMost(3)
          adaptivePenaltyLevel = (adaptivePenaltyLevel + 1).coerceAtMost(ADAPTIVE_MAX_PENALTY_LEVEL)
          consecutiveSuccessForRecovery = 0
          val escalatedCooldown = (RATE_LIMIT_429_COOLDOWN_MS * consecutive429Count).coerceAtMost(36_000L)
          val cooldown = maxOf(resp.cooldownMs, escalatedCooldown)
          rateLimitCooldownUntilMs = maxOf(rateLimitCooldownUntilMs, System.currentTimeMillis() + cooldown)
          return evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
        }

        val body = resp.body.orEmpty()
        val isHttpSuccess = resp.httpCode in 200..299
        if (isHttpSuccess) {
          saw2xxResponse = true
          consecutive429Count = 0
        }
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
          if (adaptivePenaltyLevel > 0) {
            consecutiveSuccessForRecovery++
            if (consecutiveSuccessForRecovery >= ADAPTIVE_RECOVERY_SUCCESS_COUNT) {
              adaptivePenaltyLevel = (adaptivePenaltyLevel - 1).coerceAtLeast(0)
              consecutiveSuccessForRecovery = 0
            }
          }
        }
        return evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
      }

      if (customTransport != null) {
        val spec = endpointSpec(GmgnEndpointLane.TOKEN_INFO, cleanMint)
        processAttempt(LaneAttempt(GmgnEndpointLane.TOKEN_INFO, spec, fetchEndpoint(spec, cleanMint)))
      } else if (!laneLocked) {
        // Probe single fastest lane first; lock immediately on any usable payload so missing
        // supply/authority fields (filled by mainnet-beta RPC) never trigger 2-3x GMGN bursts.
        val firstSpec = endpointSpec(preferredLane, cleanMint)
        processAttempt(
          LaneAttempt(firstSpec.lane, firstSpec, fetchEndpoint(firstSpec, cleanMint))
        )
        if (sawUsableGmgnPayload) {
          laneLocked = true
        } else if (!saw429Response && adaptivePenaltyLevel == 0) {
          // Probe at most 1 alternate lane when the primary lane returned no usable payload.
          val fallbackLane = listOf(
            GmgnEndpointLane.MUTIL_WINDOW,
            GmgnEndpointLane.TOKEN_INFO
          ).firstOrNull { it != preferredLane }
          if (fallbackLane != null) {
            val spec = endpointSpec(fallbackLane, cleanMint)
            processAttempt(LaneAttempt(fallbackLane, spec, fetchEndpoint(spec, cleanMint)))
            if (sawUsableGmgnPayload) {
              preferredLane = fallbackLane
              laneLocked = true
            }
          }
        }
      } else {
        // Warm steady state: strictly 1 GMGN Request to the locked lane.
        val primaryLane = preferredLane
        val primarySpec = endpointSpec(primaryLane, cleanMint)
        processAttempt(
          LaneAttempt(primaryLane, primarySpec, fetchEndpoint(primarySpec, cleanMint))
        )

        // Never unlock or fan out on missing secondary fields — only try 1 alternate lane if
        // GMGN returned no usable payload at all and we are not in adaptive 429 slowdown.
        if (!saw429Response && !sawUsableGmgnPayload && adaptivePenaltyLevel == 0) {
          val fallbackLane = listOf(
            GmgnEndpointLane.QUOTATION_TOKENS,
            GmgnEndpointLane.MUTIL_WINDOW,
            GmgnEndpointLane.TOKEN_INFO
          ).firstOrNull { it != primaryLane }
          if (fallbackLane != null) {
            val spec = endpointSpec(fallbackLane, cleanMint)
            processAttempt(LaneAttempt(fallbackLane, spec, fetchEndpoint(spec, cleanMint)))
            if (sawUsableGmgnPayload) {
              preferredLane = fallbackLane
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
          ?: fallbackPool.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
          ?: "Unknown",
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

  /**
   * Batches up to [MAX_MUTIL_WINDOW_BATCH_SIZE] (8) Scout candidates into **1** GMGN
   * `POST /api/v1/mutil_window_token_info` request alongside **1** Solana RPC
   * `getMultipleAccounts` (`jsonParsed`) call on `api.mainnet-beta.solana.com`.
   * Reduces GMGN request volume by ~85% for bulk Trending feeds.
   */
  suspend fun analyzeTokensBatch(
    requests: List<BatchTokenRequest>
  ): Map<String, SnapshotOutcome> = withContext(Dispatchers.IO) {
    val deduped = requests
      .map { it.copy(mint = it.mint.trim()) }
      .filter { it.mint.isNotEmpty() }
      .distinctBy { it.mint.lowercase(Locale.US) }
    if (deduped.isEmpty()) return@withContext emptyMap()

    val results = linkedMapOf<String, SnapshotOutcome>()
    for (chunk in deduped.chunked(MAX_MUTIL_WINDOW_BATCH_SIZE)) {
      if (chunk.size == 1) {
        val single = chunk.first()
        results[single.mint.lowercase(Locale.US)] = analyzeToken(
          mint = single.mint,
          fallbackSymbol = single.fallbackSymbol,
          fallbackPool = single.fallbackPool,
          poolAddressHint = single.poolAddressHint,
          fallbackPriceUsd = single.fallbackPriceUsd,
          fallbackLiquidityUsd = single.fallbackLiquidityUsd,
          fallbackMarketCapUsd = single.fallbackMarketCapUsd,
          fallbackBuysCount = single.fallbackBuysCount,
          fallbackSellsCount = single.fallbackSellsCount,
          fallbackVolumeUsd = single.fallbackVolumeUsd
        )
        continue
      }

      val startMs = System.currentTimeMillis()
      val useOnChainLookup = (customTransport == null) || (onChainAuthorityLookup != null)
      val cachedAuthorities = mutableMapOf<String, OnChainAuthorityInfo>()
      val uncachedMints = ArrayList<String>(chunk.size)
      if (useOnChainLookup) {
        for (req in chunk) {
          val cached = getCachedAuthority(req.mint, startMs)
          if (cached != null) {
            cachedAuthorities[req.mint] = cached
          } else {
            uncachedMints += req.mint
          }
        }
      }
      val rpcBatchDeferred = if (useOnChainLookup && uncachedMints.isNotEmpty()) {
        async { fetchMintsAuthorityBatch(uncachedMints) }
      } else null

      val chunkMints = chunk.map { it.mint }
      val batchSpec = mutilWindowBatchSpec(chunkMints)
      val batchResp = try {
        fetchEndpoint(batchSpec, chunkMints.first())
      } catch (t: Throwable) {
        rpcBatchDeferred?.cancel()
        throw t
      }

      val is429 = batchResp.httpCode == 429
      val body = batchResp.body.orEmpty()
      val isHttpSuccess = batchResp.httpCode in 200..299
      val isCloudflareHtml = !isHttpSuccess || GmgnSessionManager.isCloudflareChallengeBody(body)

      if (is429) {
        consecutive429Count = (consecutive429Count + 1).coerceAtMost(3)
        adaptivePenaltyLevel = (adaptivePenaltyLevel + 1).coerceAtMost(ADAPTIVE_MAX_PENALTY_LEVEL)
        consecutiveSuccessForRecovery = 0
        val escalatedCooldown = (RATE_LIMIT_429_COOLDOWN_MS * consecutive429Count).coerceAtMost(36_000L)
        val cooldown = maxOf(batchResp.cooldownMs, escalatedCooldown)
        rateLimitCooldownUntilMs = maxOf(rateLimitCooldownUntilMs, System.currentTimeMillis() + cooldown)
      } else if (isHttpSuccess && !isCloudflareHtml) {
        consecutive429Count = 0
      }

      val perMintPayloads = if (!is429 && isHttpSuccess && !isCloudflareHtml) {
        GmgnJsonAnalystParser.extractBatchTokenPayloads(body, chunkMints)
      } else {
        emptyMap()
      }

      val needAnyAuthority = perMintPayloads.isNotEmpty()
      val batchAuthorities = if (needAnyAuthority && rpcBatchDeferred != null) {
        val elapsedSoFar = System.currentTimeMillis() - startMs
        val tailWaitMs = (TOTAL_AUTHORITY_WAIT_BUDGET_MS - elapsedSoFar)
          .coerceIn(MIN_RPC_TAIL_WAIT_MS, TOTAL_AUTHORITY_WAIT_BUDGET_MS)
        withTimeoutOrNull(tailWaitMs) { rpcBatchDeferred.await() }.orEmpty()
      } else {
        rpcBatchDeferred?.cancel()
        emptyMap()
      }
      val allAuthorities = cachedAuthorities + batchAuthorities

      var batchSawUsable = false
      val batchSourceTag = if (batchResp.viaWebView) "GMGN_WEBVIEW_FETCH" else "GMGN_DIRECT"
      val nowEndMs = System.currentTimeMillis()
      val elapsedMs = (nowEndMs - startMs).coerceAtLeast(1L)

      for (req in chunk) {
        val mintKey = req.mint.lowercase(Locale.US)
        val mintJson = perMintPayloads[mintKey]
        var mergedGmgn = TokenAnalysisResult(contractAddress = req.mint)
        var sawUsableMint = false
        if (mintJson != null) {
          val (isEmptyParsed, parsedMint) = GmgnJsonAnalystParser.parseIfNonEmpty(
            current = mergedGmgn,
            url = batchSpec.fullUrl,
            rawJson = mintJson,
            previousPrice = 0.0
          )
          if (!isEmptyParsed) {
            mergedGmgn = parsedMint
            sawUsableMint = true
          }
        }

        if (sawUsableMint) {
          val needMintAuth = !mergedGmgn.security.mintAuthorityChecked ||
            !mergedGmgn.security.freezeAuthorityChecked ||
            mergedGmgn.info.totalSupply <= 0.0
          val authInfo = if (needMintAuth) allAuthorities[req.mint] else null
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
        }

        val readiness = evaluateReadiness(mergedGmgn, req.fallbackMarketCapUsd)
        val infoReady = sawUsableMint && readiness.infoReady
        val securityReady = sawUsableMint && readiness.securityReady
        val anyDataReady = infoReady || securityReady
        if (anyDataReady) batchSawUsable = true

        val isRateLimited = is429 && !anyDataReady
        val isHttpError = !isRateLimited && (!isHttpSuccess || isCloudflareHtml)
        val isEmpty200 = !isRateLimited && isHttpSuccess && !isCloudflareHtml && !anyDataReady

        val resolvedInfo = mergedGmgn.info.copy(
          symbol = mergedGmgn.info.symbol.ifBlank { req.fallbackSymbol },
          totalSupply = if (anyDataReady) readiness.resolvedSupply else 0.0
        )
        val resolvedPool = mergedGmgn.pool.copy(
          poolAddress = mergedGmgn.pool.poolAddress.ifBlank { req.poolAddressHint?.trim().orEmpty() },
          dexName = mergedGmgn.pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
            ?: req.fallbackPool.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
            ?: "Unknown",
          liquidityDepthUsd = if (anyDataReady) {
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
          anyDataReady || (isHttpSuccess && !isCloudflareHtml) -> 200
          else -> batchResp.httpCode
        }
        val previewBody = (mintJson ?: body).take(1_200)
        val statuses = listOf(
          EndpointFetchStatus(
            key = "info",
            label = "GMGN Info & Pool (Batch)",
            url = batchSpec.fullUrl,
            httpStatus = effectiveHttpStatus,
            ok = infoReady,
            hasData = infoReady,
            responsePreview = previewBody,
            contractAddress = req.mint
          ),
          EndpointFetchStatus(
            key = "security",
            label = "GMGN Security (Batch)",
            url = batchSpec.fullUrl,
            httpStatus = effectiveHttpStatus,
            ok = securityReady,
            hasData = securityReady,
            responsePreview = previewBody,
            contractAddress = req.mint
          )
        )
        val didError = isRateLimited || isHttpError || isEmpty200
        val finalStatus = when {
          completedNames.size >= 2 -> SnapshotStatus.DONE
          didError -> SnapshotStatus.ERROR
          else -> SnapshotStatus.TIMEOUT_PARTIAL
        }
        val finalResult = mergedGmgn.copy(
          contractAddress = req.mint,
          info = resolvedInfo,
          pool = resolvedPool,
          isAnalyzing = false,
          lastUpdatedAt = nowEndMs,
          analysisSource = batchSourceTag,
          snapshotStatus = finalStatus,
          snapshotCompletedModules = completedNames.size,
          snapshotTotalModules = 2,
          snapshotElapsedMs = elapsedMs,
          completedModuleNames = completedNames,
          endpointStatuses = statuses
        )
        results[mintKey] = SnapshotOutcome(
          mint = req.mint,
          result = finalResult,
          isTimeout = false,
          didError = didError,
          elapsedMs = elapsedMs,
          completedModules = completedNames.size,
          totalModules = 2,
          endpointStatuses = statuses,
          rawPayloadJson = mintJson ?: body,
          isEmpty200 = isEmpty200
        )
      }

      if (batchSawUsable && adaptivePenaltyLevel > 0) {
        consecutiveSuccessForRecovery++
        if (consecutiveSuccessForRecovery >= ADAPTIVE_RECOVERY_SUCCESS_COUNT) {
          adaptivePenaltyLevel = (adaptivePenaltyLevel - 1).coerceAtLeast(0)
          consecutiveSuccessForRecovery = 0
        }
      }
    }

    results
  }

  private fun mutilWindowBatchSpec(mints: List<String>): EndpointSpec = EndpointSpec(
    lane = GmgnEndpointLane.MUTIL_WINDOW,
    apiPath = GMGN_MUTIL_WINDOW_PATH,
    fullUrl = "$GMGN_BASE_URL$GMGN_MUTIL_WINDOW_PATH",
    method = "POST",
    jsonBody = JSONObject().apply {
      put("chain", "sol")
      put("addresses", JSONArray(mints))
    }.toString()
  )

  private fun getCachedAuthority(mint: String, nowMs: Long = System.currentTimeMillis()): OnChainAuthorityInfo? {
    val cached = authorityCache[mint] ?: return null
    if (nowMs >= cached.expiresAtMs) {
      authorityCache.remove(mint, cached)
      return null
    }
    return cached.info
  }

  private fun cacheAuthorityEntry(mint: String, info: OnChainAuthorityInfo) {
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
  }

  private suspend fun fetchMintsAuthorityBatch(mints: List<String>): Map<String, OnChainAuthorityInfo> {
    if (mints.isEmpty()) return emptyMap()
    val customLookup = onChainAuthorityLookup
    if (customLookup != null) {
      val resolved = linkedMapOf<String, OnChainAuthorityInfo>()
      for (m in mints) {
        val info = runCatching { customLookup.invoke(m) }.getOrNull() ?: continue
        cacheAuthorityEntry(m, info)
        resolved[m] = info
      }
      return resolved
    }
    if (System.currentTimeMillis() < rpcCooldownUntilMs) return emptyMap()
    if (!paceOutboundRpcCall()) return emptyMap()

    val payload = JSONObject().apply {
      put("jsonrpc", "2.0")
      put("id", 1)
      put("method", "getMultipleAccounts")
      put(
        "params",
        JSONArray()
          .put(JSONArray(mints))
          .put(
            JSONObject()
              .put("encoding", "jsonParsed")
              .put("commitment", "confirmed")
          )
      )
    }.toString()

    return try {
      val req = Request.Builder()
        .url(SOLANA_MAINNET_BETA_RPC_URL)
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .build()
      rpcHttpClient.newCall(req).execute().use { resp ->
        if (resp.code == 429) {
          val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
          val cooldown = (retrySec?.times(1_000L) ?: RPC_429_COOLDOWN_MS)
            .coerceIn(RPC_429_COOLDOWN_MS, RPC_MAX_COOLDOWN_MS)
          rpcCooldownUntilMs = maxOf(rpcCooldownUntilMs, System.currentTimeMillis() + cooldown)
          return emptyMap()
        }
        if (!resp.isSuccessful) return emptyMap()
        val body = resp.body?.string().orEmpty()
        if (body.isBlank()) return emptyMap()
        val errObj = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        if (errObj != null) {
          val code = errObj.optInt("code", 0)
          val msg = errObj.optString("message", "")
          if (code == 429 || msg.contains("rate", ignoreCase = true) || msg.contains("limit", ignoreCase = true)) {
            rpcCooldownUntilMs = maxOf(rpcCooldownUntilMs, System.currentTimeMillis() + RPC_429_COOLDOWN_MS)
          }
          return emptyMap()
        }
        val parsed = parseSolanaMintsBatchRpc(body, mints)
        parsed.forEach { (mint, info) -> cacheAuthorityEntry(mint, info) }
        parsed
      }
    } catch (_: Exception) {
      emptyMap()
    }
  }

  private suspend fun resolveAuthorityWithCache(mint: String): OnChainAuthorityInfo? {
    val info = try {
      if (onChainAuthorityLookup != null) {
        onChainAuthorityLookup.invoke(mint)
      } else {
        fetchSolanaMintAuthorityViaRpc(mint)
      }
    } catch (_: Exception) {
      null
    } ?: return null

    cacheAuthorityEntry(mint, info)
    return info
  }

  private suspend fun paceOutboundRpcCall(): Boolean = rpcPaceMutex.withLock {
    val now = System.currentTimeMillis()
    if (now < rpcCooldownUntilMs) return false
    val waitMs = ((lastRpcOutboundAtMs + RPC_MIN_INTERVAL_MS) - now).coerceAtLeast(0L)
    if (waitMs > 0L) kotlinx.coroutines.delay(waitMs)
    val afterWait = System.currentTimeMillis()
    if (afterWait < rpcCooldownUntilMs) return false
    lastRpcOutboundAtMs = afterWait
    true
  }

  private suspend fun fetchSolanaMintAuthorityViaRpc(mint: String): OnChainAuthorityInfo? {
    if (System.currentTimeMillis() < rpcCooldownUntilMs) return null
    if (!paceOutboundRpcCall()) return null

    val payload = JSONObject().apply {
      put("jsonrpc", "2.0")
      put("id", 1)
      put("method", "getAccountInfo")
      put(
        "params",
        JSONArray()
          .put(mint)
          .put(
            JSONObject()
              .put("encoding", "jsonParsed")
              .put("commitment", "confirmed")
          )
      )
    }.toString()

    return try {
      val req = Request.Builder()
        .url(SOLANA_MAINNET_BETA_RPC_URL)
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .build()
      rpcHttpClient.newCall(req).execute().use { resp ->
        if (resp.code == 429) {
          val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
          val cooldown = (retrySec?.times(1_000L) ?: RPC_429_COOLDOWN_MS)
            .coerceIn(RPC_429_COOLDOWN_MS, RPC_MAX_COOLDOWN_MS)
          rpcCooldownUntilMs = maxOf(rpcCooldownUntilMs, System.currentTimeMillis() + cooldown)
          return null
        }
        if (!resp.isSuccessful) return null
        val body = resp.body?.string().orEmpty()
        if (body.isBlank()) return null
        val errObj = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        if (errObj != null) {
          val code = errObj.optInt("code", 0)
          val msg = errObj.optString("message", "")
          if (code == 429 || msg.contains("rate", ignoreCase = true) || msg.contains("limit", ignoreCase = true)) {
            rpcCooldownUntilMs = maxOf(rpcCooldownUntilMs, System.currentTimeMillis() + RPC_429_COOLDOWN_MS)
          }
          return null
        }
        parseSolanaMintAccountRpc(body)
      }
    } catch (_: Exception) {
      null
    }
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

  private suspend fun paceOutboundGmgnCall() = gmgnRequestPaceMutex.withLock {
    val now = System.currentTimeMillis()
    val minInterval = currentMinPacingIntervalMs()
    val waitMs = ((lastGmgnOutboundAtMs + minInterval) - now).coerceAtLeast(0L)
    if (waitMs > 0L) kotlinx.coroutines.delay(waitMs)
    lastGmgnOutboundAtMs = System.currentTimeMillis()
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

    paceOutboundGmgnCall()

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
        paceOutboundGmgnCall()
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
