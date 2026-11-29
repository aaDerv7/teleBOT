package com.example.engine

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.security.MessageDigest

data class QuickNodeMarketData(
  val mint: String,
  val symbol: String,
  val tokenName: String?,
  val imageUrl: String? = null,
  val pool: String,
  val poolAddress: String,
  val baseMint: String,
  val quoteMint: String,
  val lpMint: String,
  val poolLpSupplyRaw: BigInteger,
  val creator: String,
  val baseReserve: BigDecimal,
  val quoteReserve: BigDecimal,
  val priceUsd: Double,
  val marketCapUsd: Double,
  val liquidityUsd: Double,
  val totalSupply: BigDecimal,
  val decimals: Int
)

/**
 * PumpSwap-only market decoder. A pool is accepted only when it is present in the
 * supplied migration transaction AND its account owner/discriminator/layout match
 * the canonical PumpSwap Pool account. No address guessing or DexScreener fallback.
 */
class QuickNodeMarketEngine(private val rpc: QuickNodeRpcClient) {
  companion object {
    const val PUMPSWAP_PROGRAM_ID = "pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA"
    const val TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    const val TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
    const val WSOL_MINT = "So11111111111111111111111111111111111111112"
    const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
    const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
    private const val POOL_ACCOUNT_SIZE = 243
  }

  data class PoolState(
    val address: String,
    val creator: String,
    val baseMint: String,
    val quoteMint: String,
    val lpMint: String,
    val lpSupplyRaw: BigInteger,
    val baseVault: String,
    val quoteVault: String
  )

  suspend fun resolve(
    mint: String,
    migrationSignature: String?,
    solPriceUsd: Double
  ): QuickNodeMarketData? {
    if (migrationSignature.isNullOrBlank() || !solPriceUsd.isFinite() || solPriceUsd <= 0.0) return null
    val tx = rpc.getTransaction(migrationSignature) ?: return null
    val keys = transactionKeys(tx)
    if (keys.isEmpty()) return null

    var pool: PoolState? = null
    for (key in keys.distinct()) {
      val candidate = decodePool(key) ?: continue
      if (candidate.baseMint == mint || candidate.quoteMint == mint) {
        pool = candidate
        break
      }
    }
    val state = pool ?: return null
    // The token must be the base side. Quote-side PumpSwap pools are not silently inverted.
    if (state.baseMint != mint) return null

    val baseVault = tokenAccountAmount(state.baseVault, state.baseMint) ?: return null
    val quoteVault = tokenAccountAmount(state.quoteVault, state.quoteMint) ?: return null
    val quoteUsd = when (state.quoteMint) {
      WSOL_MINT -> BigDecimal.valueOf(solPriceUsd)
      USDC_MINT, USDT_MINT -> BigDecimal.ONE
      else -> return null
    }
    if (baseVault <= BigDecimal.ZERO || quoteVault <= BigDecimal.ZERO) return null

    val mintInfo = rpc.getAccountInfo(mint)?.optJSONObject("data")
      ?.optJSONObject("parsed")?.optJSONObject("info") ?: return null
    val decimals = mintInfo.optInt("decimals", -1)
    if (decimals !in 0..18) return null
    val supplyInfo = rpc.getTokenSupply(mint) ?: return null
    val rawSupply = supplyInfo.optString("amount").toBigIntegerOrNull() ?: return null
    val supplyDecimals = supplyInfo.optInt("decimals", -1)
    if (supplyDecimals != decimals || rawSupply <= BigInteger.ZERO) return null

    val supply = BigDecimal(rawSupply).divide(BigDecimal.TEN.pow(decimals), MathContext.DECIMAL128)
    val priceUsd = quoteVault.multiply(quoteUsd).divide(baseVault, MathContext.DECIMAL128)
    val marketCap = priceUsd.multiply(supply, MathContext.DECIMAL128)
    val liquidity = baseVault.multiply(priceUsd).add(quoteVault.multiply(quoteUsd))
    if (priceUsd <= BigDecimal.ZERO || marketCap <= BigDecimal.ZERO || liquidity <= BigDecimal.ZERO) return null

    return QuickNodeMarketData(
      mint = mint,
      symbol = mint.take(6),
      tokenName = null,
      imageUrl = null,
      pool = "PumpSwap",
      poolAddress = state.address,
      baseMint = state.baseMint,
      quoteMint = state.quoteMint,
      lpMint = state.lpMint,
      poolLpSupplyRaw = state.lpSupplyRaw,
      creator = state.creator,
      baseReserve = baseVault,
      quoteReserve = quoteVault,
      priceUsd = priceUsd.toDouble(),
      marketCapUsd = marketCap.toDouble(),
      liquidityUsd = liquidity.toDouble(),
      totalSupply = supply,
      decimals = decimals
    )
  }

