package com.example.engine

import com.example.EndpointFetchStatus
import com.example.GmgnJsonAnalystParser
import com.example.SnapshotOutcome
import com.example.SnapshotStatus
import com.example.TokenAnalysisResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * GMGN Direct HTTPS / Idle-WebView Analyst Client (1 Coin = 1 Request in steady state).
 *
 * Uses [preferredLane] (starting with `/api/v1/token_info/sol/{mint}` and auto-promoting
 * `/defi/quotation/v1/tokens/sol/{mint}` or `/api/v1/mutil_window_token_info` if the initial
 * web lane returns an error or empty/partial payload) so each coin settles in 1 request
 * once the active GMGN web route is locked in.
 *
 * Never seeds Scout/DexScreener fallback price or liquidity before checking GMGN parsing,
 * preventing empty/error GMGN responses from appearing as `1/2 modules` TokenInfo snapshots.
 *
 * Transport priority:
 * 1. If [GmgnSessionManager] has the 1x idle `gmgn.ai` WebView ready, executes
 *    `window.fetch(...)` via JS bridge using Chrome's genuine TLS fingerprint & `cf_clearance`.
 * 2. Otherwise (or in headless/unit-test environments), executes direct HTTPS via
 *    [OkHttpClient] with `Cookie`, `User-Agent`, `Referer`, and `Origin` headers from
 *    [GmgnSessionManager].
 *
 * On HTTP `403` (or Cloudflare HTML challenge), triggers `refreshSession()` and retries once.
 * On HTTP `429`, aborts immediately and surfaces `httpStatus = 429` with
 * `RATE_LIMIT_429_COOLDOWN_MS = 12_000L` so the orchestrator worker holds the queue for 12s.
 */
class FastRestAnalystClient(
  private val sessionManagerProvider: () -> GmgnSessionManager? = { null },
  private val customTransport: GmgnTokenTransport? = null,
  private val httpClient: OkHttpClient = defaultOkHttpClient()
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

  companion object {
    const val GMGN_BASE_URL = "https://gmgn.ai"
    const val GMGN_TOKEN_INFO_PATH_PREFIX = "/api/v1/token_info/sol/"
    const val GMGN_TOKEN_INFO_URL_PREFIX = "$GMGN_BASE_URL$GMGN_TOKEN_INFO_PATH_PREFIX"
    const val GMGN_QUOTATION_TOKENS_PATH_PREFIX = "/defi/quotation/v1/tokens/sol/"
    const val GMGN_MUTIL_WINDOW_PATH = "/api/v1/mutil_window_token_info?from_app=gmgn&app_lang=en"
    const val RATE_LIMIT_429_COOLDOWN_MS = 12_000L
    const val MIN_PACING_DELAY_MS = 220L
    const val MAX_PACING_DELAY_MS = 330L

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun tokenInfoUrl(mint: String): String = "$GMGN_TOKEN_INFO_URL_PREFIX${mint.trim()}"
    fun tokenInfoPath(mint: String): String = "$GMGN_TOKEN_INFO_PATH_PREFIX${mint.trim()}"

    private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectTimeout(3, TimeUnit.SECONDS)
      .readTimeout(4, TimeUnit.SECONDS)
      .callTimeout(5, TimeUnit.SECONDS)
      .build()
  }

  private val inFlightMutex = Mutex()
  private val inFlightAnalyses = HashMap<String, CompletableDeferred<SnapshotOutcome>>()

  @Volatile private var rateLimitCooldownUntilMs = 0L
  @Volatile private var preferredLane: GmgnEndpointLane = GmgnEndpointLane.QUOTATION_TOKENS

  fun currentCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (rateLimitCooldownUntilMs - nowMs).coerceAtLeast(0L)

  fun currentRugCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    currentCooldownRemainingMs(nowMs)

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

    try {
      val startMs = System.currentTimeMillis()
      val lanesToTry = if (customTransport != null) {
        listOf(GmgnEndpointLane.TOKEN_INFO)
      } else {
        val primary = preferredLane
        listOf(primary) + listOf(
          GmgnEndpointLane.QUOTATION_TOKENS,
          GmgnEndpointLane.MUTIL_WINDOW,
          GmgnEndpointLane.TOKEN_INFO
        ).filter { it != primary }
      }

      var mergedGmgn = TokenAnalysisResult(contractAddress = cleanMint)
      var finalResponse = HttpOutcome()
      var finalUrl = tokenInfoUrl(cleanMint)
      var saw2xxResponse = false
      var sawUsableGmgnPayload = false
      var winningBody = ""
      var bestMergedScore = -1

      for (lane in lanesToTry) {
        val spec = endpointSpec(lane, cleanMint)
        val resp = fetchEndpoint(spec, cleanMint)
        finalResponse = resp
        finalUrl = spec.fullUrl

        if (resp.httpCode == 429) {
          val cooldown = maxOf(resp.cooldownMs, RATE_LIMIT_429_COOLDOWN_MS)
          rateLimitCooldownUntilMs = maxOf(rateLimitCooldownUntilMs, System.currentTimeMillis() + cooldown)
          break
        }

        val body = resp.body.orEmpty()
        val isHttpSuccess = resp.httpCode in 200..299
        if (isHttpSuccess) saw2xxResponse = true
        val isCloudflareHtml = !isHttpSuccess || GmgnSessionManager.isCloudflareChallengeBody(body)
        val (isEmptyParsed, nextMerged) = if (isHttpSuccess && !isCloudflareHtml) {
          GmgnJsonAnalystParser.parseIfNonEmpty(
            current = mergedGmgn,
            url = spec.fullUrl,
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
          mergedGmgn = nextMerged
        }

        val readiness = evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
        val score = (if (readiness.infoReady) 1 else 0) +
          (if (readiness.securityReady) 1 else 0) +
          (if (readiness.authorityReady) 1 else 0)
        if (score > bestMergedScore) {
          bestMergedScore = score
        }

        val completeForStop = if (customTransport != null) {
          readiness.infoReady && readiness.securityReady
        } else {
          readiness.infoReady && readiness.securityReady && readiness.authorityReady
        }
        if (completeForStop) {
          if (customTransport == null && lane != preferredLane) {
            preferredLane = lane
          }
          break
        }
      }

      val readiness = evaluateReadiness(mergedGmgn, fallbackMarketCapUsd)
      val infoReady = sawUsableGmgnPayload && readiness.infoReady
      val securityReady = sawUsableGmgnPayload && readiness.securityReady
      val anyGmgnDataReady = infoReady || securityReady

      val isRateLimited = finalResponse.httpCode == 429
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
