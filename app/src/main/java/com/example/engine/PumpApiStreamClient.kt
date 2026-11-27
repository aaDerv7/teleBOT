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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

data class PumpApiStreamEvent(
  val action: String,
  val mint: String,
  val signature: String,
  val poolId: String,
  val pool: String,
  val block: Long,
  val txIndex: Long,
  val timestampMillis: Long,
  val market: PumpApiMarketData?,
  val priceUpdated: Boolean,
  val marketCapUpdated: Boolean,
  val liquidityUpdated: Boolean,
  val buyVolumeUsd: Double,
  val sellVolumeUsd: Double,
  val buyCount: Int,
  val sellCount: Int,
  val isMigration: Boolean,
  val mintAuthority: String?,
  val freezeAuthority: String?,
  val burnedLiquidity: String?
)

data class PumpApiConnectionStatus(
  val state: String = "STOPPED",
  val receivedMessages: Long = 0L,
  val migrationEvents: Long = 0L,
  val marketEvents: Long = 0L,
  val ignoredMessages: Long = 0L,
  val droppedEvents: Long = 0L,
  val lastEventType: String = "—",
  val lastError: String? = null,
  val updatedAtMillis: Long = System.currentTimeMillis()
)

/**
 * One app-scoped PumpAPI stream. PumpAPI sends the whole indexed event stream;
 * filtering, mint watching, deduplication and reconnects are handled locally.
 */
class PumpApiStreamClient private constructor() {
  companion object {
    @Volatile private var INSTANCE: PumpApiStreamClient? = null
    fun getInstance(): PumpApiStreamClient =
      INSTANCE ?: synchronized(this) {
        INSTANCE ?: PumpApiStreamClient().also { INSTANCE = it }
      }

    private const val WS_URL = "wss://stream.pumpapi.io/"
    private const val MAX_SEEN_EVENTS = 12_000
    private const val MAX_MARKET_CACHE_ENTRIES = 5_000
    private const val WSOL = "So11111111111111111111111111111111111111112"
    private val STABLE_MINTS = setOf(
      "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
      "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
    )
  }

  private data class CachedMarket(val value: PumpApiMarketData, val receivedAtMs: Long)

  private val http = OkHttpClient.Builder()
    .pingInterval(0, TimeUnit.SECONDS)
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .build()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _events = MutableSharedFlow<PumpApiStreamEvent>(replay = 0, extraBufferCapacity = 8_192)
  val events = _events.asSharedFlow()
  private val _connectionStatus = MutableStateFlow(PumpApiConnectionStatus())
  val connectionStatus: StateFlow<PumpApiConnectionStatus> = _connectionStatus.asStateFlow()

