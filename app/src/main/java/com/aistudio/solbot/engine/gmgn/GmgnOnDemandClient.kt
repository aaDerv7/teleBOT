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
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class GmgnSnapshotResult(
    val analysis: TokenAnalysisResult,
    val complete: Boolean,
    val elapsedMs: Long,
    val missingEndpoints: List<String>
)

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
              if (window.__telebotGmgnSnapshotStarted) return;
              window.__telebotGmgnSnapshotStarted = true;
              const mint = new URL(window.location.href).pathname.split('/').filter(Boolean).pop();
              const cleanMint = decodeURIComponent(mint || '');
              const endpoints = [
                {key:'info', url:'/defi/quotation/v1/tokens/sol/' + encodeURIComponent(cleanMint)},
                {key:'security', url:'/defi/quotation/v1/tokens/security/sol/' + encodeURIComponent(cleanMint)},
                {key:'holders', url:'/defi/quotation/v1/tokens/top_holders/sol/' + encodeURIComponent(cleanMint)},
                {key:'traders', url:'/defi/quotation/v1/tokens/top_traders/sol/' + encodeURIComponent(cleanMint)},
                {key:'kline', url:'/defi/quotation/v1/tokens/kline/sol/' + encodeURIComponent(cleanMint) + '?resolution=1m&limit=30'}
              ];
              const labels = {info:'TokenInfo',security:'Security',holders:'Holders',traders:'Traders',kline:'Kline'};
              const combined = {ca:cleanMint,fetchedAt:Date.now(),info:null,security:null,holders:null,traders:null,kline:null,endpointStatuses:[]};
              const hasData = function(p) {
                if (!p || typeof p !== 'object') return false;
                if (typeof p.code === 'number' && p.code !== 0 && !p.data) return false;
                const d = Object.prototype.hasOwnProperty.call(p,'data') ? p.data : p;
                if (d === null || d === undefined) return false;
                if (Array.isArray(d)) return d.length > 0;
                if (typeof d === 'object') return Object.keys(d).length > 0;
                return Boolean(d);
              };
              const send = function(complete) {
                try {
                  window.AndroidBridge.postMessage(JSON.stringify({type:'snapshot',complete:complete,payload:combined}));
                } catch (_) {}
              };
              const sleep = ms => new Promise(resolve => setTimeout(resolve,ms));
              const run = async function() {
                const deadline = Date.now() + 9000;
                while (Date.now() < deadline) {
                  const missing = endpoints.filter(e => {
                    const status = combined.endpointStatuses.find(s => s.key === e.key);
                    return !status || !status.hasData;
                  });
                  if (missing.length === 0) { send(true); return; }
                  const settled = await Promise.allSettled(missing.map(async e => {
                    const controller = new AbortController();
                    const timer = setTimeout(() => controller.abort(), 1800);
                    try {
                      const response = await fetch(e.url,{method:'GET',credentials:'include',headers:{'Accept':'application/json'},signal:controller.signal});
                      const raw = await response.text();
                      let parsed = null;
                      try { parsed = raw ? JSON.parse(raw) : null; } catch (_) {}
                      return {entry:e,status:response.status,ok:response.ok,data:parsed,rawText:parsed ? null : raw.slice(0,1000)};
                    } finally {
                      clearTimeout(timer);
                    }
                  }));
                  settled.forEach((item,index) => {
                    const entry = missing[index];
                    let status;
                    if (item.status === 'fulfilled') {
                      const v = item.value;
                      const valid = v.ok && hasData(v.data);
                      if (valid) combined[entry.key] = v.data;
                      status = {key:entry.key,label:labels[entry.key],url:window.location.origin + entry.url,status:v.status,ok:v.ok,hasData:valid,rawText:v.data ? JSON.stringify(v.data).slice(0,1000) : v.rawText};
                    } else {
                      status = {key:entry.key,label:labels[entry.key],url:window.location.origin + entry.url,status:-1,ok:false,hasData:false,error:String(item.reason || 'fetch rejected')};
                    }
                    const oldIndex = combined.endpointStatuses.findIndex(s => s.key === entry.key);
                    if (oldIndex >= 0) combined.endpointStatuses[oldIndex] = status;
                    else combined.endpointStatuses.push(status);
                  });
                  combined.fetchedAt = Date.now();
                  const complete = endpoints.every(e => {
                    const status = combined.endpointStatuses.find(s => s.key === e.key);
                    return !!status && status.ok && status.hasData;
                  });
                  send(complete);
                  if (complete) return;
                  await sleep(350);
                }
                send(false);
              };
              run().catch(error => {
                try { window.AndroidBridge.postMessage(JSON.stringify({type:'error',message:String(error)})); } catch (_) {}
              });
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
                            "snapshot" -> {
                                val payload = messageJson.optJSONObject("payload")?.toString() ?: return@addWebMessageListener
                                latestJson.set(payload)
                                if (messageJson.optBoolean("complete")) finish(payload, true)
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
                            if (uri?.scheme != "https" || uri.host != "gmgn.ai") finish(latestJson.get(), false)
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
