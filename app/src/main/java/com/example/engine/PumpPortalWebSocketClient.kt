package com.example.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Call
import org.json.JSONObject
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

data class PumpPortalNewPair(
  val mint: String,
  val pool: String,
  val signature: String,
  val cachedName: String? = null,
  val cachedSymbol: String? = null
)

data class PumpPortalConnectionStatus(
  val state: String = "STOPPED",
  val receivedMessages: Long = 0L,
  val migrationEvents: Long = 0L,
  val ignoredMessages: Long = 0L,
  val lastEventType: String = "—",
  val lastError: String? = null,
  val updatedAtMillis: Long = System.currentTimeMillis()
)

data class DexTokenMetadata(
  val name: String,
  val symbol: String,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val pool: String
)

/**
 * App-scoped PumpPortal listener. A single instance owns the only WebSocket.
 * Reconnects are serialized and the previous socket is closed before a new one is opened.
 */
class PumpPortalWebSocketClient private constructor() {
  companion object {
    @Volatile private var INSTANCE: PumpPortalWebSocketClient? = null
    fun getInstance(): PumpPortalWebSocketClient =
      INSTANCE ?: synchronized(this) {
        INSTANCE ?: PumpPortalWebSocketClient().also { INSTANCE = it }
      }

    private const val WS_URL = "wss://pumpportal.fun/api/data"
    private const val DEX_URL = "https://api.dexscreener.com/latest/dex/tokens/"
    private const val RECONNECT_DELAY_MS = 5_000L
    private const val MAX_CACHE_ENTRIES = 5_000
  }

  private val http = OkHttpClient.Builder()
    .pingInterval(25, TimeUnit.SECONDS)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .build()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  // Do not replay old migrations when Engine restarts; collector is attached before socket start.
  private val _newPairs = MutableSharedFlow<PumpPortalNewPair>(replay = 0, extraBufferCapacity = 128)
  val newPairs = _newPairs.asSharedFlow()
  private val _connectionStatus = MutableStateFlow(PumpPortalConnectionStatus())
  val connectionStatus: StateFlow<PumpPortalConnectionStatus> = _connectionStatus.asStateFlow()

  private fun updateStatus(transform: (PumpPortalConnectionStatus) -> PumpPortalConnectionStatus) {
    _connectionStatus.value = transform(_connectionStatus.value).copy(updatedAtMillis = System.currentTimeMillis())
  }

