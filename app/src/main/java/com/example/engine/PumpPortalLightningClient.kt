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

class PumpPortalLightningClient {
  private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
  suspend fun trade(apiKey: String, action: String, mint: String, amount: String, denominatedInSol: Boolean, slippage: Double, priorityFee: Double, pool: String): LightningTradeResult = withContext(Dispatchers.IO) {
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
  suspend fun getSolBalance(address: String): Double? = withContext(Dispatchers.IO) {
    val request = rpc("getBalance", JSONArray().put(address).put(JSONObject().put("commitment", "confirmed")))
    try { http.newCall(request).execute().use { response ->
      if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optJSONObject("result")?.optLong("value", -1L)?.takeIf { it >= 0 }?.div(1_000_000_000.0)
    } } catch (_: Throwable) { null }
  }
  suspend fun awaitConfirmation(signature: String, timeoutMs: Long = 20000): Boolean = withContext(Dispatchers.IO) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
      val request = rpc("getSignatureStatuses", JSONArray().put(JSONArray().put(signature)).put(JSONObject().put("searchTransactionHistory", true)))
      val result = try { http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optJSONObject("result")?.optJSONArray("value")?.optJSONObject(0)
      } } catch (_: Throwable) { null }
      if (result != null) {
        if (result.opt("err") != null && result.opt("err") != JSONObject.NULL) return@withContext false
        if (result.optString("confirmationStatus") == "confirmed" || result.optString("confirmationStatus") == "finalized") return@withContext true
      }
      delay(800)
    }
    false
  }
  private fun rpc(method: String, params: JSONArray): Request {
    val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString().toRequestBody("application/json; charset=utf-8".toMediaType())
    return Request.Builder().url("https://api.mainnet-beta.solana.com").post(body).build()
  }
}
