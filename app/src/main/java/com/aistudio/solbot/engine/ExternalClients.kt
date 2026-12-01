package com.aistudio.solbot.engine

import com.aistudio.solbot.model.NewPairSignal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.pow

data class PumpPortalTradeResponse(
    val signature: String? = null,
    val error: String? = null
)

data class WalletSettlementResult(
    val walletDeltaSol: Double? = null,
    val networkFeeSol: Double? = null,
    val tokenAmountDelta: Double? = null,
    val effectivePriceSolPerToken: Double? = null,
    val parsedSlot: Long? = null,
    val parsedBlockTime: Long? = null,
    val parseStatus: String = "UNAVAILABLE"
)

data class JupiterMintMarket(
    val mint: String,
    val priceUsd: Double?,
    val marketCapUsd: Double?,
    val liquidityUsd: Double?,
    val symbol: String?,
    val name: String?,
    val imageUrl: String?
)

data class PumpPortalConnectionStatus(
    val connected: Boolean = false,
    val lastMessageAtMs: Long? = null,
    val error: String? = null
)

data class WithdrawalQuote(
    val currentBalanceSol: Double,
    val estimatedFeeSol: Double,
    val maxSendableSol: Double
)

data class WithdrawalResult(
    val signature: String,
    val amountSol: Double,
    val feeSol: Double
)

