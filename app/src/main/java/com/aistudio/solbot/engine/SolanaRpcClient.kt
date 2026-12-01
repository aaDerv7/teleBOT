package com.aistudio.solbot.engine

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SolanaSignatureStatus(
    val confirmationStatus: String?,
    val err: Any?
)

/** Public Solana RPC used only for balance, confirmation and settlement verification. */
class SolanaRpcClient(
    private val endpoint: String = "https://api.mainnet-beta.solana.com"
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .build()
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    fun isConfigured(): Boolean = endpoint.startsWith("https://")

    fun rpc(method: String, params: JSONArray): JSONObject {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()
        val request = Request.Builder()
            .url(endpoint)
            .post(body.toRequestBody(mediaType))
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("Solana RPC HTTP " + response.code)
            val parsed = JSONObject(raw)
            if (parsed.has("error") && !parsed.isNull("error")) {
                val error = parsed.optJSONObject("error")
                throw IllegalStateException(error?.optString("message") ?: "Solana RPC error")
            }
            return parsed
        }
    }

    fun getSignatureStatus(signature: String): SolanaSignatureStatus? {
        val params = JSONArray()
            .put(JSONArray().put(signature))
            .put(JSONObject().put("searchTransactionHistory", true))
        val item = rpc("getSignatureStatuses", params)
            .optJSONObject("result")?.optJSONArray("value")?.optJSONObject(0) ?: return null
        return SolanaSignatureStatus(
            confirmationStatus = if (item.isNull("confirmationStatus")) null else item.optString("confirmationStatus"),
            err = if (item.isNull("err")) null else item.opt("err")
        )
    }

    fun getTransaction(signature: String): JSONObject? {
        val params = JSONArray()
            .put(signature)
            .put(
                JSONObject()
                    .put("encoding", "jsonParsed")
                    .put("maxSupportedTransactionVersion", 0)
                    .put("commitment", "confirmed")
            )
        return rpc("getTransaction", params)
    }
}
