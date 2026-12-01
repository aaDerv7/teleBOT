package com.aistudio.solbot.engine.gmgn

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class GmgnSnapshotResult(
    val analysis: TokenAnalysisResult,
    val complete: Boolean,
    val elapsedMs: Long,
    val missingEndpoints: List<String>
)

private fun hasMeaningfulJsonData(value: Any?): Boolean = when (value) {
    is JSONObject -> {
        val keys = value.keys()
        var meaningful = false
        while (keys.hasNext() && !meaningful) {
            val key = keys.next()
            if (key !in setOf("code", "msg", "message", "success", "request_id")) {
                meaningful = hasMeaningfulJsonData(value.opt(key))
            }
        }
        meaningful
    }
    is JSONArray -> value.length() > 0
    is String -> value.isNotBlank()
    is Number -> value.toDouble().isFinite()
    is Boolean -> true
    else -> false
}

/**
 * One-at-a-time, on-demand GMGN WebView worker.
 * Each mint gets a fresh WebView session; the view is destroyed after the snapshot
 * or the hard 10-second deadline. No background GMGN polling is performed.
 */
class GmgnOnDemandClient(context: Context) {
    companion object {
        const val HARD_TIMEOUT_MS = 10_000L
        private const val GMGN_ORIGIN = "https://gmgn.ai"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val SNAPSHOT_JS = """
            (function() {
              if (window.__telebotGmgnInterceptorInstalled) return;
              window.__telebotGmgnInterceptorInstalled = true;
              var bridge = function(payload) {
                try {
                  if (window.AndroidBridge && window.AndroidBridge.postMessage) {
                    window.AndroidBridge.postMessage(JSON.stringify(payload));
                  }
                } catch (_) {}
              };
              var resolveUrl = function(raw) {
                try { return new URL(String(raw || ''), window.location.href).href; }
                catch (_) { return String(raw || ''); }
              };
              var shouldCapture = function(url) {
                var u = String(url || '').toLowerCase();
                if (!u || u.indexOf('data:') === 0 || u.indexOf('blob:') === 0) return false;
                if (/google-analytics|googletagmanager|sentry.io|cloudflareinsights/.test(u)) return false;
                var p = u.split('?')[0];
                return !/\.(js|css|png|jpe?g|webp|gif|svg|woff2?|ttf|ico|map)$/.test(p);
              };
              var forward = function(url, status, body) {
                var full = String(url || '');
                if (!shouldCapture(full)) return;
                var raw = typeof body === 'string' ? body.trim() : '';
                var code = Number(status || 0);
                var low = full.toLowerCase();
                var isWs = low.indexOf('ws://') === 0 || low.indexOf('wss://') === 0;
                var api = /\/api\/|\/defi\/|\/vas\/|\/quotation\/|\/v1\/|\/market\/|\/token/i.test(low);
                var looksJson = raw.charAt(0) === '{' || raw.charAt(0) === '[';
                if (!api && !isWs && !looksJson && code < 400) return;
                if (!raw && code < 400) return;
                bridge({type:'capture',url:full,status:code,body:raw.slice(0,48000)});
              };
              if (typeof window.fetch === 'function') {
                var originalFetch = window.fetch.bind(window);
                window.fetch = function(input, init) {
                  var requestUrl = '';
                  try { requestUrl = typeof input === 'string' ? input : (input && input.url ? input.url : String(input)); } catch (_) {}
                  var fullUrl = resolveUrl(requestUrl);
                  return originalFetch(input, init).then(function(response) {
                    try {
                      if (response && response.clone && shouldCapture(fullUrl)) {
                        var status = response.status || 0;
                        response.clone().text().then(function(body) { forward(fullUrl,status,body); })
                          .catch(function() { forward(fullUrl,status,''); });
                      }
                    } catch (_) {}
                    return response;
                  });
                };
              }
              if (typeof window.XMLHttpRequest === 'function') {
                var originalOpen = XMLHttpRequest.prototype.open;
                var originalSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method,url) {
                  this.__telebotUrl = resolveUrl(url);
                  return originalOpen.apply(this,arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                  if (!this.__telebotHooked) {
                    this.__telebotHooked = true;
                    this.addEventListener('load',function() {
                      try {
                        var body = '';
                        if (this.responseType === '' || this.responseType === 'text') body = this.responseText;
                        else if (this.responseType === 'json' && this.response) body = JSON.stringify(this.response);
                        forward(this.responseURL || this.__telebotUrl || '',this.status || 0,body);
                      } catch (_) {}
                    });
                  }
                  return originalSend.apply(this,arguments);
                };
              }
              if (typeof window.WebSocket === 'function') {
                var NativeWebSocket = window.WebSocket;
                class TelebotWebSocket extends NativeWebSocket {
                  constructor(url,protocols) {
                    if (protocols !== undefined) super(url,protocols); else super(url);
                    var wsUrl = String(url || '');
                    this.addEventListener('message',function(event) {
                      try {
                        var data = event && event.data;
                        if (typeof data === 'string') forward(wsUrl,101,data);
                        else if (data instanceof ArrayBuffer && typeof TextDecoder !== 'undefined')
                          forward(wsUrl,101,new TextDecoder('utf-8',{fatal:false}).decode(new Uint8Array(data)));
                        else if (typeof Blob !== 'undefined' && data instanceof Blob && typeof TextDecoder !== 'undefined')
                          data.arrayBuffer().then(function(buf) { forward(wsUrl,101,new TextDecoder('utf-8',{fatal:false}).decode(new Uint8Array(buf))); });
                      } catch (_) {}
                    });
                  }
                }
                window.WebSocket = TelebotWebSocket;
              }
              bridge({type:'interceptor_ready',url:window.location.href});
            })();
        """.trimIndent()
    }

