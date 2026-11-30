package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal Solana JSON-RPC transport for QuickNode.
 * Endpoint and x-token are supplied at runtime and are never embedded in source.
 */
class QuickNodeRpcClient(
  private val endpointProvider: () -> String?,
  private val tokenProvider: () -> String?
) {
  companion object {
    private val JSON = "application/json; charset=utf-8".toMediaType()
  }

  private val ids = AtomicLong(0L)
  private val http = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .callTimeout(15, TimeUnit.SECONDS)
    .build()

  suspend fun callArray(method: String, params: JSONArray = JSONArray()): JSONArray? =
    withContext(Dispatchers.IO) {
      val endpoint = endpointProvider()?.trim()?.trimEnd('/') ?: return@withContext null
      if (!endpoint.startsWith("https://", ignoreCase = true)) return@withContext null
      val token = tokenProvider()?.trim().orEmpty()
      if (token.isBlank()) return@withContext null
      val payload = JSONObject().put("jsonrpc", "2.0").put("id", ids.incrementAndGet())
        .put("method", method).put("params", params)
      val request = Request.Builder().url(endpoint)
        .header("Content-Type", "application/json").header("Accept", "application/json")
        .header("x-token", token).post(payload.toString().toRequestBody(JSON)).build()
      runCatching {
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@use null
          val root = JSONObject(response.body?.string().orEmpty())
          if (root.has("error")) null else root.optJSONArray("result")
        }
      }.getOrNull()
    }

  suspend fun call(method: String, params: JSONArray = JSONArray()): JSONObject? =
    withContext(Dispatchers.IO) {
      val endpoint = endpointProvider()?.trim()?.trimEnd('/') ?: return@withContext null
      if (!endpoint.startsWith("https://", ignoreCase = true)) return@withContext null
      val token = tokenProvider()?.trim().orEmpty()
      if (token.isBlank()) return@withContext null

      val id = ids.incrementAndGet()
      val payload = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("method", method)
        .put("params", params)
      val request = Request.Builder()
        .url(endpoint)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("x-token", token)
        .post(payload.toString().toRequestBody(JSON))
        .build()

      runCatching {
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@use null
          val root = JSONObject(response.body?.string().orEmpty())
          if (root.has("error")) null else root.optJSONObject("result")
        }
      }.getOrNull()
    }

  /** Reads a coherent set of account states in one RPC round-trip. */
  suspend fun getMultipleAccounts(
    addresses: List<String>,
    commitment: String = "processed",
    minContextSlot: Long? = null
  ): JSONObject? {
    if (addresses.isEmpty() || addresses.size > 100) return null
    val config = JSONObject().put("encoding", "base64").put("commitment", commitment)
    if (minContextSlot != null && minContextSlot > 0L) config.put("minContextSlot", minContextSlot)
    return call("getMultipleAccounts", JSONArray(addresses).put(config))
  }

  /** Lightweight migration-signature status check. Null means not currently found. */
  suspend fun getSignatureStatus(signature: String): JSONObject? {
    val result = call(
      "getSignatureStatuses",
      JSONArray().put(JSONArray().put(signature)).put(JSONObject().put("searchTransactionHistory", true))
    ) ?: return null
    return result.optJSONArray("value")?.optJSONObject(0)
  }

  suspend fun getAccountInfo(address: String): JSONObject? = call(
    "getAccountInfo",
    JSONArray().put(address).put(JSONObject().put("encoding", "jsonParsed").put("commitment", "confirmed"))
  )?.optJSONObject("value")

  /** Raw account bytes are required for deterministic PumpSwap and SPL layouts. */
  suspend fun getAccountInfoBase64(address: String): JSONObject? = call(
    "getAccountInfo",
    JSONArray().put(address).put(JSONObject().put("encoding", "base64").put("commitment", "processed"))
  )?.optJSONObject("value")

  /** Enumerates every token account for a mint; callers must fail closed on truncation/errors. */
  suspend fun getTokenProgramAccounts(programId: String, mint: String): JSONArray? = callArray(
    "getProgramAccounts",
    JSONArray().put(programId).put(
      JSONObject()
        .put("encoding", "base64")
        .put("commitment", "confirmed")
        .put("filters", JSONArray().put(JSONObject().put("memcmp", JSONObject().put("offset", 0).put("bytes", mint))))
    )
  )

  suspend fun getTokenSupply(mint: String): JSONObject? =
    call("getTokenSupply", JSONArray().put(mint).put(JSONObject().put("commitment", "confirmed")))
      ?.optJSONObject("value")

  suspend fun getTokenLargestAccounts(mint: String): JSONArray? =
    call("getTokenLargestAccounts", JSONArray().put(mint).put(JSONObject().put("commitment", "confirmed")))
      ?.optJSONArray("value")

  suspend fun getSignaturesForAddress(address: String, limit: Int = 20): JSONArray? =
    call(
      "getSignaturesForAddress",
      JSONArray().put(address).put(JSONObject().put("limit", limit.coerceIn(1, 1000)).put("commitment", "confirmed"))
    )?.optJSONArray("value")

  /** Lists PumpSwap pool addresses whose baseMint matches the migrated mint. */
  suspend fun getPumpSwapPoolAccountsByBaseMint(mint: String): List<String>? {
    val result = callArray(
      "getProgramAccounts",
      JSONArray().put("pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA").put(
        JSONObject()
          .put("encoding", "base64")
          .put("commitment", "processed")
          .put("dataSlice", JSONObject().put("offset", 0).put("length", 0))
          .put("filters", JSONArray().put(
            JSONObject().put("memcmp", JSONObject().put("offset", 43).put("bytes", mint))
          ))
      )
    ) ?: return null
    return buildList {
      for (i in 0 until result.length()) {
        val address = result.optJSONObject(i)?.optString("pubkey").orEmpty()
        if (address.isNotBlank()) add(address)
      }
    }
  }

  suspend fun getTransaction(signature: String): JSONObject? = call(
    "getTransaction",
    JSONArray().put(signature).put(
      JSONObject()
        .put("encoding", "json")
        .put("commitment", "confirmed")
        .put("maxSupportedTransactionVersion", 0)
    )
  )
}
