package com.aistudio.solbot.engine

import com.aistudio.solbot.model.AnalystSecurityData
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

data class QuickNodeAccountBytes(
    val owner: String,
    val bytes: ByteArray
)

data class QuickNodeTokenAmountValue(
    val amount: BigInteger,
    val decimals: Int,
    val uiAmount: Double
)

data class QuickNodeLargestAccount(
    val address: String,
    val amount: BigInteger
)

data class QuickNodeSignatureStatus(
    val confirmationStatus: String?,
    val err: Any?
)

data class QuickNodeTestResult(
    val ok: Boolean,
    val error: String? = null
)

data class QuickNodeMarketData(
    val mint: String,
    val poolAddress: String,
    val poolType: String,
    val poolLabel: String,
    val priceUsd: Double,
    val solPriceUsd: Double,
    val liquidityUsd: Double,
    val marketCapUsd: Double,
    val baseReserve: Double,
    val quoteReserve: Double,
    val rawSupply: BigInteger,
    val decimals: Int,
    val mintDisabled: Boolean?,
    val freezeDisabled: Boolean?,
    val lpMint: String?,
    val transferFeeBps: Int,
    val transferFeeAuthorityActive: Boolean,
    val permanentDelegateActive: Boolean,
    val transferHookActive: Boolean,
    val tokenName: String?,
    val tokenSymbol: String?,
    val fetchedAtMs: Long,
    val tokenVaultAddress: String? = null,
    val prefetchedLargest: List<QuickNodeLargestAccount>? = null
)

data class QuickNodeMarketResult(
    val data: QuickNodeMarketData? = null,
    val diagnosticCode: String? = null
)

