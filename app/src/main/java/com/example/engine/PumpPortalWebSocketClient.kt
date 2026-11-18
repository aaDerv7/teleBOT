package com.example.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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

data class PumpPortalMigration(
  val mint: String,
  val pool: String,
  val signature: String,
  val cachedName: String? = null,
  val cachedSymbol: String? = null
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
  private val _migrations = MutableSharedFlow<PumpPortalMigration>(extraBufferCapacity = 128)
  val migrations = _migrations.asSharedFlow()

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
      connectLocked()
    }
  }

  fun stop() {
    synchronized(lock) {
      running = false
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
        webSocket.send(JSONObject().put("method", "subscribeMigration").toString())
        webSocket.send(JSONObject().put("method", "subscribeNewToken").toString())
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        handleMessage(text)
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        scheduleReconnect(webSocket, attempt)
      }

      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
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
      val json = JSONObject(raw)
      when (json.optString("txType")) {
        "create" -> {
          val mint = json.optString("mint")
          if (mint.isNotBlank()) {
            val name = json.optString("name").takeIf { it.isNotBlank() }
            val symbol = json.optString("symbol").takeIf { it.isNotBlank() }
            if (name != null || symbol != null) {
              synchronized(tokenCache) {
                tokenCache[mint] = (name ?: symbol ?: "TOKEN") to (symbol ?: name ?: "TOKEN")
              }
            }
          }
        }
        "migrate" -> {
          val mint = json.optString("mint")
          if (mint.isBlank()) return
          val cached = synchronized(tokenCache) { tokenCache[mint] }
          _migrations.tryEmit(
            PumpPortalMigration(
              mint = mint,
              pool = json.optString("pool").ifBlank { "unknown" },
              signature = json.optString("signature"),
              cachedName = cached?.first,
              cachedSymbol = cached?.second
            )
          )
        }
      }
    } catch (_: Exception) {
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
