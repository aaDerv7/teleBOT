package com.example.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * App-wide Helius on-chain data provider.
 *
 * Uses one authenticated WebSocket for Pump.fun/PumpSwap program logs and the
 * same API key for read-only JSON-RPC calls. It never signs or submits trades.
 */
class HeliusGlobalDataClient {
  companion object {
    private const val WS_BASE = "wss://mainnet.helius-rpc.com/?api-key="
    private const val RPC_BASE = "https://mainnet.helius-rpc.com/?api-key="
    private const val PUMP_FUN_PROGRAM = "6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P"
    private const val PUMP_AMM_PROGRAM = "pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA"
    private const val MAX_SEEN = 4000
    private val QUOTE_MINTS = setOf(
      "So11111111111111111111111111111111111111112",
      "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
      "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
    )
  }

  private val http = OkHttpClient.Builder()
    .pingInterval(25, TimeUnit.SECONDS)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .build()
  private val rpcHttp = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .build()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _newPairs = MutableSharedFlow<PumpPortalNewPair>(extraBufferCapacity = 128)
  val newPairs = _newPairs.asSharedFlow()
  private val _status = MutableStateFlow("STOPPED")
  val status = _status.asStateFlow()
  private val seen = LinkedHashSet<String>()
  private val lock = Any()
  @Volatile private var apiKey: String? = null
  @Volatile private var socket: WebSocket? = null
  @Volatile private var running = false
  private var reconnectJob: Job? = null
  private var generation = 0L
  private var requestId = 1

  fun start(key: String?) {
    val normalized = key?.trim().orEmpty()
    if (normalized.isBlank()) {
      _status.value = "API KEY MISSING"
      return
    }
    synchronized(lock) {
      if (running && apiKey == normalized) return
      stopLocked()
      apiKey = normalized
      running = true
      _status.value = "CONNECTING"
      connectLocked()
    }
  }

  fun stop() {
    synchronized(lock) { stopLocked() }
    _status.value = "STOPPED"
  }

  private fun stopLocked() {
    running = false
    generation++
    reconnectJob?.cancel()
    reconnectJob = null
    socket?.close(1000, "Helius provider stopped")
    socket = null
  }

  private fun connectLocked() {
    if (!running || socket != null) return
    val key = apiKey ?: return
    val attempt = ++generation
    val request = Request.Builder().url(WS_BASE + key).build()
    socket = http.newWebSocket(request, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        synchronized(lock) {
          if (!running || attempt != generation) {
            webSocket.close(1000, "Stale Helius connection")
            return
          }
          socket = webSocket
        }
        val pumpFun = webSocket.send(subscription(1, PUMP_FUN_PROGRAM))
        val pumpAmm = webSocket.send(subscription(2, PUMP_AMM_PROGRAM))
        _status.value = if (pumpFun && pumpAmm) "CONNECTED • 2 PROGRAMS" else "SUBSCRIPTION SEND FAILED"
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        handleNotification(text)
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        _status.value = "CONNECTION ERROR • ${response?.code ?: t.message ?: "unknown"}"
        scheduleReconnect(webSocket, attempt)
      }

      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        _status.value = "DISCONNECTED • $code"
        scheduleReconnect(webSocket, attempt)
      }
    })
  }

  private fun subscription(id: Int, program: String): String =
    JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "logsSubscribe")
      .put("params", JSONArray().put(JSONObject().put("mentions", JSONArray().put(program)))
        .put(JSONObject().put("commitment", "confirmed"))).toString()

  private fun scheduleReconnect(failed: WebSocket, attempt: Long) {
    synchronized(lock) {
      if (socket === failed) socket = null
      if (!running || attempt != generation || reconnectJob?.isActive == true) return
      reconnectJob = scope.launch {
        var backoff = 2_000L
        while (isActive && running && attempt == generation) {
          delay(backoff + Random.nextLong(250L, 1250L))
          synchronized(lock) {
            if (running && socket == null && attempt == generation) connectLocked()
          }
          if (socket != null) break
          backoff = (backoff * 2).coerceAtMost(60_000L)
        }
      }
    }
  }

  private fun handleNotification(raw: String) {
    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
    val params = root.optJSONObject("params") ?: return
    val result = params.optJSONObject("result") ?: return
    val value = result.optJSONObject("value") ?: return
    if (value.has("err") && !value.isNull("err")) return
    val signature = value.optString("signature").takeIf { it.isNotBlank() } ?: return
    val logs = value.optJSONArray("logs") ?: return
    val joined = buildString {
      for (i in 0 until logs.length()) append(logs.optString(i)).append('\n')
    }.lowercase()
    // Only pool creation / migration events are forwarded; ordinary swaps are ignored.
    if (!joined.contains("migrat") && !joined.contains("createpool") &&
      !joined.contains("initializepool") && !joined.contains("initialize pool")) return
    synchronized(seen) {
      if (!seen.add(signature)) return
      if (seen.size > MAX_SEEN) seen.remove(seen.first())
    }
    scope.launch { resolveCandidate(signature, joined) }
  }

  private suspend fun resolveCandidate(signature: String, logs: String) {
    val key = apiKey ?: return
    val body = JSONObject()
      .put("jsonrpc", "2.0").put("id", requestId++)
      .put("method", "getTransaction")
      .put("params", JSONArray().put(signature).put(JSONObject()
        .put("encoding", "jsonParsed").put("commitment", "confirmed")
        .put("maxSupportedTransactionVersion", 0)))
    val request = okhttp3.Request.Builder().url(RPC_BASE + key)
      .post(body.toString().toRequestBody("application/json".toMediaType()))
      .header("Content-Type", "application/json").build()
    val responseText = runCatching {
      rpcHttp.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@use null
        response.body?.string()
      }
    }.getOrNull() ?: return
    val root = runCatching { JSONObject(responseText) }.getOrNull() ?: return
    val tx = root.optJSONObject("result") ?: return
    val meta = tx.optJSONObject("meta") ?: return
    val balances = meta.optJSONArray("postTokenBalances") ?: return
    val mints = LinkedHashSet<String>()
    for (i in 0 until balances.length()) {
      val mint = balances.optJSONObject(i)?.optString("mint").orEmpty()
      if (mint.isNotBlank() && mint !in QUOTE_MINTS) mints.add(mint)
    }
    // Ambiguous transactions are deliberately discarded to avoid feeding LP/quote mints to Analyst.
    if (mints.size != 1) {
      _status.value = "CONNECTED • AMBIGUOUS EVENT SKIPPED"
      return
    }
    val mint = mints.first()
    val pool = if (logs.contains("pump-amm") || logs.contains("pamm")) "PumpSwap" else "PumpSwap"
    _newPairs.emit(PumpPortalNewPair(mint, pool, signature))
    _status.value = "CONNECTED • MIGRATION EVENT"
  }

  suspend fun rpc(method: String, params: JSONArray = JSONArray()): JSONObject? {
    val key = apiKey ?: return null
    val body = JSONObject().put("jsonrpc", "2.0").put("id", requestId++).put("method", method).put("params", params)
    val request = okhttp3.Request.Builder().url(RPC_BASE + key)
      .post(body.toString().toRequestBody("application/json".toMediaType()))
      .header("Content-Type", "application/json").build()
    return runCatching {
      rpcHttp.newCall(request).execute().use { response ->
        if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optJSONObject("result")
      }
    }.getOrNull()
  }
}
