package com.example.engine

import com.example.EndpointFetchStatus
import com.example.GmgnJsonAnalystParser
import com.example.SnapshotOutcome
import com.example.SnapshotStatus
import com.example.TokenAnalysisResult
import com.example.TokenInfo
import com.example.TokenPool
import com.example.TokenSecurity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * GMGN Direct HTTPS / Idle-WebView Analyst Client (1 Coin = 1 Request).
 *
 * Sends a single request per token to GMGN's main token detail endpoint
 * (`/api/v1/token_info/sol/{mint}`), which returns Token Info, Pool, Security, and
 * `price_change_percent1m` together in one payload.
 *
 * Transport priority:
 * 1. If [GmgnSessionManager] has the 1x idle `gmgn.ai` WebView ready, executes
 *    `window.fetch('/api/v1/token_info/sol/{mint}')` via JS bridge using Chrome's
 *    genuine TLS fingerprint & `cf_clearance` (anti-bot 403/429 resilience).
 * 2. Otherwise (or in headless/unit-test environments), executes direct HTTPS via
 *    [OkHttpClient] with `Cookie`, `User-Agent`, `Referer`, and `Origin` headers from
 *    [GmgnSessionManager].
 *
 * On HTTP `403` (or Cloudflare HTML challenge), triggers `refreshSession()` and retries once.
 * On HTTP `429`, surfaces `httpStatus = 429` with `RATE_LIMIT_COOLDOWN_MS = 12_000L` so the
 * orchestrator worker holds the queue for 12 seconds.
 * On HTTP `200` with empty/null/unusable data, explicitly flags `isEmpty200 = true` and
 * `200 EMPTY` status without forwarding invalid data to Sniper.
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

  companion object {
    const val GMGN_BASE_URL = "https://gmgn.ai"
    const val GMGN_TOKEN_INFO_PATH_PREFIX = "/api/v1/token_info/sol/"
    const val GMGN_TOKEN_INFO_URL_PREFIX = "$GMGN_BASE_URL$GMGN_TOKEN_INFO_PATH_PREFIX"
    const val RATE_LIMIT_429_COOLDOWN_MS = 12_000L
    const val MIN_PACING_DELAY_MS = 280L
    const val MAX_PACING_DELAY_MS = 420L

    fun tokenInfoUrl(mint: String): String = "$GMGN_TOKEN_INFO_URL_PREFIX${mint.trim()}"
    fun tokenInfoPath(mint: String): String = "$GMGN_TOKEN_INFO_PATH_PREFIX${mint.trim()}"

    private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(7, TimeUnit.SECONDS)
      .callTimeout(9, TimeUnit.SECONDS)
      .build()
  }

  private val inFlightMutex = Mutex()
  private val inFlightAnalyses = HashMap<String, CompletableDeferred<SnapshotOutcome>>()

  @Volatile private var rateLimitCooldownUntilMs = 0L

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
      val requestUrl = tokenInfoUrl(cleanMint)
      val response = fetchSingleGmgnEndpoint(cleanMint, requestUrl)

      if (response.httpCode == 429) {
        val cooldown = maxOf(response.cooldownMs, RATE_LIMIT_429_COOLDOWN_MS)
        rateLimitCooldownUntilMs = maxOf(rateLimitCooldownUntilMs, System.currentTimeMillis() + cooldown)
      }

      val rawBody = response.body.orEmpty()
      val isHttpSuccess = response.httpCode in 200..299
      val isCloudflareHtml = GmgnSessionManager.isCloudflareChallengeBody(rawBody)
      val isEmpty200Payload = isHttpSuccess && (isCloudflareHtml || GmgnJsonAnalystParser.isEmptyOrNullGmgnPayload(rawBody))

      val initialSeed = TokenAnalysisResult(
        contractAddress = cleanMint,
        info = TokenInfo(
          symbol = fallbackSymbol,
          price = fallbackPriceUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
          liquidity = fallbackLiquidityUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
          volume24h = fallbackVolumeUsd.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
          buysCount = fallbackBuysCount.coerceAtLeast(0),
          sellsCount = fallbackSellsCount.coerceAtLeast(0),
          priceChange1mPct = fallbackPriceChange1mPct?.takeIf { it.isFinite() }
        ),
        pool = TokenPool(
          poolAddress = poolAddressHint?.trim().orEmpty(),
          dexName = fallbackPool.ifBlank { "PumpSwap" },
          liquidityDepthUsd = fallbackLiquidityUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        ),
        security = TokenSecurity()
      )

      val parsed = if (isHttpSuccess && !isEmpty200Payload) {
        GmgnJsonAnalystParser.parseAndMerge(
          current = initialSeed,
          url = requestUrl,
          rawJson = rawBody,
          previousPrice = initialSeed.info.price
        )
      } else {
        initialSeed
      }

      val resolvedSupply = parsed.info.totalSupply.takeIf { it.isFinite() && it > 0.0 }
        ?: if (parsed.info.price > 0.0 && fallbackMarketCapUsd.isFinite() && fallbackMarketCapUsd > 0.0) {
          fallbackMarketCapUsd / parsed.info.price
        } else {
          0.0
        }
      val resolvedInfo = parsed.info.copy(
        symbol = parsed.info.symbol.ifBlank { fallbackSymbol },
        totalSupply = resolvedSupply
      )
      val resolvedPool = parsed.pool.copy(
        poolAddress = parsed.pool.poolAddress.ifBlank { poolAddressHint?.trim().orEmpty() },
        dexName = parsed.pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }
          ?: fallbackPool.ifBlank { "PumpSwap" },
        liquidityDepthUsd = parsed.pool.liquidityDepthUsd.takeIf { it > 0.0 } ?: resolvedInfo.liquidity
      )

      val infoReady = !isEmpty200Payload &&
        isHttpSuccess &&
        resolvedInfo.price > 0.0 &&
        resolvedInfo.liquidity > 0.0 &&
        resolvedSupply > 0.0

      val securityReady = !isEmpty200Payload &&
        isHttpSuccess && (
          parsed.security.top10DataAvailable ||
            parsed.security.top10HolderPercent > 0.0 ||
            parsed.security.rugRatio > 0.0 ||
            parsed.security.devRiskStatus != "UNKNOWN" ||
            parsed.security.isLpBurned ||
            parsed.security.isMintable ||
            parsed.security.isFreezable
          )

      val isEmpty200 = isHttpSuccess && (isEmpty200Payload || (!infoReady && !securityReady))

      val completedNames = linkedSetOf<String>().apply {
        if (infoReady) add("TokenInfo & Pool")
        if (securityReady) add("Security")
      }
      val statuses = listOf(
        EndpointFetchStatus(
          key = "info",
          label = "GMGN Info & Pool",
          url = requestUrl,
          httpStatus = response.httpCode,
          ok = isHttpSuccess && infoReady,
          hasData = infoReady,
          responsePreview = rawBody.take(1_200),
          contractAddress = cleanMint
        ),
        EndpointFetchStatus(
          key = "security",
          label = "GMGN Security",
          url = requestUrl,
          httpStatus = response.httpCode,
          ok = isHttpSuccess && securityReady,
          hasData = securityReady,
          responsePreview = rawBody.take(1_200),
          contractAddress = cleanMint
        )
      )

      val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
      val sourceTag = if (response.viaWebView) "GMGN_WEBVIEW_FETCH" else "GMGN_DIRECT"
      val finalStatus = when {
        completedNames.size >= 2 -> SnapshotStatus.DONE
        response.httpCode == 0 || response.httpCode >= 400 || isEmpty200 -> SnapshotStatus.ERROR
        else -> SnapshotStatus.TIMEOUT_PARTIAL
      }

      val finalResult = parsed.copy(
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
        didError = response.httpCode == 0 || response.httpCode >= 400 || isEmpty200,
        elapsedMs = elapsedMs,
        completedModules = completedNames.size,
        totalModules = 2,
        endpointStatuses = statuses,
        rawPayloadJson = rawBody,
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

  private suspend fun fetchSingleGmgnEndpoint(cleanMint: String, requestUrl: String): HttpOutcome {
    val sessionMgr = sessionManagerProvider()
    val apiPath = tokenInfoPath(cleanMint)

    if (customTransport != null) {
      val headers = sessionMgr?.buildDirectHeaders(cleanMint) ?: defaultDirectHeaders(cleanMint)
      val first = customTransport.fetchTokenInfo(cleanMint, requestUrl, headers)
      if (first.httpCode == 403 || (first.httpCode in 200..299 && GmgnSessionManager.isCloudflareChallengeBody(first.body))) {
        customTransport.refreshSession()
        val refreshedHeaders = sessionMgr?.buildDirectHeaders(cleanMint) ?: headers
        return customTransport.fetchTokenInfo(cleanMint, requestUrl, refreshedHeaders)
      }
      return first
    }

    // 1. Primary Anti-Bot lane: 1 idle gmgn.ai WebView window.fetch() (genuine Chrome TLS + cf_clearance)
    if (sessionMgr != null) {
      val webFetch = sessionMgr.fetchViaIdleWebView(apiPath)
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
    val first = executeOkHttpGet(requestUrl, initialHeaders)
    if (first.httpCode == 403 || (first.httpCode in 200..299 && GmgnSessionManager.isCloudflareChallengeBody(first.body))) {
      if (sessionMgr != null) {
        sessionMgr.refreshSession(forceReload = true)
        val refreshedWebFetch = sessionMgr.fetchViaIdleWebView(apiPath)
        if (refreshedWebFetch != null && refreshedWebFetch.httpCode > 0) {
          return HttpOutcome(
            body = refreshedWebFetch.body,
            httpCode = refreshedWebFetch.httpCode,
            cooldownMs = if (refreshedWebFetch.httpCode == 429) RATE_LIMIT_429_COOLDOWN_MS else 0L,
            viaWebView = true
          )
        }
        val refreshedHeaders = sessionMgr.buildDirectHeaders(cleanMint)
        return executeOkHttpGet(requestUrl, refreshedHeaders)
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

  private fun executeOkHttpGet(url: String, headers: Map<String, String>): HttpOutcome = try {
    val builder = Request.Builder().url(url)
    headers.forEach { (k, v) -> builder.header(k, v) }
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
