package com.example.engine

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.ensureActive
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

/**
 * Security checks backed by direct Solana account state. All holder calculations
 * aggregate token accounts by the embedded owner wallet, never by token-account
 * address. Incomplete provider responses remain UNKNOWN.
 */
class QuickNodeSecurityEngine(private val rpc: QuickNodeRpcClient) {
  companion object {
    private const val ZERO_ADDRESS = "11111111111111111111111111111111"
  }

  private data class TokenOwnerBalances(val byOwner: Map<String, BigInteger>, val totalAmount: BigInteger)

  suspend fun audit(mint: String, market: QuickNodeMarketData? = null): AnalystSecurityData? {
    val mintAccount = rpc.getAccountInfo(mint) ?: return null
    if (mintAccount.optString("owner") != QuickNodeMarketEngine.TOKEN_PROGRAM_ID &&
      mintAccount.optString("owner") != QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID) return null
    val info = mintAccount.optJSONObject("data")?.optJSONObject("parsed")?.optJSONObject("info")
      ?: return null
    val mintAuthority = authorityDisabled(info, "mintAuthority")
    val freezeAuthority = authorityDisabled(info, "freezeAuthority")
    val supplyInfo = rpc.getTokenSupply(mint) ?: return null
    val supplyRaw = supplyInfo.optString("amount").toBigIntegerOrNull() ?: return null
    val decimals = supplyInfo.optInt("decimals", -1)
    if (decimals !in 0..18 || supplyRaw <= BigInteger.ZERO) return null

    // Pool vault balances are liquidity reserves, not investor/holder wallets.
    // Reconcile all token accounts against mint supply, but exclude the two vault ATAs
    // from concentration and creator-holdings calculations.
    val excludedVaults = setOfNotNull(market?.baseVault, market?.quoteVault).filter { it.isNotBlank() }.toSet()
    val holderBalances = tokenOwnerBalances(mint, excludedVaults, market?.tokenProgramId) ?: return null
    if (holderBalances.totalAmount != supplyRaw) return null
    val ownerBalances = holderBalances.byOwner
    val circulatingHolderSupply = ownerBalances.values.fold(BigInteger.ZERO, BigInteger::add)
    val topTenPct = percentage(ownerBalances.values.sortedDescending().take(10)
      .fold(BigInteger.ZERO, BigInteger::add), circulatingHolderSupply)
    val creator = market?.creator?.takeIf { it.isNotBlank() && it != ZERO_ADDRESS }
    val creatorRaw = creator?.let { owner -> ownerBalances[owner] ?: BigInteger.ZERO }
    val creatorPct = if (creator != null && creatorRaw != null) percentage(creatorRaw, supplyRaw) else null

    val lpMint = market?.lpMint
    val lpBurnPct = if (!lpMint.isNullOrBlank() && market != null) {
      verifyLpBurn(lpMint, market.poolLpSupplyRaw)
    } else null

    val risks = mutableListOf<String>()
    if (mintAuthority == false) risks += "DANGER: Mint authority is active"
    if (freezeAuthority == false) risks += "DANGER: Freeze authority is active"
    if (mintAuthority == null) risks += "UNKNOWN: Mint authority unavailable"
    if (freezeAuthority == null) risks += "UNKNOWN: Freeze authority unavailable"
    if (topTenPct == null) risks += "UNKNOWN: Top 10 owner concentration unavailable"
    if (creator == null) risks += "UNKNOWN: Creator identity not verified from PumpSwap pool"
    else if (creatorPct == null) risks += "UNKNOWN: Verified creator token balance unavailable"
    if (lpBurnPct == null) risks += "UNKNOWN: LP mint supply did not reconcile with all LP token accounts"
    else if (lpBurnPct < 99.99) risks += "WARN: only ${"%.2f".format(java.util.Locale.US, lpBurnPct)}% of reference LP supply has been burned"
    else risks += "LP burn verified from pool reference supply vs live LP mint supply: ${"%.2f".format(java.util.Locale.US, lpBurnPct)}%"
    // Insider/bundler detection is intentionally outside this first implementation.
    risks += "NOT IMPLEMENTED: insider and bundler clustering"

    // Completeness and pass/fail are separate: a known LP burn below threshold is
    // a completed WARN, not missing data that should trigger another 15s audit loop.
    val requestedChecksComplete = mintAuthority != null && freezeAuthority != null &&
      topTenPct != null && creatorPct != null && lpBurnPct != null
    val level = when {
      mintAuthority == false || freezeAuthority == false -> "Danger"
      requestedChecksComplete && (lpBurnPct ?: 0.0) >= 99.99 -> "Good"
      requestedChecksComplete -> "Warn"
      else -> "Partial"
    }
    return AnalystSecurityData(
      name = "",
      symbol = mint.take(6),
      riskLevel = level,
      riskScore = null,
      mintDisabled = mintAuthority,
      freezeDisabled = freezeAuthority,
      top10HoldersPct = topTenPct,
      devHoldingPct = creatorPct,
      insiderPct = null,
      risks = risks,
      source = "QuickNode"
    )
  }