  suspend fun decodePool(address: String): PoolState? {
    val account = rpc.getAccountInfoBase64(address) ?: return null
    if (account.optString("owner") != PUMPSWAP_PROGRAM_ID) return null
    val bytes = accountData(account) ?: return null
    if (bytes.size < POOL_ACCOUNT_SIZE) return null
    val discriminator = anchorDiscriminator("account:Pool")
    if (!bytes.copyOfRange(0, 8).contentEquals(discriminator)) return null

    // Anchor Pool layout: bump, index, creator, baseMint, quoteMint, lpMint,
    // poolBaseTokenAccount, poolQuoteTokenAccount, lpSupply, coinCreator.
    var offset = 8 + 1 + 2
    offset += 32 // pool creator; not assumed to be the token creator
    val baseMint = key(bytes, offset); offset += 32
    val quoteMint = key(bytes, offset); offset += 32
    val lpMint = key(bytes, offset); offset += 32
    val baseVault = key(bytes, offset); offset += 32
    val quoteVault = key(bytes, offset); offset += 32
    val lpSupplyRaw = unsignedLittleEndian(bytes.copyOfRange(offset, offset + 8)); offset += 8
    val coinCreator = key(bytes, offset)
    if (listOf(baseMint, quoteMint, lpMint, baseVault, quoteVault, coinCreator).any { it.isBlank() }) return null
    return PoolState(address, coinCreator, baseMint, quoteMint, lpMint, lpSupplyRaw, baseVault, quoteVault)
  }

  suspend fun tokenAccountAmount(address: String, expectedMint: String): BigDecimal? {
    val account = rpc.getAccountInfoBase64(address) ?: return null
    val bytes = accountData(account) ?: return null
    if (bytes.size < 165) return null
    val mint = encodeBase58(bytes.copyOfRange(0, 32))
    if (mint != expectedMint) return null
    val raw = unsignedLittleEndian(bytes.copyOfRange(64, 72))
    val parsed = rpc.getAccountInfo(address)?.optJSONObject("data")
      ?.optJSONObject("parsed")?.optJSONObject("info")
    val decimals = parsed?.optJSONObject("tokenAmount")?.optInt("decimals", -1) ?: -1
    if (decimals !in 0..18) return null
    return BigDecimal(raw).divide(BigDecimal.TEN.pow(decimals), MathContext.DECIMAL128)
  }

  private fun transactionKeys(tx: JSONObject): List<String> {
    val result = tx.optJSONObject("result") ?: tx
    val message = result.optJSONObject("transaction")?.optJSONObject("message") ?: return emptyList()
    val keys = mutableListOf<String>()
    val staticKeys = message.optJSONArray("accountKeys") ?: JSONArray()
    for (i in 0 until staticKeys.length()) {
      val item = staticKeys.opt(i)
      val key = if (item is JSONObject) item.optString("pubkey") else item?.toString().orEmpty()
      if (key.isNotBlank()) keys += key
    }
    val loaded = result.optJSONObject("meta")?.optJSONObject("loadedAddresses")
    listOf("writable", "readonly").forEach { field ->
      val arr = loaded?.optJSONArray(field) ?: return@forEach
      for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(keys::add)
    }
    return keys
  }

  private fun accountData(account: JSONObject): ByteArray? {
    val data = account.opt("data")
    val encoded = when (data) {
      is JSONArray -> data.optString(0)
      is String -> data
      else -> return null
    }
    return runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
  }

  private fun key(bytes: ByteArray, offset: Int): String =
    if (offset < 0 || offset + 32 > bytes.size) "" else encodeBase58(bytes.copyOfRange(offset, offset + 32))

  private fun anchorDiscriminator(name: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8)).copyOfRange(0, 8)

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
