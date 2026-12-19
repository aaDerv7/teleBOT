package com.example.engine

import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.sol4k.Base58
import org.sol4k.PublicKey
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.pow

data class OnChainRiskSnapshot(
  val mint: String,
  val priceUsd: Double,
  val marketCapUsd: Double?,
  val liquidityUsd: Double?,
  val venue: String,
  val sourceTag: String,
  val slot: Long?,
  val totalSupply: Double?,
  val poolAddress: String? = null,
  val fetchedAtMillis: Long = System.currentTimeMillis(),
  val confirmed: Boolean = false
)

data class OnChainRiskBatchResult(
  val snapshots: Map<String, OnChainRiskSnapshot> = emptyMap(),
  val slot: Long? = null,
  val resolvedSolPriceUsd: Double? = null,
  val missingMints: List<String> = emptyList(),
  val unsupportedQuoteMints: Map<String, String> = emptyMap(),
  val rateLimited: Boolean = false,
  val errorMessage: String? = null
)

/**
 * Primary On-Chain Solana PublicNode RPC + Real-Time WebSocket Client for RISK
 * (100% Free, Batch 30, 1 RPS HTTP Reconciler + Real-Time `accountSubscribe` Stream).
 *
 * - **Real-Time Stream (`wss://solana-rpc.publicnode.com`)**: subscribes via `accountSubscribe`
 *   (`encoding="base64"`, `commitment="processed"`) to active open coins' Pump.fun `BondingCurve`
 *   PDAs, PumpSwap `baseVault` + `quoteVault`, and Pyth SOL/USD for fast ~400ms ticks while marking
 *   frames `confirmed = false` so upward MC spikes still require confirmation from the 1s `confirmed`
 *   HTTP reconciler (preventing microfork fake profits without stalling live ticks).
 * - **1 RPS HTTP Reconciler (`getMultipleAccounts` max 30 mints, `commitment="confirmed"`)**: runs
 *   alongside as the deterministic cluster-confirmed anchor and discovers initial accounts cleanly
 *   without blocking on slow `getProgramAccounts` scans.
 */