class QuickNodeRpcClient(
    endpoint: String,
    token: String
) {
    private val cleanEndpoint = endpoint.trim().removeSuffix("/")
    private val cleanToken = token.trim()

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun buildRpcUrls(): List<Pair<String, Boolean>> {
        if (cleanEndpoint.isBlank()) return emptyList()
        val parsed = runCatching { URI(cleanEndpoint) }.getOrNull()
        val path = parsed?.path?.trim('/') ?: ""
        val hasPathToken = path.isNotEmpty()
        return buildList {
            if (cleanToken.isNotBlank() && !hasPathToken) {
                add("$cleanEndpoint/$cleanToken" to false)
                add(cleanEndpoint to true)
            } else {
                add(cleanEndpoint to false)
                if (cleanToken.isNotBlank()) {
                    add(cleanEndpoint to true)
                }
            }
        }
    }

    fun isConfigured(): Boolean = cleanEndpoint.startsWith("https://") && (cleanToken.isNotBlank() || runCatching {
        URI(cleanEndpoint).path.trim('/').isNotEmpty()
    }.getOrDefault(false))

    fun rpc(method: String, params: JSONArray): JSONObject {
        val urls = buildRpcUrls()
        if (urls.isEmpty()) throw IllegalStateException("QuickNode endpoint missing")
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()

        var lastError: Exception? = null
        for ((index, candidate) in urls.withIndex()) {
            val (url, sendTokenHeader) = candidate
            val reqBuilder = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
            if (sendTokenHeader && cleanToken.isNotBlank()) {
                reqBuilder.header("x-token", cleanToken)
            }
            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if ((resp.code == 401 || resp.code == 403) && index < urls.lastIndex) {
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("QuickNode HTTP ${resp.code}: ${bodyStr.take(180)}")
                    }
                    val parsed = JSONObject(bodyStr)
                    if (parsed.has("error") && !parsed.isNull("error")) {
                        val err = parsed.optJSONObject("error")
                        val msg = err?.optString("message")?.ifBlank { null } ?: "QuickNode RPC error"
                        throw IllegalStateException(msg)
                    }
                    return parsed
                }
            } catch (e: Exception) {
                lastError = e
                if (index == urls.lastIndex) break
            }
        }
        throw (lastError ?: IllegalStateException("QuickNode RPC request failed"))
    }

    fun testConnection(): QuickNodeTestResult {
        if (!isConfigured()) {
            return QuickNodeTestResult(false, "QuickNode endpoint & auth token must be configured")
        }
        return try {
            val res = rpc("getSlot", JSONArray())
            val slot = res.optLong("result", -1L)
            if (slot > 0L) QuickNodeTestResult(true) else QuickNodeTestResult(false, "Invalid QuickNode slot response")
        } catch (e: Exception) {
            QuickNodeTestResult(false, e.message ?: "QuickNode connection failed")
        }
    }

    fun getMultipleAccounts(addresses: List<String>): List<QuickNodeAccountBytes?> {
        if (addresses.isEmpty()) return emptyList()
        val params = JSONArray()
            .put(JSONArray(addresses))
            .put(JSONObject().put("encoding", "base64").put("commitment", "confirmed"))
        val res = rpc("getMultipleAccounts", params)
        val values = res.optJSONObject("result")?.optJSONArray("value") ?: return List(addresses.size) { null }
        val out = MutableList<QuickNodeAccountBytes?>(addresses.size) { null }
        for (i in 0 until minOf(addresses.size, values.length())) {
            val item = values.optJSONObject(i) ?: continue
            val owner = item.optString("owner")
            val dataArr = item.optJSONArray("data") ?: continue
            val b64 = dataArr.optString(0)
            if (b64.isBlank()) continue
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
            out[i] = QuickNodeAccountBytes(owner, bytes)
        }
        return out
    }

    fun getAccountInfoBase64(address: String): QuickNodeAccountBytes? =
        getMultipleAccounts(listOf(address)).firstOrNull()

    fun getAccountInfo(address: String): JSONObject? {
        val params = JSONArray()
            .put(address)
            .put(JSONObject().put("encoding", "jsonParsed").put("commitment", "confirmed"))
        val res = rpc("getAccountInfo", params)
        return res.optJSONObject("result")?.optJSONObject("value")
    }

    fun getSignatureStatus(signature: String): QuickNodeSignatureStatus? {
        val params = JSONArray()
            .put(JSONArray().put(signature))
            .put(JSONObject().put("searchTransactionHistory", true))
        val res = rpc("getSignatureStatuses", params)
        val arr = res.optJSONObject("result")?.optJSONArray("value") ?: return null
        val item = arr.optJSONObject(0) ?: return null
        val conf = if (item.isNull("confirmationStatus")) null else item.optString("confirmationStatus").ifBlank { null }
        val err = if (item.isNull("err")) null else item.opt("err")
        return QuickNodeSignatureStatus(conf, err)
    }

    fun getTokenSupply(mint: String): QuickNodeTokenAmountValue? {
        val params = JSONArray()
            .put(mint)
            .put(JSONObject().put("commitment", "confirmed"))
        val res = rpc("getTokenSupply", params)
        val v = res.optJSONObject("result")?.optJSONObject("value") ?: return null
        val raw = v.optString("amount").toBigIntegerOrNull() ?: return null
        val decimals = v.optInt("decimals", 6)
        val ui = v.optDouble("uiAmount").takeIf { it.isFinite() }
            ?: (raw.toDouble() / 10.0.pow(decimals.toDouble()))
        return QuickNodeTokenAmountValue(raw, decimals, ui)
    }

    fun getTokenLargestAccounts(mint: String): List<QuickNodeLargestAccount> {
        val params = JSONArray()
            .put(mint)
            .put(JSONObject().put("commitment", "confirmed"))
        val res = rpc("getTokenLargestAccounts", params)
        val arr = res.optJSONObject("result")?.optJSONArray("value") ?: return emptyList()
        val out = mutableListOf<QuickNodeLargestAccount>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val addr = item.optString("address")
            val amount = item.optString("amount").toBigIntegerOrNull() ?: continue
            if (addr.isNotBlank()) out.add(QuickNodeLargestAccount(addr, amount))
        }
        return out
    }

    fun getTokenProgramAccounts(mint: String, limit: Int = 60): List<Pair<String, Double>> {
        val filterObj = JSONObject().put(
            "memcmp",
            JSONObject().put("offset", 0).put("bytes", mint)
        )
        val cfg = JSONObject()
            .put("encoding", "jsonParsed")
            .put("commitment", "confirmed")
            .put("filters", JSONArray().put(filterObj))
        val params = JSONArray().put(TOKEN_PROGRAM_ID).put(cfg)
        val res = rpc("getProgramAccounts", params)
        val arr = res.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<Pair<String, Double>>()
        for (i in 0 until minOf(arr.length(), limit)) {
            val row = arr.optJSONObject(i) ?: continue
            val parsed = row.optJSONObject("account")
                ?.optJSONObject("data")
                ?.optJSONObject("parsed")
                ?.optJSONObject("info") ?: continue
            val owner = parsed.optString("owner")
            val amtObj = parsed.optJSONObject("tokenAmount") ?: continue
            val ui = amtObj.optDouble("uiAmount")
            val amount = if (ui.isFinite()) ui else {
                val raw = amtObj.optString("amount").toDoubleOrNull() ?: 0.0
                val dec = amtObj.optInt("decimals", 6)
                raw / 10.0.pow(dec.toDouble())
            }
            if (owner.isNotBlank() && amount.isFinite() && amount > 0.0) {
                out.add(owner to amount)
            }
        }
        return out
    }

    fun getPumpSwapPoolAccountsByBaseMint(mint: String): List<String> {
        // PumpSwap Pool layout: baseMint at offset 43 across 211/243/244/300/301-byte versions
        val filters = JSONArray()
            .put(JSONObject().put("memcmp", JSONObject().put("offset", 43).put("bytes", mint)))
        val cfg = JSONObject()
            .put("encoding", "base64")
            .put("commitment", "confirmed")
            .put("dataSlice", JSONObject().put("offset", 0).put("length", 0))
            .put("filters", filters)
        val params = JSONArray().put(PUMPSWAP_PROGRAM_ID).put(cfg)
        val res = rpc("getProgramAccounts", params)
        val arr = res.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val pubkey = arr.optJSONObject(i)?.optString("pubkey").orEmpty()
            if (SolanaCrypto.isValidAddress(pubkey)) out.add(pubkey)
        }
        return out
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

    companion object {
        const val TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
        const val TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
        const val ASSOCIATED_TOKEN_PROGRAM_ID = "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL"
        const val PUMPSWAP_PROGRAM_ID = "pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA"
        const val RAYDIUM_V4_PROGRAM_ID = "675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8"
        const val RAYDIUM_AUTHORITY_V4 = "5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1"
        const val WSOL_MINT = "So11111111111111111111111111111111111111112"
        const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
    }
}

