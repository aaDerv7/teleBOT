package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.example.domain.model.TargetPool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight ephemeral WebView scanner that captures GMGN Solana trending & trenches
 * API responses and extracts ranked candidates via [GmgnDiscoveryParser].
 */
class GmgnScoutScanner(
  private val context: Context,
  private val hostContainer: ViewGroup
) {
  private val parseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  @SuppressLint("SetJavaScriptEnabled")
  suspend fun scanFrontpage(
    url: String,
    targetPool: TargetPool,
    maxMarketCapUsd: Double,
    maxCandidates: Int = 5
  ): List<GmgnDiscoveredCandidate> {
    val isDisposed = AtomicBoolean(false)
    val done = CompletableDeferred<Unit>()
    val candidatesLock = Any()
    val collected = LinkedHashMap<String, GmgnDiscoveredCandidate>()
    var webView: WebView? = null

    try {
      val bridge = ScoutJsBridge(isDisposed) { capturedUrl, statusCode, body ->
        if (isDisposed.get() || statusCode !in 200..299) return@ScoutJsBridge
        if (!GmgnDiscoveryParser.isCandidateFeedUrl(capturedUrl)) return@ScoutJsBridge
        parseScope.launch {
          if (isDisposed.get()) return@launch
          val parsed = GmgnDiscoveryParser.parseCandidates(
            rawJson = body,
            targetPool = targetPool,
            maxMarketCapUsd = maxMarketCapUsd,
            maxResults = maxCandidates * 2
          )
          if (parsed.isEmpty()) return@launch
          val reachedLimit: Boolean
          synchronized(candidatesLock) {
            for (item in parsed) {
              val prev = collected[item.signal.contractAddress]
              if (prev == null || item.score > prev.score) {
                collected[item.signal.contractAddress] = item
              }
            }
            reachedLimit = collected.size >= maxCandidates
          }
          if (reachedLimit && !done.isCompleted) {
            done.complete(Unit)
          }
        }
      }

      withContext(Dispatchers.Main) {
        val wv = WebView(hostContainer.context)
        webView = wv
        val oneDpPx = TypedValue.applyDimension(
          TypedValue.COMPLEX_UNIT_DIP, 1f, context.resources.displayMetrics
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
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(wv, true)
        with(wv.settings) {
          javaScriptEnabled = true
          domStorageEnabled = true
          databaseEnabled = true
          userAgentString = DESKTOP_UA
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
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) offscreenPreRaster = false
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = false
        }
        wv.addJavascriptInterface(bridge, "ScoutBridge")
        wv.webChromeClient = object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
          override fun onJsAlert(v: WebView?, u: String?, m: String?, r: JsResult?): Boolean { r?.cancel(); return true }
          override fun onJsConfirm(v: WebView?, u: String?, m: String?, r: JsResult?): Boolean { r?.cancel(); return true }
          override fun onJsPrompt(v: WebView?, u: String?, m: String?, d: String?, r: JsPromptResult?): Boolean { r?.cancel(); return true }
        }
        wv.webViewClient = object : WebViewClient() {
          override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val reqUrl = request?.url?.toString()?.lowercase(Locale.US).orEmpty()
            if (BLOCKED_EXTENSIONS.any { reqUrl.contains(it) }) {
              return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            return super.shouldInterceptRequest(view, request)
          }

          override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
            super.onPageStarted(view, pageUrl, favicon)
            if (!isDisposed.get() && pageUrl != null && pageUrl != "about:blank") {
              view?.evaluateJavascript(SCOUT_INTERCEPTOR_JS, null)
            }
          }

          override fun onPageFinished(view: WebView?, pageUrl: String?) {
            super.onPageFinished(view, pageUrl)
            if (!isDisposed.get() && pageUrl != null && pageUrl != "about:blank") {
              view?.evaluateJavascript(SCOUT_INTERCEPTOR_JS, null)
            }
          }

          override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            if (!done.isCompleted) done.complete(Unit)
            return true
          }
        }
        hostContainer.addView(wv)
        wv.loadUrl(url)
      }

      withTimeoutOrNull(SCAN_TIMEOUT_MS) { done.await() }
      return synchronized(candidatesLock) {
        collected.values.sortedByDescending { it.score }.take(maxCandidates)
      }
    } finally {
      isDisposed.set(true)
      withContext(NonCancellable + Dispatchers.Main) {
        webView?.let { wv ->
          runCatching { wv.stopLoading() }
          runCatching { wv.onPause() }
          runCatching { wv.removeJavascriptInterface("ScoutBridge") }
          runCatching { hostContainer.removeView(wv) }
          runCatching { wv.loadUrl("about:blank") }
          runCatching { wv.clearHistory() }
          runCatching { wv.removeAllViews() }
          runCatching { wv.destroy() }
        }
      }
    }
  }

  private class ScoutJsBridge(
    private val isDisposed: AtomicBoolean,
    private val onCaptured: (url: String, statusCode: Int, body: String) -> Unit
  ) {
    @JavascriptInterface
    fun onScoutPayload(url: String?, statusCode: Int, body: String?) {
      if (isDisposed.get() || url.isNullOrBlank() || body.isNullOrBlank()) return
      onCaptured(url, statusCode, body)
    }
  }

  companion object {
    const val URL_TRENDING = "https://gmgn.ai/?chain=sol"
    const val URL_TRENCHES = "https://gmgn.ai/sol/trenches"
    private const val SCAN_TIMEOUT_MS = 7_500L
    private const val DESKTOP_UA =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val BLOCKED_EXTENSIONS = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".woff", ".woff2", ".ttf", ".mp4")

    private const val SCOUT_INTERCEPTOR_JS = """
      (function() {
        if (window.__gmgnScoutInstalled) return;
        window.__gmgnScoutInstalled = true;
        function report(url, status, body) {
          try {
            if (!url || !body || typeof ScoutBridge === 'undefined') return;
            var u = String(url).toLowerCase();
            if (u.indexOf('trenches') === -1 && u.indexOf('/rank') === -1 &&
                u.indexOf('pump_rank') === -1 && u.indexOf('new_pair') === -1 &&
                u.indexOf('new_creation') === -1 && u.indexOf('hot_token') === -1 &&
                u.indexOf('/pairs') === -1) return;
            var str = typeof body === 'string' ? body : JSON.stringify(body);
            if (str && str.length > 2) ScoutBridge.onScoutPayload(String(url), Number(status || 200), str.slice(0, 120000));
          } catch (_) {}
        }
        var origFetch = window.fetch;
        if (typeof origFetch === 'function') {
          window.fetch = function() {
            var arg0 = arguments[0];
            var reqUrl = typeof arg0 === 'string' ? arg0 : (arg0 && arg0.url ? arg0.url : '');
            return origFetch.apply(this, arguments).then(function(resp) {
              try {
                resp.clone().text().then(function(txt) { report(resp.url || reqUrl, resp.status, txt); }).catch(function(){});
              } catch (_) {}
              return resp;
            });
          };
        }
        var OrigXhr = window.XMLHttpRequest;
        if (OrigXhr && OrigXhr.prototype) {
          var origOpen = OrigXhr.prototype.open;
          var origSend = OrigXhr.prototype.send;
          OrigXhr.prototype.open = function(m, u) { this.__scoutUrl = u ? String(u) : ''; return origOpen.apply(this, arguments); };
          OrigXhr.prototype.send = function() {
            var self = this;
            this.addEventListener('load', function() {
              try {
                if (typeof self.responseText === 'string') report(self.responseURL || self.__scoutUrl, self.status, self.responseText);
              } catch (_) {}
            });
            return origSend.apply(this, arguments);
          };
        }
      })();
    """
  }
}
