package com.aistudio.solbot.engine.gmgn

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class SnapshotProgressUpdate(
    val mint: String,
    val partialResult: TokenAnalysisResult,
    val completedModules: Int,
    val totalModules: Int = 5,
    val elapsedMs: Long,
    val completedModuleNames: Set<String>,
    val endpointStatuses: List<EndpointFetchStatus>
)

data class SnapshotOutcome(
    val mint: String,
    val result: TokenAnalysisResult,
    val isTimeout: Boolean,
    val didError: Boolean,
    val elapsedMs: Long,
    val completedModules: Int,
    val totalModules: Int = 5,
    val endpointStatuses: List<EndpointFetchStatus>
)

interface SnapshotAnalyzer {
    suspend fun analyzeMintSnapshot(
        mint: String,
        initialResult: TokenAnalysisResult,
        onProgress: (SnapshotProgressUpdate) -> Unit,
        onEndpointCaptured: (CapturedApiEndpoint) -> Unit
    ): SnapshotOutcome
}

/**
 * Ephemeral / Temporary WebView Snapshot Engine.
 *
 * For each migrated Solana mint (CA):
 * 1. Programmatically creates a fresh lightweight 1dp x 1dp (alpha = 0f) WebView.
 *    Blocks heavy images, fonts, media, and analytics to prevent Chromium renderer OOM crashes (`code -1`).
 * 2. Injects fetch / XHR / WebSocket interceptors on page start & finish for `https://gmgn.ai/sol/token/{mint}`.
 * 3. Collects all 5 target modules in parallel (`tokenInfo & pool`, `security`, `holders`, `traders`, `kline1m`)
 *    and exits early as soon as all 5 modules are populated.
 * 4. Enforces a hard timeout of 10,000 ms (`withTimeoutOrNull(10_000L)`), preserving all partial data.
 * 5. Guarantees full WebView cleanup (`stopLoading`, `onPause`, `removeView`, `clearHistory`, `destroy`) in `finally`.
 */