class PumpPortalLightningClient(
    private val onDiagnostic: (String, String, String?) -> Unit = { _, _, _ -> }
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val mainRpcUrl = "https://api.mainnet-beta.solana.com"

    fun executeTrade(
        apiKey: String,
        action: String,
        mint: String,
        amount: String,
        denominatedInSol: Boolean,
        slippagePct: Int,
        priorityFeeSol: Double,
        pool: String = "auto"
    ): PumpPortalTradeResponse {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return PumpPortalTradeResponse(error = "PumpPortal API key is missing")
        }
        val url = "https://pumpportal.fun/api/trade?api-key=${URLEncoder.encode(cleanKey, "UTF-8")}"
        val bodyJson = JSONObject()
            .put("action", action)
            .put("mint", mint)
            .put("amount", amount)
            .put("denominatedInSol", denominatedInSol.toString())
            .put("slippage", slippagePct.coerceIn(1, 50))
            .put("priorityFee", priorityFeeSol.coerceIn(0.00001, 0.25))
            .put("pool", pool)

        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/json")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (!resp.isSuccessful) {
                    val err = json?.optString("error")?.ifBlank { null }
                        ?: json?.optJSONArray("errors")?.optString(0)?.ifBlank { null }
                        ?: "PumpPortal HTTP ${resp.code}"
                    if (resp.code in setOf(429, 500, 502, 503, 504)) {
                        onDiagnostic(
                            "ERROR",
                            "PumpPortal HTTP ${resp.code} ${resp.message.ifBlank { "request failed" }} • endpoint https://pumpportal.fun/api/trade",
                            mint
                        )
                    }
                    return@use PumpPortalTradeResponse(error = err)
                }
                val sig = json?.optString("signature")?.ifBlank { null }
                val errors = json?.optJSONArray("errors")
                val errMsg = if (errors != null && errors.length() > 0) errors.optString(0) else null
                if (!sig.isNullOrBlank()) {
                    PumpPortalTradeResponse(signature = sig)
                } else {
                    PumpPortalTradeResponse(error = errMsg ?: json?.optString("error")?.ifBlank { null } ?: "Missing transaction signature")
                }
            }
        } catch (e: Exception) {
            onDiagnostic(
                "WARN",
                "PumpPortal trade request exception • endpoint https://pumpportal.fun/api/trade • ${e.javaClass.simpleName}: ${e.message ?: "unknown"}",
                mint
            )
            PumpPortalTradeResponse(error = e.message ?: "PumpPortal Lightning request failed")
        }
    }

    private fun rpcCall(rpcUrl: String, method: String, params: JSONArray): JSONObject? {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()
        val req = Request.Builder()
            .url(rpcUrl)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                JSONObject(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    fun getSolBalance(walletAddress: String, solanaRpc: SolanaRpcClient? = null): Double? {
        if (!SolanaCrypto.isValidAddress(walletAddress)) return null
        val params = JSONArray()
            .put(walletAddress)
            .put(JSONObject().put("commitment", "confirmed"))
        val res = if (solanaRpc != null && solanaRpc.isConfigured()) {
            runCatching { solanaRpc.rpc("getBalance", params) }.getOrNull()
        } else {
            rpcCall(mainRpcUrl, "getBalance", params)
        } ?: return null
        val lamports = res.optJSONObject("result")?.optLong("value", -1L) ?: -1L
        return if (lamports >= 0L) lamports.toDouble() / 1_000_000_000.0 else null
    }

    fun getTokenBalance(
        walletAddress: String,
        mint: String,
        solanaRpc: SolanaRpcClient? = null
    ): Double? {
        if (!SolanaCrypto.isValidAddress(walletAddress) || !SolanaCrypto.isValidAddress(mint)) return null
        val params = JSONArray()
            .put(walletAddress)
            .put(JSONObject().put("mint", mint))
            .put(JSONObject().put("encoding", "jsonParsed").put("commitment", "confirmed"))
        val res = if (solanaRpc != null && solanaRpc.isConfigured()) {
            runCatching { solanaRpc.rpc("getTokenAccountsByOwner", params) }.getOrNull()
        } else {
            rpcCall(mainRpcUrl, "getTokenAccountsByOwner", params)
        } ?: return null
        val arr = res.optJSONObject("result")?.optJSONArray("value") ?: return 0.0
        var total = 0.0
        for (i in 0 until arr.length()) {
            val tokenAmt = arr.optJSONObject(i)
                ?.optJSONObject("account")
                ?.optJSONObject("data")
                ?.optJSONObject("parsed")
                ?.optJSONObject("info")
                ?.optJSONObject("tokenAmount") ?: continue
            val ui = tokenAmt.optDouble("uiAmount")
            if (ui.isFinite()) {
                total += ui
            } else {
                val raw = tokenAmt.optString("amount").toDoubleOrNull() ?: 0.0
                val dec = tokenAmt.optInt("decimals", 6)
                total += raw / 10.0.pow(dec.toDouble())
            }
        }
        return total
    }

    suspend fun awaitConfirmation(
        signature: String,
        solanaRpc: SolanaRpcClient? = null,
        timeoutMs: Long = 18_000L
    ): Boolean {
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < timeoutMs) {
            val status = if (solanaRpc != null && solanaRpc.isConfigured()) {
                runCatching { solanaRpc.getSignatureStatus(signature) }.getOrNull()
            } else {
                val params = JSONArray()
                    .put(JSONArray().put(signature))
                    .put(JSONObject().put("searchTransactionHistory", true))
                val res = rpcCall(mainRpcUrl, "getSignatureStatuses", params)
                val item = res?.optJSONObject("result")?.optJSONArray("value")?.optJSONObject(0)
                if (item != null) {
                    SolanaSignatureStatus(
                        confirmationStatus = if (item.isNull("confirmationStatus")) null else item.optString("confirmationStatus"),
                        err = if (item.isNull("err")) null else item.opt("err")
                    )
                } else null
            }
            if (status != null) {
                if (status.err != null) return false
                if (status.confirmationStatus == "confirmed" || status.confirmationStatus == "finalized") {
                    return true
                }
            }
            delay(900L)
        }
        return false
    }

    fun getWalletSettlement(
        signature: String,
        walletAddress: String,
        mint: String,
        solanaRpc: SolanaRpcClient? = null
    ): WalletSettlementResult {
        val tx = if (solanaRpc != null && solanaRpc.isConfigured()) {
            solanaRpc.getTransaction(signature)
        } else {
            val params = JSONArray()
                .put(signature)
                .put(
                    JSONObject()
                        .put("encoding", "jsonParsed")
                        .put("maxSupportedTransactionVersion", 0)
                        .put("commitment", "confirmed")
                )
            rpcCall(mainRpcUrl, "getTransaction", params)
        } ?: return WalletSettlementResult(parseStatus = "RPC_PENDING")

        val parsed = SolanaTransactionParser.parse(tx, walletAddress, mint)
            ?: return WalletSettlementResult(parseStatus = "PARSE_FAILED")

        return WalletSettlementResult(
            walletDeltaSol = parsed.walletDeltaSol,
            networkFeeSol = parsed.networkFeeSol,
            tokenAmountDelta = parsed.tokenAmountDelta,
            effectivePriceSolPerToken = parsed.effectivePriceSolPerToken,
            parsedSlot = parsed.slot,
            parsedBlockTime = parsed.blockTime,
            parseStatus = "PARSED"
        )
    }
}

