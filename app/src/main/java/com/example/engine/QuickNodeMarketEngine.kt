package com.example.engine

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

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
  val decimals: Int,
  val baseVault: String = "",
  val quoteVault: String = "",
  val tokenProgramId: String = ""
)

/**
 * PumpSwap-only market decoder. A pool is accepted only when it is present in the
 * supplied migration transaction AND its account owner/discriminator/layout match
 * the canonical PumpSwap Pool account. No address guessing or DexScreener fallback.
 */
class QuickNodeMarketEngine(private val rpc: QuickNodeRpcClient) {
  private data class CachedPythPrice(val price: Double, val publishTime: Long, val cachedAtMs: Long)
  private val pythPriceCache = ConcurrentHashMap<String, CachedPythPrice>()

  companion object {
    const val PUMPSWAP_PROGRAM_ID = "pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA"
    const val TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    const val TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
    const val WSOL_MINT = "So11111111111111111111111111111111111111112"
    const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
    const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
    const val PYTH_PUSH_ORACLE_PROGRAM_ID = "pythWSnswVUd12oZpeFP8e9CVaEqJg25g1Vtc2biRsT"
    const val PYTH_RECEIVER_PROGRAM_ID = "rec5EKMGg6MxZYaMdyBfgwp4d5rB9T1VQH5pJv5LtFJ"
    private const val SOL_USD_FEED = "ef0d8b6fda2ceba41da15d4095d1da392a0d2f8ed0c6c7bc0f4cfac8c280b56d"
    private const val USDC_USD_FEED = "eaa020c61cc479712813461ce153894a96a6c00b21ed0cfc2798d1f9a9e9c94a"
    private const val USDT_USD_FEED = "2b89b9dc8fdf9f34709a5b106b472f0f39bb6ca9ce04b0fd7f2e971688e2e53b"
    private const val POOL_ACCOUNT_SIZE = 243
    private val CREATE_POOL_DISCRIMINATOR = byteArrayOf(233.toByte(), 146.toByte(), 209.toByte(), 142.toByte(), 207.toByte(), 104.toByte(), 64.toByte(), 188.toByte())
  }

  data class PoolState(
    val address: String,
    val poolCreator: String,
    val creator: String,
    val index: Int,
    val baseMint: String,
    val quoteMint: String,
    val lpMint: String,
    val lpSupplyRaw: BigInteger,
    val baseVault: String,
    val quoteVault: String,
    val virtualQuoteReservesRaw: BigInteger = BigInteger.ZERO
  )

