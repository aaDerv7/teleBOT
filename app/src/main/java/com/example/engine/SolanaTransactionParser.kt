package com.example.engine

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext

data class ParsedSolanaSwap(
  val walletDeltaSol: Double,
  val networkFeeSol: Double,
  val tokenAmountDelta: Double?,
  val effectivePriceSolPerToken: Double?,
  val slot: Long?,
  val blockTime: Long?
)

/** Parses confirmed getTransaction(jsonParsed) responses for one wallet and mint. */
object SolanaTransactionParser {
  private const val LAMPORTS_PER_SOL = 1_000_000_000.0

  fun parse(response: JSONObject, walletAddress: String, mint: String): ParsedSolanaSwap? {
    val tx = response.optJSONObject("result") ?: return null
    val meta = tx.optJSONObject("meta") ?: return null
    if (meta.opt("err") != null && meta.opt("err") != JSONObject.NULL) return null
    val message = tx.optJSONObject("transaction")?.optJSONObject("message") ?: return null
    val keys = message.optJSONArray("accountKeys") ?: return null
    val pre = meta.optJSONArray("preBalances") ?: return null
    val post = meta.optJSONArray("postBalances") ?: return null
    var walletIndex = -1
    for (i in 0 until keys.length()) {
      val item = keys.opt(i)
      val key = if (item is JSONObject) item.optString("pubkey") else item?.toString().orEmpty()
      if (key == walletAddress) { walletIndex = i; break }
    }
    if (walletIndex < 0 || walletIndex >= pre.length() || walletIndex >= post.length()) return null
    val walletDelta = (post.optLong(walletIndex) - pre.optLong(walletIndex)) / LAMPORTS_PER_SOL
    val fee = meta.optLong("fee", 0L).coerceAtLeast(0L) / LAMPORTS_PER_SOL
    val before = tokenAmount(meta.optJSONArray("preTokenBalances"), walletAddress, mint)
    val after = tokenAmount(meta.optJSONArray("postTokenBalances"), walletAddress, mint)
    val tokenDelta = after - before
    val quantity = kotlin.math.abs(tokenDelta)
    // Remove the known base network fee from the wallet movement. Rent deposits,
    // wrapped-SOL flows and unrelated SOL transfers can still affect this estimate.
    val tradeSolMovement = when {
      tokenDelta > 0.0 && walletDelta < 0.0 -> (kotlin.math.abs(walletDelta) - fee).coerceAtLeast(0.0)
      tokenDelta < 0.0 && walletDelta > 0.0 -> walletDelta + fee
      else -> kotlin.math.abs(walletDelta)
    }
    return ParsedSolanaSwap(
      walletDeltaSol = walletDelta,
      networkFeeSol = fee,
      tokenAmountDelta = tokenDelta.takeIf { it != 0.0 },
      effectivePriceSolPerToken = if (quantity > 0.0) tradeSolMovement / quantity else null,
      slot = tx.optLong("slot").takeIf { it > 0L },
      blockTime = tx.optLong("blockTime").takeIf { it > 0L }
    )
  }

  private fun tokenAmount(balances: JSONArray?, owner: String, mint: String): Double {
    if (balances == null) return 0.0
    var total = BigDecimal.ZERO
    for (i in 0 until balances.length()) {
      val item = balances.optJSONObject(i) ?: continue
      if (item.optString("mint") != mint || item.optString("owner") != owner) continue
      val amount = item.optJSONObject("uiTokenAmount") ?: continue
      val raw = amount.optString("amount").takeIf { it.isNotBlank() } ?: continue
      val decimals = amount.optInt("decimals", 0).coerceIn(0, 18)
      val value = runCatching { BigDecimal(raw).divide(BigDecimal.TEN.pow(decimals), MathContext.DECIMAL128) }.getOrNull() ?: continue
      total = total.add(value)
    }
    return total.toDouble()
  }
}