class JupiterRiskClient {
    companion object {
        const val MIN_REQUEST_INTERVAL_MS = 1_050L
        const val MAX_MINTS_PER_BATCH = 50
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var lastRequestAtMs: Long = 0L

    fun fetchTokenPrices(mints: List<String>, apiKey: String): Map<String, JupiterMintMarket> {
        val cleanMints = mints.map { it.trim() }.filter { SolanaCrypto.isValidAddress(it) }.distinct().take(MAX_MINTS_PER_BATCH)
        if (cleanMints.isEmpty() || apiKey.isBlank()) return emptyMap()

        val now = System.currentTimeMillis()
        val waitMs = MIN_REQUEST_INTERVAL_MS - (now - lastRequestAtMs)
        if (waitMs > 0L) {
            runCatching { Thread.sleep(waitMs) }
        }
        lastRequestAtMs = System.currentTimeMillis()

        val query = cleanMints.joinToString(",")
        val url = "https://api.jup.ag/tokens/v2/search?query=${URLEncoder.encode(query, "UTF-8")}"
        val req = Request.Builder()
            .url(url)
            .get()
            .header("x-api-key", apiKey.trim())
            .header("Accept", "application/json")
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyMap()
                val raw = resp.body?.string().orEmpty()
                val arr = JSONArray(raw)
                val out = linkedMapOf<String, JupiterMintMarket>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").ifBlank { obj.optString("address") }
                    if (!SolanaCrypto.isValidAddress(id)) continue
                    val usdPrice = obj.optDouble("usdPrice").takeIf { it.isFinite() && it > 0.0 }
                    val mcap = obj.optDouble("mcap").takeIf { it.isFinite() && it > 0.0 }
                        ?: obj.optDouble("fdv").takeIf { it.isFinite() && it > 0.0 }
                    val liquidity = obj.optDouble("liquidity").takeIf { it.isFinite() && it >= 0.0 }
                    out[id] = JupiterMintMarket(
                        mint = id,
                        priceUsd = usdPrice,
                        marketCapUsd = mcap,
                        liquidityUsd = liquidity,
                        symbol = obj.optString("symbol").ifBlank { null },
                        name = obj.optString("name").ifBlank { null },
                        imageUrl = obj.optString("icon").ifBlank { null }
                    )
                }
                out
            }
        }.getOrDefault(emptyMap())
    }
}