  suspend fun resolve(
    mint: String,
    migrationSignature: String?,
    poolAddressHint: String? = null,
    onDiagnostic: (String) -> Unit = {}
  ): QuickNodeMarketData? {
    var failureStage = "RESOLVE_START"
    var state: PoolState? = null
    var mintAccount: JSONObject? = null
    var snapshotSlot = 0L

    suspend fun tryCandidates(candidates: List<String>): Boolean {
      val uniqueCandidates = candidates.distinct().filter { it.isNotBlank() }
      if (uniqueCandidates.isEmpty()) {
        failureStage = "NO_POOL_CANDIDATES"
        return false
      }
      // getMultipleAccounts accepts up to 100 keys. Read up to 99 pool accounts
      // plus the mint in each request, then validate every candidate locally.
      for (chunk in uniqueCandidates.chunked(99)) {
        failureStage = "POOL_ACCOUNT_BATCH_READ"
        val batch = rpc.getMultipleAccounts(chunk + mint, commitment = "processed")
        if (batch == null) {
          failureStage = "POOL_ACCOUNT_BATCH_RPC_FAILED"
          onDiagnostic(failureStage + ":count=" + chunk.size)
          continue
        }
        val values = batch.optJSONArray("value")
        if (values == null || values.length() != chunk.size + 1) {
          failureStage = "POOL_ACCOUNT_BATCH_MALFORMED"
          onDiagnostic(failureStage + ":expected=" + (chunk.size + 1) + ":actual=" + (values?.length() ?: -1))
          continue
        }
        val mintState = values.optJSONObject(chunk.size)
        if (mintState == null) {
          failureStage = "MINT_ACCOUNT_NULL"
          onDiagnostic(failureStage)
          continue
        }
        for (index in chunk.indices) {
          val key = chunk[index]
          val poolAccount = values.optJSONObject(index)
          if (poolAccount == null) {
            failureStage = "POOL_ACCOUNT_NULL"
            onDiagnostic(failureStage + ":" + key)
            continue
          }
          failureStage = "POOL_ACCOUNT_VALIDATION"
          val candidate = decodePool(key, poolAccount)
          if (candidate == null) {
            failureStage = when {
              poolAccount.optString("owner") != PUMPSWAP_PROGRAM_ID -> "POOL_OWNER_MISMATCH"
              else -> "POOL_LAYOUT_OR_PDA_INVALID"
            }
            onDiagnostic(failureStage + ":" + key)
            continue
          }
          if (candidate.baseMint != mint && candidate.quoteMint != mint) {
            failureStage = "MINT_NOT_IN_POOL"
            onDiagnostic(failureStage + ":" + key)
            continue
          }
          state = candidate
          mintAccount = mintState
          snapshotSlot = batch.optJSONObject("context")?.optLong("slot", 0L) ?: 0L
          onDiagnostic("POOL_MINT_SNAPSHOT_READY:" + System.currentTimeMillis() + ":slot=" + snapshotSlot)
          return true
        }
      }
      return false
    }

    // Resolve the supplied pool account and verify the migration transaction concurrently.
    // This method returns market data only after both sources agree, keeping BUY fail-closed.
    suspend fun loadVerifiedPoolCandidates(): List<String>? {
      if (migrationSignature.isNullOrBlank()) {
        onDiagnostic("MIGRATION_SIGNATURE_MISSING")
        return null
      }
      var signatureStatus = rpc.getSignatureStatus(migrationSignature)
      repeat(2) {
        if (signatureStatus == null) {
          kotlinx.coroutines.delay(200L)
          signatureStatus = rpc.getSignatureStatus(migrationSignature)
        }
      }
      if (signatureStatus?.opt("err")?.let { it != JSONObject.NULL } == true) {
        onDiagnostic("MIGRATION_TRANSACTION_FAILED")
        return null
      }
      val statusName = signatureStatus?.optString("confirmationStatus").orEmpty()
      if (statusName == "processed") {
        kotlinx.coroutines.delay(200L)
        signatureStatus = rpc.getSignatureStatus(migrationSignature) ?: signatureStatus
        if (signatureStatus?.opt("err")?.let { it != JSONObject.NULL } == true) {
          onDiagnostic("MIGRATION_TRANSACTION_FAILED")
          return null
        }
      }
      val tx = rpc.getTransaction(migrationSignature)
      if (tx == null) {
        onDiagnostic("TRANSACTION_NOT_INDEXED")
        return null
      }
      val txResult = tx.optJSONObject("result") ?: tx
      val txMeta = txResult.optJSONObject("meta")
      if (txMeta == null) {
        onDiagnostic("TRANSACTION_META_MISSING")
        return null
      }
      if (txMeta.opt("err") != null && txMeta.opt("err") != JSONObject.NULL) {
        onDiagnostic("MIGRATION_TRANSACTION_FAILED")
        return null
      }
      val keys = transactionKeys(tx)
      if (keys.isEmpty() || PUMPSWAP_PROGRAM_ID !in keys) {
        onDiagnostic("PUMPSWAP_PROGRAM_NOT_IN_TRANSACTION")
        return null
      }
      val candidates = pumpSwapPoolCandidates(tx, keys)
      if (candidates.isEmpty()) {
        onDiagnostic("CREATE_POOL_INSTRUCTION_NOT_FOUND")
        return null
      }
      return candidates
    }

    val hintBytes = poolAddressHint?.let(::decodeBase58)
    val usablePoolHint = poolAddressHint?.takeIf { hintBytes?.size == 32 }
    val canonicalPdas = deriveCanonicalPumpSwapPools(mint)
    val fastCandidates = (listOfNotNull(usablePoolHint) + canonicalPdas).distinct()

    // Start the account snapshot and transaction verification together. The
    // account result is never accepted unless the verified migration transaction
    // independently names that exact pool address.
    val parallelResults = coroutineScope {
      val accountRead = async {
        if (fastCandidates.isEmpty()) false else tryCandidates(fastCandidates)
      }
      val transactionRead = async { loadVerifiedPoolCandidates() }
      Pair(accountRead.await(), transactionRead.await())
    }
    val fastAccountFound = parallelResults.first
    val verifiedCandidates = parallelResults.second
    if (verifiedCandidates.isNullOrEmpty()) {
      state = null
      mintAccount = null
      snapshotSlot = 0L
      if (failureStage == "RESOLVE_START") failureStage = "TRANSACTION_POOL_CANDIDATES_UNAVAILABLE"
      onDiagnostic("POOL_RESOLUTION_BLOCKED:" + failureStage)
      return null
    }

    var found = fastAccountFound && (state?.address?.let { it in verifiedCandidates } == true)
    if (fastAccountFound && !found) {
      onDiagnostic("POOL_HINT_NOT_IN_VERIFIED_TRANSACTION")
      state = null
      mintAccount = null
      snapshotSlot = 0L
    }
    if (!found) {
      failureStage = "VERIFIED_TRANSACTION_POOL_BATCH"
      found = tryCandidates(verifiedCandidates)
    }
    if (!found) {
      onDiagnostic("POOL_RESOLUTION_BLOCKED:" + failureStage)
      return null
    }
    onDiagnostic("TRANSACTION_POOL_CORRELATION_VERIFIED:" + state?.address)
    val poolState = state ?: run { onDiagnostic("POOL_STATE_UNAVAILABLE"); return null }
    val mintState = mintAccount ?: run { onDiagnostic("MINT_ACCOUNT_NULL"); return null }
    if (mintState.optString("owner") != TOKEN_PROGRAM_ID &&
      mintState.optString("owner") != TOKEN_2022_PROGRAM_ID) {
      onDiagnostic("MINT_TOKEN_PROGRAM_UNSUPPORTED")
      return null
    }
    val mintBytes = accountData(mintState) ?: run { onDiagnostic("MINT_ACCOUNT_DATA_INVALID"); return null }
    if (mintBytes.size < 82) { onDiagnostic("MINT_LAYOUT_INVALID"); return null }
    val rawSupply = unsignedLittleEndian(mintBytes.copyOfRange(36, 44))
    val decimals = mintBytes[44].toInt() and 0xff
    if (decimals !in 0..18 || rawSupply <= BigInteger.ZERO) { onDiagnostic("MINT_SUPPLY_OR_DECIMALS_INVALID"); return null }
    val mintAuthorityTag = unsignedLittleEndian(mintBytes.copyOfRange(0, 4)).toInt()
    val freezeAuthorityTag = unsignedLittleEndian(mintBytes.copyOfRange(46, 50)).toInt()
    if (mintAuthorityTag !in 0..1 || freezeAuthorityTag !in 0..1) { onDiagnostic("MINT_AUTHORITY_LAYOUT_INVALID"); return null }

    val tokenIsBase = poolState.baseMint == mint
    val quoteMint = if (tokenIsBase) poolState.quoteMint else poolState.baseMint
    val tokenVaultAddress = if (tokenIsBase) poolState.baseVault else poolState.quoteVault
    val quoteVaultAddress = if (tokenIsBase) poolState.quoteVault else poolState.baseVault
    val quoteDecimals = when (quoteMint) {
      WSOL_MINT -> 9
      USDC_MINT, USDT_MINT -> 6
      else -> { onDiagnostic("QUOTE_MINT_UNSUPPORTED"); return null }
    }
    val quoteFeed = when (quoteMint) {
      WSOL_MINT -> SOL_USD_FEED
      USDC_MINT -> USDC_USD_FEED
      USDT_MINT -> USDT_USD_FEED
      else -> { onDiagnostic("QUOTE_FEED_UNAVAILABLE"); return null }
    }
    failureStage = "VAULT_ACCOUNT_READ"
    val vaultBatch = rpc.getMultipleAccounts(
      listOf(tokenVaultAddress, quoteVaultAddress),
      commitment = "processed",
      minContextSlot = snapshotSlot.takeIf { it > 0L }
    ) ?: run { onDiagnostic("VAULT_BATCH_UNAVAILABLE"); return null }
    val vaultValues = vaultBatch.optJSONArray("value") ?: run { onDiagnostic("VAULT_BATCH_MALFORMED"); return null }
    if (vaultValues.length() != 2) { onDiagnostic("VAULT_ACCOUNT_COUNT_MISMATCH"); return null }
    val rawTokenVault = tokenAccountAmount(tokenVaultAddress, mint, decimals, vaultValues.optJSONObject(0), poolState.address)
      ?: run { onDiagnostic("TOKEN_VAULT_VALIDATION_FAILED"); return null }
    val rawQuoteVault = tokenAccountAmount(quoteVaultAddress, quoteMint, quoteDecimals, vaultValues.optJSONObject(1), poolState.address)
      ?: run { onDiagnostic("QUOTE_VAULT_VALIDATION_FAILED"); return null }
    val virtualQuoteDecimals = if (tokenIsBase) quoteDecimals else decimals
    val virtualQuote = BigDecimal(poolState.virtualQuoteReservesRaw)
      .divide(BigDecimal.TEN.pow(virtualQuoteDecimals), MathContext.DECIMAL128)
    val tokenVault = if (tokenIsBase) rawTokenVault else rawTokenVault.add(virtualQuote)
    val quoteVault = if (tokenIsBase) rawQuoteVault.add(virtualQuote) else rawQuoteVault
    failureStage = "PYTH_PRICE_READ"
    val validQuoteUsdValue = readVerifiedPythUsd(quoteFeed)
      ?: run { onDiagnostic("PYTH_PRICE_UNAVAILABLE_OR_STALE"); return null }
    val quoteUsd = BigDecimal.valueOf(validQuoteUsdValue)
    if (tokenVault <= BigDecimal.ZERO || quoteVault <= BigDecimal.ZERO) { onDiagnostic("POOL_RESERVES_EMPTY"); return null }

    val supply = BigDecimal(rawSupply).divide(BigDecimal.TEN.pow(decimals), MathContext.DECIMAL128)
    val priceUsd = quoteVault.multiply(quoteUsd).divide(tokenVault, MathContext.DECIMAL128)
    val marketCap = priceUsd.multiply(supply, MathContext.DECIMAL128)
    val liquidity = tokenVault.multiply(priceUsd).add(quoteVault.multiply(quoteUsd))
    if (priceUsd <= BigDecimal.ZERO || marketCap <= BigDecimal.ZERO || liquidity <= BigDecimal.ZERO) {
      onDiagnostic("MARKET_METRICS_NON_POSITIVE")
      return null
    }

    return QuickNodeMarketData(
      mint = mint, symbol = "", tokenName = null, imageUrl = null,
      pool = "PumpSwap", poolAddress = poolState.address,
      baseMint = poolState.baseMint, quoteMint = poolState.quoteMint,
      lpMint = poolState.lpMint, poolLpSupplyRaw = poolState.lpSupplyRaw,
      creator = poolState.creator,
      baseReserve = if (tokenIsBase) tokenVault else quoteVault,
      quoteReserve = if (tokenIsBase) quoteVault else tokenVault,
      priceUsd = priceUsd.toDouble(), marketCapUsd = marketCap.toDouble(),
      liquidityUsd = liquidity.toDouble(), totalSupply = supply, decimals = decimals,
      baseVault = poolState.baseVault, quoteVault = poolState.quoteVault,
      tokenProgramId = mintState.optString("owner")
    )
  }

