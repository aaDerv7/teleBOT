package com.aistudio.solbot.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

data class ParsedSolanaSwap(
    val walletDeltaSol: Double,
    val networkFeeSol: Double,
    val tokenAmountDelta: Double?,
    val effectivePriceSolPerToken: Double?,
    val slot: Long?,
    val blockTime: Long?
)

object SolanaTransactionParser {
    private const val LAMPORTS_PER_SOL = 1_000_000_000.0

    private fun tokenAmount(balances: JSONArray?, owner: String, mint: String): Double {
        if (balances == null) return 0.0
        var total = 0.0
        for (i in 0 until balances.length()) {
            val item = balances.optJSONObject(i) ?: continue
            if (item.optString("mint") != mint || item.optString("owner") != owner) continue
            val amountObj = item.optJSONObject("uiTokenAmount") ?: continue
            val amountStr = amountObj.optString("amount")
            if (amountStr.isBlank()) continue
            val raw = amountStr.toDoubleOrNull() ?: continue
            val decimals = amountObj.optInt("decimals", 0).coerceIn(0, 18)
            if (raw.isFinite()) {
                total += raw / 10.0.pow(decimals.toDouble())
            }
        }
        return total
    }

    fun parse(response: JSONObject, walletAddress: String, mint: String): ParsedSolanaSwap? {
        val tx = response.optJSONObject("result") ?: return null
        val meta = tx.optJSONObject("meta") ?: return null
        if (!meta.isNull("err")) return null
        val keys = tx.optJSONObject("transaction")
            ?.optJSONObject("message")
            ?.optJSONArray("accountKeys") ?: return null
        val pre = meta.optJSONArray("preBalances") ?: return null
        val post = meta.optJSONArray("postBalances") ?: return null

        var walletIndex = -1
        for (i in 0 until keys.length()) {
            val rawItem = keys.opt(i)
            val key = when (rawItem) {
                is String -> rawItem
                is JSONObject -> rawItem.optString("pubkey")
                else -> ""
            }
            if (key == walletAddress) {
                walletIndex = i
                break
            }
        }
        if (walletIndex < 0 || walletIndex >= pre.length() || walletIndex >= post.length()) return null

        val walletDelta = (post.optLong(walletIndex) - pre.optLong(walletIndex)).toDouble() / LAMPORTS_PER_SOL
        val fee = max(0L, meta.optLong("fee", 0L)).toDouble() / LAMPORTS_PER_SOL
        val before = tokenAmount(meta.optJSONArray("preTokenBalances"), walletAddress, mint)
        val after = tokenAmount(meta.optJSONArray("postTokenBalances"), walletAddress, mint)
        val tokenDelta = after - before
        val quantity = abs(tokenDelta)

        var tradeSolMovement = abs(walletDelta)
        if (tokenDelta > 0.0 && walletDelta < 0.0) {
            tradeSolMovement = max(0.0, abs(walletDelta) - fee)
        } else if (tokenDelta < 0.0 && walletDelta > 0.0) {
            tradeSolMovement = walletDelta + fee
        }

        val slotVal = if (!tx.isNull("slot")) tx.optLong("slot", 0L).takeIf { it > 0L } else null
        val blockTimeVal = if (!tx.isNull("blockTime")) tx.optLong("blockTime", 0L).takeIf { it > 0L } else null

        return ParsedSolanaSwap(
            walletDeltaSol = walletDelta,
            networkFeeSol = fee,
            tokenAmountDelta = if (tokenDelta != 0.0) tokenDelta else null,
            effectivePriceSolPerToken = if (quantity > 0.0) tradeSolMovement / quantity else null,
            slot = slotVal,
            blockTime = blockTimeVal
        )
    }
}