class SolanaOnChainRiskClient(
  private val http: OkHttpClient = defaultHttpClient(),
  private val wsHttp: OkHttpClient = defaultWsHttpClient(),
  private val base64Decoder: (String) -> ByteArray = { b64 -> Base64.decode(b64, Base64.DEFAULT) }
) {
  companion object {
    const val MIN_REQUEST_INTERVAL_MS = 1_000L
    const val MAX_MINTS_PER_BATCH = 30
    private const val MAX_KEYS_PER_RPC_BATCH = 95
    private const val DEFAULT_429_COOLDOWN_MS = 3_000L
    private const val DISCOVERY_VAULT_DELAY_MS = 120L
    private const val INTER_CHUNK_DELAY_MS = 120L
    private const val MISSING_CANONICAL_POOL_RETRY_MS = 10_000L
    private const val VAULT_SLOT_HEAL_AGE_MS = 2_500L
    private const val WS_RECONNECT_DELAY_MS = 3_000L
    private const val MIN_PUMPSWAP_QUOTE_SOL = 0.05
    private const val MIN_PUMPSWAP_QUOTE_USDC = 5.0

    const val SYSTEM_PROGRAM_ID = "11111111111111111111111111111111"
    const val TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    const val TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
    const val WSOL_MINT = "So11111111111111111111111111111111111111112"
    const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
    const val PUMP_FUN_PROGRAM_ID = "6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P"
    const val PUMP_AMM_PROGRAM_ID = "pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA"
    const val PYTH_SOL_USD_ACCOUNT = "7UVimffxr9ow1uXYxsr4LHAcV58mLzhmwaeKvJ1pjLiE"
    const val PUBLICNODE_RPC_URL = "https://solana-rpc.publicnode.com"
    const val PUBLICNODE_WS_URL = "wss://solana-rpc.publicnode.com"
    const val STANDARD_PUMP_FUN_SUPPLY = 1_000_000_000.0
    private const val MAYHEM_MODE_OFFSET = 81

    // Pyth SOL/USD Price Feed ID: ef0d8b6fda2ceba41da15d4095d1da392a0d2f8ed0c6c7bc0f4cfac8c280b56d
    private val PYTH_SOL_USD_FEED_ID = byteArrayOf(
      0xef.toByte(), 0x0d, 0x8b.toByte(), 0x6f, 0xda.toByte(), 0x2c, 0xeb.toByte(), 0xa4.toByte(),
      0x1d, 0xa1.toByte(), 0x5d, 0x40, 0x95.toByte(), 0xd1.toByte(), 0xda.toByte(), 0x39,
      0x2a, 0x0d, 0x2f, 0x8e.toByte(), 0xd0.toByte(), 0xc6.toByte(), 0xc7.toByte(), 0xbc.toByte(),
      0x0f, 0x4c, 0xfa.toByte(), 0xc8.toByte(), 0xc2.toByte(), 0x80.toByte(), 0xb5.toByte(), 0x6d
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val PUMP_FUN_PROGRAM_KEY = PublicKey(PUMP_FUN_PROGRAM_ID)
    private val PUMP_AMM_PROGRAM_KEY = PublicKey(PUMP_AMM_PROGRAM_ID)
    private val WSOL_BYTES = Base58.decode(WSOL_MINT)
    private val BONDING_CURVE_SEED = "bonding-curve".toByteArray(Charsets.UTF_8)
    private val POOL_AUTHORITY_SEED = "pool-authority".toByteArray(Charsets.UTF_8)
    private val POOL_SEED = "pool".toByteArray(Charsets.UTF_8)
    private val ZERO_INDEX_U16_LE = byteArrayOf(0, 0)

    private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
      .connectTimeout(2_500, TimeUnit.MILLISECONDS)
      .readTimeout(3_500, TimeUnit.MILLISECONDS)
      .callTimeout(4_500, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()

    private fun defaultWsHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .pingInterval(20, TimeUnit.SECONDS)
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .build()
  }

  internal data class MintChainMeta(
    val decimals: Int,
    val totalSupply: Double,
    val fromChain: Boolean = false
  )

  internal data class PumpSwapVaultPair(
    val poolAddress: String,
    val baseVault: String,
    val quoteVault: String,
    val quoteIsUsdc: Boolean
  )

  internal data class DecodedBondingCurve(
    val virtualTokenReserves: Double,
    val virtualSolReserves: Double,
    val realTokenReserves: Double,
    val realSolReserves: Double,
    val tokenTotalSupply: Double,
    val complete: Boolean,
    val quoteMint: String? = null,
    val quoteDecimals: Int? = null,
    val isMayhemMode: Boolean = false
  )

  internal data class DecodedPumpSwapPool(
    val baseMint: String,
    val quoteMint: String,
    val baseVault: String,
    val quoteVault: String
  )

  internal data class RpcAccountData(
    val data: ByteArray,
    val owner: String?
  )

  internal data class RpcResult(
    val slot: Long? = null,
    val accountsByAddress: Map<String, RpcAccountData?> = emptyMap(),
    val rateLimited: Boolean = false,
    val errorMessage: String? = null
  )

  private fun isTokenProgramOwner(owner: String?): Boolean =
    owner == null || owner == TOKEN_PROGRAM_ID || owner == TOKEN_2022_PROGRAM_ID

  internal enum class SubscribedRole {
    PYTH_SOL_USD,
    PUMPFUN_CURVE,
    PUMPSWAP_BASE_VAULT,
    PUMPSWAP_QUOTE_VAULT
  }

  private data class SubscribedTarget(
    val address: String,
    val canonicalMint: String,
    val role: SubscribedRole
  )

  private data class PendingSubscription(
    val target: SubscribedTarget,
    val sentAtMs: Long
  )

  private data class VaultReading(
    val amount: Double,
    val slot: Long,
    val updatedAtMs: Long
  )

  private val paceMutex = Mutex()
  @Volatile private var lastPollTickAtMs = 0L
  @Volatile private var rateLimitedUntilMs = 0L

  private val mintMetaCache = ConcurrentHashMap<String, MintChainMeta>()
  private val pumpSwapPoolCache = ConcurrentHashMap<String, PumpSwapVaultPair>()
  private val seededPoolAddressByMint = ConcurrentHashMap<String, String>()
  private val bondingCurvePdaCache = ConcurrentHashMap<String, String>()
  private val canonicalPoolPdaCache = ConcurrentHashMap<String, String>()
  private val missingCanonicalPoolRetryAfterMs = ConcurrentHashMap<String, Long>()
  private val healthyPoolSeenByMint = ConcurrentHashMap.newKeySet<String>()
  private val mayhemModeByMint = ConcurrentHashMap.newKeySet<String>()
  private val unsupportedQuoteMintByMint = ConcurrentHashMap<String, String>()

  fun unsupportedQuoteMint(mint: String): String? =
    unsupportedQuoteMintByMint[mint.trim().lowercase(Locale.US)]

  internal fun isMayhemModeMint(mint: String): Boolean =
    mayhemModeByMint.contains(mint.trim().lowercase(Locale.US))

  internal fun effectiveSupplyForMint(mintKey: String, meta: MintChainMeta): Double {
    val raw = meta.totalSupply
    if (!raw.isFinite() || raw <= 0.0) return raw
    // Pump.fun Mayhem Mode mints an extra 1B tokens for the 24h AI agent (2B total on-chain).
    // Normalize to the standard 1B circulating basis used by Axiom/Birdeye/Jupiter/GMGN
    // so Entry and RISK share one consistent universal-chart market cap basis.
    return if (mayhemModeByMint.contains(mintKey) && raw > STANDARD_PUMP_FUN_SUPPLY) {
      STANDARD_PUMP_FUN_SUPPLY
    } else {
      raw
    }
  }

  // Real-time WebSocket stream state
  private val wsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _realtimeUpdates = MutableSharedFlow<OnChainRiskSnapshot>(
    replay = 0,
    extraBufferCapacity = 128,
    onBufferOverflow = BufferOverflow.DROP_OLDEST
  )
  val realtimeUpdates: SharedFlow<OnChainRiskSnapshot> = _realtimeUpdates.asSharedFlow()

  private val wsLock = Any()
  @Volatile private var wsRunning = false
  @Volatile private var wsOpen = false
  @Volatile private var webSocket: WebSocket? = null
  private var wsReconnectJob: Job? = null
  private var wsGeneration = 0L
  private val rpcReqId = AtomicLong(100L)

  private val activeWatchMints = ConcurrentHashMap<String, String>() // mintLower -> canonicalMint
  private val desiredTargetsByAddress = ConcurrentHashMap<String, SubscribedTarget>()
  private val pendingReqIdToTarget = ConcurrentHashMap<Long, PendingSubscription>()
  private val activeSubIdToTarget = ConcurrentHashMap<Long, SubscribedTarget>()
  private val addressToSubId = ConcurrentHashMap<String, Long>()

  private val vaultReadingsByAddress = ConcurrentHashMap<String, VaultReading>()
  @Volatile private var latestKnownSolPriceUsd: Double = 0.0
  @Volatile private var lastHttpError: String? = null

  fun startRealtimeStream() {
    synchronized(wsLock) {
      if (wsRunning) return
      wsRunning = true
      connectWebSocketLocked()
    }
  }

  fun stopRealtimeStream() {
    synchronized(wsLock) {
      wsRunning = false
      wsOpen = false
      wsGeneration++
      wsReconnectJob?.cancel()
      wsReconnectJob = null
      webSocket?.close(1000, "Risk engine stopped")
      webSocket = null
      pendingReqIdToTarget.clear()
      activeSubIdToTarget.clear()
      addressToSubId.clear()
      desiredTargetsByAddress.clear()
      activeWatchMints.clear()
      vaultReadingsByAddress.clear()
      healthyPoolSeenByMint.clear()
    }
  }

  fun seedSolPriceUsd(solPriceUsd: Double) {
    if (solPriceUsd.isFinite() && solPriceUsd in 5.0..5_000.0) {
      latestKnownSolPriceUsd = solPriceUsd
    }
  }

  fun seedTotalSupply(mint: String, totalSupply: Double?, decimals: Int = 6) {
    if (totalSupply == null || !totalSupply.isFinite() || totalSupply <= 0.0) return
    val key = mint.trim().lowercase(Locale.US)
    if (key.isEmpty()) return
    mintMetaCache.putIfAbsent(
      key,
      MintChainMeta(decimals = decimals.coerceIn(0, 18), totalSupply = totalSupply, fromChain = false)
    )
  }

  fun seedPumpSwapPoolAddress(mint: String, poolAddress: String?) {
    val cleanMint = mint.trim()
    val cleanPool = poolAddress?.trim().orEmpty()
    if (cleanMint.isEmpty() || cleanPool.isEmpty()) return
    if (runCatching { Base58.decode(cleanPool).size == 32 }.getOrDefault(false)) {
      val key = cleanMint.lowercase(Locale.US)
      seededPoolAddressByMint[key] = cleanPool
      missingCanonicalPoolRetryAfterMs.remove(key)
    }
  }

  fun evictMint(mint: String) {
    val key = mint.trim().lowercase(Locale.US)
    if (key.isEmpty()) return
    synchronized(wsLock) {
      activeWatchMints.remove(key)
      pumpSwapPoolCache.remove(key)?.let { pair ->
        vaultReadingsByAddress.remove(pair.baseVault)
        vaultReadingsByAddress.remove(pair.quoteVault)
      }
      seededPoolAddressByMint.remove(key)
      bondingCurvePdaCache.remove(key)
      canonicalPoolPdaCache.remove(key)
      missingCanonicalPoolRetryAfterMs.remove(key)
      healthyPoolSeenByMint.remove(key)
      mayhemModeByMint.remove(key)
      unsupportedQuoteMintByMint.remove(key)
      mintMetaCache.remove(key)
      syncWebSocketSubscriptionsLocked()
    }
  }

  fun syncRealtimeWatchMints(mints: List<String>) {
    val next = LinkedHashMap<String, String>()
    for (m in mints) {
      val clean = m.trim()
      if (clean.isEmpty()) continue
      val key = clean.lowercase(Locale.US)
      if (!next.containsKey(key)) next[key] = clean
      if (next.size >= MAX_MINTS_PER_BATCH) break
    }
    synchronized(wsLock) {
      activeWatchMints.clear()
      activeWatchMints.putAll(next)
      syncWebSocketSubscriptionsLocked()
    }
  }

  private fun connectWebSocketLocked() {
    if (!wsRunning || webSocket != null) return
    val attempt = ++wsGeneration
    val req = Request.Builder().url(PUBLICNODE_WS_URL).build()
    webSocket = wsHttp.newWebSocket(req, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        synchronized(wsLock) {
          if (!wsRunning || attempt != wsGeneration) {
            webSocket.close(1000, "Stale WS")
            return
          }
          this@SolanaOnChainRiskClient.webSocket = webSocket
          wsOpen = true
          wsReconnectJob?.cancel()
          wsReconnectJob = null
          pendingReqIdToTarget.clear()
          activeSubIdToTarget.clear()
          addressToSubId.clear()
          desiredTargetsByAddress.clear()
        }
        syncWebSocketSubscriptions()
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        handleWebSocketMessage(text)
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        scheduleWsReconnect(webSocket, attempt)
      }

      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        scheduleWsReconnect(webSocket, attempt)
      }
    })
  }

  private fun scheduleWsReconnect(failedSocket: WebSocket, attempt: Long) {
    synchronized(wsLock) {
      if (webSocket === failedSocket) {
        webSocket = null
        wsOpen = false
      }
      pendingReqIdToTarget.clear()
      activeSubIdToTarget.clear()
      addressToSubId.clear()
      desiredTargetsByAddress.clear()
      if (!wsRunning || attempt != wsGeneration || wsReconnectJob?.isActive == true) return
      wsReconnectJob = wsScope.launch {
        delay(WS_RECONNECT_DELAY_MS)
        synchronized(wsLock) {
          if (wsRunning && webSocket == null && attempt == wsGeneration) {
            connectWebSocketLocked()
          }
        }
      }
    }
  }

  private fun syncWebSocketSubscriptions() {
    synchronized(wsLock) {
      syncWebSocketSubscriptionsLocked()
    }
  }

  private fun syncWebSocketSubscriptionsLocked() {
    val ws = webSocket ?: return
    if (!wsOpen) return
    val nowMs = System.currentTimeMillis()
    pendingReqIdToTarget.entries.removeIf { (_, pending) -> nowMs - pending.sentAtMs > 4_000L }

    val nextTargets = linkedMapOf<String, SubscribedTarget>()
    if (activeWatchMints.isNotEmpty()) {
      nextTargets[PYTH_SOL_USD_ACCOUNT] = SubscribedTarget(
        address = PYTH_SOL_USD_ACCOUNT,
        canonicalMint = WSOL_MINT,
        role = SubscribedRole.PYTH_SOL_USD
      )
      for ((mintKey, canonicalMint) in activeWatchMints) {
        val pair = pumpSwapPoolCache[mintKey]
        if (pair != null) {
          nextTargets[pair.baseVault] = SubscribedTarget(pair.baseVault, canonicalMint, SubscribedRole.PUMPSWAP_BASE_VAULT)
          nextTargets[pair.quoteVault] = SubscribedTarget(pair.quoteVault, canonicalMint, SubscribedRole.PUMPSWAP_QUOTE_VAULT)
        } else {
          deriveBondingCurvePda(canonicalMint)?.let { curveAddr ->
            nextTargets[curveAddr] = SubscribedTarget(curveAddr, canonicalMint, SubscribedRole.PUMPFUN_CURVE)
          }
        }
      }
    }

    // Unsubscribe removed accounts
    val toRemove = desiredTargetsByAddress.keys.filter { !nextTargets.containsKey(it) }
    for (addr in toRemove) {
      desiredTargetsByAddress.remove(addr)
      val subId = addressToSubId.remove(addr)
      if (subId != null) {
        activeSubIdToTarget.remove(subId)
        val unsubPayload = JSONObject().apply {
          put("jsonrpc", "2.0")
          put("id", rpcReqId.getAndIncrement())
          put("method", "accountUnsubscribe")
          put("params", JSONArray().put(subId))
        }.toString()
        ws.send(unsubPayload)
      }
    }

    // Subscribe newly added accounts
    for ((addr, target) in nextTargets) {
      if (desiredTargetsByAddress.containsKey(addr) &&
        (addressToSubId.containsKey(addr) || pendingReqIdToTarget.values.any { it.target.address == addr })
      ) {
        continue
      }
      desiredTargetsByAddress[addr] = target
      val reqId = rpcReqId.getAndIncrement()
      pendingReqIdToTarget[reqId] = PendingSubscription(target = target, sentAtMs = nowMs)
      val subPayload = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", reqId)
        put("method", "accountSubscribe")
        put("params", JSONArray().apply {
          put(addr)
          put(JSONObject().apply {
            put("encoding", "base64")
            put("commitment", "processed")
          })
        })
      }.toString()
      if (!ws.send(subPayload)) {
        pendingReqIdToTarget.remove(reqId)
        desiredTargetsByAddress.remove(addr)
      }
    }
  }

  internal fun registerSubscriptionForTest(subId: Long, address: String, canonicalMint: String, role: SubscribedRole) {
    synchronized(wsLock) {
      val target = SubscribedTarget(address = address, canonicalMint = canonicalMint, role = role)
      desiredTargetsByAddress[address] = target
      activeSubIdToTarget[subId] = target
      addressToSubId[address] = subId
    }
  }

  internal fun seedPumpSwapPoolForTest(
    mint: String,
    poolAddress: String,
    baseVault: String,
    quoteVault: String,
    quoteIsUsdc: Boolean = false
  ) {
    val key = mint.trim().lowercase(Locale.US)
    pumpSwapPoolCache[key] = PumpSwapVaultPair(
      poolAddress = poolAddress,
      baseVault = baseVault,
      quoteVault = quoteVault,
      quoteIsUsdc = quoteIsUsdc
    )
  }

  internal fun seedVerifiedMintMetaForTest(mint: String, decimals: Int, totalSupply: Double) {
    val key = mint.trim().lowercase(Locale.US)
    mintMetaCache[key] = MintChainMeta(decimals = decimals, totalSupply = totalSupply, fromChain = true)
  }

  internal fun handleWebSocketMessage(raw: String) {
    try {
      val root = JSONObject(raw)
      // Handle accountSubscribe acknowledgment: {"jsonrpc":"2.0","result":12345,"id":101}
      val idOpt = if (root.has("id") && !root.isNull("id")) root.optLong("id", -1L) else -1L
      if (idOpt > 0L) {
        synchronized(wsLock) {
          val pendingSub = pendingReqIdToTarget.remove(idOpt)
          if (pendingSub != null && root.has("result") && !root.isNull("result")) {
            val subId = root.optLong("result", -1L)
            if (subId > 0L && desiredTargetsByAddress.containsKey(pendingSub.target.address)) {
              activeSubIdToTarget[subId] = pendingSub.target
              addressToSubId[pendingSub.target.address] = subId
            }
          } else if (pendingSub != null && root.has("error")) {
            desiredTargetsByAddress.remove(pendingSub.target.address)
          }
        }
        return
      }

      if (root.optString("method") != "accountNotification") return
      val params = root.optJSONObject("params") ?: return
      val subId = params.optLong("subscription", -1L)
      val result = params.optJSONObject("result") ?: return
      val slot = result.optJSONObject("context")?.optLong("slot", -1L)?.takeIf { it > 0L } ?: return
      val value = result.optJSONObject("value") ?: return
      val b64 = value.optJSONArray("data")?.optString(0)?.takeIf { it.isNotBlank() } ?: return
      val bytes = runCatching { base64Decoder(b64) }.getOrNull() ?: return
      processAccountNotification(subId = subId, slot = slot, bytes = bytes)
    } catch (_: Exception) {
    }
  }

  internal fun processAccountNotification(subId: Long, slot: Long, bytes: ByteArray) {
    val target = activeSubIdToTarget[subId] ?: return
    val now = System.currentTimeMillis()
    val mintKey = target.canonicalMint.lowercase(Locale.US)

    when (target.role) {
      SubscribedRole.PYTH_SOL_USD -> {
        decodePythSolUsdPrice(bytes)?.let { solUsd ->
          latestKnownSolPriceUsd = solUsd
        }
      }
      SubscribedRole.PUMPFUN_CURVE -> {
        val decoded = decodePumpFunBondingCurve(bytes) ?: return
        if (decoded.isMayhemMode) mayhemModeByMint.add(mintKey)
        if (decoded.complete) {
          // Curve just graduated! Next 1s reconciler or immediate Pool lookup will switch to PumpSwap vaults
          missingCanonicalPoolRetryAfterMs.remove(mintKey)
          unsupportedQuoteMintByMint.remove(mintKey)
          return
        }
        val snap = buildPumpFunSnapshot(
          mint = target.canonicalMint,
          curveAddress = target.address,
          decodedCurve = decoded,
          meta = mintMetaCache[mintKey],
          solPriceUsd = latestKnownSolPriceUsd,
          slot = slot,
          fetchedAtMillis = now,
          confirmed = false
        ) ?: return
        _realtimeUpdates.tryEmit(snap)
      }
      SubscribedRole.PUMPSWAP_BASE_VAULT, SubscribedRole.PUMPSWAP_QUOTE_VAULT -> {
        val amount = decodeTokenAccountAmount(bytes) ?: return
        recordVaultReadingIfNewer(target.address, amount, slot, now)
        val pair = pumpSwapPoolCache[mintKey] ?: return
        val baseReading = vaultReadingsByAddress[pair.baseVault] ?: return
        val quoteReading = vaultReadingsByAddress[pair.quoteVault] ?: return
        // Require identical Solana slot across both vaults on WebSocket frames so a single swap's
        // two vault notifications never trigger a skewed half-updated AMM ratio.
        if (baseReading.slot != quoteReading.slot) return
        val snap = buildPumpSwapSnapshot(
          mint = target.canonicalMint,
          pool = pair,
          baseRaw = baseReading.amount,
          quoteRaw = quoteReading.amount,
          meta = mintMetaCache[mintKey],
          solPriceUsd = latestKnownSolPriceUsd,
          slot = maxOf(baseReading.slot, quoteReading.slot),
          fetchedAtMillis = now,
          confirmed = false
        ) ?: return
        _realtimeUpdates.tryEmit(snap)
      }
    }
  }

  internal fun recordVaultReadingIfNewer(address: String, amount: Double, slot: Long, updatedAtMs: Long) {
    vaultReadingsByAddress.compute(address) { _, existing ->
      val isFresh = existing == null ||
        (slot > 0L && slot >= existing.slot) ||
        (existing.slot == 0L && slot == 0L) ||
        (slot > 0L && (updatedAtMs - existing.updatedAtMs) > VAULT_SLOT_HEAL_AGE_MS)
      if (isFresh) {
        VaultReading(amount = amount, slot = slot, updatedAtMs = updatedAtMs)
      } else {
        existing
      }
    }
  }

  private suspend fun pacePollTick() = paceMutex.withLock {
    val now = System.currentTimeMillis()
    val readyAt = maxOf(lastPollTickAtMs + MIN_REQUEST_INTERVAL_MS, rateLimitedUntilMs)
    val waitMs = (readyAt - now).coerceAtLeast(0L)
    if (waitMs > 0L) delay(waitMs)
    lastPollTickAtMs = System.currentTimeMillis()
  }

  suspend fun fetchMarketsBatch(
    mints: List<String>,
    knownSolPriceUsd: Double,
    includeSolPrice: Boolean = true
  ): OnChainRiskBatchResult = withContext(Dispatchers.IO) {
    if (knownSolPriceUsd.isFinite() && knownSolPriceUsd in 5.0..5_000.0 && latestKnownSolPriceUsd <= 0.0) {
      latestKnownSolPriceUsd = knownSolPriceUsd
    }

    val uniqueMints = mints.map { it.trim() }
      .filter { it.isNotBlank() }
      .distinctBy { it.lowercase(Locale.US) }
      .take(MAX_MINTS_PER_BATCH)
    if (uniqueMints.isEmpty() && !includeSolPrice) return@withContext OnChainRiskBatchResult()

    pacePollTick()

    val validMints = uniqueMints.filter { mint ->
      runCatching { Base58.decode(mint).size == 32 }.getOrDefault(false)
    }
    syncRealtimeWatchMints(validMints)

    val keysToFetch = linkedSetOf<String>()
    if (includeSolPrice) keysToFetch += PYTH_SOL_USD_ACCOUNT

    val curvePdaByMintKey = HashMap<String, String>(validMints.size)
    val canonicalPoolByMintKey = HashMap<String, String>(validMints.size)
    val seededPoolByMintKey = HashMap<String, String>(validMints.size)

    for (mint in validMints) {
      val mintKey = mint.lowercase(Locale.US)
      if (mintMetaCache[mintKey]?.fromChain != true) {
        keysToFetch += mint
      }
      val cachedVaults = pumpSwapPoolCache[mintKey]
      if (cachedVaults != null) {
        keysToFetch += cachedVaults.baseVault
        keysToFetch += cachedVaults.quoteVault
      } else {
        deriveBondingCurvePda(mint)?.let { curvePda ->
          curvePdaByMintKey[mintKey] = curvePda
          keysToFetch += curvePda
        }
        val nowMs = System.currentTimeMillis()
        val retryAfter = missingCanonicalPoolRetryAfterMs[mintKey] ?: 0L
        val canonicalPool = if (nowMs >= retryAfter) deriveCanonicalPumpSwapPoolPda(mint) else null
        val seededPool = seededPoolAddressByMint[mintKey]
        if (!canonicalPool.isNullOrBlank()) {
          canonicalPoolByMintKey[mintKey] = canonicalPool
          keysToFetch += canonicalPool
        }
        if (!seededPool.isNullOrBlank() && seededPool != canonicalPool) {
          seededPoolByMintKey[mintKey] = seededPool
          keysToFetch += seededPool
        }
      }
    }

    if (keysToFetch.isEmpty()) {
      return@withContext OnChainRiskBatchResult(missingMints = uniqueMints)
    }

    val batchRpc = fetchMultipleAccountsChunked(keysToFetch.toList())
    if (batchRpc.errorMessage != null && batchRpc.accountsByAddress.isEmpty()) {
      return@withContext OnChainRiskBatchResult(
        rateLimited = batchRpc.rateLimited,
        errorMessage = batchRpc.errorMessage,
        missingMints = uniqueMints
      )
    }

    val fetchedAt = System.currentTimeMillis()
    var latestSlot = batchRpc.slot
    val effectiveSolPriceUsd = batchRpc.accountsByAddress[PYTH_SOL_USD_ACCOUNT]
      ?.data
      ?.let { decodePythSolUsdPrice(it) }
      ?.takeIf { it.isFinite() && it in 5.0..5_000.0 }
      ?.also { latestKnownSolPriceUsd = it }
      ?: knownSolPriceUsd.takeIf { it.isFinite() && it in 5.0..5_000.0 }
      ?: latestKnownSolPriceUsd

    // Cache authentic on-chain Mint decimals & totalSupply (overwriting unverified BUY seed)
    for (mint in validMints) {
      val mintKey = mint.lowercase(Locale.US)
      if (mintMetaCache[mintKey]?.fromChain != true) {
        val rawMintAcct = batchRpc.accountsByAddress[mint]
        if (rawMintAcct != null && isTokenProgramOwner(rawMintAcct.owner)) {
          decodeMintAccountMeta(rawMintAcct.data)?.let { meta -> mintMetaCache[mintKey] = meta }
        }
      }
    }

    val snapshots = linkedMapOf<String, OnChainRiskSnapshot>()
    val unsupportedQuotes = linkedMapOf<String, String>()
    val discoveredPoolsByMint = HashMap<String, List<PumpSwapVaultPair>>()
    val newlyDiscoveredVaultMints = ArrayList<String>()

    for (mint in validMints) {
      val mintKey = mint.lowercase(Locale.US)
      val meta = mintMetaCache[mintKey]
      val cachedVaults = pumpSwapPoolCache[mintKey]
      if (cachedVaults != null) {
        val baseVaultAcct = batchRpc.accountsByAddress[cachedVaults.baseVault]
        val quoteVaultAcct = batchRpc.accountsByAddress[cachedVaults.quoteVault]
        val baseRaw = baseVaultAcct
          ?.takeIf { isTokenProgramOwner(it.owner) }
          ?.let { decodeTokenAccountAmount(it.data) }
        val quoteRaw = quoteVaultAcct
          ?.takeIf { isTokenProgramOwner(it.owner) }
          ?.let { decodeTokenAccountAmount(it.data) }
        if (baseRaw != null && quoteRaw != null) {
          val slotNow = latestSlot ?: 0L
          recordVaultReadingIfNewer(cachedVaults.baseVault, baseRaw, slotNow, fetchedAt)
          recordVaultReadingIfNewer(cachedVaults.quoteVault, quoteRaw, slotNow, fetchedAt)
          buildPumpSwapSnapshot(
            mint = mint,
            pool = cachedVaults,
            baseRaw = baseRaw,
            quoteRaw = quoteRaw,
            meta = meta,
            solPriceUsd = effectiveSolPriceUsd,
            slot = latestSlot,
            fetchedAtMillis = fetchedAt,
            confirmed = true
          )?.let { snap ->
            snapshots[mintKey] = snap
            continue
          }
        }
      }

      // Check active Pump.fun bonding curve (only while owner == PUMP_FUN_PROGRAM_ID && incomplete == false)
      val curvePda = curvePdaByMintKey[mintKey]
      val curveAcct = curvePda?.let { batchRpc.accountsByAddress[it] }
      val decodedCurve = curveAcct
        ?.takeIf { it.owner == null || it.owner == PUMP_FUN_PROGRAM_ID }
        ?.let { decodePumpFunBondingCurve(it.data) }
      if (decodedCurve != null && !decodedCurve.complete) {
        if (decodedCurve.isMayhemMode) mayhemModeByMint.add(mintKey)
        val quoteMint = decodedCurve.quoteMint
        if (!isSupportedBondingCurveQuote(quoteMint)) {
          unsupportedQuoteMintByMint[mintKey] = quoteMint!!
          unsupportedQuotes[mintKey] = quoteMint
          continue
        }
        unsupportedQuoteMintByMint.remove(mintKey)
        buildPumpFunSnapshot(
          mint = mint,
          curveAddress = curvePda,
          decodedCurve = decodedCurve,
          meta = meta,
          solPriceUsd = effectiveSolPriceUsd,
          slot = latestSlot,
          fetchedAtMillis = fetchedAt,
          confirmed = true
        )?.let { snap ->
          snapshots[mintKey] = snap
        }
        continue
      } else if (decodedCurve != null && decodedCurve.complete) {
        if (decodedCurve.isMayhemMode) mayhemModeByMint.add(mintKey)
        unsupportedQuoteMintByMint.remove(mintKey)
      }

      // Check canonical and/or seeded PumpSwap pools discovered in this batch (must be owned by PUMP_AMM_PROGRAM_ID)
      val canonicalAddr = canonicalPoolByMintKey[mintKey]
      val seededAddr = seededPoolByMintKey[mintKey]
      val candidatePairs = ArrayList<PumpSwapVaultPair>(2)
      for (poolAddr in listOfNotNull(canonicalAddr, seededAddr)) {
        val poolAcct = batchRpc.accountsByAddress[poolAddr]
        if (poolAcct != null && poolAcct.owner != null && poolAcct.owner != PUMP_AMM_PROGRAM_ID) {
          if (poolAddr == seededAddr) seededPoolAddressByMint.remove(mintKey)
          continue
        }
        val decodedPool = poolAcct
          ?.takeIf { it.owner == null || it.owner == PUMP_AMM_PROGRAM_ID }
          ?.let { decodePumpSwapPoolAccount(it.data) }
          ?: continue
        if (decodedPool.baseMint != mint) continue
        val quoteIsUsdc = decodedPool.quoteMint == USDC_MINT
        val quoteSupported = quoteIsUsdc || decodedPool.quoteMint == WSOL_MINT
        if (quoteSupported) {
          candidatePairs += PumpSwapVaultPair(
            poolAddress = poolAddr,
            baseVault = decodedPool.baseVault,
            quoteVault = decodedPool.quoteVault,
            quoteIsUsdc = quoteIsUsdc
          )
        }
      }
      if (candidatePairs.isNotEmpty()) {
        discoveredPoolsByMint[mintKey] = candidatePairs
        newlyDiscoveredVaultMints += mint
      } else if (
        decodedCurve == null &&
        canonicalAddr != null &&
        canonicalAddr in batchRpc.accountsByAddress &&
        batchRpc.accountsByAddress[canonicalAddr] == null &&
        seededAddr == null
      ) {
        missingCanonicalPoolRetryAfterMs[mintKey] = System.currentTimeMillis() + MISSING_CANONICAL_POOL_RETRY_MS
      }
    }

    // Read vaults for newly discovered PumpSwap pools immediately in 1 fast batched getMultipleAccounts
    // and select the deepest healthy pool (preferring canonical PDA on comparable depth) so shallow
    // secondary/bait pools never shadow the primary PumpSwap market.
    var vaultRateLimited = false
    var vaultErrorMessage: String? = null
    if (newlyDiscoveredVaultMints.isNotEmpty()) {
      val vaultKeys = linkedSetOf<String>()
      for (mint in newlyDiscoveredVaultMints) {
        val pairs = discoveredPoolsByMint[mint.lowercase(Locale.US)] ?: continue
        for (pair in pairs) {
          vaultKeys += pair.baseVault
          vaultKeys += pair.quoteVault
        }
      }
      if (vaultKeys.isNotEmpty()) {
        delay(DISCOVERY_VAULT_DELAY_MS)
        val vaultRpc = fetchMultipleAccountsChunked(vaultKeys.toList())
        vaultRateLimited = vaultRpc.rateLimited
        vaultErrorMessage = vaultRpc.errorMessage
        if (vaultRpc.slot != null) {
          latestSlot = maxOf(latestSlot ?: 0L, vaultRpc.slot)
        }
        val vaultFetchedAt = System.currentTimeMillis()
        for (mint in newlyDiscoveredVaultMints) {
          val mintKey = mint.lowercase(Locale.US)
          val pairs = discoveredPoolsByMint[mintKey] ?: continue
          val meta = mintMetaCache[mintKey] ?: continue
          if (!meta.fromChain) continue
          val canonicalAddr = canonicalPoolByMintKey[mintKey]

          var bestPair: PumpSwapVaultPair? = null
          var bestBaseRaw = 0.0
          var bestQuoteRaw = 0.0
          var bestQuoteUsd = -1.0
          var bestIsCanonical = false

          for (pair in pairs) {
            val baseRaw = vaultRpc.accountsByAddress[pair.baseVault]
              ?.takeIf { isTokenProgramOwner(it.owner) }
              ?.let { decodeTokenAccountAmount(it.data) }
              ?: continue
            val quoteRaw = vaultRpc.accountsByAddress[pair.quoteVault]
              ?.takeIf { isTokenProgramOwner(it.owner) }
              ?.let { decodeTokenAccountAmount(it.data) }
              ?: continue
            val baseTokens = baseRaw / 10.0.pow(meta.decimals.toDouble())
            val quoteAmount = quoteRaw / if (pair.quoteIsUsdc) 1_000_000.0 else 1_000_000_000.0
            val minQuoteDepth = if (pair.quoteIsUsdc) MIN_PUMPSWAP_QUOTE_USDC else MIN_PUMPSWAP_QUOTE_SOL
            if (!baseTokens.isFinite() || baseTokens <= 0.0 || !quoteAmount.isFinite() || quoteAmount < minQuoteDepth) {
              continue
            }
            val quoteUsd = if (pair.quoteIsUsdc) {
              quoteAmount
            } else {
              if (!effectiveSolPriceUsd.isFinite() || effectiveSolPriceUsd <= 0.0) continue
              quoteAmount * effectiveSolPriceUsd
            }
            val isCanonical = pair.poolAddress == canonicalAddr
            val shouldSelect = bestPair == null ||
              (isCanonical && !bestIsCanonical && quoteUsd >= bestQuoteUsd * 0.90) ||
              (!bestIsCanonical && !isCanonical && quoteUsd > bestQuoteUsd) ||
              (isCanonical == bestIsCanonical && quoteUsd > bestQuoteUsd) ||
              (!isCanonical && bestIsCanonical && quoteUsd > bestQuoteUsd * 1.15)
            if (shouldSelect) {
              bestPair = pair
              bestBaseRaw = baseRaw
              bestQuoteRaw = quoteRaw
              bestQuoteUsd = quoteUsd
              bestIsCanonical = isCanonical
            }
          }

          val winningPair = bestPair ?: continue
          pumpSwapPoolCache[mintKey] = winningPair
          val slotNow = latestSlot ?: 0L
          recordVaultReadingIfNewer(winningPair.baseVault, bestBaseRaw, slotNow, vaultFetchedAt)
          recordVaultReadingIfNewer(winningPair.quoteVault, bestQuoteRaw, slotNow, vaultFetchedAt)
          buildPumpSwapSnapshot(
            mint = mint,
            pool = winningPair,
            baseRaw = bestBaseRaw,
            quoteRaw = bestQuoteRaw,
            meta = meta,
            solPriceUsd = effectiveSolPriceUsd,
            slot = latestSlot,
            fetchedAtMillis = vaultFetchedAt,
            confirmed = true
          )?.let { snap -> snapshots[mintKey] = snap }
        }
      }
      syncWebSocketSubscriptions()
    }

    val missing = validMints.filter { !snapshots.containsKey(it.lowercase(Locale.US)) }
    OnChainRiskBatchResult(
      snapshots = snapshots,
      slot = latestSlot,
      resolvedSolPriceUsd = effectiveSolPriceUsd.takeIf { it in 5.0..5_000.0 },
      missingMints = missing,
      unsupportedQuoteMints = unsupportedQuotes,
      rateLimited = batchRpc.rateLimited || vaultRateLimited,
      errorMessage = batchRpc.errorMessage ?: vaultErrorMessage
    )
  }

  internal fun isSupportedBondingCurveQuote(quoteMint: String?): Boolean =
    quoteMint == null || quoteMint == SYSTEM_PROGRAM_ID || quoteMint == WSOL_MINT || quoteMint == USDC_MINT

  internal fun buildPumpFunSnapshot(
    mint: String,
    curveAddress: String,
    decodedCurve: DecodedBondingCurve,
    meta: MintChainMeta?,
    solPriceUsd: Double,
    slot: Long?,
    fetchedAtMillis: Long,
    confirmed: Boolean = false
  ): OnChainRiskSnapshot? {
    if (decodedCurve.complete) return null
    val mintKey = mint.trim().lowercase(Locale.US)
    val quoteMint = decodedCurve.quoteMint
    if (!isSupportedBondingCurveQuote(quoteMint)) {
      unsupportedQuoteMintByMint[mintKey] = quoteMint!!
      return null
    }
    unsupportedQuoteMintByMint.remove(mintKey)
    // Require authentic on-chain Mint decimals & totalSupply so unverified seeds never skew MC.
    if (meta == null || !meta.fromChain) return null
    if (decodedCurve.virtualTokenReserves <= 0.0 || decodedCurve.virtualSolReserves <= 0.0) return null

    val tokenDivisor = 10.0.pow(meta.decimals.toDouble())
    val vTokens = decodedCurve.virtualTokenReserves / tokenDivisor
    if (!vTokens.isFinite() || vTokens <= 0.0) return null

    val quoteIsUsdc = quoteMint == USDC_MINT
    val quoteDivisor = if (quoteIsUsdc) {
      val qDec = decodedCurve.quoteDecimals?.takeIf { it in 0..18 } ?: 6
      10.0.pow(qDec.toDouble())
    } else {
      1_000_000_000.0
    }
    val vQuote = decodedCurve.virtualSolReserves / quoteDivisor
    if (!vQuote.isFinite() || vQuote <= 0.0) return null

    val priceUsd = if (quoteIsUsdc) {
      vQuote / vTokens
    } else {
      if (!solPriceUsd.isFinite() || solPriceUsd <= 0.0) return null
      (vQuote / vTokens) * solPriceUsd
    }
    if (!priceUsd.isFinite() || priceUsd <= 0.0) return null

    if (decodedCurve.isMayhemMode) mayhemModeByMint.add(mintKey)
    val supply = effectiveSupplyForMint(mintKey, meta)
    val marketCapUsd = if (supply > 0.0) (priceUsd * supply).takeIf { it.isFinite() && it > 0.0 } else null
    val liquidityUsd = (if (quoteIsUsdc) 2.0 * vQuote else 2.0 * vQuote * solPriceUsd)
      .takeIf { it.isFinite() && it > 0.0 }
    return OnChainRiskSnapshot(
      mint = mint,
      priceUsd = priceUsd,
      marketCapUsd = marketCapUsd,
      liquidityUsd = liquidityUsd,
      venue = "Pump.fun",
      sourceTag = "RPC_PUMPFUN",
      slot = slot,
      totalSupply = supply.takeIf { it > 0.0 },
      poolAddress = curveAddress,
      fetchedAtMillis = fetchedAtMillis,
      confirmed = confirmed
    )
  }

  internal fun buildPumpSwapSnapshot(
    mint: String,
    pool: PumpSwapVaultPair,
    baseRaw: Double,
    quoteRaw: Double,
    meta: MintChainMeta?,
    solPriceUsd: Double,
    slot: Long?,
    fetchedAtMillis: Long,
    confirmed: Boolean = false
  ): OnChainRiskSnapshot? {
    if (meta == null || !meta.fromChain) return null
    val mintKey = mint.trim().lowercase(Locale.US)
    val decimals = meta.decimals
    val baseTokens = baseRaw / 10.0.pow(decimals.toDouble())
    val quoteAmount = quoteRaw / if (pool.quoteIsUsdc) 1_000_000.0 else 1_000_000_000.0
    val minQuoteDepth = if (pool.quoteIsUsdc) MIN_PUMPSWAP_QUOTE_USDC else MIN_PUMPSWAP_QUOTE_SOL
    val hasHealthyDepth = baseTokens.isFinite() && baseTokens > 0.0 && quoteAmount.isFinite() && quoteAmount >= minQuoteDepth
    if (!hasHealthyDepth) {
      // Ignore brand-new dust pools, but if an already-watched healthy pool suddenly drains
      // below 0.05 SOL / 5 USDC, emit a real emergency low-liquidity snapshot so RISK triggers
      // LIQUIDITY_COLLAPSE immediately instead of falling back to slower HTTP polling.
      if (!healthyPoolSeenByMint.contains(mintKey)) return null
      if (!pool.quoteIsUsdc && solPriceUsd <= 0.0) return null
      val drainedLiquidityUsd = (if (pool.quoteIsUsdc) 2.0 * quoteAmount.coerceAtLeast(0.0) else 2.0 * quoteAmount.coerceAtLeast(0.0) * solPriceUsd)
        .takeIf { it.isFinite() && it > 0.0 } ?: 0.01
      val rawDrainedPriceUsd = if (baseTokens.isFinite() && baseTokens > 0.0 && quoteAmount.isFinite() && quoteAmount > 0.0) {
        if (pool.quoteIsUsdc) quoteAmount / baseTokens else (quoteAmount / baseTokens) * solPriceUsd
      } else 1e-12
      val priceUsd = rawDrainedPriceUsd.takeIf { it.isFinite() && it > 0.0 } ?: 1e-12
      val supply = effectiveSupplyForMint(mintKey, meta)
      val marketCapUsd = if (supply > 0.0) (priceUsd * supply).takeIf { it.isFinite() && it > 0.0 } else null
      return OnChainRiskSnapshot(
        mint = mint,
        priceUsd = priceUsd,
        marketCapUsd = marketCapUsd,
        liquidityUsd = drainedLiquidityUsd,
        venue = "PumpSwap",
        sourceTag = "RPC_PUMPSWAP",
        slot = slot,
        totalSupply = supply,
        poolAddress = pool.poolAddress,
        fetchedAtMillis = fetchedAtMillis,
        confirmed = confirmed
      )
    }
    val priceUsd = if (pool.quoteIsUsdc) {
      quoteAmount / baseTokens
    } else {
      if (solPriceUsd <= 0.0) return null
      (quoteAmount / baseTokens) * solPriceUsd
    }
    if (!priceUsd.isFinite() || priceUsd <= 0.0) return null
    val supply = effectiveSupplyForMint(mintKey, meta)
    val marketCapUsd = if (supply > 0.0) (priceUsd * supply).takeIf { it.isFinite() && it > 0.0 } else null
    val liquidityUsd = (if (pool.quoteIsUsdc) 2.0 * quoteAmount else 2.0 * quoteAmount * solPriceUsd)
      .takeIf { it.isFinite() && it > 0.0 }
    healthyPoolSeenByMint.add(mintKey)
    return OnChainRiskSnapshot(
      mint = mint,
      priceUsd = priceUsd,
      marketCapUsd = marketCapUsd,
      liquidityUsd = liquidityUsd,
      venue = "PumpSwap",
      sourceTag = "RPC_PUMPSWAP",
      slot = slot,
      totalSupply = supply,
      poolAddress = pool.poolAddress,
      fetchedAtMillis = fetchedAtMillis,
      confirmed = confirmed
    )
  }

  internal fun deriveBondingCurvePda(mint: String): String? {
    val key = mint.trim().lowercase(Locale.US)
    bondingCurvePdaCache[key]?.let { return it }
    return runCatching {
      val mintBytes = Base58.decode(mint.trim())
      if (mintBytes.size != 32) return null
      val pda = PublicKey.findProgramAddress(
        listOf(PublicKey(BONDING_CURVE_SEED), PublicKey(mintBytes)),
        PUMP_FUN_PROGRAM_KEY
      ).publicKey.toBase58()
      bondingCurvePdaCache[key] = pda
      pda
    }.getOrNull()
  }

  internal fun deriveCanonicalPumpSwapPoolPda(mint: String): String? {
    val key = mint.trim().lowercase(Locale.US)
    canonicalPoolPdaCache[key]?.let { return it }
    return runCatching {
      val mintBytes = Base58.decode(mint.trim())
      if (mintBytes.size != 32) return null
      val poolAuthority = PublicKey.findProgramAddress(
        listOf(PublicKey(POOL_AUTHORITY_SEED), PublicKey(mintBytes)),
        PUMP_FUN_PROGRAM_KEY
      ).publicKey
      val poolPda = PublicKey.findProgramAddress(
        listOf(
          PublicKey(POOL_SEED),
          PublicKey(ZERO_INDEX_U16_LE),
          poolAuthority,
          PublicKey(mintBytes),
          PublicKey(WSOL_BYTES)
        ),
        PUMP_AMM_PROGRAM_KEY
      ).publicKey.toBase58()
      canonicalPoolPdaCache[key] = poolPda
      poolPda
    }.getOrNull()
  }

  internal fun decodeMintAccountMeta(data: ByteArray): MintChainMeta? {
    if (data.size < 45) return null
    val rawSupply = readU64LeAsDouble(data, 36)
    val decimals = data[44].toInt() and 0xFF
    if (decimals !in 0..18 || !rawSupply.isFinite() || rawSupply <= 0.0) return null
    val humanSupply = rawSupply / 10.0.pow(decimals.toDouble())
    if (!humanSupply.isFinite() || humanSupply <= 0.0) return null
    return MintChainMeta(decimals = decimals, totalSupply = humanSupply, fromChain = true)
  }

  internal fun decodeTokenAccountAmount(data: ByteArray): Double? {
    if (data.size < 72) return null
    val raw = readU64LeAsDouble(data, 64)
    return raw.takeIf { it.isFinite() && it >= 0.0 }
  }

  internal fun decodePumpFunBondingCurve(data: ByteArray): DecodedBondingCurve? {
    if (data.size < 49) return null
    val virtualToken = readU64LeAsDouble(data, 8)
    val virtualSol = readU64LeAsDouble(data, 16)
    val realToken = readU64LeAsDouble(data, 24)
    val realSol = readU64LeAsDouble(data, 32)
    val totalSupply = readU64LeAsDouble(data, 40)
    val complete = (data[48].toInt() and 0xFF) != 0
    // Updated Pump.fun BondingCurve layout:
    // byte 48: complete (bool), bytes 49..80: creator (Pubkey),
    // byte 81: is_mayhem_mode (bool), byte 82: is_cashback_coin (bool),
    // bytes 83..114: quote_mint (all zeros = native SOL), byte 147: quote_decimals.
    val isMayhemMode = if (data.size > MAYHEM_MODE_OFFSET) {
      (data[MAYHEM_MODE_OFFSET].toInt() and 0xFF) != 0
    } else false
    val quoteMint = if (data.size >= 115) {
      Base58.encode(data.copyOfRange(83, 115))
    } else null
    val quoteDecimals = if (data.size > 147) {
      (data[147].toInt() and 0xFF).takeIf { it in 0..18 }
    } else null
    return DecodedBondingCurve(
      virtualTokenReserves = virtualToken,
      virtualSolReserves = virtualSol,
      realTokenReserves = realToken,
      realSolReserves = realSol,
      tokenTotalSupply = totalSupply,
      complete = complete,
      quoteMint = quoteMint,
      quoteDecimals = quoteDecimals,
      isMayhemMode = isMayhemMode
    )
  }

  internal fun decodePumpSwapPoolAccount(data: ByteArray): DecodedPumpSwapPool? {
    if (data.size < 203) return null
    val baseMint = Base58.encode(data.copyOfRange(43, 75))
    val quoteMint = Base58.encode(data.copyOfRange(75, 107))
    val baseVault = Base58.encode(data.copyOfRange(139, 171))
    val quoteVault = Base58.encode(data.copyOfRange(171, 203))
    return DecodedPumpSwapPool(
      baseMint = baseMint,
      quoteMint = quoteMint,
      baseVault = baseVault,
      quoteVault = quoteVault
    )
  }

  internal fun decodePythSolUsdPrice(data: ByteArray): Double? {
    if (data.size < 126) return null
    val feedStart = when {
      matchesFeedIdAt(data, 42) -> 42
      matchesFeedIdAt(data, 41) -> 41
      else -> return null
    }
    val priceOffset = feedStart + 32
    val exponentOffset = priceOffset + 16
    if (data.size < exponentOffset + 4) return null
    val rawPrice = readI64Le(data, priceOffset)
    val exponent = readI32Le(data, exponentOffset)
    if (rawPrice <= 0L || exponent < -18 || exponent > 6) return null
    val usd = rawPrice.toDouble() * 10.0.pow(exponent.toDouble())
    return usd.takeIf { it.isFinite() && it in 5.0..5_000.0 }
  }

  private fun matchesFeedIdAt(data: ByteArray, offset: Int): Boolean {
    if (data.size < offset + PYTH_SOL_USD_FEED_ID.size) return false
    for (i in PYTH_SOL_USD_FEED_ID.indices) {
      if (data[offset + i] != PYTH_SOL_USD_FEED_ID[i]) return false
    }
    return true
  }

  private fun readU64LeAsDouble(data: ByteArray, offset: Int): Double {
    val raw = readI64Le(data, offset)
    if (raw >= 0L) return raw.toDouble()
    val unsignedHigh = (raw ushr 1).toDouble() * 2.0
    val unsignedLow = (raw and 1L).toDouble()
    return unsignedHigh + unsignedLow
  }

  private fun readI64Le(data: ByteArray, offset: Int): Long =
    ByteBuffer.wrap(data, offset, 8).order(ByteOrder.LITTLE_ENDIAN).long

  private fun readI32Le(data: ByteArray, offset: Int): Int =
    ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

  private suspend fun fetchMultipleAccountsChunked(addresses: List<String>): RpcResult {
    val merged = linkedMapOf<String, RpcAccountData?>()
    var maxSlot: Long? = null
    var lastError: String? = null
    var rateLimited = false

    for ((index, chunk) in addresses.chunked(MAX_KEYS_PER_RPC_BATCH).withIndex()) {
      if (rateLimited) break
      if (index > 0) delay(INTER_CHUNK_DELAY_MS)
      val payload = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "getMultipleAccounts")
        put("params", JSONArray().apply {
          put(JSONArray(chunk))
          put(JSONObject().apply {
            put("encoding", "base64")
            put("commitment", "confirmed")
          })
        })
      }.toString()

      val rawBody = postJsonRpc(payload)
      if (rawBody == null) {
        lastError = lastHttpError ?: "Solana PublicNode RPC unavailable"
        if (lastError.contains("429")) {
          rateLimited = true
          break
        }
        continue
      }
      val parsed = parseMultipleAccountsResponse(rawBody, chunk)
      if (parsed.rateLimited) rateLimited = true
      if (parsed.errorMessage != null) lastError = parsed.errorMessage
      if (parsed.slot != null) maxSlot = maxOf(maxSlot ?: 0L, parsed.slot)
      merged.putAll(parsed.accountsByAddress)
      if (parsed.rateLimited) break
    }

    return RpcResult(
      slot = maxSlot,
      accountsByAddress = merged,
      rateLimited = rateLimited,
      errorMessage = if (merged.isEmpty() || lastError != null && merged.size < addresses.size) lastError else null
    )
  }

  internal fun parseMultipleAccountsResponse(rawJson: String, requestedKeys: List<String>): RpcResult {
    return try {
      val root = JSONObject(rawJson)
      val errObj = root.optJSONObject("error")
      if (errObj != null) {
        val code = errObj.optInt("code", 0)
        val msg = errObj.optString("message", "RPC error $code")
        return RpcResult(
          rateLimited = code == 429 || msg.contains("rate", ignoreCase = true),
          errorMessage = msg
        )
      }
      val resultObj = root.optJSONObject("result") ?: return RpcResult(errorMessage = "Missing RPC result")
      val slot = resultObj.optJSONObject("context")?.optLong("slot", -1L)?.takeIf { it > 0L }
      val values = resultObj.optJSONArray("value") ?: return RpcResult(slot = slot, errorMessage = "Missing RPC values")
      val map = linkedMapOf<String, RpcAccountData?>()
      val count = minOf(values.length(), requestedKeys.size)
      for (i in 0 until count) {
        val key = requestedKeys[i]
        val item = values.optJSONObject(i)
        if (item == null) {
          map[key] = null
          continue
        }
        val owner = item.optString("owner").trim().takeIf { it.isNotBlank() && it != "null" }
        val dataArr = item.optJSONArray("data")
        val b64 = dataArr?.optString(0)?.takeIf { it.isNotBlank() }
        val decoded = b64?.let { runCatching { base64Decoder(it) }.getOrNull() }
        map[key] = decoded?.let { RpcAccountData(data = it, owner = owner) }
      }
      RpcResult(slot = slot, accountsByAddress = map)
    } catch (e: Exception) {
      RpcResult(errorMessage = e.message ?: "RPC parse error")
    }
  }

  private suspend fun postJsonRpc(payload: String): String? {
    val body = try {
      val req = Request.Builder()
        .url(PUBLICNODE_RPC_URL)
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .build()
      awaitCall(http.newCall(req)) { resp ->
        if (resp.code == 429) {
          rateLimitedUntilMs = maxOf(rateLimitedUntilMs, System.currentTimeMillis() + DEFAULT_429_COOLDOWN_MS)
          lastHttpError = "PublicNode HTTP 429 (rate limit)"
          null
        } else if (resp.isSuccessful) {
          lastHttpError = null
          resp.body?.string()
        } else {
          lastHttpError = "PublicNode HTTP ${resp.code}"
          null
        }
      }
    } catch (e: Exception) {
      lastHttpError = "PublicNode ${e.javaClass.simpleName}"
      null
    }
    if (!body.isNullOrBlank()) {
      val errObj = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
      if (errObj == null) return body
      val code = errObj.optInt("code", 0)
      val msg = errObj.optString("message", "")
      if (code == 429 || msg.contains("rate", ignoreCase = true) || msg.contains("limit", ignoreCase = true)) {
        rateLimitedUntilMs = maxOf(rateLimitedUntilMs, System.currentTimeMillis() + DEFAULT_429_COOLDOWN_MS)
      }
      return body
    }
    return null
  }

  private suspend fun <T> awaitCall(call: Call, transform: (Response) -> T): T =
    suspendCancellableCoroutine { cont ->
      cont.invokeOnCancellation { call.cancel() }
      call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (cont.isActive) cont.resumeWith(Result.failure(e))
        }

        override fun onResponse(call: Call, response: Response) {
          response.use { res ->
            val result = runCatching { transform(res) }
            if (cont.isActive) cont.resumeWith(result)
          }
        }
      })
    }
}