  suspend fun decodePool(address: String, suppliedAccount: JSONObject? = null): PoolState? {
    val account = suppliedAccount ?: rpc.getAccountInfoBase64(address) ?: return null
    if (account.optString("owner") != PUMPSWAP_PROGRAM_ID) return null
    val bytes = accountData(account) ?: return null
    if (bytes.size < POOL_ACCOUNT_SIZE) return null
    val discriminator = anchorDiscriminator("account:Pool")
    if (!bytes.copyOfRange(0, 8).contentEquals(discriminator)) return null

    // Anchor Pool layout: bump, index, creator, baseMint, quoteMint, lpMint,
    // poolBaseTokenAccount, poolQuoteTokenAccount, lpSupply, coinCreator.
    val index = unsignedLittleEndian(bytes.copyOfRange(9, 11)).toInt()
    if (index != 0) return null
    var offset = 8 + 1 + 2
    val poolCreator = key(bytes, offset); offset += 32
    val baseMint = key(bytes, offset); offset += 32
    val quoteMint = key(bytes, offset); offset += 32
    val lpMint = key(bytes, offset); offset += 32
    val baseVault = key(bytes, offset); offset += 32
    val quoteVault = key(bytes, offset); offset += 32
    val lpSupplyRaw = unsignedLittleEndian(bytes.copyOfRange(offset, offset + 8)); offset += 8
    val coinCreator = key(bytes, offset)
    // Current PumpSwap layout appends mayhem/cashback flags, then i128 virtual_quote_reserves.
    // Older 243-byte pool accounts have no appended field and correctly default to zero.
    val virtualQuoteReservesRaw = if (bytes.size >= 261) {
      BigInteger(bytes.copyOfRange(245, 261).reversedArray())
    } else BigInteger.ZERO
    if (listOf(poolCreator, baseMint, quoteMint, lpMint, baseVault, quoteVault, coinCreator).any { it.isBlank() }) return null
    val expectedPda = derivePda(
      listOf(
        "pool".toByteArray(Charsets.UTF_8),
        byteArrayOf(0, 0),
        decodeBase58(poolCreator) ?: return null,
        decodeBase58(baseMint) ?: return null,
        decodeBase58(quoteMint) ?: return null
      ),
      PUMPSWAP_PROGRAM_ID
    ) ?: return null
    if (expectedPda != address) return null
    return PoolState(address, poolCreator, coinCreator, index, baseMint, quoteMint, lpMint, lpSupplyRaw, baseVault, quoteVault, virtualQuoteReservesRaw)
  }