  private val seenMigrations = object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
      size > MAX_CACHE_ENTRIES
  }

  private val tokenCache = object : LinkedHashMap<String, Pair<String, String>>(256, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, String>>?): Boolean =
      size > MAX_CACHE_ENTRIES
  }

  private val lock = Any()
  @Volatile private var socket: WebSocket? = null
  @Volatile private var running = false
  private var reconnectJob: Job? = null
  private var generation = 0L

  fun start() {
    synchronized(lock) {
      if (running) return
      running = true
      updateStatus { it.copy(state = "CONNECTING", lastError = null) }
      connectLocked()
    }
  }

  fun stop() {
    synchronized(lock) {
      running = false
      updateStatus { it.copy(state = "STOPPED") }
      generation++
      reconnectJob?.cancel()
      reconnectJob = null
      socket?.close(1000, "Scout stopped")
      socket = null
    }
  }

  private fun connectLocked() {
    if (!running || socket != null) return
    val attempt = ++generation
    val request = Request.Builder().url(WS_URL).build()
    socket = http.newWebSocket(request, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        synchronized(lock) {
          if (!running || attempt != generation) {
            webSocket.close(1000, "Stale connection")
            return
          }
          socket = webSocket
          reconnectJob?.cancel()
          reconnectJob = null
        }
        val subscribed = webSocket.send(JSONObject().put("method", "subscribeMigration").toString())
        updateStatus { it.copy(state = if (subscribed) "CONNECTED • SUBSCRIBE SENT" else "SUBSCRIBE SEND FAILED", lastError = if (subscribed) null else "WebSocket rejected subscribeMigration") }
        if (!subscribed) webSocket.close(1011, "Migration subscription send failed")
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        handleMessage(text)
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        updateStatus { it.copy(state = "CONNECTION ERROR", lastError = t.message ?: t.javaClass.simpleName) }
        scheduleReconnect(webSocket, attempt)
      }

      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        updateStatus { it.copy(state = "DISCONNECTED", lastError = "WebSocket closed: $code $reason".take(180)) }
        scheduleReconnect(webSocket, attempt)
      }
    })
  }

  private fun scheduleReconnect(failedSocket: WebSocket, attempt: Long) {
    synchronized(lock) {
      if (socket === failedSocket) socket = null
      if (!running || attempt != generation || reconnectJob?.isActive == true) return
      reconnectJob = scope.launch {
        delay(RECONNECT_DELAY_MS)
        synchronized(lock) {
          if (running && socket == null && attempt == generation) connectLocked()
        }
      }
    }
  }

  private fun handleMessage(raw: String) {
    try {
      val root = JSONObject(raw)
      val payload = root.optJSONObject("data")
        ?: root.optJSONObject("transaction")
        ?: root
      fun firstString(key: String): String {
        val direct = root.optString(key).trim()
        if (direct.isNotBlank() && direct != "null") return direct
        val nested = payload.optString(key).trim()
        return nested.takeUnless { it.isBlank() || it == "null" }.orEmpty()
      }

      val rawType = sequenceOf("txType", "type", "event", "method")
        .map { firstString(it) }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
      updateStatus {
        it.copy(
          receivedMessages = it.receivedMessages + 1,
          lastEventType = rawType.ifBlank { "(no event type)" }
        )
      }

      val eventType = sequenceOf("txType", "type", "event")
        .map { firstString(it).lowercase() }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
      val isMigration = eventType in setOf("complete", "migration", "migrate", "migrated")
      if (isMigration) {
        val mint = firstString("mint").ifBlank { firstString("tokenMint") }
        if (mint.isBlank()) {
          updateStatus {
            it.copy(
              ignoredMessages = it.ignoredMessages + 1,
              state = "MIGRATION EVENT WITHOUT MINT",
              lastError = "Migration payload did not contain mint/tokenMint"
            )
          }
          return
        }

        val signature = firstString("signature").ifBlank { firstString("txSignature") }
        val dedupeKey = signature.ifBlank { mint }
        val isDuplicate = synchronized(seenMigrations) {
          if (seenMigrations.containsKey(dedupeKey)) true
          else {
            seenMigrations[dedupeKey] = true
            false
          }
        }
        if (isDuplicate) {
          updateStatus { it.copy(ignoredMessages = it.ignoredMessages + 1, state = "DUPLICATE MIGRATION IGNORED") }
          return
        }

        val cached = synchronized(tokenCache) { tokenCache[mint] }
        val name = firstString("name").takeIf { it.isNotBlank() } ?: cached?.first
        val symbol = firstString("symbol").takeIf { it.isNotBlank() } ?: cached?.second
        val emitted = _newPairs.tryEmit(
          PumpPortalNewPair(
            mint = mint,
            pool = firstString("pool").ifBlank { "PumpSwap" },
            signature = signature,
            cachedName = name,
            cachedSymbol = symbol
          )
        )
        updateStatus {
          it.copy(
            migrationEvents = it.migrationEvents + 1,
            state = if (emitted) "MIGRATION RECEIVED" else "MIGRATION BUFFER FULL",
            lastError = if (emitted) null else "SharedFlow buffer rejected migration"
          )
        }
      } else {
        updateStatus { current ->
          val state = if (rawType.isBlank()) "CONNECTED • UNKNOWN MESSAGE SHAPE" else "CONNECTED • UNHANDLED EVENT: $rawType"
          current.copy(
            ignoredMessages = current.ignoredMessages + 1,
            state = if (current.state.startsWith("CONNECTED • UNHANDLED") ||
              current.state == "CONNECTED • UNKNOWN MESSAGE SHAPE") current.state else state
          )
        }
      }
    } catch (error: Exception) {
      updateStatus {
        it.copy(
          ignoredMessages = it.ignoredMessages + 1,
          state = "MESSAGE PARSE ERROR",
          lastError = error.message ?: error.javaClass.simpleName
        )
      }
      // Ignore malformed or unrelated stream messages; keep the socket alive.
    }
  }

  suspend fun fetchDexMetadata(mint: String): DexTokenMetadata? = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url(DEX_URL + mint)
      .header("Accept", "application/json")
      .build()
    try {
      http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@withContext null
        val root = JSONObject(response.body?.string().orEmpty())
        val pairs = root.optJSONArray("pairs") ?: return@withContext null
        var best: JSONObject? = null
        var bestLiquidity = -1.0
        for (i in 0 until pairs.length()) {
          val pair = pairs.optJSONObject(i) ?: continue
          val liquidity = pair.optJSONObject("liquidity")?.optDouble("usd", 0.0) ?: 0.0
          if (liquidity > bestLiquidity) {
            bestLiquidity = liquidity
            best = pair
          }
        }
        val pair = best ?: return@withContext null
        val base = pair.optJSONObject("baseToken")
        val quote = pair.optJSONObject("quoteToken")
        val baseAddress = base?.optString("address").orEmpty()
        val token = if (baseAddress.equals(mint, true)) base else quote
        val tokenName = token?.optString("name").orEmpty()
        val tokenSymbol = token?.optString("symbol").orEmpty()
        val marketCap = pair.optDouble("marketCap", pair.optDouble("fdv", 0.0))
        val dexId = pair.optString("dexId")
        val pool = when {
          dexId.contains("raydium", true) -> "Raydium"
          dexId.contains("pump", true) -> "PumpSwap"
          else -> dexId.ifBlank { "unknown" }
        }
        DexTokenMetadata(
          name = tokenName,
          symbol = tokenSymbol,
          liquidityUsd = bestLiquidity.coerceAtLeast(0.0),
          marketCapUsd = marketCap.coerceAtLeast(0.0),
          pool = pool
        )
      }
    } catch (_: IOException) {
      null
    } catch (_: Exception) {
      null
    }
  }
}