    private val appContext = context.applicationContext
    private val workerMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    suspend fun analyze(mint: String): GmgnSnapshotResult = workerMutex.withLock {
        require(mint.matches(Regex("[1-9A-HJ-NP-Za-km-z]{32,44}"))) { "Invalid Solana mint address" }
        val startedAt = System.currentTimeMillis()
        val latestJson = AtomicReference<String?>(null)
        val result = withTimeoutOrNull(HARD_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Pair<String, Boolean>> { continuation ->
                    val webView = WebView(appContext)
                    val finished = AtomicBoolean(false)
                    val destroyed = AtomicBoolean(false)
                    fun cleanup() {
                        if (destroyed.compareAndSet(false, true)) {
                            runCatching { WebViewCompat.removeWebMessageListener(webView, "AndroidBridge") }
                            runCatching { webView.stopLoading() }
                            runCatching { webView.loadUrl("about:blank") }
                            runCatching { webView.destroy() }
                        }
                    }
                    fun finish(json: String?, complete: Boolean) {
                        if (finished.compareAndSet(false, true)) {
                            if (continuation.isActive) continuation.resume((json ?: latestJson.get().orEmpty()) to complete)
                            cleanup()
                        }
                    }
                    continuation.invokeOnCancellation {
                        mainHandler.post { cleanup() }
                    }

                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                        finish(null, false)
                        return@suspendCancellableCoroutine
                    }

                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = false
                        userAgentString = DESKTOP_UA
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        javaScriptCanOpenWindowsAutomatically = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        allowFileAccess = false
                        allowContentAccess = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }
                    CookieManager.getInstance().setAcceptCookie(true)

                    WebViewCompat.addWebMessageListener(
                        webView,
                        "AndroidBridge",
                        setOf(GMGN_ORIGIN)
                    ) { _, message, sourceOrigin, isMainFrame, _ ->
                        if (!isMainFrame || sourceOrigin.toString() != GMGN_ORIGIN) return@addWebMessageListener
                        val messageJson = runCatching { JSONObject(message.data ?: "") }.getOrNull() ?: return@addWebMessageListener
                        when (messageJson.optString("type")) {
                            "interceptor_ready" -> {
                                val aggregate = runCatching { JSONObject(latestJson.get().orEmpty()) }.getOrElse {
                                    JSONObject().put("ca", mint)
                                }
                                aggregate.put("bridgeReady", true)
                                aggregate.put("pageUrl", messageJson.optString("url", ""))
                                val statuses = aggregate.optJSONArray("endpointStatuses") ?: JSONArray()
                                for (key in listOf("info", "security", "holders", "traders", "kline")) {
                                    val exists = (0 until statuses.length()).any { statuses.optJSONObject(it)?.optString("key") == key }
                                    if (!exists) statuses.put(JSONObject()
                                        .put("key", key).put("label", key.replaceFirstChar { it.uppercase() })
                                        .put("url", "").put("status", 0).put("ok", false).put("hasData", false)
                                        .put("rawText", "INTERCEPTOR_READY • waiting for matching GMGN response"))
                                }
                                aggregate.put("endpointStatuses", statuses)
                                latestJson.set(aggregate.toString())
                            }
                            "capture" -> {
                                val url = messageJson.optString("url", "")
                                val status = messageJson.optInt("status", -1)
                                val body = messageJson.optString("body", "")
                                val lower = url.lowercase()
                                val key = when {
                                    lower.contains("security") || lower.contains("rug") -> "security"
                                    lower.contains("holder") -> "holders"
                                    lower.contains("trader") || lower.contains("profit") -> "traders"
                                    lower.contains("kline") || lower.contains("candle") || lower.contains("ohlc") -> "kline"
                                    lower.contains("/tokens/") || lower.contains("token_info") || lower.contains("mutil_window") || lower.contains("token_stat") -> "info"
                                    lower.startsWith("ws://") || lower.startsWith("wss://") -> "stream"
                                    else -> ""
                                }
                                val aggregate = runCatching { JSONObject(latestJson.get().orEmpty()) }.getOrElse {
                                    JSONObject().put("ca", mint).put("endpointStatuses", JSONArray())
                                }
                                val captures = aggregate.optJSONArray("captures") ?: JSONArray()
                                captures.put(JSONObject().put("url", url).put("status", status).put("body", body.take(24000)))
                                if (captures.length() > 80) {
                                    val bounded = JSONArray()
                                    for (i in captures.length() - 80 until captures.length()) bounded.put(captures.opt(i))
                                    aggregate.put("captures", bounded)
                                } else aggregate.put("captures", captures)
                                if (key.isNotBlank()) {
                                    val parsed = runCatching {
                                        when {
                                            body.trim().startsWith("{") -> JSONObject(body)
                                            body.trim().startsWith("[") -> JSONArray(body)
                                            else -> null
                                        }
                                    }.getOrNull()
                                    if (key == "stream") {
                                        if (parsed != null) {
                                            val stream = aggregate.optJSONArray("stream") ?: JSONArray()
                                            if (parsed is JSONArray) {
                                                for (i in 0 until parsed.length()) stream.put(parsed.opt(i))
                                            } else {
                                                stream.put(parsed)
                                            }
                                            val bounded = JSONArray()
                                            for (i in maxOf(0, stream.length() - 30) until stream.length()) bounded.put(stream.opt(i))
                                            aggregate.put("stream", bounded)
                                            aggregate.put("streamUrl", url)
                                        }
                                        latestJson.set(aggregate.toString())
                                        return@addWebMessageListener
                                    }
                                    if (parsed != null) aggregate.put(key, parsed)
                                    val statuses = aggregate.optJSONArray("endpointStatuses") ?: JSONArray()
                                    val statusItem = JSONObject()
                                        .put("key", key)
                                        .put("label", key.replaceFirstChar { it.uppercase() })
                                        .put("url", url)
                                        .put("status", status)
                                        .put("ok", status in 200..299)
                                        .put("hasData", hasMeaningfulJsonData(parsed))
                                        .put("rawText", body.take(4000))
                                    val rebuilt = JSONArray()
                                    for (i in 0 until statuses.length()) {
                                        val item = statuses.optJSONObject(i) ?: continue
                                        if (item.optString("key") != key) rebuilt.put(item)
                                    }
                                    rebuilt.put(statusItem)
                                    aggregate.put("endpointStatuses", rebuilt)
                                    latestJson.set(aggregate.toString())
                                } else {
                                    latestJson.set(aggregate.toString())
                                }
                                val required = listOf("info", "security", "holders", "traders", "kline")
                                    val complete = required.all { requiredKey ->
                                        (0 until rebuilt.length()).any { i ->
                                            val item = rebuilt.optJSONObject(i)
                                            item?.optString("key") == requiredKey &&
                                                item.optBoolean("ok") && item.optBoolean("hasData")
                                        }
                                    }
                                    if (complete) finish(aggregate.toString(), true)
                                }
                            }
                            "error" -> finish(latestJson.get(), false)
                        }
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val uri = request?.url ?: return true
                            return !(uri.scheme == "https" && uri.host == "gmgn.ai")
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            val uri = runCatching { Uri.parse(url.orEmpty()) }.getOrNull()
                            if (uri?.scheme != "https" || uri.host != "gmgn.ai") {
                                finish(latestJson.get(), false)
                            } else {
                                view?.evaluateJavascript(SNAPSHOT_JS, null)
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            val uri = runCatching { Uri.parse(url.orEmpty()) }.getOrNull()
                            if (uri?.scheme == "https" && uri.host == "gmgn.ai") {
                                view?.evaluateJavascript(SNAPSHOT_JS, null)
                            }
                        }

                        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                            if (request?.isForMainFrame == true) finish(latestJson.get(), false)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            finish(latestJson.get(), false)
                            return true
                        }
                    }
                    webView.loadUrl("$GMGN_ORIGIN/sol/token/${Uri.encode(mint)}")
                }
            }
        }

        val json = result?.first ?: latestJson.get()
        val completeFromWorker = result?.second == true
        val base = TokenAnalysisResult(contractAddress = mint)
        val analysis = json?.let { GmgnJsonAnalystParser.parseInstantCombinedResult(base, it) } ?: base
        val required = listOf("info", "security", "holders", "traders", "kline")
        val missing = required.filter { key ->
            analysis.endpointStatuses.none { it.key == key && it.ok && it.hasData }
        }
        GmgnSnapshotResult(
            analysis = analysis,
            complete = completeFromWorker && missing.isEmpty(),
            elapsedMs = System.currentTimeMillis() - startedAt,
            missingEndpoints = missing
        )
    }
}
