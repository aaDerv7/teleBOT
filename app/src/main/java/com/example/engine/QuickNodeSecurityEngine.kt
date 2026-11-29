package com.example.engine

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * Deterministic first-pass Solana token security audit over QuickNode RPC.
 *
 * Deliberately leaves holder concentration, creator holdings and LP burn UNKNOWN:
 * the RPC calls currently available do not prove those metrics without complete
 * owner-account enumeration and a validated PumpSwap/LP account decoder.
 */
class QuickNodeSecurityEngine(private val rpc: QuickNodeRpcClient) {
  suspend fun audit(mint: String): RugCheckData? {
    val account = rpc.getAccountInfo(mint) ?: return null
    val parsed = account.optJSONObject("data")
      ?.optJSONObject("parsed")
      ?.optJSONObject("info")
      ?: return null
    val supply = rpc.getTokenSupply(mint)
    val amount = supply?.optJSONObject("amount")?.optString("amount")
      ?: supply?.optString("amount")
    val decimals = supply?.optInt("decimals", -1) ?: -1
    val supplyKnown = amount?.toBigDecimalOrNull() != null && decimals >= 0
    val mintAuthority = parsed.opt("mintAuthority")?.toString()
    val freezeAuthority = parsed.opt("freezeAuthority")?.toString()
    val mintDisabled = mintAuthority?.let { it.isBlank() || it == "null" }
    val freezeDisabled = freezeAuthority?.let { it.isBlank() || it == "null" }
    val risks = buildList {
      if (mintDisabled == false) add("DANGER: Mint authority is active")
      if (freezeDisabled == false) add("DANGER: Freeze authority is active")
      if (mintDisabled == null) add("UNKNOWN: Mint authority unavailable")
      if (freezeDisabled == null) add("UNKNOWN: Freeze authority unavailable")
      if (!supplyKnown) add("UNKNOWN: Token supply unavailable")
      add("UNKNOWN: Top 10 owner concentration not yet verified")
      add("UNKNOWN: Creator holdings not yet verified")
      add("UNKNOWN: LP burn not yet verified")
    }
    val level = when {
      mintDisabled == false || freezeDisabled == false -> "Danger"
      mintDisabled == true && freezeDisabled == true && supplyKnown -> "Partial"
      else -> "Unknown"
    }
    return RugCheckData(
      name = "",
      symbol = "",
      riskLevel = level,
      riskScore = null,
      mintDisabled = mintDisabled,
      freezeDisabled = freezeDisabled,
      top10HoldersPct = null,
      devHoldingPct = null,
      insiderPct = null,
      risks = risks,
      source = "QuickNode"
    )
  }

  suspend fun auditWithRetry(mint: String, timeoutMs: Long = 15_000L): RugCheckData? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      currentCoroutineContext().ensureActive()
      val result = runCatching { audit(mint) }.getOrNull()
      if (result != null) return result
      val remaining = deadline - System.currentTimeMillis()
      if (remaining <= 0L) return null
      delay(minOf(1_050L, remaining))
    }
  }
}