class GmgnSnapshotAnalyzer(
    private val context: Context,
    private val hostContainer: ViewGroup,
    private val isDebugExpanded: () -> Boolean = { false }
) : SnapshotAnalyzer {

    private val parseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val seq = AtomicLong(0L)
    private val lowRamSerialMutex = Mutex()

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun analyzeMintSnapshot(
        mint: String,
        initialResult: TokenAnalysisResult,
        onProgress: (SnapshotProgressUpdate) -> Unit,
        onEndpointCaptured: (CapturedApiEndpoint) -> Unit
    ): SnapshotOutcome {
        return if (shouldSerializeWebViewsForMemory()) {
            lowRamSerialMutex.withLock {
                runAnalyzeMintSnapshot(
                    mint = mint,
                    initialResult = initialResult,
                    onProgress = onProgress,
                    onEndpointCaptured = onEndpointCaptured
                )
            }
        } else {
            runAnalyzeMintSnapshot(
                mint = mint,
                initialResult = initialResult,
                onProgress = onProgress,
                onEndpointCaptured = onEndpointCaptured
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runAnalyzeMintSnapshot(
        mint: String,
        initialResult: TokenAnalysisResult,
        onProgress: (SnapshotProgressUpdate) -> Unit,
        onEndpointCaptured: (CapturedApiEndpoint) -> Unit
    ): SnapshotOutcome {
        val cleanMint = mint.trim()
        val targetUrl = tokenPageUrl(cleanMint)
        val startMs = System.currentTimeMillis()

        val stateLock = Any()
        val isDisposed = AtomicBoolean(false)
        var workingResult = initialResult.copy(
            contractAddress = cleanMint,
            isAnalyzing = true,
            snapshotStatus = SnapshotStatus.RUNNING,
            snapshotCompletedModules = 0,
            snapshotTotalModules = TOTAL_MODULES,
            snapshotElapsedMs = 0L,
            analysisSource = "SNAPSHOT"
        )
        val moduleUrlMap = LinkedHashMap<String, String>()
        val moduleStatusMap = LinkedHashMap<String, Int>()
        val modulePreviewMap = LinkedHashMap<String, String>()

        val allFiveModulesDone = CompletableDeferred<Unit>()
        var didCrashOrFatalError = false
        var ephemeralWebView: WebView? = null
        var tickerJob: Job? = null

        fun buildModuleStatusesLocked(result: TokenAnalysisResult): List<EndpointFetchStatus> {
            val moduleChecks = listOf(
                Triple("info", "TokenInfo & Pool", isTokenInfoModuleReady(result)),
                Triple("security", "Security", isSecurityModuleReady(result)),
                Triple("holders", "Holders", isHoldersModuleReady(result)),
                Triple("traders", "Traders", isTradersModuleReady(result)),
                Triple("kline", "Kline 1m", isKlineModuleReady(result))
            )
            return moduleChecks.map { (key, label, ready) ->
                val url = moduleUrlMap[key] ?: targetUrl
                val code = moduleStatusMap[key] ?: if (ready) 200 else 0
                val preview = modulePreviewMap[key].orEmpty()
                EndpointFetchStatus(
                    key = key,
                    label = label,
                    url = url,
                    httpStatus = if (ready && code <= 0) 200 else code,
                    ok = ready || code in 200..299,
                    hasData = ready,
                    responsePreview = preview,
                    contractAddress = cleanMint
                )
            }
        }

        fun evaluateModulesLocked(result: TokenAnalysisResult): Set<String> {
            val done = linkedSetOf<String>()
            if (isTokenInfoModuleReady(result)) done.add("TokenInfo & Pool")
            if (isSecurityModuleReady(result)) done.add("Security")
            if (isHoldersModuleReady(result)) done.add("Holders")
            if (isTradersModuleReady(result)) done.add("Traders")
            if (isKlineModuleReady(result)) done.add("Kline 1m")
            return done
        }

        fun emitSnapshotProgress() {
            if (isDisposed.get()) return
            val update: SnapshotProgressUpdate
            val isComplete: Boolean
            synchronized(stateLock) {
                val doneSet = evaluateModulesLocked(workingResult)
                val statuses = buildModuleStatusesLocked(workingResult)
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                workingResult = workingResult.copy(
                    snapshotStatus = SnapshotStatus.RUNNING,
                    snapshotCompletedModules = doneSet.size,
                    snapshotTotalModules = TOTAL_MODULES,
                    snapshotElapsedMs = elapsed,
                    completedModuleNames = doneSet,
                    endpointStatuses = statuses
                )
                update = SnapshotProgressUpdate(
                    mint = cleanMint,
                    partialResult = workingResult,
                    completedModules = doneSet.size,
                    totalModules = TOTAL_MODULES,
                    elapsedMs = elapsed,
                    completedModuleNames = doneSet,
                    endpointStatuses = statuses
                )
                isComplete = doneSet.size >= TOTAL_MODULES
            }
            onProgress(update)
            if (isComplete && !allFiveModulesDone.isCompleted) {
                allFiveModulesDone.complete(Unit)
            }
        }

        try {
            val bridge = SnapshotJsBridge(
                isDisposed = isDisposed,
                onApiCapturedCallback = { url, statusCode, body ->
                    if (isDisposed.get()) return@SnapshotJsBridge
                    val sourceType = if (url.startsWith("ws://") || url.startsWith("wss://")) "WS" else "SNAPSHOT"
                    val formatted = GmgnJsonAnalystParser.summarizeEndpoint(url)
                    onEndpointCaptured(
                        CapturedApiEndpoint(
                            id = "SNAP_${cleanMint.take(6)}_${seq.incrementAndGet()}",
                            sourceType = sourceType,
                            url = url,
                            payloadJson = body.take(24_000),
                            summaryLabel = "$formatted (${cleanMint.take(6)})",
                            httpStatus = if (sourceType == "WS" && statusCode == 0) 101 else statusCode,
                            contractAddress = cleanMint
                        )
                    )

                    if (GmgnJsonAnalystParser.isFrontpageListEndpoint(url)) {
                        return@SnapshotJsBridge
                    }
                    if (statusCode !in 200..299 && sourceType != "WS") {
                        return@SnapshotJsBridge
                    }

                    parseScope.launch {
                        if (isDisposed.get()) return@launch
                        synchronized(stateLock) {
                            val before = workingResult
                            val merged = GmgnJsonAnalystParser.parseAndMerge(
                                current = before,
                                url = url,
                                rawJson = body,
                                previousPrice = before.info.price
                            )
                            workingResult = merged

                            if (!isTokenInfoModuleReady(before) && isTokenInfoModuleReady(merged)) {
                                moduleUrlMap["info"] = url
                                moduleStatusMap["info"] = statusCode
                                modulePreviewMap["info"] = body.take(3_000)
                            } else if (url.contains("token", ignoreCase = true) && !moduleUrlMap.containsKey("info")) {
                                moduleUrlMap["info"] = url
                                moduleStatusMap["info"] = statusCode
                                modulePreviewMap["info"] = body.take(3_000)
                            }
                            if ((!isSecurityModuleReady(before) && isSecurityModuleReady(merged)) ||
                                url.contains("security", ignoreCase = true)
                            ) {
                                moduleUrlMap["security"] = url
                                moduleStatusMap["security"] = statusCode
                                modulePreviewMap["security"] = body.take(3_000)
                            }
                            if ((!isHoldersModuleReady(before) && isHoldersModuleReady(merged)) ||
                                url.contains("holder", ignoreCase = true)
                            ) {
                                moduleUrlMap["holders"] = url
                                moduleStatusMap["holders"] = statusCode
                                modulePreviewMap["holders"] = body.take(3_000)
                            }
                            if ((!isTradersModuleReady(before) && isTradersModuleReady(merged)) ||
                                url.contains("trader", ignoreCase = true)
                            ) {
                                moduleUrlMap["traders"] = url
                                moduleStatusMap["traders"] = statusCode
                                modulePreviewMap["traders"] = body.take(3_000)
                            }
                            if ((!isKlineModuleReady(before) && isKlineModuleReady(merged)) ||
                                url.contains("kline", ignoreCase = true) ||
                                url.contains("candle", ignoreCase = true)
                            ) {
                                moduleUrlMap["kline"] = url
                                moduleStatusMap["kline"] = statusCode
                                modulePreviewMap["kline"] = body.take(3_000)
                            }
                        }
                        emitSnapshotProgress()
                    }
                },
                onBridgeLogCallback = { msg ->
                    if (isDisposed.get()) return@SnapshotJsBridge
                    onEndpointCaptured(
                        CapturedApiEndpoint(
                            id = "SNAP_LOG_${seq.incrementAndGet()}",
                            sourceType = "SYS",
                            url = targetUrl,
                            payloadJson = msg,
                            summaryLabel = "Snapshot JS (${cleanMint.take(6)})",
                            contractAddress = cleanMint
                        )
                    )
                }
            )

            // 1. Create and attach a lightweight 1dp x 1dp WebView on Main thread
            withContext(Dispatchers.Main) {
                val wv = WebView(hostContainer.context)
                ephemeralWebView = wv

                val expanded = isDebugExpanded()
                val oneDpPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    1f,
                    context.resources.displayMetrics
                ).toInt().coerceAtLeast(1)

                val lp = if (expanded) {
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                } else {
                    FrameLayout.LayoutParams(oneDpPx, oneDpPx)
                }
                wv.layoutParams = lp
                // Software layer prevents missing rendernode errors in cloud emulators
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                wv.visibility = View.VISIBLE
                wv.alpha = if (expanded) 1f else 0f
                wv.isFocusable = expanded
                wv.isFocusableInTouchMode = expanded

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(wv, true)

                with(wv.settings) {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    userAgentString = DESKTOP_CHROME_UA
                    // Disable wide desktop viewport & image decoding to keep renderer RAM minimal
                    useWideViewPort = false
                    loadWithOverviewMode = false
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    setSupportZoom(false)
                    builtInZoomControls = false
                    javaScriptCanOpenWindowsAutomatically = false
                    mediaPlaybackRequiresUserGesture = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    cacheMode = WebSettings.LOAD_DEFAULT
                    setNeedInitialFocus(false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        offscreenPreRaster = false
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        safeBrowsingEnabled = false
                    }
                }

                wv.removeJavascriptInterface("AndroidBridge")
                wv.addJavascriptInterface(bridge, "AndroidBridge")

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true

                    override fun onJsAlert(
                        view: WebView?,
                        url: String?,
                        message: String?,
                        result: JsResult?
                    ): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsConfirm(
                        view: WebView?,
                        url: String?,
                        message: String?,
                        result: JsResult?
                    ): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsPrompt(
                        view: WebView?,
                        url: String?,
                        message: String?,
                        defaultValue: String?,
                        result: JsPromptResult?
                    ): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onGeolocationPermissionsShowPrompt(
                        origin: String?,
                        callback: GeolocationPermissions.Callback?
                    ) {
                        callback?.invoke(origin, false, false)
                    }

                    override fun onPermissionRequest(request: PermissionRequest?) {
                        request?.deny()
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val stub = stubResponseForRequest(request)
                        if (stub != null) {
                            return stub
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (!isDisposed.get() && url != null && url != "about:blank") {
                            view?.evaluateJavascript(SNAPSHOT_INTERCEPTOR_JS, null)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!isDisposed.get() && url != null && url != "about:blank") {
                            view?.evaluateJavascript(SNAPSHOT_INTERCEPTOR_JS, null)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            val desc = error?.description?.toString() ?: "Main frame error"
                            Log.w(TAG, "Snapshot main frame error [$cleanMint]: $desc")
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        didCrashOrFatalError = true
                        val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            detail?.didCrash() == true
                        } else {
                            true
                        }
                        Log.e(TAG, "Ephemeral WebView renderer gone for $cleanMint (didCrash=$didCrash)")
                        onEndpointCaptured(
                            CapturedApiEndpoint(
                                id = "SNAP_ERR_${seq.incrementAndGet()}",
                                sourceType = "SYS",
                                url = targetUrl,
                                payloadJson = "Renderer process terminated (didCrash=$didCrash). Preserving partial snapshot data.",
                                summaryLabel = "Renderer Crash (${cleanMint.take(6)})",
                                httpStatus = 500,
                                contractAddress = cleanMint
                            )
                        )
                        if (!allFiveModulesDone.isCompleted) {
                            allFiveModulesDone.complete(Unit)
                        }
                        return true
                    }
                }

                hostContainer.addView(wv)
                wv.loadUrl(targetUrl)
            }

            tickerJob = parseScope.launch {
                while (isActive && !allFiveModulesDone.isCompleted) {
                    emitSnapshotProgress()
                    delay(500L)
                }
            }

            val finishedBeforeTimeout = withTimeoutOrNull(HARD_TIMEOUT_MS) {
                allFiveModulesDone.await()
                true
            } ?: false

            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            val finalSnapshot: SnapshotOutcome
            synchronized(stateLock) {
                val doneSet = evaluateModulesLocked(workingResult)
                val statuses = buildModuleStatusesLocked(workingResult)
                val isTimedOut = !finishedBeforeTimeout && doneSet.size < TOTAL_MODULES
                val finalStatus = when {
                    didCrashOrFatalError && doneSet.isEmpty() -> SnapshotStatus.ERROR
                    isTimedOut || (didCrashOrFatalError && doneSet.size < TOTAL_MODULES) -> SnapshotStatus.TIMEOUT_PARTIAL
                    else -> SnapshotStatus.DONE
                }
                val finalResult = workingResult.copy(
                    isAnalyzing = false,
                    lastUpdatedAt = System.currentTimeMillis(),
                    snapshotStatus = finalStatus,
                    snapshotCompletedModules = doneSet.size,
                    snapshotTotalModules = TOTAL_MODULES,
                    snapshotElapsedMs = elapsedMs,
                    completedModuleNames = doneSet,
                    endpointStatuses = statuses,
                    analysisSource = if (finalStatus == SnapshotStatus.DONE) "SNAPSHOT_DONE" else "TIMEOUT_PARTIAL"
                )
                finalSnapshot = SnapshotOutcome(
                    mint = cleanMint,
                    result = finalResult,
                    isTimeout = isTimedOut,
                    didError = didCrashOrFatalError,
                    elapsedMs = elapsedMs,
                    completedModules = doneSet.size,
                    totalModules = TOTAL_MODULES,
                    endpointStatuses = statuses
                )
            }
            return finalSnapshot
        } finally {
            isDisposed.set(true)
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                tickerJob?.cancel()
                ephemeralWebView?.let { wv ->
                    runCatching { wv.webViewClient = WebViewClient() }
                    runCatching { wv.webChromeClient = null }
                    runCatching { wv.stopLoading() }
                    if (!didCrashOrFatalError) {
                        runCatching { wv.loadUrl("about:blank") }
                    }
                    runCatching { wv.onPause() }
                    runCatching { wv.removeJavascriptInterface("AndroidBridge") }
                    runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                    runCatching { wv.clearHistory() }
                    runCatching { wv.removeAllViews() }
                    runCatching { wv.destroy() }
                }
                ephemeralWebView = null
            }
            if (didCrashOrFatalError || shouldSerializeWebViewsForMemory()) {
                withContext(NonCancellable) {
                    delay(250L)
                }
            }
        }
    }

    private fun shouldSerializeWebViewsForMemory(): Boolean {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            if (am.isLowRamDevice) return true
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            memInfo.lowMemory ||
                memInfo.totalMem <= 4_500_000_000L ||
                memInfo.availMem < 1_500_000_000L
        }.getOrDefault(true)
    }

    private fun stubResponseForRequest(request: WebResourceRequest?): WebResourceResponse? {
        val rawUrl = request?.url?.toString().orEmpty()
        if (rawUrl.isBlank()) return null
        val lower = rawUrl.lowercase(Locale.US)
        if (lower.contains("challenges.cloudflare.com")) return null
        if (lower.contains("/api/") ||
            lower.contains("/defi/") ||
            lower.contains("/vas/") ||
            lower.contains("/quotation/")
        ) {
            return null
        }

        val pathOnly = lower.substringBefore('?')
        val acceptHeader = request?.requestHeaders?.get("Accept")
            ?: request?.requestHeaders?.get("accept")
            ?: ""

        if (!isDebugExpanded() && pathOnly.endsWith(".css")) {
            return emptyStubResponse(mimeType = "text/css", body = "")
        }

        if (lower.contains("/_next/image") ||
            lower.contains("/cdn-cgi/image") ||
            acceptHeader.lowercase(Locale.US).startsWith("image/") ||
            HEAVY_RESOURCE_EXTENSIONS.any { pathOnly.endsWith(it) }
        ) {
            return emptyStubResponse(mimeType = "text/plain", body = "")
        }

        if (TELEMETRY_DOMAINS.any { lower.contains(it) }) {
            val isJs = pathOnly.endsWith(".js") || pathOnly.endsWith(".mjs")
            return emptyStubResponse(
                mimeType = if (isJs) "application/javascript" else "text/plain",
                body = if (isJs) "/* stub */" else ""
            )
        }
        return null
    }

    private fun emptyStubResponse(
        mimeType: String = "text/plain",
        body: String = ""
    ): WebResourceResponse =
        WebResourceResponse(
            mimeType,
            "utf-8",
            200,
            "OK",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        )

    private fun isTokenInfoModuleReady(r: TokenAnalysisResult): Boolean =
        r.info.price > 0.0 || r.info.liquidity > 0.0 || r.info.symbol.isNotBlank() || r.pool.poolAddress.isNotBlank()

    private fun isSecurityModuleReady(r: TokenAnalysisResult): Boolean =
        r.security.top10HolderPercent > 0.0 ||
            r.security.rugRatio > 0.0 ||
            r.security.devRiskStatus != "UNKNOWN" ||
            r.security.isLpBurned

    private fun isHoldersModuleReady(r: TokenAnalysisResult): Boolean =
        r.holders.isNotEmpty()

    private fun isTradersModuleReady(r: TokenAnalysisResult): Boolean =
        r.traders.isNotEmpty()

    private fun isKlineModuleReady(r: TokenAnalysisResult): Boolean =
        r.kline.candles.isNotEmpty()

    private class SnapshotJsBridge(
        private val isDisposed: AtomicBoolean,
        private val onApiCapturedCallback: (url: String, statusCode: Int, body: String) -> Unit,
        private val onBridgeLogCallback: (message: String) -> Unit
    ) {
        @JavascriptInterface
        fun onApiCaptured(url: String?, statusCode: Int, body: String?) {
            if (isDisposed.get()) return
            val safeUrl = url.orEmpty().trim()
            val safeBody = body.orEmpty()
            if (safeUrl.isNotBlank()) {
                onApiCapturedCallback(safeUrl, statusCode, safeBody)
            }
        }

        @JavascriptInterface
        fun onBridgeLog(message: String?) {
            if (isDisposed.get()) return
            val safeMsg = message.orEmpty().trim()
            if (safeMsg.isNotBlank()) {
                onBridgeLogCallback(safeMsg)
            }
        }
    }

    companion object {
        private const val TAG = "GmgnSnapshotAnalyzer"
        const val GMGN_BASE_URL = "https://gmgn.ai"
        const val HARD_TIMEOUT_MS = 10_000L
        const val TOTAL_MODULES = 5

        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val HEAVY_RESOURCE_EXTENSIONS = listOf(
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".ico", ".avif", ".bmp",
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".mp4", ".webm", ".mp3", ".wav", ".ogg", ".m4a",
            ".lottie", ".riv", ".glb", ".gltf", ".map"
        )

        private val TELEMETRY_DOMAINS = listOf(
            "google-analytics.com",
            "googletagmanager.com",
            "sentry.io",
            "doubleclick.net",
            "googlesyndication.com",
            "cloudflareinsights.com",
            "hotjar.com",
            "clarity.ms",
            "mixpanel.com",
            "amplitude.com",
            "datadoghq.com",
            "posthog.com",
            "intercom.io",
            "crisp.chat",
            "tawk.to",
            "zendesk.com",
            "segment.io",
            "segment.com",
            "facebook.net",
            "platform.twitter.com",
            "telegram.org/js"
        )

        fun tokenPageUrl(mint: String): String = "$GMGN_BASE_URL/sol/token/$mint"

        val SNAPSHOT_INTERCEPTOR_JS: String = """
            (function() {
                if (window.__gmgnSnapshotHooked) {
                    return;
                }
                window.__gmgnSnapshotHooked = true;

                // Neutralize heavy GPU/WebGL/Audio/Worker APIs on non-Cloudflare hosts to prevent emulator renderer crashes (code -1)
                try {
                    var host = String(window.location && window.location.hostname || '').toLowerCase();
                    if (host.indexOf('cloudflare') === -1) {
                        if (typeof HTMLCanvasElement !== 'undefined' && HTMLCanvasElement.prototype && HTMLCanvasElement.prototype.getContext) {
                            var origGetContext = HTMLCanvasElement.prototype.getContext;
                            HTMLCanvasElement.prototype.getContext = function(type, attrs) {
                                var t = String(type || '').toLowerCase();
                                if (t === 'webgl' || t === 'webgl2' || t === 'experimental-webgl' || t === 'experimental-webgl2' || t === 'webgpu' || t === 'bitmaprenderer') {
                                    return null;
                                }
                                return origGetContext.call(this, type, attrs);
                            };
                        }
                        if (typeof navigator !== 'undefined') {
                            try {
                                Object.defineProperty(navigator, 'gpu', { get: function() { return undefined; }, configurable: true });
                            } catch (_) {}
                            try {
                                if (navigator.serviceWorker) {
                                    navigator.serviceWorker.register = function() {
                                        return Promise.reject(new Error('Disabled in snapshot mode'));
                                    };
                                }
                            } catch (_) {}
                        }
                        try {
                            window.SharedWorker = undefined;
                        } catch (_) {}
                        try {
                            window.AudioContext = undefined;
                            window.webkitAudioContext = undefined;
                            window.OfflineAudioContext = undefined;
                        } catch (_) {}
                        if (typeof window.requestAnimationFrame === 'function') {
                            window.requestAnimationFrame = function(cb) {
                                return window.setTimeout(function() {
                                    try { cb(Date.now()); } catch (_) {}
                                }, 250);
                            };
                            window.cancelAnimationFrame = function(id) {
                                window.clearTimeout(id);
                            };
                        }
                    }
                } catch (_) {}

                var hasBridge = function() {
                    return typeof window.AndroidBridge !== 'undefined' &&
                        window.AndroidBridge !== null &&
                        typeof window.AndroidBridge.onApiCaptured === 'function';
                };

                var logBridge = function(msg) {
                    try {
                        if (typeof window.AndroidBridge !== 'undefined' &&
                            window.AndroidBridge !== null &&
                            typeof window.AndroidBridge.onBridgeLog === 'function') {
                            window.AndroidBridge.onBridgeLog(String(msg));
                        }
                    } catch (_) {}
                };

                var resolveUrl = function(rawUrl) {
                    try {
                        return new URL(String(rawUrl || ''), window.location.href).href;
                    } catch (_) {
                        return String(rawUrl || '');
                    }
                };

                var shouldCapture = function(url) {
                    var u = String(url || '').toLowerCase();
                    if (!u) return false;
                    if (u.indexOf('data:') === 0 || u.indexOf('blob:') === 0) return false;
                    if (u.indexOf('google-analytics') !== -1 ||
                        u.indexOf('googletagmanager') !== -1 ||
                        u.indexOf('sentry.io') !== -1 ||
                        u.indexOf('cloudflareinsights') !== -1) {
                        return false;
                    }
                    var pathOnly = u.split('?')[0];
                    var staticExts = ['.js', '.css', '.png', '.jpg', '.jpeg', '.webp', '.gif', '.svg', '.woff', '.woff2', '.ttf', '.ico', '.map'];
                    for (var i = 0; i < staticExts.length; i++) {
                        if (pathOnly.endsWith(staticExts[i])) return false;
                    }
                    return true;
                };

                var forward = function(url, status, body) {
                    if (!hasBridge()) return;
                    var fullUrl = String(url || '');
                    if (!shouldCapture(fullUrl)) return;
                    var raw = (typeof body === 'string') ? body.trim() : '';
                    if (!raw && Number(status || 0) < 400) return;
                    var code = Number(status || 0);
                    var first = raw.charAt(0);
                    if (first === '{' || first === '[') {
                        window.AndroidBridge.onApiCaptured(fullUrl, code, raw.length > 48000 ? raw.slice(0, 48000) : raw);
                        return;
                    }
                    var isApi = fullUrl.indexOf('/api/') !== -1 ||
                        fullUrl.indexOf('/defi/') !== -1 ||
                        fullUrl.indexOf('/vas/') !== -1 ||
                        fullUrl.indexOf('/quotation/') !== -1 ||
                        code >= 400;
                    if (isApi) {
                        var snippet = raw ? raw.slice(0, 1200) : ('<empty body, HTTP ' + code + '>');
                        window.AndroidBridge.onApiCaptured(fullUrl, code, snippet);
                    }
                };

                if (typeof window.fetch === 'function') {
                    var origFetch = window.fetch.bind(window);
                    window.fetch = function(input, init) {
                        var reqUrl = '';
                        try {
                            reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : String(input));
                        } catch (_) {}
                        var fullUrl = resolveUrl(reqUrl);
                        return origFetch(input, init).then(function(response) {
                            try {
                                var st = response ? (response.status || 0) : 0;
                                if (response && typeof response.clone === 'function' && shouldCapture(fullUrl)) {
                                    response.clone().text().then(function(txt) {
                                        forward(fullUrl, st, txt);
                                    }).catch(function() {
                                        forward(fullUrl, st, '');
                                    });
                                }
                            } catch (e) {
                                logBridge('Snapshot fetch err: ' + e);
                            }
                            return response;
                        });
                    };
                }

                if (typeof window.XMLHttpRequest === 'function') {
                    var origOpen = window.XMLHttpRequest.prototype.open;
                    var origSend = window.XMLHttpRequest.prototype.send;
                    window.XMLHttpRequest.prototype.open = function(method, url) {
                        this.__snapUrl = resolveUrl(url);
                        return origOpen.apply(this, arguments);
                    };
                    window.XMLHttpRequest.prototype.send = function() {
                        if (!this.__snapHooked) {
                            this.__snapHooked = true;
                            this.addEventListener('load', function() {
                                try {
                                    var targetUrl = this.responseURL || this.__snapUrl || '';
                                    var st = this.status || 0;
                                    if (this.responseType === '' || this.responseType === 'text') {
                                        forward(targetUrl, st, this.responseText);
                                    } else if (this.responseType === 'json' && this.response) {
                                        forward(targetUrl, st, JSON.stringify(this.response));
                                    } else if (st >= 400) {
                                        forward(targetUrl, st, '');
                                    }
                                } catch (e) {
                                    logBridge('Snapshot XHR err: ' + e);
                                }
                            });
                        }
                        return origSend.apply(this, arguments);
                    };
                }

                if (typeof window.WebSocket === 'function') {
                    var NativeWS = window.WebSocket;
                    class SnapshotPatchedWS extends NativeWS {
                        constructor(url, protocols) {
                            if (protocols !== undefined) {
                                super(url, protocols);
                            } else {
                                super(url);
                            }
                            var wsUrl = String(url || '');
                            this.addEventListener('message', function(ev) {
                                try {
                                    if (!ev) return;
                                    var data = ev.data;
                                    if (typeof data === 'string') {
                                        if (data.length > 512000) return;
                                        var s = data.trim();
                                        if (s && (s.charAt(0) === '{' || s.charAt(0) === '[')) {
                                            forward(wsUrl, 101, s);
                                        }
                                    } else if (data instanceof ArrayBuffer && typeof TextDecoder !== 'undefined') {
                                        if (data.byteLength > 512000) return;
                                        var txt = new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(data)).trim();
                                        if (txt && (txt.charAt(0) === '{' || txt.charAt(0) === '[')) {
                                            forward(wsUrl, 101, txt);
                                        }
                                    } else if (typeof Blob !== 'undefined' && data instanceof Blob && typeof TextDecoder !== 'undefined') {
                                        if (data.size > 512000) return;
                                        data.arrayBuffer().then(function(buf) {
                                            var txt = new TextDecoder('utf-8', { fatal: false }).decode(new Uint8Array(buf)).trim();
                                            if (txt && (txt.charAt(0) === '{' || txt.charAt(0) === '[')) {
                                                forward(wsUrl, 101, txt);
                                            }
                                        }).catch(function() {});
                                    }
                                } catch (_) {}
                            });
                        }
                    }
                    window.WebSocket = SnapshotPatchedWS;
                }

                logBridge('Ephemeral snapshot interceptor installed.');
            })();
        """.trimIndent()
    }
}