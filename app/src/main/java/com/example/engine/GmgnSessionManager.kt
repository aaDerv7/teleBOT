package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class GmgnSessionSnapshot(
  val cookie: String,
  val userAgent: String,
  val hasCfClearance: Boolean,
  val isIdleWebViewReady: Boolean,
  val updatedAtMs: Long
)

data class GmgnFetchOutcome(
  val httpCode: Int = 0,
  val body: String? = null,
  val error: String? = null,
  val viaWebView: Boolean = false
)

/**
 * Single-WebView Session Keeper & Anti-Bot `window.fetch()` Bridge for GMGN.
 *
 * - Opens `https://gmgn.ai` using at most **1** hidden 1dp x 1dp WebView when the app/service starts
 *   (never creating per-coin WebViews) to clear Cloudflare and capture `Cookie` (including
 *   `cf_clearance`) + `User-Agent`.
 * - Keeps that single idle `gmgn.ai` page available so Analyst requests can execute
 *   `window.fetch('/api/v1/token_info/sol/...')` via JS bridge using Chrome's genuine TLS
 *   fingerprint and `cf_clearance`, dramatically reducing Cloudflare 403/429 blocks.
 * - Provides [refreshSession] (auto-triggered on HTTP 403 or CF challenge) and [destroySession]
 *   to free WebView RAM/CPU when the engine stops.
 */
class GmgnSessionManager private constructor(private val appContext: Context) {