  suspend fun auditWithRetry(
    mint: String,
    market: QuickNodeMarketData? = null,
    timeoutMs: Long = 15_000L
  ): AnalystSecurityData? {
    val deadline = System.currentTimeMillis() + timeoutMs
    var lastPartial: AnalystSecurityData? = null
    while (true) {
      kotlinx.coroutines.currentCoroutineContext().ensureActive()
      val result = runCatching { audit(mint, market) }.getOrNull()
      if (result != null) {
        when (result.riskLevel) {
          "Danger", "Good", "Warn" -> return result
          else -> lastPartial = result
        }
      }
      val remaining = deadline - System.currentTimeMillis()
      if (remaining <= 0L) return lastPartial
      kotlinx.coroutines.delay(minOf(1_050L, remaining))
    }
  }

  private fun authorityDisabled(info: JSONObject, field: String): Boolean? {
    if (!info.has(field)) return null
    val value = info.opt(field)
    return value == JSONObject.NULL || value == null || value.toString().isBlank()
  }

  private suspend fun tokenOwnerBalances(
    mint: String,
    excludedTokenAccounts: Set<String> = emptySet(),
    verifiedProgramId: String? = null
  ): TokenOwnerBalances? {
    val programs = when (verifiedProgramId) {
      QuickNodeMarketEngine.TOKEN_PROGRAM_ID, QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID -> listOf(verifiedProgramId!!)
      else -> listOf(QuickNodeMarketEngine.TOKEN_PROGRAM_ID, QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID)
    }
    val accountSets = programs.map { program -> rpc.getTokenProgramAccounts(program, mint) ?: return null }
    val aggregate = linkedMapOf<String, BigInteger>()
    var total = BigInteger.ZERO
    for (accounts in accountSets) {
      for (i in 0 until accounts.length()) {
        val item = accounts.optJSONObject(i) ?: return null
        val accountAddress = item.optString("pubkey")
        val account = item.optJSONObject("account") ?: return null
        val bytes = accountBytes(account) ?: return null
        if (bytes.size < 165) return null
        if (encodeBase58(bytes.copyOfRange(0, 32)) != mint) return null
        val owner = encodeBase58(bytes.copyOfRange(32, 64))
        val amount = unsignedLittleEndian(bytes.copyOfRange(64, 72))
        total = total.add(amount)
        if (accountAddress !in excludedTokenAccounts) {
          aggregate[owner] = (aggregate[owner] ?: BigInteger.ZERO).add(amount)
        }
      }
    }
    return TokenOwnerBalances(aggregate, total)
  }

  /**
   * PumpSwap's pool.lp_supply is the reference LP issuance before user burns;
   * getTokenSupply(lp_mint) is the live remaining supply. We also enumerate all
   * LP token accounts and require their owner-aggregated balances to reconcile
   * exactly with mint supply before reporting a burn percentage.
   */
  private suspend fun verifyLpBurn(lpMint: String, poolReferenceSupply: BigInteger): Double? {
    if (poolReferenceSupply <= BigInteger.ZERO) return null
    val lpMintAccount = rpc.getAccountInfo(lpMint) ?: return null
    if (lpMintAccount.optString("owner") != QuickNodeMarketEngine.TOKEN_PROGRAM_ID &&
      lpMintAccount.optString("owner") != QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID) return null
    val supply = rpc.getTokenSupply(lpMint) ?: return null
    val rawSupply = supply.optString("amount").toBigIntegerOrNull() ?: return null
    if (rawSupply < BigInteger.ZERO || rawSupply > poolReferenceSupply) return null
    val owners = tokenOwnerBalances(lpMint, verifiedProgramId = lpMintAccount.optString("owner")) ?: return null
    if (owners.totalAmount != rawSupply) return null
    val burned = poolReferenceSupply.subtract(rawSupply)
    return percentage(burned, poolReferenceSupply)
  }

  private fun percentage(part: BigInteger, whole: BigInteger): Double? {
    if (whole <= BigInteger.ZERO || part < BigInteger.ZERO) return null
    return BigDecimal(part).multiply(BigDecimal.valueOf(100L))
      .divide(BigDecimal(whole), MathContext.DECIMAL128).toDouble()
      .takeIf { it.isFinite() && it in 0.0..100.000001 }
  }

  private fun accountBytes(account: JSONObject): ByteArray? {
    val data = account.opt("data")
    val encoded = when (data) {
      is JSONArray -> data.optString(0)
      is String -> data
      else -> return null
    }
    return runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
  }

  private fun unsignedLittleEndian(bytes: ByteArray): BigInteger =
    BigInteger(1, bytes.reversedArray())

  private fun encodeBase58(input: ByteArray): String {
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    var value = BigInteger(1, input)
    val radix = BigInteger.valueOf(58)
    val out = StringBuilder()
    while (value > BigInteger.ZERO) {
      val qr = value.divideAndRemainder(radix)
      out.append(alphabet[qr[1].toInt()])
      value = qr[0]
    }
    for (b in input) {
      if (b.toInt() != 0) break
      out.append('1')
    }
    return out.reverse().toString()
  }
}