class PumpPortalWebSocketClient(
    private val scope: CoroutineScope,
    private val onPair: suspend (NewPairSignal) -> Unit,
    private val onDiagnostic: (String, String, String?) -> Unit = { _, _, _ -> }
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _status = MutableStateFlow(PumpPortalConnectionStatus())
    val status: StateFlow<PumpPortalConnectionStatus> = _status.asStateFlow()

    @Volatile
    private var running = false
    private var ws: WebSocket? = null
    private var reconnectJob: Job? = null
    private var timeoutWatchJob: Job? = null
    @Volatile private var migrationTimeoutLogged = false

    fun start() {
        if (running) return
        running = true
        onDiagnostic("INFO", "PumpPortal migration WebSocket connecting • endpoint wss://pumpportal.fun/api/data", null)
        timeoutWatchJob = scope.launch(Dispatchers.IO) {
            while (isActive && running) {
                delay(30_000L)
                val lastMessage = _status.value.lastMessageAtMs
                if (_status.value.connected &&
                    !migrationTimeoutLogged &&
                    (lastMessage == null || System.currentTimeMillis() - lastMessage >= 30_000L)
                ) {
                    migrationTimeoutLogged = true
                    onDiagnostic("WARN", "PumpPortal migration event timeout • no event/message for 30s • endpoint wss://pumpportal.fun/api/data", null)
                }
            }
        }
        connectNow()
    }

    fun stop() {
        running = false
        reconnectJob?.cancel()
        reconnectJob = null
        timeoutWatchJob?.cancel()
        timeoutWatchJob = null
        ws?.close(1000, "Stopped")
        ws = null
        _status.value = _status.value.copy(connected = false)
    }

    private fun connectNow() {
        if (!running) return
        val req = Request.Builder()
            .url("wss://pumpportal.fun/api/data")
            .build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onDiagnostic("INFO", "PumpPortal WebSocket connected • HTTP ${response.code} • endpoint wss://pumpportal.fun/api/data", null)
                val subscriptionSent = webSocket.send("""{"method":"subscribeMigration"}""")
                if (subscriptionSent) {
                    onDiagnostic("INFO", "PumpPortal subscribeMigration sent", null)
                } else {
                    onDiagnostic("ERROR", "PumpPortal subscribeMigration send failed", null)
                }
                _status.value = PumpPortalConnectionStatus(
                    connected = true,
                    lastMessageAtMs = System.currentTimeMillis(),
                    error = null
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                _status.value = _status.value.copy(
                    connected = true,
                    lastMessageAtMs = System.currentTimeMillis(),
                    error = null
                )
                val obj = runCatching { JSONObject(text) }.getOrElse {
                    onDiagnostic("WARN", "PumpPortal message parse failed • ${it.javaClass.simpleName}: ${it.message ?: "invalid JSON"}", null)
                    return
                }
                val mint = obj.optString("mint").ifBlank { obj.optString("tokenAddress") }
                if (!SolanaCrypto.isValidAddress(mint)) {
                    if (obj.has("txType") || obj.has("pool")) {
                        onDiagnostic("WARN", "PumpPortal migration message missing/invalid mint", null)
                    }
                    return
                }
                val txType = obj.optString("txType").lowercase()
                if (txType == "buy" || txType == "sell") return
                if (txType.isNotEmpty() && txType != "migrate" && txType != "migration" && txType != "create") {
                    if (!obj.has("pool")) return
                }
                migrationTimeoutLogged = false
                onDiagnostic("INFO", "PumpPortal migration event received • ${obj.optString("txType").ifBlank { "migration" }} • ${obj.optString("symbol").ifBlank { mint.take(6) }}", mint)
                val rawPool = obj.optString("pool").ifBlank { "pumpswap" }
                val poolAddress = obj.optString("poolAddress").ifBlank {
                    obj.optString("amm").ifBlank { obj.optString("bondingCurveKey").ifBlank { null } }
                }?.takeIf { SolanaCrypto.isValidAddress(it) }
                val symbol = obj.optString("symbol").ifBlank { mint.take(6).uppercase() }
                val mcapSol = obj.optDouble("marketCapSol").takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                val vSol = obj.optDouble("vSolInBondingCurve").takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                val sig = obj.optString("signature").ifBlank { null }

                val signal = NewPairSignal(
                    contractAddress = mint,
                    symbol = symbol,
                    liquidityUsd = vSol * 145.0 * 2.0,
                    marketCapUsd = mcapSol * 145.0,
                    pool = rawPool,
                    migrationSignature = sig,
                    firstSeenAtMs = System.currentTimeMillis(),
                    poolAddressHint = poolAddress
                )
                scope.launch(Dispatchers.IO) {
                    onPair(signal)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                val httpSummary = if (httpCode != null) "HTTP ${httpCode} ${response?.message.orEmpty()}" else "no HTTP response"
                val level = if (httpCode != null && httpCode in setOf(429, 500, 502, 503, 504)) "ERROR" else "WARN"
                onDiagnostic(
                    level,
                    "PumpPortal WebSocket failure • ${httpSummary} • endpoint wss://pumpportal.fun/api/data • ${t.javaClass.simpleName}: ${t.message ?: "connection lost"}",
                    null
                )
                _status.value = _status.value.copy(
                    connected = false,
                    error = t.message ?: "WebSocket connection lost"
                )
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onDiagnostic("WARN", "PumpPortal WebSocket closed • code ${code} • ${reason.ifBlank { "no reason" }}", null)
                _status.value = _status.value.copy(connected = false)
                if (running) scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!running) return
        if (reconnectJob?.isActive == true) return
        onDiagnostic("WARN", "PumpPortal reconnect scheduled • retry in 5s", null)
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(5_000L)
            if (isActive && running) {
                connectNow()
            }
        }
    }
}

class SolanaWithdrawalClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val rpcUrl = "https://api.mainnet-beta.solana.com"

    private fun rpc(method: String, params: JSONArray): JSONObject {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()
        val req = Request.Builder()
            .url(rpcUrl)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Solana RPC HTTP ${resp.code}")
            }
            val parsed = JSONObject(raw)
            if (parsed.has("error") && !parsed.isNull("error")) {
                throw IllegalStateException(parsed.optJSONObject("error")?.optString("message") ?: "Solana RPC error")
            }
            return parsed
        }
    }

    fun verifyKey(privateKeyBase58: String, expectedPublicAddress: String): Boolean {
        val kp = SolanaCrypto.keypairFromBase58(privateKeyBase58)
        if (expectedPublicAddress.isNotBlank() && kp.publicAddress != expectedPublicAddress.trim()) {
            throw IllegalArgumentException("Private key derives ${kp.publicAddress}, expected ${expectedPublicAddress.trim()}")
        }
        return true
    }

    fun quote(privateKeyBase58: String): WithdrawalQuote {
        val kp = SolanaCrypto.keypairFromBase58(privateKeyBase58)
        val balRes = rpc(
            "getBalance",
            JSONArray().put(kp.publicAddress).put(JSONObject().put("commitment", "confirmed"))
        )
        val lamports = balRes.optJSONObject("result")?.optLong("value", 0L) ?: 0L
        val currentSol = lamports.toDouble() / 1_000_000_000.0

        val bhRes = rpc(
            "getLatestBlockhash",
            JSONArray().put(JSONObject().put("commitment", "confirmed"))
        )
        val blockhash = bhRes.optJSONObject("result")?.optJSONObject("value")?.optString("blockhash")
            ?: throw IllegalStateException("Unable to fetch latest blockhash")

        val msgBase64 = SolanaCrypto.buildUnsignedTransferMessageBase64(kp.publicKey32, blockhash)
        val feeRes = rpc(
            "getFeeForMessage",
            JSONArray().put(msgBase64).put(JSONObject().put("commitment", "confirmed"))
        )
        val feeLamports = feeRes.optJSONObject("result")?.optLong("value", 5_000L) ?: 5_000L
        val feeSol = max(5_000L, feeLamports).toDouble() / 1_000_000_000.0
        val maxSendable = max(0.0, currentSol - feeSol - 0.00001)
        return WithdrawalQuote(currentSol, feeSol, maxSendable)
    }

    suspend fun withdraw(
        privateKeyBase58: String,
        destinationAddress: String,
        amountSol: Double,
        sendMax: Boolean
    ): WithdrawalResult {
        val kp = SolanaCrypto.keypairFromBase58(privateKeyBase58)
        if (!SolanaCrypto.isValidAddress(destinationAddress)) {
            throw IllegalArgumentException("Invalid destination Solana address")
        }
        val quote = quote(privateKeyBase58)
        val targetSol = if (sendMax) quote.maxSendableSol else amountSol
        if (!targetSol.isFinite() || targetSol <= 0.0) {
            throw IllegalArgumentException("Amount must be greater than zero")
        }
        if (targetSol > quote.maxSendableSol + 1e-9) {
            throw IllegalArgumentException("Insufficient balance after fee (${"%.6f".format(quote.maxSendableSol)} SOL max)")
        }

        val bhRes = rpc(
            "getLatestBlockhash",
            JSONArray().put(JSONObject().put("commitment", "confirmed"))
        )
        val blockhash = bhRes.optJSONObject("result")?.optJSONObject("value")?.optString("blockhash")
            ?: throw IllegalStateException("Missing latest blockhash")

        val lamports = (targetSol * 1_000_000_000.0).toLong().coerceAtLeast(1L)
        val signedTxBase64 = SolanaCrypto.buildSignedTransferTxBase64(kp, destinationAddress, lamports, blockhash)
        val sendRes = rpc(
            "sendTransaction",
            JSONArray().put(signedTxBase64).put(JSONObject().put("encoding", "base64").put("preflightCommitment", "confirmed"))
        )
        val signature = sendRes.optString("result")
        if (signature.isBlank()) throw IllegalStateException("Transaction signature missing")

        // Wait up to 18s for confirmation
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < 18_000L) {
            val st = rpc(
                "getSignatureStatuses",
                JSONArray().put(JSONArray().put(signature)).put(JSONObject().put("searchTransactionHistory", true))
            )
            val item = st.optJSONObject("result")?.optJSONArray("value")?.optJSONObject(0)
            if (item != null) {
                if (!item.isNull("err")) {
                    throw IllegalStateException("Transaction failed on-chain")
                }
                val conf = item.optString("confirmationStatus")
                if (conf == "confirmed" || conf == "finalized") break
            }
            delay(900L)
        }
        return WithdrawalResult(signature, targetSol, quote.estimatedFeeSol)
    }
}