  companion object {
    private const val TAG = "GmgnSessionManager"
    const val GMGN_BASE_URL = "https://gmgn.ai"
    const val DESKTOP_CHROME_UA =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val SESSION_WARMUP_TIMEOUT_MS = 14_000L
    private const val FETCH_TIMEOUT_MS = 4_000L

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

    private const val ANTI_CRASH_INIT_JS = """
      (function() {
        if (window.__gmgnSessionLiteInit) return;
        window.__gmgnSessionLiteInit = true;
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
                    return Promise.reject(new Error('Disabled in session mode'));
                  };
                }
              } catch (_) {}
            }
            try { window.SharedWorker = undefined; } catch (_) {}
            try {
              window.AudioContext = undefined;
              window.webkitAudioContext = undefined;
              window.OfflineAudioContext = undefined;
            } catch (_) {}
            try {
              if (typeof window.WebSocket === 'function' && !window.__gmgnWsWrapped) {
                var OrigWs = window.WebSocket;
                window.__gmgnWsWrapped = true;
                window.__gmgnSpaSockets = [];
                window.__gmgnSpaSilence = false;
                var WrappedWs = function(url, protocols) {
                  if (window.__gmgnSpaSilence) {
                    return {
                      url: String(url || ''),
                      readyState: 3,
                      close: function() {},
                      send: function() {},
                      addEventListener: function() {},
                      removeEventListener: function() {}
                    };
                  }
                  var ws = (protocols !== undefined) ? new OrigWs(url, protocols) : new OrigWs(url);
                  if (window.__gmgnSpaSockets.length < 32) {
                    window.__gmgnSpaSockets.push(ws);
                  }
                  return ws;
                };
                WrappedWs.prototype = OrigWs.prototype;
                WrappedWs.CONNECTING = OrigWs.CONNECTING;
                WrappedWs.OPEN = OrigWs.OPEN;
                WrappedWs.CLOSING = OrigWs.CLOSING;
                WrappedWs.CLOSED = OrigWs.CLOSED;
                window.WebSocket = WrappedWs;
              }
            } catch (_) {}
          }
        } catch (_) {}
      })();
    """

    @Volatile private var instance: GmgnSessionManager? = null

    fun getInstance(context: Context): GmgnSessionManager {
      return instance ?: synchronized(this) {
        instance ?: GmgnSessionManager(context.applicationContext).also { instance = it }
      }
    }

    fun isCloudflareChallengeBody(body: String?): Boolean {
      if (body.isNullOrBlank()) return false
      val trimmed = body.trimStart()
      if (!trimmed.startsWith("<")) return false
      val lower = trimmed.take(4_096).lowercase(Locale.US)
      return lower.contains("just a moment") ||
        lower.contains("cf-browser-verification") ||
        lower.contains("challenge-platform") ||
        lower.contains("attention required") ||
        lower.contains("__cf_chl_")
    }
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val sessionMutex = Mutex()
  private val pendingFetches = ConcurrentHashMap<String, CompletableDeferred<GmgnFetchOutcome>>()
  private val isWebViewDestroyed = AtomicBoolean(true)
  private val requestSeq = AtomicLong(0L)

  private var hostContainerRef: WeakReference<ViewGroup>? = null
  private var sessionWebView: WebView? = null

  @Volatile private var cachedCookie: String = ""
  @Volatile private var cachedUserAgent: String = DESKTOP_CHROME_UA
  @Volatile private var lastUpdatedAtMs: Long = 0L
  @Volatile private var idleReady: Boolean = false
  @Volatile private var currentLoadDeferred: CompletableDeferred<Boolean>? = null

  fun attachHostContainer(hostContainer: ViewGroup) {
    hostContainerRef = WeakReference(hostContainer)
    scope.launch {
      val wv = sessionWebView ?: return@launch
      if (wv.parent == null && !isWebViewDestroyed.get()) {
        runCatching { hostContainer.addView(wv) }
      }
    }
  }

  fun currentSnapshot(): GmgnSessionSnapshot {
    syncCookiesFromManager()
    return GmgnSessionSnapshot(
      cookie = cachedCookie,
      userAgent = cachedUserAgent,
      hasCfClearance = cachedCookie.contains("cf_clearance=", ignoreCase = true),
      isIdleWebViewReady = idleReady && sessionWebView != null && !isWebViewDestroyed.get(),
      updatedAtMs = lastUpdatedAtMs
    )
  }

  fun buildDirectHeaders(mint: String? = null): Map<String, String> {
    val snap = currentSnapshot()
    val referer = if (!mint.isNullOrBlank()) "$GMGN_BASE_URL/sol/token/${mint.trim()}" else "$GMGN_BASE_URL/"
    return buildMap {
      put("Accept", "application/json, text/plain, */*")
      put("Accept-Language", "en-US,en;q=0.9")
      put("User-Agent", snap.userAgent.ifBlank { DESKTOP_CHROME_UA })
      put("Origin", GMGN_BASE_URL)
      put("Referer", referer)
      if (snap.cookie.isNotBlank()) {
        put("Cookie", snap.cookie)
      }
    }
  }

  /**
   * Non-blocking warm-up triggered when the app or trading foreground service starts.
   */
  fun warmUp() {
    scope.launch {
      runCatching { ensureSession() }
    }
  }

  suspend fun ensureSession(): GmgnSessionSnapshot {
    val snap = currentSnapshot()
    if (snap.isIdleWebViewReady) return snap
    return refreshSession(forceReload = false)
  }

  /**
   * Loads `https://gmgn.ai` in the single hidden WebView to obtain or renew `cf_clearance` & cookies.
   * Automatically called when an Analyst request hits HTTP 403 or a Cloudflare challenge page.
   */
  suspend fun refreshSession(forceReload: Boolean = true): GmgnSessionSnapshot = sessionMutex.withLock {
    if (!forceReload && idleReady && sessionWebView != null && !isWebViewDestroyed.get()) {
      return@withLock currentSnapshot()
    }

    val loadSignal = CompletableDeferred<Boolean>()
    currentLoadDeferred = loadSignal

    withContext(Dispatchers.Main.immediate) {
      val wv = ensureOrCreateWebViewLocked()
      if (wv == null) {
        if (!loadSignal.isCompleted) loadSignal.complete(false)
        return@withContext
      }
      idleReady = false
      runCatching {
        if (forceReload && wv.url?.startsWith(GMGN_BASE_URL) == true) {
          wv.loadUrl(GMGN_BASE_URL)
        } else {
          wv.loadUrl(GMGN_BASE_URL)
        }
      }.onFailure {
        if (!loadSignal.isCompleted) loadSignal.complete(false)
      }
    }

    val loaded = withTimeoutOrNull(SESSION_WARMUP_TIMEOUT_MS) {
      // Poll briefly if Cloudflare JS challenge needs a few seconds after initial page finish.
      val deadline = System.currentTimeMillis() + SESSION_WARMUP_TIMEOUT_MS
      val initialDone = loadSignal.await()
      if (!initialDone) return@withTimeoutOrNull false

      while (System.currentTimeMillis() < deadline) {
        syncCookiesFromManager(flush = false)
        val readyOnOrigin = checkOriginReadyInWebView()
        if (readyOnOrigin) {
          idleReady = true
          silenceSpaBackgroundActivity()
          return@withTimeoutOrNull true
        }
        delay(300L)
      }
      syncCookiesFromManager(flush = false)
      idleReady = sessionWebView != null && !isWebViewDestroyed.get()
      if (idleReady) {
        silenceSpaBackgroundActivity()
      }
      idleReady
    } ?: false

    if (loaded) {
      syncCookiesFromManager(flush = true)
    }
    return@withLock currentSnapshot()
  }

  /**
   * Executes `window.fetch(apiPath, { credentials: 'include' })` inside the single idle
   * `gmgn.ai` WebView so Cloudflare sees Chromium's real TLS fingerprint and `cf_clearance`.
   *
   * Automatically calls [refreshSession] and retries once if HTTP 403 or CF HTML challenge occurs.
   * Does NOT retry on HTTP 429 so the caller's 12_000ms rate-limit backoff runs immediately.
   */
  suspend fun fetchViaIdleWebView(
    apiPath: String,
    method: String = "GET",
    jsonBody: String? = null
  ): GmgnFetchOutcome? {
    if (!idleReady || sessionWebView == null || isWebViewDestroyed.get()) {
      val firstSnap = ensureSession()
      if (!firstSnap.isIdleWebViewReady) return null
    }

    val first = executeFetchInWebView(apiPath, method, jsonBody) ?: return null
    if (first.httpCode == 403 || isCloudflareChallengeBody(first.body)) {
      Log.w(TAG, "GMGN WebView fetch hit ${first.httpCode}/CF challenge; refreshing session...")
      val refreshed = refreshSession(forceReload = true)
      if (!refreshed.isIdleWebViewReady) return first
      return executeFetchInWebView(apiPath, method, jsonBody) ?: first
    }
    return first
  }

  /**
   * Releases the single idle WebView to reclaim RAM and CPU when the trading engine stops.
   */
  suspend fun destroySession() {
    pendingFetches.values.forEach { deferred ->
      if (!deferred.isCompleted) {
        deferred.complete(GmgnFetchOutcome(httpCode = 0, error = "Session destroyed"))
      }
    }
    pendingFetches.clear()
    idleReady = false
    currentLoadDeferred?.let { if (!it.isCompleted) it.complete(false) }
    currentLoadDeferred = null

    withContext(Dispatchers.Main.immediate) {
      destroyWebViewLocked()
    }
  }

  private suspend fun executeFetchInWebView(
    apiPath: String,
    method: String = "GET",
    jsonBody: String? = null
  ): GmgnFetchOutcome? {
    val wv = sessionWebView
    if (wv == null || isWebViewDestroyed.get() || !idleReady) return null

    val requestId = requestSeq.incrementAndGet().toString()
    val deferred = CompletableDeferred<GmgnFetchOutcome>()
    pendingFetches[requestId] = deferred

    val js = buildFetchJs(requestId, apiPath, method, jsonBody)
    val dispatchEval = Runnable {
      val activeWv = sessionWebView
      if (activeWv == null || isWebViewDestroyed.get()) {
        pendingFetches.remove(requestId)?.complete(GmgnFetchOutcome(httpCode = 0, error = "WebView unavailable"))
      } else {
        runCatching {
          activeWv.evaluateJavascript(js, null)
        }.onFailure { err ->
          pendingFetches.remove(requestId)?.complete(
            GmgnFetchOutcome(httpCode = 0, error = err.message ?: "evaluateJavascript failed")
          )
        }
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      dispatchEval.run()
    } else if (!mainHandler.post(dispatchEval)) {
      pendingFetches.remove(requestId)
      return null
    }

    return try {
      withTimeoutOrNull(FETCH_TIMEOUT_MS) { deferred.await() }
        ?.takeIf { it.httpCode > 0 || it.viaWebView }
    } finally {
      pendingFetches.remove(requestId)
    }
  }

  private suspend fun checkOriginReadyInWebView(): Boolean = withContext(Dispatchers.Main.immediate) {
    val wv = sessionWebView ?: return@withContext false
    if (isWebViewDestroyed.get()) return@withContext false
    val checkDeferred = CompletableDeferred<Boolean>()
    val js = """
      (function() {
        try {
          var host = String(window.location && window.location.hostname || '').toLowerCase();
          var title = String(document.title || '').toLowerCase();
          var bodyText = document.body ? String(document.body.innerText || '').slice(0, 500).toLowerCase() : '';
          var isChallenge = title.indexOf('just a moment') !== -1 ||
            title.indexOf('attention required') !== -1 ||
            bodyText.indexOf('checking your browser') !== -1 ||
            bodyText.indexOf('verify you are human') !== -1;
          return (host.indexOf('gmgn.ai') !== -1 && !isChallenge) ? 'READY' : 'WAIT';
        } catch (e) {
          return 'WAIT';
        }
      })();
    """.trimIndent()
    runCatching {
      wv.evaluateJavascript(js) { value ->
        val clean = value?.trim()?.trim('"')
        if (!checkDeferred.isCompleted) checkDeferred.complete(clean == "READY")
      }
    }.onFailure {
      if (!checkDeferred.isCompleted) checkDeferred.complete(false)
    }
    withTimeoutOrNull(1_500L) { checkDeferred.await() } ?: false
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun ensureOrCreateWebViewLocked(): WebView? {
    val existing = sessionWebView
    if (existing != null && !isWebViewDestroyed.get()) {
      return existing
    }

    return runCatching {
      val host = hostContainerRef?.get()
      val wvContext = host?.context ?: appContext
      val wv = WebView(wvContext)
      sessionWebView = wv
      isWebViewDestroyed.set(false)

      val oneDpPx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        1f,
        appContext.resources.displayMetrics
      ).toInt().coerceAtLeast(1)

      wv.layoutParams = FrameLayout.LayoutParams(oneDpPx, oneDpPx)
      wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
      wv.visibility = View.VISIBLE
      wv.alpha = 0f
      wv.isFocusable = false
      wv.isFocusableInTouchMode = false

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
      cachedUserAgent = wv.settings.userAgentString?.ifBlank { DESKTOP_CHROME_UA } ?: DESKTOP_CHROME_UA

      wv.removeJavascriptInterface("GmgnSessionBridge")
      wv.addJavascriptInterface(SessionFetchBridge(), "GmgnSessionBridge")

      wv.webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
          result?.cancel()
          return true
        }
        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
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
        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
          callback?.invoke(origin, false, false)
        }
        override fun onPermissionRequest(request: PermissionRequest?) {
          request?.deny()
        }
      }

      wv.webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
          val stub = stubResponseForRequest(request)
          if (stub != null) return stub
          return super.shouldInterceptRequest(view, request)
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
          super.onPageStarted(view, url, favicon)
          if (!isWebViewDestroyed.get() && url != null && url != "about:blank") {
            view?.evaluateJavascript(ANTI_CRASH_INIT_JS, null)
          }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
          super.onPageFinished(view, url)
          if (isWebViewDestroyed.get()) return
          syncCookiesFromManager(flush = true)
          if (url != null && url.startsWith(GMGN_BASE_URL)) {
            view?.evaluateJavascript(ANTI_CRASH_INIT_JS + FAST_FETCH_INSTALL_JS, null)
            currentLoadDeferred?.let { if (!it.isCompleted) it.complete(true) }
          }
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
          super.onReceivedError(view, request, error)
          if (request?.isForMainFrame == true) {
            Log.w(TAG, "GMGN session WebView main frame error: ${error?.description}")
            currentLoadDeferred?.let { if (!it.isCompleted) it.complete(false) }
          }
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
          Log.e(TAG, "GMGN session WebView renderer gone")
          idleReady = false
          isWebViewDestroyed.set(true)
          currentLoadDeferred?.let { if (!it.isCompleted) it.complete(false) }
          pendingFetches.values.forEach { d ->
            if (!d.isCompleted) d.complete(GmgnFetchOutcome(httpCode = 0, error = "Renderer gone"))
          }
          pendingFetches.clear()
          destroyWebViewLocked()
          return true
        }
      }

      host?.addView(wv)
      wv
    }.onFailure { err ->
      Log.w(TAG, "Unable to initialize GMGN session WebView: ${err.message}")
      isWebViewDestroyed.set(true)
      sessionWebView = null
    }.getOrNull()
  }

  private fun destroyWebViewLocked() {
    isWebViewDestroyed.set(true)
    idleReady = false
    val wv = sessionWebView ?: return
    sessionWebView = null
    runCatching { wv.webViewClient = WebViewClient() }
    runCatching { wv.webChromeClient = null }
    runCatching { wv.stopLoading() }
    runCatching { wv.loadUrl("about:blank") }
    runCatching { wv.onPause() }
    runCatching { wv.removeJavascriptInterface("GmgnSessionBridge") }
    runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
    runCatching { wv.clearHistory() }
    runCatching { wv.removeAllViews() }
    runCatching { wv.destroy() }
  }

  private fun syncCookiesFromManager(flush: Boolean = false) {
    runCatching {
      val cm = CookieManager.getInstance()
      if (flush) cm.flush()
      val raw = cm.getCookie(GMGN_BASE_URL).orEmpty().trim()
      if (raw.isNotBlank()) {
        cachedCookie = raw
        lastUpdatedAtMs = System.currentTimeMillis()
      }
    }
  }

  private fun silenceSpaBackgroundActivity() {
    val silenceJs = """
      (function(){
        try{
          window.__gmgnSpaSilence=true;
          if(Array.isArray(window.__gmgnSpaSockets)){
            window.__gmgnSpaSockets.forEach(function(ws){try{ws.close();}catch(_){}});
            window.__gmgnSpaSockets=[];
          }
        }catch(_){}
      })();
    """.trimIndent()
    mainHandler.post {
      val wv = sessionWebView
      if (wv != null && !isWebViewDestroyed.get()) {
        runCatching { wv.evaluateJavascript(silenceJs, null) }
      }
    }
  }

  private val FAST_FETCH_INSTALL_JS = """
    (function(){
      if(window.__gmgnFastFetch) return;
      window.__gmgnFastFetch=function(rid,target,reqMethod,reqBody){
        try{
          var ctrl=typeof AbortController!=='undefined'?new AbortController():null;
          var timer=ctrl?setTimeout(function(){try{ctrl.abort();}catch(_){}},3500):0;
          var headers={'Accept':'application/json, text/plain, */*'};
          var opts={method:reqMethod||'GET',credentials:'include',cache:'no-store',headers:headers};
          if(ctrl){opts.signal=ctrl.signal;}
          if(reqBody!==null&&reqBody!==undefined){headers['Content-Type']='application/json';opts.body=reqBody;}
          fetch(target,opts).then(function(resp){
            if(timer)clearTimeout(timer);
            var st=resp?(resp.status||0):0;
            return resp.text().then(function(txt){
              if(window.GmgnSessionBridge&&window.GmgnSessionBridge.onFetchResult){
                window.GmgnSessionBridge.onFetchResult(rid,st,txt||'','');
              }
            });
          }).catch(function(err){
            if(timer)clearTimeout(timer);
            if(window.GmgnSessionBridge&&window.GmgnSessionBridge.onFetchResult){
              window.GmgnSessionBridge.onFetchResult(rid,0,'',String(err||'fetch error'));
            }
          });
        }catch(e){
          if(window.GmgnSessionBridge&&window.GmgnSessionBridge.onFetchResult){
            window.GmgnSessionBridge.onFetchResult(rid,0,'',String(e||'eval error'));
          }
        }
      };
    })();
  """.trimIndent()

  private fun buildFetchJs(
    requestId: String,
    apiPath: String,
    method: String = "GET",
    jsonBody: String? = null
  ): String {
    val ridLiteral = JSONObject.quote(requestId)
    val urlLiteral = JSONObject.quote(apiPath)
    val methodLiteral = JSONObject.quote(method.uppercase(Locale.US))
    val bodyLiteral = if (jsonBody != null) JSONObject.quote(jsonBody) else "null"
    return "if(!window.__gmgnFastFetch){$FAST_FETCH_INSTALL_JS}window.__gmgnFastFetch($ridLiteral,$urlLiteral,$methodLiteral,$bodyLiteral);"
  }

  private fun stubResponseForRequest(request: WebResourceRequest?): WebResourceResponse? {
    val rawUrl = request?.url?.toString().orEmpty()
    if (rawUrl.isBlank()) return null
    val lower = rawUrl.lowercase(Locale.US)
    if (lower.contains("challenges.cloudflare.com")) return null
    val isAnalystRoute = lower.contains("/api/v1/token_info/") ||
      lower.contains("/api/v1/mutil_window_token_info") ||
      lower.contains("/defi/quotation/v1/tokens/sol/")
    if (isAnalystRoute) return null
    if (idleReady && (
        lower.contains("/rank/") ||
          lower.contains("/trenches") ||
          lower.contains("/swaps/") ||
          lower.contains("/hot_token") ||
          lower.contains("/banner") ||
          lower.contains("/notice") ||
          lower.contains("/advert") ||
          lower.contains("/user/") ||
          lower.contains("/wallet/") ||
          lower.contains("/portfolio") ||
          lower.contains("/kline") ||
          lower.contains("/candles") ||
          lower.contains("/holdings") ||
          lower.contains("/recommend") ||
          lower.contains("/discover")
        )
    ) {
      return emptyStubResponse(mimeType = "application/json", body = """{"code":0,"msg":"ok","data":{}}""")
    }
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

    if (pathOnly.endsWith(".css")) {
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

  private fun emptyStubResponse(mimeType: String = "text/plain", body: String = ""): WebResourceResponse =
    WebResourceResponse(
      mimeType,
      "utf-8",
      200,
      "OK",
      mapOf("Access-Control-Allow-Origin" to "*"),
      ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
    )

  private inner class SessionFetchBridge {
    @JavascriptInterface
    fun onFetchResult(requestId: String?, statusCode: Int, body: String?, error: String?) {
      val rid = requestId.orEmpty().trim()
      if (rid.isBlank()) return
      val outcome = GmgnFetchOutcome(
        httpCode = statusCode,
        body = body,
        error = error?.takeIf { it.isNotBlank() },
        viaWebView = true
      )
      pendingFetches.remove(rid)?.complete(outcome)
    }
  }
}