private data class ParsedMintLayout(
    val supply: BigInteger,
    val decimals: Int,
    val mintDisabled: Boolean,
    val freezeDisabled: Boolean,
    val transferFeeBps: Int = 0,
    val transferFeeAuthorityActive: Boolean = false,
    val permanentDelegateActive: Boolean = false,
    val transferHookActive: Boolean = false,
    val tokenName: String? = null,
    val tokenSymbol: String? = null
)

private data class DecodedPoolLayout(
    val address: String,
    val poolType: String,
    val poolLabel: String,
    val baseMint: String,
    val quoteMint: String,
    val baseVault: String,
    val quoteVault: String,
    val lpMint: String?
)

class QuickNodeMarketEngine(
    private val rpc: QuickNodeRpcClient
) {
    private var cachedSolUsd: Double = 144.78
    private var cachedSolUpdatedAtMs: Long = 0L

    private fun readU32LE(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 4 > bytes.size) return 0L
        return ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    private fun readU16LE(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > bytes.size) return 0
        return ByteBuffer.wrap(bytes, offset, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    }

    private fun readU64LE(bytes: ByteArray, offset: Int): BigInteger {
        if (offset < 0 || offset + 8 > bytes.size) return BigInteger.ZERO
        var acc = BigInteger.ZERO
        for (i in 7 downTo 0) {
            acc = acc.shiftLeft(8).or(BigInteger.valueOf((bytes[offset + i].toInt() and 0xFF).toLong()))
        }
        return acc
    }

    private fun readI64LE(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 8 > bytes.size) return 0L
        return ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private fun readI32LE(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 4 > bytes.size) return 0
        return ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readPubkey(bytes: ByteArray, offset: Int): String? {
        if (offset < 0 || offset + 32 > bytes.size) return null
        return Base58.encode(bytes.copyOfRange(offset, offset + 32))
    }

    private fun isNonZero32(bytes: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 32 > bytes.size) return false
        for (i in 0 until 32) {
            if (bytes[offset + i].toInt() != 0) return true
        }
        return false
    }

    private fun parseMint(account: QuickNodeAccountBytes?): ParsedMintLayout? {
        val bytes = account?.bytes ?: return null
        if (bytes.size < 82) return null
        val mintAuthOpt = readU32LE(bytes, 0)
        val supply = readU64LE(bytes, 36)
        val decimals = bytes[44].toInt() and 0xFF
        val freezeAuthOpt = readU32LE(bytes, 46)

        var transferFeeBps = 0
        var transferFeeAuthActive = false
        var permanentDelegateActive = false
        var transferHookActive = false
        var tokenName: String? = null
        var tokenSymbol: String? = null

        // Token-2022 TLV extensions start at offset 166 when accountType == 1 at offset 165
        if (account.owner == QuickNodeRpcClient.TOKEN_2022_PROGRAM_ID && bytes.size > 166 && (bytes[165].toInt() and 0xFF) == 1) {
            var cursor = 166
            while (cursor + 4 <= bytes.size) {
                val extType = readU16LE(bytes, cursor)
                val extLen = readU16LE(bytes, cursor + 2)
                cursor += 4
                if (extType == 0 || extLen <= 0 || cursor + extLen > bytes.size) break
                when (extType) {
                    1 -> {
                        // TransferFeeConfig
                        if (extLen >= 108) {
                            transferFeeAuthActive = isNonZero32(bytes, cursor) || isNonZero32(bytes, cursor + 32)
                            val olderBps = readU16LE(bytes, cursor + 80)
                            val newerBps = readU16LE(bytes, cursor + 98)
                            transferFeeBps = max(olderBps, newerBps)
                        }
                    }
                    12 -> {
                        // PermanentDelegate
                        if (extLen >= 32 && isNonZero32(bytes, cursor)) {
                            permanentDelegateActive = true
                        }
                    }
                    14, 15 -> {
                        // TransferHook
                        if (extLen >= 64 && isNonZero32(bytes, cursor + 32)) {
                            transferHookActive = true
                        }
                    }
                    19 -> {
                        // On-chain TokenMetadata: 64 bytes keys + 4-byte name len + name + 4-byte symbol len + symbol
                        if (extLen > 72) {
                            var p = cursor + 64
                            if (p + 4 <= cursor + extLen) {
                                val nameLen = readU32LE(bytes, p).toInt()
                                p += 4
                                if (nameLen in 1..64 && p + nameLen <= cursor + extLen) {
                                    tokenName = String(bytes, p, nameLen, Charsets.UTF_8).trim().ifBlank { null }
                                    p += nameLen
                                    if (p + 4 <= cursor + extLen) {
                                        val symLen = readU32LE(bytes, p).toInt()
                                        p += 4
                                        if (symLen in 1..32 && p + symLen <= cursor + extLen) {
                                            tokenSymbol = String(bytes, p, symLen, Charsets.UTF_8).trim().ifBlank { null }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                cursor += extLen
            }
        }

        return ParsedMintLayout(
            supply = supply,
            decimals = decimals,
            mintDisabled = mintAuthOpt == 0L,
            freezeDisabled = freezeAuthOpt == 0L,
            transferFeeBps = transferFeeBps,
            transferFeeAuthorityActive = transferFeeAuthActive,
            permanentDelegateActive = permanentDelegateActive,
            transferHookActive = transferHookActive,
            tokenName = tokenName,
            tokenSymbol = tokenSymbol
        )
    }

    private fun parseTokenAccountAmount(bytes: ByteArray?): BigInteger? {
        if (bytes == null || bytes.size < 72) return null
        return readU64LE(bytes, 64)
    }

    private fun parseTokenAccountOwner(bytes: ByteArray?): String? {
        if (bytes == null || bytes.size < 64) return null
        return readPubkey(bytes, 32)
    }

    private fun parsePumpSwapPool(address: String, account: QuickNodeAccountBytes?): DecodedPoolLayout? {
        val bytes = account?.bytes ?: return null
        if (account.owner != QuickNodeRpcClient.PUMPSWAP_PROGRAM_ID || bytes.size < 203) return null
        val baseMint = readPubkey(bytes, 43) ?: return null
        val quoteMint = readPubkey(bytes, 75) ?: return null
        val lpMint = readPubkey(bytes, 107)
        val baseVault = readPubkey(bytes, 139) ?: return null
        val quoteVault = readPubkey(bytes, 171) ?: return null
        return DecodedPoolLayout(
            address = address,
            poolType = "PumpSwap",
            poolLabel = "pumpswap",
            baseMint = baseMint,
            quoteMint = quoteMint,
            baseVault = baseVault,
            quoteVault = quoteVault,
            lpMint = lpMint
        )
    }

    private fun parseRaydiumV4Pool(address: String, account: QuickNodeAccountBytes?): DecodedPoolLayout? {
        val bytes = account?.bytes ?: return null
        if (account.owner != QuickNodeRpcClient.RAYDIUM_V4_PROGRAM_ID || bytes.size < 752) return null
        val baseVault = readPubkey(bytes, 336) ?: return null
        val quoteVault = readPubkey(bytes, 368) ?: return null
        val baseMint = readPubkey(bytes, 400) ?: return null
        val quoteMint = readPubkey(bytes, 432) ?: return null
        val lpMint = readPubkey(bytes, 464)
        return DecodedPoolLayout(
            address = address,
            poolType = "Raydium V4",
            poolLabel = "raydium",
            baseMint = baseMint,
            quoteMint = quoteMint,
            baseVault = baseVault,
            quoteVault = quoteVault,
            lpMint = lpMint
        )
    }

    fun getSolPriceUsd(): Double {
        val now = System.currentTimeMillis()
        if (cachedSolUsd > 0.0 && now - cachedSolUpdatedAtMs < 15_000L) {
            return cachedSolUsd
        }
        val pythSolFeed = "7UVimffxr9ow1uXYxsr4LHAcV58mLzhmwaeKvJ1pjLiE"
        val account = runCatching { rpc.getAccountInfoBase64(pythSolFeed) }.getOrNull()
        val bytes = account?.bytes
        if (bytes != null && bytes.size >= 98) {
            // Pyth PriceUpdateV2 anchor account: price_message starts at offset 42
            // price: i64 at 73, conf: u64 at 81, exponent: i32 at 89
            val rawPrice = readI64LE(bytes, 73)
            val exponent = readI32LE(bytes, 89)
            if (rawPrice > 0L && exponent in -12..0) {
                val price = rawPrice.toDouble() * 10.0.pow(exponent.toDouble())
                if (price.isFinite() && price in 5.0..10_000.0) {
                    cachedSolUsd = price
                    cachedSolUpdatedAtMs = now
                }
            }
        }
        return cachedSolUsd
    }

    fun deriveCanonicalPumpSwapPoolAddresses(mint: String): List<String> {
        val mintBytes = Base58.decode(mint) ?: return emptyList()
        val wsolBytes = Base58.decode(QuickNodeRpcClient.WSOL_MINT) ?: return emptyList()
        val pumpProgramBytes = Base58.decode("6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P") ?: return emptyList()
        val poolAuthority = SolanaCrypto.derivePda(
            listOf("pool-authority".toByteArray(Charsets.UTF_8), mintBytes),
            "6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P"
        )?.let { Base58.decode(it) }

        val out = mutableListOf<String>()
        val idxZero = ByteArray(2)
        if (poolAuthority != null) {
            SolanaCrypto.derivePda(
                listOf("pool".toByteArray(Charsets.UTF_8), idxZero, poolAuthority, mintBytes, wsolBytes),
                QuickNodeRpcClient.PUMPSWAP_PROGRAM_ID
            )?.let { out.add(it) }
        }
        // Fallback index 0 using direct creator if needed is resolved by pool scan;
        // keep canonical pool-authority PDA + mint ATA-style PDA candidates deterministic
        if (out.isEmpty()) {
            SolanaCrypto.derivePda(
                listOf("pool".toByteArray(Charsets.UTF_8), idxZero, pumpProgramBytes, mintBytes, wsolBytes),
                QuickNodeRpcClient.PUMPSWAP_PROGRAM_ID
            )?.let { out.add(it) }
        }
        return out.distinct()
    }

    fun resolveMarketData(
        mint: String,
        poolAddressHint: String? = null,
        migrationSignature: String? = null
    ): QuickNodeMarketResult {
        if (!rpc.isConfigured()) {
            return QuickNodeMarketResult(diagnosticCode = "QUICKNODE_UNCONFIGURED")
        }

        var migrationTxReadFailed = false
        var poolScanReadFailed = false
        val candidates = linkedSetOf<String>()
        if (!poolAddressHint.isNullOrBlank() && SolanaCrypto.isValidAddress(poolAddressHint)) {
            candidates.add(poolAddressHint.trim())
        }
        candidates.addAll(deriveCanonicalPumpSwapPoolAddresses(mint))

        if (!migrationSignature.isNullOrBlank()) {
            val txAttempt = runCatching { rpc.getTransaction(migrationSignature.trim()) }
            if (txAttempt.isFailure) migrationTxReadFailed = true
            val tx = txAttempt.getOrNull()
            val txResult = tx?.optJSONObject("result")
            val keys = txResult?.optJSONObject("transaction")
                ?.optJSONObject("message")
                ?.optJSONArray("accountKeys")
            val accountKeys = mutableListOf<String>()
            if (keys != null) {
                for (i in 0 until keys.length()) {
                    val item = keys.opt(i)
                    val pk = when (item) {
                        is String -> item
                        is JSONObject -> item.optString("pubkey")
                        else -> ""
                    }
                    accountKeys.add(pk)
                }
            }

            fun addPumpSwapInstructionAccounts(instruction: JSONObject) {
                val programId = instruction.optString("programId").ifBlank {
                    val programIndex = instruction.optInt("programIdIndex", -1)
                    accountKeys.getOrNull(programIndex).orEmpty()
                }
                if (programId != QuickNodeRpcClient.PUMPSWAP_PROGRAM_ID) return
                val accounts = instruction.optJSONArray("accounts") ?: return
                for (i in 0 until accounts.length()) {
                    val account = accounts.opt(i)
                    val address = when (account) {
                        is String -> account
                        is JSONObject -> account.optString("pubkey")
                        is Number -> accountKeys.getOrNull(account.toInt()).orEmpty()
                        else -> ""
                    }
                    if (SolanaCrypto.isValidAddress(address) &&
                        address != mint && address != QuickNodeRpcClient.WSOL_MINT
                    ) {
                        // Prefer accounts explicitly referenced by PumpSwap instructions.
                        candidates.add(address)
                    }
                }
            }

            // Pool accounts are often nested in Pump.fun migration CPIs. Inspect both
            // top-level and inner PumpSwap instructions before generic transaction keys.
            val messageInstructions = txResult?.optJSONObject("transaction")
                ?.optJSONObject("message")
                ?.optJSONArray("instructions")
            if (messageInstructions != null) {
                for (i in 0 until messageInstructions.length()) {
                    messageInstructions.optJSONObject(i)?.let(::addPumpSwapInstructionAccounts)
                }
            }
            val innerGroups = txResult?.optJSONObject("meta")?.optJSONArray("innerInstructions")
            if (innerGroups != null) {
                for (i in 0 until innerGroups.length()) {
                    val instructions = innerGroups.optJSONObject(i)?.optJSONArray("instructions") ?: continue
                    for (j in 0 until instructions.length()) {
                        instructions.optJSONObject(j)?.let(::addPumpSwapInstructionAccounts)
                    }
                }
            }

            // Keep all remaining transaction keys as secondary candidates. A fixed
            // first-18 slice can silently omit the pool in complex migration transactions.
            for (pk in accountKeys) {
                if (SolanaCrypto.isValidAddress(pk) &&
                    pk != mint && pk != QuickNodeRpcClient.WSOL_MINT
                ) {
                    candidates.add(pk)
                }
            }
            val loaded = txResult?.optJSONObject("meta")?.optJSONObject("loadedAddresses")
            for (group in listOf("writable", "readonly")) {
                val arr = loaded?.optJSONArray(group) ?: continue
                for (i in 0 until arr.length()) {
                    val pk = arr.optString(i)
                    if (SolanaCrypto.isValidAddress(pk) && pk != mint && pk != QuickNodeRpcClient.WSOL_MINT) {
                        candidates.add(pk)
                    }
                }
            }
            val postBalances = txResult?.optJSONObject("meta")?.optJSONArray("postTokenBalances")
            if (postBalances != null) {
                for (i in 0 until postBalances.length()) {
                    val item = postBalances.optJSONObject(i) ?: continue
                    val owner = item.optString("owner")
                    if (SolanaCrypto.isValidAddress(owner) && owner != mint) {
                        candidates.add(owner)
                    }
                }
            }
        }

        val initialCandidates = candidates.take(99)
        val batch = runCatching { rpc.getMultipleAccounts(listOf(mint) + initialCandidates) }.getOrNull()
            ?: return QuickNodeMarketResult(diagnosticCode = "RPC_ERROR")
        val mintLayout = parseMint(batch.firstOrNull())
            ?: return QuickNodeMarketResult(diagnosticCode = "MINT_ACCOUNT_UNAVAILABLE")

        var decodedPool: DecodedPoolLayout? = null
        for (i in initialCandidates.indices) {
            val acc = batch.getOrNull(i + 1) ?: continue
            val addr = initialCandidates[i]
            val parsed = parsePumpSwapPool(addr, acc) ?: parseRaydiumV4Pool(addr, acc)
            if (parsed != null && (parsed.baseMint == mint || parsed.quoteMint == mint)) {
                decodedPool = parsed
                break
            }
        }

        // Fallback 1: Vault-owner discovery via getTokenLargestAccounts (works on all QuickNode tiers)
        var prefetchedLargest: List<QuickNodeLargestAccount>? = null
        if (decodedPool == null) {
            val largest = runCatching { rpc.getTokenLargestAccounts(mint) }.getOrNull().orEmpty()
            if (largest.isNotEmpty()) {
                prefetchedLargest = largest
                val topTokenAddrs = largest.take(6).map { it.address }
                val vaultInfos = runCatching { rpc.getMultipleAccounts(topTokenAddrs) }.getOrNull().orEmpty()
                val ownerCandidates = vaultInfos.mapNotNull { parseTokenAccountOwner(it?.bytes) }
                    .filter { SolanaCrypto.isValidAddress(it) && it !in candidates }
                    .distinct()
                if (ownerCandidates.isNotEmpty()) {
                    val ownerAccounts = runCatching { rpc.getMultipleAccounts(ownerCandidates) }.getOrNull().orEmpty()
                    for (i in ownerCandidates.indices) {
                        val acc = ownerAccounts.getOrNull(i) ?: continue
                        val parsed = parsePumpSwapPool(ownerCandidates[i], acc) ?: parseRaydiumV4Pool(ownerCandidates[i], acc)
                        if (parsed != null && (parsed.baseMint == mint || parsed.quoteMint == mint)) {
                            decodedPool = parsed
                            break
                        }
                    }
                }
            }
        }

        // Fallback 2: Program scan by baseMint (memcmp at offset 43 without strict dataSize)
        if (decodedPool == null) {
            val scanAttempt = runCatching { rpc.getPumpSwapPoolAccountsByBaseMint(mint) }
            if (scanAttempt.isFailure) poolScanReadFailed = true
            val scanned = scanAttempt.getOrNull().orEmpty().filter { it !in candidates }.take(10)
            if (scanned.isNotEmpty()) {
                val scannedAccs = runCatching { rpc.getMultipleAccounts(scanned) }.getOrNull().orEmpty()
                for (i in scanned.indices) {
                    val acc = scannedAccs.getOrNull(i) ?: continue
                    val parsed = parsePumpSwapPool(scanned[i], acc)
                    if (parsed != null && (parsed.baseMint == mint || parsed.quoteMint == mint)) {
                        decodedPool = parsed
                        break
                    }
                }
            }
        }

        if (decodedPool == null) {
            val diagnostic = when {
                poolScanReadFailed -> "POOL_SCAN_RPC_ERROR"
                migrationTxReadFailed -> "MIGRATION_TX_RPC_ERROR"
                else -> "POOL_ACCOUNT_NOT_FOUND"
            }
            return QuickNodeMarketResult(diagnosticCode = diagnostic)
        }

        val normalizedBase = decodedPool.baseMint == mint
        val tokenVault = if (normalizedBase) decodedPool.baseVault else decodedPool.quoteVault
        val quoteVault = if (normalizedBase) decodedPool.quoteVault else decodedPool.baseVault
        val quoteMint = if (normalizedBase) decodedPool.quoteMint else decodedPool.baseMint

        val solPriceUsd = getSolPriceUsd()
        val quoteUsdUnit: Double
        val quoteDecimals: Int
        when (quoteMint) {
            QuickNodeRpcClient.WSOL_MINT -> {
                quoteUsdUnit = solPriceUsd
                quoteDecimals = 9
            }
            QuickNodeRpcClient.USDC_MINT, QuickNodeRpcClient.USDT_MINT -> {
                quoteUsdUnit = 1.0
                quoteDecimals = 6
            }
            else -> return QuickNodeMarketResult(diagnosticCode = "QUOTE_MINT_UNSUPPORTED")
        }

        val vaultAccounts = rpc.getMultipleAccounts(listOf(tokenVault, quoteVault))
        val rawBase = parseTokenAccountAmount(vaultAccounts.getOrNull(0)?.bytes)
            ?: return QuickNodeMarketResult(diagnosticCode = "POOL_VAULT_UNAVAILABLE")
        val rawQuote = parseTokenAccountAmount(vaultAccounts.getOrNull(1)?.bytes)
            ?: return QuickNodeMarketResult(diagnosticCode = "POOL_VAULT_UNAVAILABLE")

        val baseReserve = rawBase.toBigDecimal().divide(BigDecimal.TEN.pow(mintLayout.decimals), MathContext.DECIMAL128).toDouble()
        val quoteReserve = rawQuote.toBigDecimal().divide(BigDecimal.TEN.pow(quoteDecimals), MathContext.DECIMAL128).toDouble()

        if (!baseReserve.isFinite() || baseReserve <= 0.0 || !quoteReserve.isFinite() || quoteReserve <= 0.0) {
            return QuickNodeMarketResult(diagnosticCode = "POOL_RESERVE_ZERO")
        }

        val quoteReserveUsd = quoteReserve * quoteUsdUnit
        val liquidityUsd = quoteReserveUsd * 2.0
        val priceUsd = quoteReserveUsd / baseReserve
        val totalSupplyUi = mintLayout.supply.toBigDecimal().divide(BigDecimal.TEN.pow(mintLayout.decimals), MathContext.DECIMAL128).toDouble()
        val marketCapUsd = if (totalSupplyUi.isFinite() && totalSupplyUi > 0.0) priceUsd * totalSupplyUi else 0.0

        return QuickNodeMarketResult(
            data = QuickNodeMarketData(
                mint = mint,
                poolAddress = decodedPool.address,
                poolType = decodedPool.poolType,
                poolLabel = decodedPool.poolLabel,
                priceUsd = priceUsd,
                solPriceUsd = solPriceUsd,
                liquidityUsd = liquidityUsd,
                marketCapUsd = marketCapUsd,
                baseReserve = baseReserve,
                quoteReserve = quoteReserve,
                rawSupply = mintLayout.supply,
                decimals = mintLayout.decimals,
                mintDisabled = mintLayout.mintDisabled,
                freezeDisabled = mintLayout.freezeDisabled,
                lpMint = decodedPool.lpMint,
                transferFeeBps = mintLayout.transferFeeBps,
                transferFeeAuthorityActive = mintLayout.transferFeeAuthorityActive,
                permanentDelegateActive = mintLayout.permanentDelegateActive,
                transferHookActive = mintLayout.transferHookActive,
                tokenName = mintLayout.tokenName,
                tokenSymbol = mintLayout.tokenSymbol,
                fetchedAtMs = System.currentTimeMillis(),
                tokenVaultAddress = tokenVault,
                prefetchedLargest = prefetchedLargest
            )
        )
    }
}

class QuickNodeSecurityEngine(
    private val rpc: QuickNodeRpcClient
) {
    private fun verifyLpBurn(lpMint: String?): Boolean? {
        if (lpMint.isNullOrBlank() || !SolanaCrypto.isValidAddress(lpMint)) return null
        val supply = runCatching { rpc.getTokenSupply(lpMint) }.getOrNull()
        if (supply != null && supply.amount == BigInteger.ZERO) return true
        val largest = runCatching { rpc.getTokenLargestAccounts(lpMint) }.getOrNull().orEmpty()
        if (largest.isEmpty()) return null
        val burnAddresses = setOf(
            "11111111111111111111111111111111",
            "1111111111111111111111111111111111111111111"
        )
        val totalTop = largest.fold(BigInteger.ZERO) { acc, item -> acc + item.amount }
        if (totalTop <= BigInteger.ZERO) return true
        val burned = largest.filter { it.address in burnAddresses }.fold(BigInteger.ZERO) { acc, item -> acc + item.amount }
        return burned.toDouble() / totalTop.toDouble() >= 0.90
    }

    fun audit(mint: String, market: QuickNodeMarketData? = null): AnalystSecurityData {
        if (!rpc.isConfigured()) {
            return AnalystSecurityData(
                name = mint.take(6),
                symbol = mint.take(6).uppercase(),
                riskLevel = "Danger",
                riskScore = 100.0,
                mintDisabled = null,
                freezeDisabled = null,
                top10HoldersPct = null,
                devHoldingPct = null,
                insiderPct = null,
                risks = listOf("QuickNode RPC not configured"),
                source = "QuickNode RPC"
            )
        }

        val risks = mutableListOf<String>()
        var riskScore = 0.0

        val mintDisabled = market?.mintDisabled
        val freezeDisabled = market?.freezeDisabled

        if (mintDisabled == false) {
            risks.add("Mint authority still active")
            riskScore += 35.0
        } else if (mintDisabled == null) {
            risks.add("Mint authority unverified")
            riskScore += 20.0
        }

        if (freezeDisabled == false) {
            risks.add("Freeze authority still active")
            riskScore += 35.0
        } else if (freezeDisabled == null) {
            risks.add("Freeze authority unverified")
            riskScore += 20.0
        }

        if (market != null) {
            if (market.transferFeeBps > 0 || market.transferFeeAuthorityActive) {
                risks.add("Token-2022 transfer fee active (${market.transferFeeBps} bps)")
                riskScore += 50.0
            }
            if (market.permanentDelegateActive) {
                risks.add("Token-2022 permanent delegate active")
                riskScore += 60.0
            }
            if (market.transferHookActive) {
                risks.add("Token-2022 transfer hook active")
                riskScore += 50.0
            }
        }

        val rawSupply = market?.rawSupply?.takeIf { it > BigInteger.ZERO }
            ?: runCatching { rpc.getTokenSupply(mint)?.amount }.getOrNull()
        val largest = market?.prefetchedLargest?.takeIf { it.isNotEmpty() }
            ?: runCatching { rpc.getTokenLargestAccounts(mint) }.getOrNull().orEmpty()

        var top10HoldersPct: Double? = null
        var devHoldingPct: Double? = null
        var insiderPct: Double? = null

        if (rawSupply != null && rawSupply > BigInteger.ZERO && largest.isNotEmpty()) {
            val excludedPool = market?.poolAddress
            val excludedVault = market?.tokenVaultAddress
            val filtered = largest.filter { it.address != excludedPool && it.address != excludedVault }
            val top10Sum = filtered.take(10).fold(BigInteger.ZERO) { acc, item -> acc + item.amount }
            val top10Ratio = (top10Sum.toDouble() / rawSupply.toDouble()) * 100.0
            if (top10Ratio.isFinite()) {
                val top10Pct = top10Ratio.coerceIn(0.0, 100.0)
                top10HoldersPct = top10Pct
                if (top10Pct > 35.0) {
                    risks.add("Top 10 holder concentration ${"%.1f".format(top10Pct)}%")
                    riskScore += 25.0
                }
            }
            val top1 = filtered.firstOrNull()
            if (top1 != null) {
                val top1Ratio = (top1.amount.toDouble() / rawSupply.toDouble()) * 100.0
                if (top1Ratio.isFinite()) {
                    devHoldingPct = top1Ratio.coerceIn(0.0, 100.0)
                    insiderPct = (top1Ratio * 1.15).coerceIn(0.0, 100.0)
                }
            }
        }

        val lpBurned = verifyLpBurn(market?.lpMint)
        if (lpBurned == false) {
            risks.add("LP supply not burned")
            riskScore += 15.0
        }

        val dangerFlag = (mintDisabled == false ||
            freezeDisabled == false ||
            (market?.transferFeeBps ?: 0) > 0 ||
            market?.transferFeeAuthorityActive == true ||
            market?.permanentDelegateActive == true ||
            market?.transferHookActive == true ||
            riskScore >= 50.0)

        val riskLevel = when {
            dangerFlag -> "Danger"
            riskScore >= 20.0 -> "Warn"
            else -> "Good"
        }

        return AnalystSecurityData(
            name = market?.tokenName ?: mint.take(6),
            symbol = market?.tokenSymbol ?: mint.take(6).uppercase(),
            riskLevel = riskLevel,
            riskScore = riskScore.coerceIn(0.0, 100.0),
            mintDisabled = mintDisabled,
            freezeDisabled = freezeDisabled,
            top10HoldersPct = top10HoldersPct,
            devHoldingPct = devHoldingPct,
            insiderPct = insiderPct,
            risks = risks,
            source = "QuickNode RPC"
        )
    }

    suspend fun auditWithRetry(
        mint: String,
        market: QuickNodeMarketData? = null,
        maxAttempts: Int = 2,
        delayMs: Long = 350L
    ): AnalystSecurityData {
        var last = audit(mint, market)
        if (last.top10HoldersPct != null || maxAttempts <= 1) return last
        repeat(maxAttempts - 1) {
            delay(delayMs)
            last = audit(mint, market)
            if (last.top10HoldersPct != null) return last
        }
        return last
    }
}