  private val watchedMints = ConcurrentHashMap.newKeySet<String>()
  private val receivedMessageCounter = AtomicLong(0L)
  private val ignoredMessageCounter = AtomicLong(0L)
  private val markets = object : LinkedHashMap<String, CachedMarket>(256, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMarket>?): Boolean =
      size > MAX_MARKET_CACHE_ENTRIES
  }
  private val lastOrderByMint = ConcurrentHashMap<String, Pair<Long, Long>>()
  private val seenEvents = object : LinkedHashMap<String, Boolean>(2_048, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
      size > MAX_SEEN_EVENTS
  }

  private val lock = Any()
  @Volatile private var socket: WebSocket? = null
  @Volatile private var running = false
  @Volatile private var socketConnected = false
  @Volatile private var solPriceUsd = 150.0
  private var reconnectJob: Job? = null
  private var idleWatchdogJob: Job? = null
  private var stableConnectionJob: Job? = null
  private val connectionOpenedAtMs = AtomicLong(0L)
  private val lastInboundMessageAtMs = AtomicLong(0L)
  private var generation = 0L
  private var reconnectAttempts = 0

  val isConnected: Boolean
    get() = socketConnected

  fun setSolPriceUsd(value: Double) {
    if (value.isFinite() && value > 1.0) solPriceUsd = value
  }

  fun watchMint(mint: String) {
    val normalized = mint.trim()
    if (normalized.isNotBlank()) watchedMints.add(normalized)
  }

  fun watchMints(mints: Collection<String>) {
    mints.forEach(::watchMint)
  }

  fun latestMarket(mint: String): PumpApiMarketData? = synchronized(markets) { markets[mint]?.value }

  fun cachedMarket(mint: String, maxAgeMs: Long = Long.MAX_VALUE): PumpApiMarketData? {
    val cached = synchronized(markets) { markets[mint] } ?: return null
    val age = System.currentTimeMillis() - cached.receivedAtMs
    return cached.value.takeIf { age in 0..maxAgeMs }
  }

  fun start() {
    synchronized(lock) {
      if (running) return
      running = true
      reconnectAttempts = 0
      updateStatus { it.copy(state = "CONNECTING", lastError = null) }
      connectLocked()
    }
  }

  fun stop() {
    synchronized(lock) {
      running = false
      socketConnected = false
      generation++
      reconnectJob?.cancel()
      reconnectJob = null
      idleWatchdogJob?.cancel()
      idleWatchdogJob = null
      stableConnectionJob?.cancel()
      stableConnectionJob = null
      socket?.close(1000, "Engine stopped")
      socket = null
      updateStatus { it.copy(state = "STOPPED") }
    }
  }

  private fun connectLocked() {
    if (!running || socket != null) return
    val attempt = ++generation
    updateStatus { it.copy(state = "CONNECTING", lastError = null) }
    val request = Request.Builder().url(WS_URL).build()
    socket = http.newWebSocket(request, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        synchronized(lock) {
          if (!running || attempt != generation) {
            webSocket.close(1000, "Stale connection")
            return
          }
          socket = webSocket
          socketConnected = true
          lastInboundMessageAtMs.set(System.currentTimeMillis())
          connectionOpenedAtMs.set(System.currentTimeMillis())
          stableConnectionJob?.cancel()
          stableConnectionJob = scope.launch {
            delay(60_000L)
            synchronized(lock) {
              if (running && attempt == generation && socket === webSocket && socketConnected) {
                reconnectAttempts = 0
              }
            }
          }
          reconnectJob?.cancel()
          reconnectJob = null
          startIdleWatchdogLocked(webSocket, attempt)
        }
        updateStatus { it.copy(state = "CONNECTED", lastError = null) }
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        recordInboundMessage(webSocket, attempt)
        handleMessage(text)
      }

      override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        recordInboundMessage(webSocket, attempt)
        handleMessage(bytes.utf8())
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (attempt == generation && running) {
          socketConnected = false
          idleWatchdogJob?.cancel()
          idleWatchdogJob = null
          stableConnectionJob?.cancel()
          stableConnectionJob = null
          val ageMs = (System.currentTimeMillis() - connectionOpenedAtMs.get()).coerceAtLeast(0L)
          val cause = t.cause?.let { " | cause=${it.javaClass.simpleName}:${it.message}" }.orEmpty()
          val handshake = response?.let { " | HTTP ${it.code}" }.orEmpty()
          val detail = "${t.javaClass.simpleName}: ${t.message ?: "no message"}$cause$handshake | age=${ageMs}ms"
          updateStatus { it.copy(state = "CONNECTION ERROR", lastError = detail.take(360)) }
          scheduleReconnect(webSocket, attempt)
        }
      }

      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (attempt == generation && running) {
          updateStatus { it.copy(lastError = "Server closing: $code $reason".take(360)) }
        }
      }

      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (attempt == generation && running) {
          socketConnected = false
          idleWatchdogJob?.cancel()
          idleWatchdogJob = null
          stableConnectionJob?.cancel()
          stableConnectionJob = null
          val ageMs = (System.currentTimeMillis() - connectionOpenedAtMs.get()).coerceAtLeast(0L)
          updateStatus { it.copy(state = "DISCONNECTED", lastError = "WebSocket closed: $code $reason | age=${ageMs}ms".take(360)) }
          scheduleReconnect(webSocket, attempt)
        }
      }
    })
  }

  /**
   * Detect a stalled inbound stream without client-generated WebSocket pings.
   * 15s without application data is diagnostic only; reconnect at 30s to avoid
   * treating a short quiet period as a dead connection.
   */
  private fun startIdleWatchdogLocked(webSocket: WebSocket, attempt: Long) {
    idleWatchdogJob?.cancel()
    idleWatchdogJob = scope.launch {
      while (isActive && running && socketConnected && attempt == generation && socket === webSocket) {
        delay(5_000L)
        if (!running || !socketConnected || attempt != generation || socket !== webSocket) break
        val idleMs = (System.currentTimeMillis() - lastInboundMessageAtMs.get()).coerceAtLeast(0L)
        when {
          idleMs >= 30_000L -> {
            updateStatus {
              it.copy(state = "IDLE TIMEOUT", lastError = "No inbound WebSocket data for ${idleMs / 1_000L}s; reconnecting")
            }
            webSocket.close(4000, "Inbound data idle timeout")
            break
          }
          idleMs >= 15_000L -> {
            updateStatus {
              if (it.state == "IDLE SUSPECT") it
              else it.copy(state = "IDLE SUSPECT", lastError = "No inbound WebSocket data for ${idleMs / 1_000L}s")
            }
          }
          else -> {
            if (_connectionStatus.value.state == "IDLE SUSPECT") {
              updateStatus { it.copy(state = "CONNECTED", lastError = null) }
            }
          }
        }
      }
    }
  }

  private fun recordInboundMessage(webSocket: WebSocket, attempt: Long) {
    if (attempt != generation || socket !== webSocket) return
    lastInboundMessageAtMs.set(System.currentTimeMillis())
    if (_connectionStatus.value.state == "IDLE SUSPECT") {
      updateStatus { it.copy(state = "CONNECTED", lastError = null) }
    }
  }

  private fun scheduleReconnect(failedSocket: WebSocket, attempt: Long) {
    synchronized(lock) {
      if (socket === failedSocket) socket = null
      if (!running || attempt != generation || reconnectJob?.isActive == true) return
      val exponent = reconnectAttempts.coerceAtMost(5)
      val backoff = (1_000L * (1 shl exponent)).coerceAtMost(30_000L)
      reconnectAttempts++
      reconnectJob = scope.launch {
        delay(backoff)
        synchronized(lock) {
          if (running && socket == null && attempt == generation) connectLocked()
        }
      }
    }
  }

  private fun handleMessage(raw: String) {
    val received = receivedMessageCounter.incrementAndGet()
    if (received % 250L == 0L) {
      updateStatus { it.copy(receivedMessages = received, ignoredMessages = ignoredMessageCounter.get()) }
    }
    try {
      val root = JSONObject(raw)
      val action = root.optString("action").trim().lowercase()
      val mint = root.optString("mint").trim().ifBlank { root.optString("baseMint").trim() }
      val pool = root.optString("pool").trim().ifBlank { root.optString("platform").trim() }
      val isMigration = action == "migrate" && pool.contains("pump", ignoreCase = true)
      val recognizedAction = action in setOf(
        "buy", "sell", "trade", "migrate", "createpool", "add", "remove"
      ) || action.contains("liquidity")
      if (mint.isBlank() || !recognizedAction || (!isMigration && !watchedMints.contains(mint))) {
        recordIgnoredMessage()
        return
      }

      val signature = root.optString("signature").takeUnless { it.isBlank() || it == "null" }.orEmpty()
      val poolId = root.optString("poolId").takeUnless { it.isBlank() || it == "null" }.orEmpty()
      val block = root.optLong("block", 0L)
      val txIndex = root.optLong("txIndex", 0L)
      val dedupeKey = listOf(signature, action, poolId, block.toString(), txIndex.toString(), mint).joinToString("|")
      if (signature.isNotBlank()) {
        val duplicate = synchronized(seenEvents) {
          if (seenEvents.containsKey(dedupeKey)) true else {
            seenEvents[dedupeKey] = true
            false
          }
        }
        if (duplicate) {
          recordIgnoredMessage()
          return
        }
      }
      if (block > 0L) {
        val priorOrder = lastOrderByMint[mint]
        if (priorOrder != null &&
          (block < priorOrder.first || (block == priorOrder.first && txIndex < priorOrder.second))) {
          recordIgnoredMessage()
          return
        }
        if (priorOrder == null || block > priorOrder.first ||
          (block == priorOrder.first && txIndex > priorOrder.second)) {
          lastOrderByMint[mint] = block to txIndex
        }
      }

      if (isMigration) watchMint(mint)
      val timestampRaw = root.optLong("timestamp", System.currentTimeMillis())
      val timestampMs = if (timestampRaw in 1L..9_999_999_999L) timestampRaw * 1_000L else timestampRaw
      val previous = synchronized(markets) { markets[mint]?.value }
      val incomingPrice = root.optDouble("priceUsd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
      val incomingMarketCap = root.optDouble("marketCapUsd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
      val priceUpdated = incomingPrice != null
      val marketCapUpdated = incomingMarketCap != null
      val price = incomingPrice ?: previous?.priceUsd
      val marketCap = incomingMarketCap ?: previous?.marketCapUsd ?: 0.0
      val quoteMint = root.optString("quoteMint")
      val quotePriceUsd = root.optDouble("quotePriceUsd", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        ?: when {
          quoteMint == WSOL -> solPriceUsd
          STABLE_MINTS.contains(quoteMint) -> 1.0
          else -> Double.NaN
        }
      val hasReserves = root.has("tokensInPool") && root.has("quoteInPool")
      val tokenReserve = root.optDouble("tokensInPool", Double.NaN)
      val quoteReserve = root.optDouble("quoteInPool", Double.NaN)
      val explicitLiquidity = root.optDouble("liquidityUsd", Double.NaN)
      val liquidityUpdated = (explicitLiquidity.isFinite() && explicitLiquidity >= 0.0) ||
        (hasReserves && tokenReserve.isFinite() && quoteReserve.isFinite() &&
          tokenReserve >= 0.0 && quoteReserve >= 0.0 && price != null && quotePriceUsd.isFinite())
      val liquidityKnown = liquidityUpdated || previous?.liquidityKnown == true
      val computedLiquidity = when {
        explicitLiquidity.isFinite() && explicitLiquidity >= 0.0 -> explicitLiquidity
        liquidityUpdated && hasReserves -> 2.0 * min(tokenReserve * (price ?: 0.0), quoteReserve * quotePriceUsd)
        else -> previous?.liquidityUsd ?: 0.0
      }.coerceAtLeast(0.0)
      val poolLabel = when {
        pool.contains("pump", true) -> "PumpSwap"
        pool.contains("raydium", true) -> "Raydium"
        pool.contains("meteora", true) -> "Meteora"
        pool.contains("orca", true) -> "Orca"
        pool.isNotBlank() -> pool
        else -> previous?.pool ?: "Unknown"
      }
      val market = PumpApiMarketData(
        symbol = root.optString("symbol").takeIf { it.isNotBlank() && it != "null" } ?: previous?.symbol.orEmpty(),
        tokenName = root.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: previous?.tokenName,
        liquidityUsd = computedLiquidity,
        liquidityKnown = liquidityKnown,
        marketCapUsd = marketCap,
        priceUsd = price,
        pool = poolLabel,
        fetchedAtMillis = timestampMs
      )
      synchronized(markets) { markets[mint] = CachedMarket(market, System.currentTimeMillis()) }

      val (buyVolumeUsd, sellVolumeUsd, buyCount, sellCount) = parseFlow(root, action, quoteMint, quotePriceUsd)
      val event = PumpApiStreamEvent(
        action = action,
        mint = mint,
        signature = signature,
        poolId = poolId,
        pool = poolLabel,
        block = block,
        txIndex = txIndex,
        timestampMillis = timestampMs,
        market = market,
        priceUpdated = priceUpdated,
        marketCapUpdated = marketCapUpdated,
        liquidityUpdated = liquidityUpdated,
        buyVolumeUsd = buyVolumeUsd,
        sellVolumeUsd = sellVolumeUsd,
        buyCount = buyCount,
        sellCount = sellCount,
        isMigration = isMigration,
        mintAuthority = root.optString("mintAuthority").takeUnless { it.isBlank() || it == "null" },
        freezeAuthority = root.optString("freezeAuthority").takeUnless { it.isBlank() || it == "null" },
        burnedLiquidity = root.optString("burnedLiquidity").takeUnless { it.isBlank() || it == "null" }
      )
      val emitted = _events.tryEmit(event)
      updateStatus {
        it.copy(
          receivedMessages = receivedMessageCounter.get(),
          ignoredMessages = ignoredMessageCounter.get(),
          migrationEvents = it.migrationEvents + if (isMigration) 1 else 0,
          marketEvents = it.marketEvents + if (isMigration) 0 else 1,
          droppedEvents = it.droppedEvents + if (emitted) 0 else 1,
          lastEventType = action,
          state = "CONNECTED",
          lastError = if (emitted) null else "Event buffer full; stream consumer is behind"
        )
      }
    } catch (error: Exception) {
      val ignored = ignoredMessageCounter.incrementAndGet()
      updateStatus {
        it.copy(
          receivedMessages = receivedMessageCounter.get(),
          ignoredMessages = ignored,
          lastEventType = "PARSE ERROR",
          lastError = (error.message ?: error.javaClass.simpleName).take(180)
        )
      }
    }
  }

  private fun parseFlow(
    root: JSONObject,
    action: String,
    quoteMint: String,
    quotePriceUsd: Double
  ): FlowTotals {
    var buys = 0
    var sells = 0
    var buyVolume = 0.0
    var sellVolume = 0.0
    val breakdown = root.optJSONArray("breakdown")
    if (breakdown != null && breakdown.length() > 0) {
      for (index in 0 until breakdown.length()) {
        val item = breakdown.optJSONObject(index) ?: continue
        val side = item.optString("action").lowercase()
        val amount = item.optDouble("quoteAmount", 0.0).coerceAtLeast(0.0)
        val usd = if (quotePriceUsd.isFinite()) amount * quotePriceUsd else 0.0
        when (side) {
          "buy" -> { buys++; buyVolume += usd }
          "sell" -> { sells++; sellVolume += usd }
        }
      }
    } else if (action == "buy" || action == "sell") {
      val amount = root.optDouble("quoteAmount", 0.0).coerceAtLeast(0.0)
      val usd = if (quotePriceUsd.isFinite()) amount * quotePriceUsd else 0.0
      if (action == "buy") { buys = 1; buyVolume = usd }
      else { sells = 1; sellVolume = usd }
    }
    return FlowTotals(buyVolume, sellVolume, buys, sells)
  }

  private data class FlowTotals(
    val buyVolumeUsd: Double,
    val sellVolumeUsd: Double,
    val buyCount: Int,
    val sellCount: Int
  )

  private fun recordIgnoredMessage() {
    val ignored = ignoredMessageCounter.incrementAndGet()
    if (ignored % 250L == 0L) {
      updateStatus {
        it.copy(receivedMessages = receivedMessageCounter.get(), ignoredMessages = ignored)
      }
    }
  }

  private fun updateStatus(transform: (PumpApiConnectionStatus) -> PumpApiConnectionStatus) {
    _connectionStatus.value = transform(_connectionStatus.value)
      .copy(updatedAtMillis = System.currentTimeMillis())
  }
}
