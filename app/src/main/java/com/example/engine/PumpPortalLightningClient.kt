package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LightningTradeResult(val signature: String? = null, val error: String? = null) {
  val isSuccess: Boolean get() = !signature.isNullOrBlank() && error == null
}

enum class TxConfirmationState {
  CONFIRMED,
  FAILED_ON_CHAIN,
  TIMEOUT
}

enum class SignatureChainState {
  CONFIRMED,
  FAILED_ON_CHAIN,
  PENDING,
  UNKNOWN
}

data class SolanaWalletSettlement(
  val walletDeltaSol: Double,
  val networkFeeSol: Double,
  val tokenAmountDelta: Double? = null,
  val effectivePriceSolPerToken: Double? = null,
  val slot: Long? = null,
  val blockTime: Long? = null,
  val parseStatus: String = "WALLET_ONLY"
)

class PumpPortalLightningClient {
  private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
  suspend fun trade(apiKey: String, action: String, mint: String, amount: Any, denominatedInSol: Boolean, slippage: Double, priorityFee: Double, pool: String): LightningTradeResult = withContext(Dispatchers.IO) {
    val url = okhttp3.HttpUrl.Builder().scheme("https").host("pumpportal.fun").addPathSegments("api/trade").addQueryParameter("api-key", apiKey).build()
    val json = JSONObject().put("action", action).put("mint", mint).put("amount", amount).put("denominatedInSol", denominatedInSol.toString()).put("slippage", slippage.coerceIn(0.1, 99.0)).put("priorityFee", priorityFee.coerceAtLeast(0.000001)).put("pool", pool)
    val request = Request.Builder().url(url).post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    try {
      http.newCall(request).execute().use { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) return@withContext LightningTradeResult(error = "PumpPortal HTTP ${response.code}: ${body.take(200)}")
        val data = runCatching { JSONObject(body) }.getOrNull()
        val signature = data?.optString("signature")?.takeIf { it.isNotBlank() && it != "null" }
        if (signature != null) LightningTradeResult(signature = signature) else LightningTradeResult(error = data?.opt("errors")?.toString() ?: data?.optString("error") ?: body.take(200))
      }
    } catch (t: Throwable) { LightningTradeResult(error = t.message ?: "PumpPortal request failed") }
  }
  suspend fun getTokenBalance(address: String, mint: String): Double? = withContext(Dispatchers.IO) {
    val params = JSONArray().put(address)
      .put(JSONObject().put("mint", mint))
      .put(JSONObject().put("encoding", "jsonParsed").put("commitment", "confirmed"))
    val request = rpc("getTokenAccountsByOwner", params)
    try {
      http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@withContext null
        val result = JSONObject(response.body?.string().orEmpty()).optJSONObject("result") ?: return@withContext null
        val accounts = result.optJSONArray("value") ?: return@withContext null
        var total = java.math.BigDecimal.ZERO
        for (i in 0 until accounts.length()) {
          val tokenAmount = accounts.optJSONObject(i)?.optJSONObject("account")
            ?.optJSONObject("data")?.optJSONObject("parsed")?.optJSONObject("info")
            ?.optJSONObject("tokenAmount") ?: continue
          val ui = tokenAmount.optString("uiAmountString").takeIf { it.isNotBlank() }
            ?: continue
          val amount = runCatching { java.math.BigDecimal(ui) }.getOrNull() ?: continue
          total = total.add(amount)
        }
        total.toDouble().takeIf { it.isFinite() && it >= 0.0 }
      }
    } catch (_: Throwable) { null }
  }

  suspend fun getSolBalance(address: String): Double? = withContext(Dispatchers.IO) {
    val request = rpc("getBalance", JSONArray().put(address).put(JSONObject().put("commitment", "confirmed")))
    try { http.newCall(request).execute().use { response ->
      if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optJSONObject("result")?.optLong("value", -1L)?.takeIf { it >= 0 }?.div(1_000_000_000.0)
    } } catch (_: Throwable) { null }
  }
  suspend fun getSignatureChainState(signature: String): SignatureChainState = withContext(Dispatchers.IO) {
    val request = rpc("getSignatureStatuses", JSONArray().put(JSONArray().put(signature)).put(JSONObject().put("searchTransactionHistory", true)))
    val result = try { http.newCall(request).execute().use { response ->
      if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optJSONObject("result")?.optJSONArray("value")?.optJSONObject(0)
    } } catch (_: Throwable) { null }
    if (result == null) return@withContext SignatureChainState.UNKNOWN
    if (result.opt("err") != null && result.opt("err") != JSONObject.NULL) return@withContext SignatureChainState.FAILED_ON_CHAIN
    val confirmationStatus = result.optString("confirmationStatus")
    if (confirmationStatus == "confirmed" || confirmationStatus == "finalized") {
      SignatureChainState.CONFIRMED
    } else {
      SignatureChainState.PENDING
    }
  }

  suspend fun awaitConfirmationState(signature: String, timeoutMs: Long = 20000): TxConfirmationState = withContext(Dispatchers.IO) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
      when (getSignatureChainState(signature)) {
        SignatureChainState.CONFIRMED -> return@withContext TxConfirmationState.CONFIRMED
        SignatureChainState.FAILED_ON_CHAIN -> return@withContext TxConfirmationState.FAILED_ON_CHAIN
        SignatureChainState.PENDING, SignatureChainState.UNKNOWN -> delay(800)
      }
    }
    TxConfirmationState.TIMEOUT
  }

  suspend fun awaitConfirmation(signature: String, timeoutMs: Long = 20000): Boolean =
    awaitConfirmationState(signature, timeoutMs) == TxConfirmationState.CONFIRMED
  suspend fun getWalletSettlement(signature: String, walletAddress: String, mint: String? = null): SolanaWalletSettlement? = withContext(Dispatchers.IO) {
    val config = JSONObject()
      .put("encoding", "jsonParsed")
      .put("commitment", "confirmed")
      .put("maxSupportedTransactionVersion", 0)
    val request = rpc("getTransaction", JSONArray().put(signature).put(config))
    try {
      http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@withContext null
        val root = JSONObject(response.body?.string().orEmpty())
        val parsed = if (!mint.isNullOrBlank()) SolanaTransactionParser.parse(root, walletAddress, mint) else null
        if (parsed != null) return@withContext SolanaWalletSettlement(
          walletDeltaSol = parsed.walletDeltaSol,
          networkFeeSol = parsed.networkFeeSol,
          tokenAmountDelta = parsed.tokenAmountDelta,
          effectivePriceSolPerToken = parsed.effectivePriceSolPerToken,
          slot = parsed.slot,
          blockTime = parsed.blockTime,
          parseStatus = if (parsed.tokenAmountDelta != null) "PARSED" else "TOKEN_DELTA_UNAVAILABLE"
        )
        val tx = root.optJSONObject("result") ?: return@withContext null
        val meta = tx.optJSONObject("meta") ?: return@withContext null
        if (meta.opt("err") != null && meta.opt("err") != JSONObject.NULL) return@withContext null
        val message = tx.optJSONObject("transaction")?.optJSONObject("message") ?: return@withContext null
        val keys = message.optJSONArray("accountKeys") ?: return@withContext null
        var walletIndex = -1
        for (i in 0 until keys.length()) {
          val item = keys.opt(i)
          val pubkey = if (item is JSONObject) item.optString("pubkey") else item?.toString().orEmpty()
          if (pubkey == walletAddress) { walletIndex = i; break }
        }
        if (walletIndex < 0) return@withContext null
        val pre = meta.optJSONArray("preBalances") ?: return@withContext null
        val post = meta.optJSONArray("postBalances") ?: return@withContext null
        if (walletIndex >= pre.length() || walletIndex >= post.length()) return@withContext null
        val delta = (post.optLong(walletIndex) - pre.optLong(walletIndex)) / 1_000_000_000.0
        val fee = meta.optLong("fee", 0L).coerceAtLeast(0L) / 1_000_000_000.0
        SolanaWalletSettlement(delta, fee)
      }
    } catch (_: Throwable) { null }
  }

  private fun rpc(method: String, params: JSONArray): Request {
    val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString().toRequestBody("application/json; charset=utf-8".toMediaType())
    return Request.Builder().url("https://api.mainnet-beta.solana.com").post(body).build()
  }
}