  suspend fun tokenAccountAmount(address: String, expectedMint: String, decimals: Int, suppliedAccount: JSONObject? = null, expectedAuthority: String? = null): BigDecimal? {
    if (decimals !in 0..18) return null
    val account = suppliedAccount ?: rpc.getAccountInfoBase64(address) ?: return null
    if (account.optString("owner") != TOKEN_PROGRAM_ID &&
      account.optString("owner") != TOKEN_2022_PROGRAM_ID) return null
    val bytes = accountData(account) ?: return null
    if (bytes.size < 165) return null
    val mint = encodeBase58(bytes.copyOfRange(0, 32))
    if (mint != expectedMint) return null
    if (expectedAuthority != null && encodeBase58(bytes.copyOfRange(32, 64)) != expectedAuthority) return null
    val raw = unsignedLittleEndian(bytes.copyOfRange(64, 72))
    return BigDecimal(raw).divide(BigDecimal.TEN.pow(decimals), MathContext.DECIMAL128)
  }

  private suspend fun readVerifiedPythUsd(feedIdHex: String): Double? {
    val cacheNow = System.currentTimeMillis()
    pythPriceCache[feedIdHex]?.let { cached ->
      val nowSeconds = cacheNow / 1_000L
      if (cacheNow - cached.cachedAtMs in 0..15_000L &&
        cached.publishTime <= nowSeconds && nowSeconds - cached.publishTime <= 120L) {
        return cached.price
      }
    }
    val feedId = runCatching {
      require(feedIdHex.length == 64)
      ByteArray(32) { index -> feedIdHex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }.getOrNull() ?: return null
    val feedAddress = derivePda(
      listOf(byteArrayOf(0, 0), feedId),
      PYTH_PUSH_ORACLE_PROGRAM_ID
    ) ?: return null
    val account = rpc.getAccountInfoBase64(feedAddress) ?: return null
    if (account.optString("owner") != PYTH_RECEIVER_PROGRAM_ID) return null
    val bytes = accountData(account) ?: return null
    val discriminator = byteArrayOf(34, 241.toByte(), 35, 99, 157.toByte(), 126, 244.toByte(), 205.toByte())
    if (bytes.size < 125 || !bytes.copyOfRange(0, 8).contentEquals(discriminator)) return null
    // VerificationLevel::Full is enum variant 1. Partial updates are never used.
    if (bytes[40].toInt() != 1) return null
    if (!bytes.copyOfRange(41, 73).contentEquals(feedId)) return null

    val price = BigInteger(bytes.copyOfRange(73, 81).reversedArray())
    val confidence = BigInteger(1, bytes.copyOfRange(81, 89).reversedArray())
    val exponentBytes = bytes.copyOfRange(89, 93)
    val exponent = (exponentBytes[0].toInt() and 0xff) or
      ((exponentBytes[1].toInt() and 0xff) shl 8) or
      ((exponentBytes[2].toInt() and 0xff) shl 16) or
      (exponentBytes[3].toInt() shl 24)
    val publishTime = BigInteger(bytes.copyOfRange(93, 101).reversedArray()).toLong()
    if (price <= BigInteger.ZERO || exponent !in -18..18) return null
    val now = System.currentTimeMillis() / 1_000L
    if (publishTime > now || now - publishTime > 120L) return null
    if (confidence.multiply(BigInteger.valueOf(10_000L)) >
      price.multiply(BigInteger.valueOf(50L))) return null

    val value = BigDecimal(price).scaleByPowerOfTen(exponent).toDouble()
    if (!value.isFinite() || value <= 0.0) return null
    pythPriceCache[feedIdHex] = CachedPythPrice(value, publishTime, System.currentTimeMillis())
    return value
  }

  private suspend fun deriveCanonicalPumpSwapPools(mint: String): List<String> {
    val mintBytes = decodeBase58(mint) ?: return emptyList()
    val wsolBytes = decodeBase58(WSOL_MINT) ?: return emptyList()
    val pumpFunProgram = "6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P"
    val poolAuthority = derivePda(
      listOf("pool-authority".toByteArray(Charsets.UTF_8), mintBytes),
      pumpFunProgram
    ) ?: return emptyList()
    val authorityBytes = decodeBase58(poolAuthority) ?: return emptyList()
    val seedPrefix = listOf("pool".toByteArray(Charsets.UTF_8), byteArrayOf(0, 0), authorityBytes)
    val baseFirst = derivePda(seedPrefix + listOf(mintBytes, wsolBytes), PUMPSWAP_PROGRAM_ID)
    val quoteFirst = derivePda(seedPrefix + listOf(wsolBytes, mintBytes), PUMPSWAP_PROGRAM_ID)
    return listOfNotNull(baseFirst, quoteFirst).distinct()
  }

  private fun derivePda(seeds: List<ByteArray>, programId: String): String? {
    val program = decodeBase58(programId) ?: return null
    for (bump in 255 downTo 0) {
      val input = seeds.fold(ByteArray(0)) { acc, seed -> acc + seed } +
        byteArrayOf(bump.toByte()) + program + "ProgramDerivedAddress".toByteArray(Charsets.UTF_8)
      val digest = MessageDigest.getInstance("SHA-256").digest(input)
      if (!isEd25519Point(digest)) return encodeBase58(digest)
    }
    return null
  }

  private fun isEd25519Point(compressed: ByteArray): Boolean {
    if (compressed.size != 32) return false
    val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    val encodedY = compressed.copyOf()
    encodedY[31] = (encodedY[31].toInt() and 0x7f).toByte()
    val y = BigInteger(1, encodedY.reversedArray())
    if (y >= p) return false
    val y2 = y.multiply(y).mod(p)
    val numerator = y2.subtract(BigInteger.ONE).mod(p)
    val d = BigInteger.valueOf(-121665L).mod(p)
      .multiply(BigInteger.valueOf(121666L).modInverse(p)).mod(p)
    val denominator = d.multiply(y2).add(BigInteger.ONE).mod(p)
    if (denominator == BigInteger.ZERO) return false
    val x2 = numerator.multiply(denominator.modInverse(p)).mod(p)
    return x2 == BigInteger.ZERO || x2.modPow(p.subtract(BigInteger.ONE).shiftRight(1), p) == BigInteger.ONE
  }

  private fun decodeBase58(value: String): ByteArray? {
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    var number = BigInteger.ZERO
    val radix = BigInteger.valueOf(58)
    for (char in value) {
      val digit = alphabet.indexOf(char)
      if (digit < 0) return null
      number = number.multiply(radix).add(BigInteger.valueOf(digit.toLong()))
    }
    val raw = number.toByteArray()
    val encoded = if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    val zeros = value.takeWhile { it == '1' }.length
    return ByteArray(zeros) + if (number == BigInteger.ZERO) ByteArray(0) else encoded
  }

  private fun pumpSwapPoolCandidates(tx: JSONObject, keys: List<String>): List<String> {
    val result = tx.optJSONObject("result") ?: tx
    val message = result.optJSONObject("transaction")?.optJSONObject("message") ?: return emptyList()
    val meta = result.optJSONObject("meta")
    val instructions = mutableListOf<JSONObject>()
    val topLevel = message.optJSONArray("instructions") ?: JSONArray()
    for (i in 0 until topLevel.length()) topLevel.optJSONObject(i)?.let(instructions::add)
    val innerGroups = meta?.optJSONArray("innerInstructions") ?: JSONArray()
    for (i in 0 until innerGroups.length()) {
      val group = innerGroups.optJSONObject(i) ?: continue
      val inner = group.optJSONArray("instructions") ?: continue
      for (j in 0 until inner.length()) inner.optJSONObject(j)?.let(instructions::add)
    }

    return instructions.mapNotNull { instruction ->
      // Compiled instructions use numeric account indexes; resolve against static and loaded keys.
      val programId = instruction.optString("programId").takeIf { it.isNotBlank() }
        ?: keys.getOrNull(instruction.optInt("programIdIndex", -1))
      if (programId != PUMPSWAP_PROGRAM_ID) return@mapNotNull null
      val data = decodeBase58(instruction.optString("data")) ?: return@mapNotNull null
      if (data.size < 8 || !data.copyOfRange(0, 8).contentEquals(CREATE_POOL_DISCRIMINATOR)) return@mapNotNull null
      val accounts = instruction.optJSONArray("accounts") ?: return@mapNotNull null
      val first = accounts.opt(0)
      when (first) {
        is Number -> keys.getOrNull(first.toInt())
        is JSONObject -> first.optString("pubkey").takeIf { it.isNotBlank() }
        else -> first?.toString()?.takeIf { it.isNotBlank() }
      }
    }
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
