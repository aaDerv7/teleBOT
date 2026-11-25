package com.example.engine

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class HeliusRiskEvent(val mint: String, val signature: String, val direction: String, val receivedAtMillis: Long)

/** Standard Helius logsSubscribe; telemetry only, never an autonomous SELL trigger. */
class HeliusRiskStreamClient(private val apiKey: () -> String?) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
  private val _events = MutableSharedFlow<HeliusRiskEvent>(extraBufferCapacity = 256)
  val events = _events.asSharedFlow()
  private val lock = Any()
  private var socket: WebSocket? = null
  private var running = false
  private var reconnect: Job? = null
  private var delayMs = 1000L
  private var generation = 0L
  private var nextId = 1
  private val mints = linkedSetOf<String>()
  private val requests = mutableMapOf<Int, String>()
  private val subscriptions = mutableMapOf<Long, String>()

  fun start() { synchronized(lock) { if (running || apiKey().isNullOrBlank()) return; running = true; connectLocked() } }
  fun updateMints(values: Collection<String>) {
    synchronized(lock) {
      val next = values.filter { it.isNotBlank() }.toSet()
      if (mints == next) return
      mints.clear(); mints.addAll(next)
      socket?.let { ws ->
        subscriptions.keys.toList().forEach { subId ->
          ws.send(JSONObject().put("jsonrpc", "2.0").put("id", nextId++).put("method", "logsUnsubscribe").put("params", org.json.JSONArray().put(subId)).toString())
        }
        subscriptions.clear(); requests.clear(); subscribeAll(ws)
      }
    }
  }
  fun stop() { synchronized(lock) { running = false; generation++; reconnect?.cancel(); reconnect = null; socket?.close(1000, "RISK stopped"); socket = null; requests.clear(); subscriptions.clear() } }

  private fun connectLocked() {
    val key = apiKey()?.takeIf { it.isNotBlank() } ?: return
    if (!running || socket != null) return
    val attempt = ++generation
    socket = http.newWebSocket(Request.Builder().url("wss://mainnet.helius-rpc.com/?api-key=$key").build(), object : WebSocketListener() {
      override fun onOpen(ws: WebSocket, response: Response) { synchronized(lock) { if (!running || attempt != generation) { ws.close(1000, "stale"); return }; socket = ws; delayMs = 1000L; subscribeAll(ws) } }
      override fun onMessage(ws: WebSocket, text: String) { handle(text) }
      override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { schedule(ws, attempt) }
      override fun onClosed(ws: WebSocket, code: Int, reason: String) { schedule(ws, attempt) }
    })
  }
  private fun subscribeAll(ws: WebSocket) {
    mints.forEach { mint ->
      val id = nextId++; requests[id] = mint
      val params = org.json.JSONArray().put(JSONObject().put("mentions", org.json.JSONArray().put(mint))).put(JSONObject().put("commitment", "confirmed"))
      if (!ws.send(JSONObject().put("jsonrpc","2.0").put("id",id).put("method","logsSubscribe").put("params",params).toString())) requests.remove(id)
    }
  }
  private fun handle(raw: String) { runCatching {
    val root = JSONObject(raw)
    if (root.has("id") && root.has("result")) {
      val id = root.optInt("id"); val sub = root.optLong("result")
      synchronized(lock) { requests.remove(id)?.let { subscriptions[sub] = it } }; return
    }
    if (root.optString("method") != "logsNotification") return
    val p = root.optJSONObject("params") ?: return
    val mint = synchronized(lock) { subscriptions[p.optLong("subscription")] } ?: return
    val value = p.optJSONObject("result")?.optJSONObject("value") ?: return
    if (!value.isNull("err")) return
    val logs = value.optJSONArray("logs") ?: return
    val joined = (0 until logs.length()).joinToString("\n") { logs.optString(it) }
    val dir = when { joined.contains("Instruction: Buy", true) -> "BUY"; joined.contains("Instruction: Sell", true) -> "SELL"; else -> "TX" }
    _events.tryEmit(HeliusRiskEvent(mint, value.optString("signature"), dir, System.currentTimeMillis()))
  } }
  private fun schedule(ws: WebSocket, attempt: Long) { synchronized(lock) {
    if (socket === ws) socket = null
    if (!running || attempt != generation || reconnect?.isActive == true) return
    val wait = delayMs; delayMs = (delayMs * 2).coerceAtMost(30000L); requests.clear(); subscriptions.clear()
    reconnect = scope.launch { delay(wait); synchronized(lock) { if (running && socket == null && attempt == generation) connectLocked() } }
  } }
}
