package com.example

import com.example.engine.SolanaOnChainRiskClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sol4k.Base58
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class SolanaOnChainRiskClientTest {

  private val client = SolanaOnChainRiskClient(
    base64Decoder = { raw -> Base64.getDecoder().decode(raw) }
  )

  @Test
  fun enforces1RpsAndBatch30LimitsAndDerivesValidSolanaPdas() {
    assertEquals(1_000L, SolanaOnChainRiskClient.MIN_REQUEST_INTERVAL_MS)
    assertEquals(30, SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH)

    val mint = SolanaOnChainRiskClient.WSOL_MINT
    val bondingCurvePda = client.deriveBondingCurvePda(mint)
    val pumpSwapPoolPda = client.deriveCanonicalPumpSwapPoolPda(mint)

    assertNotNull(bondingCurvePda)
    assertNotNull(pumpSwapPoolPda)
    assertEquals(32, Base58.decode(bondingCurvePda!!).size)
    assertEquals(32, Base58.decode(pumpSwapPoolPda!!).size)
    assertTrue(bondingCurvePda != pumpSwapPoolPda)
  }

  @Test
  fun decodesPumpFunBondingCurveAndMintMetadata() {
    // Construct 49-byte Anchor BondingCurve account
    val curve = ByteBuffer.allocate(49).order(ByteOrder.LITTLE_ENDIAN)
    curve.putLong(0x1122334455667788L) // discriminator
    curve.putLong(1_073_000_000_000_000L) // virtualTokenReserves (1.073B @ 6 dec)
    curve.putLong(30_000_000_000L) // virtualSolReserves (30 SOL)
    curve.putLong(793_100_000_000_000L) // realTokenReserves
    curve.putLong(0L) // realSolReserves
    curve.putLong(1_000_000_000_000_000L) // tokenTotalSupply (1B @ 6 dec)
    curve.put(0.toByte()) // complete = false

    val decoded = client.decodePumpFunBondingCurve(curve.array())
    assertNotNull(decoded)
    assertFalse(decoded!!.complete)
    assertEquals(1_073_000_000_000_000.0, decoded.virtualTokenReserves, 1.0)
    assertEquals(30_000_000_000.0, decoded.virtualSolReserves, 1.0)
    assertEquals(1_000_000_000_000_000.0, decoded.tokenTotalSupply, 1.0)

    // Construct 82-byte SPL Mint account (1B supply, 6 decimals)
    val mintBuf = ByteBuffer.allocate(82).order(ByteOrder.LITTLE_ENDIAN)
    mintBuf.position(36)
    mintBuf.putLong(1_000_000_000_000_000L)
    mintBuf.put(6.toByte())
    val meta = client.decodeMintAccountMeta(mintBuf.array())
    assertNotNull(meta)
    assertEquals(6, meta!!.decimals)
    assertEquals(1_000_000_000.0, meta.totalSupply, 1.0)
  }

  @Test
  fun decodesPumpSwapPoolAndVaultBalances() {
    val baseMint = ByteArray(32) { 1 }
    val quoteMint = Base58.decode(SolanaOnChainRiskClient.WSOL_MINT)
    val baseVault = ByteArray(32) { 2 }
    val quoteVault = ByteArray(32) { 3 }

    val poolBuf = ByteArray(211)
    System.arraycopy(baseMint, 0, poolBuf, 43, 32)
    System.arraycopy(quoteMint, 0, poolBuf, 75, 32)
    System.arraycopy(baseVault, 0, poolBuf, 139, 32)
    System.arraycopy(quoteVault, 0, poolBuf, 171, 32)

    val decodedPool = client.decodePumpSwapPoolAccount(poolBuf)
    assertNotNull(decodedPool)
    assertEquals(Base58.encode(baseMint), decodedPool!!.baseMint)
    assertEquals(SolanaOnChainRiskClient.WSOL_MINT, decodedPool.quoteMint)
    assertEquals(Base58.encode(baseVault), decodedPool.baseVault)
    assertEquals(Base58.encode(quoteVault), decodedPool.quoteVault)

    val vaultBuf = ByteBuffer.allocate(165).order(ByteOrder.LITTLE_ENDIAN)
    vaultBuf.position(64)
    vaultBuf.putLong(85_000_000_000L) // 85 SOL
    val amount = client.decodeTokenAccountAmount(vaultBuf.array())
    assertNotNull(amount)
    assertEquals(85_000_000_000.0, amount!!, 1.0)
  }

  @Test
  fun decodesPythSolUsdAcrossPartialAndFullVerificationLayouts() {
    val feedId = byteArrayOf(
      0xef.toByte(), 0x0d, 0x8b.toByte(), 0x6f, 0xda.toByte(), 0x2c, 0xeb.toByte(), 0xa4.toByte(),
      0x1d, 0xa1.toByte(), 0x5d, 0x40, 0x95.toByte(), 0xd1.toByte(), 0xda.toByte(), 0x39,
      0x2a, 0x0d, 0x2f, 0x8e.toByte(), 0xd0.toByte(), 0xc6.toByte(), 0xc7.toByte(), 0xbc.toByte(),
      0x0f, 0x4c, 0xfa.toByte(), 0xc8.toByte(), 0xc2.toByte(), 0x80.toByte(), 0xb5.toByte(), 0x6d
    )

    // Partial layout: feedId at offset 42, price at 74, exponent at 90
    val partial = ByteBuffer.allocate(134).order(ByteOrder.LITTLE_ENDIAN)
    System.arraycopy(feedId, 0, partial.array(), 42, 32)
    partial.position(74)
    partial.putLong(14_250_000_000L) // $142.50 with exp -8
    partial.putLong(10_000_000L) // conf
    partial.putInt(-8)
    assertEquals(142.50, client.decodePythSolUsdPrice(partial.array())!!, 0.001)

    // Full layout: feedId at offset 41, price at 73, exponent at 89
    val full = ByteBuffer.allocate(134).order(ByteOrder.LITTLE_ENDIAN)
    System.arraycopy(feedId, 0, full.array(), 41, 32)
    full.position(73)
    full.putLong(14_875_000_000L) // $148.75 with exp -8
    full.putLong(10_000_000L)
    full.putInt(-8)
    assertEquals(148.75, client.decodePythSolUsdPrice(full.array())!!, 0.001)
  }

  @Test
  fun rejectsDustPumpSwapPoolsBelow005SolAndComputesValidPoolPrices() {
    assertEquals("wss://solana-rpc.publicnode.com", SolanaOnChainRiskClient.PUBLICNODE_WS_URL)
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val pool = SolanaOnChainRiskClient.PumpSwapVaultPair(
      poolAddress = "Pool111111111111111111111111111111111111111",
      baseVault = "Base111111111111111111111111111111111111111",
      quoteVault = "Quot111111111111111111111111111111111111111",
      quoteIsUsdc = false
    )
    val meta = SolanaOnChainRiskClient.MintChainMeta(decimals = 6, totalSupply = 1_000_000_000.0, fromChain = true)

    // Unverified seeded metadata (fromChain = false) must NOT be used to price PumpSwap pools
    val unverified = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 100_000_000_000.0,
      meta = SolanaOnChainRiskClient.MintChainMeta(decimals = 6, totalSupply = 1_000_000_000.0, fromChain = false),
      solPriceUsd = 150.0,
      slot = 300_000_000L,
      fetchedAtMillis = 1_000L
    )
    assertEquals(null, unverified)

    // 0.04 SOL quote depth (< 0.05 SOL dust threshold) must be rejected
    val dust = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 500_000_000_000.0,
      quoteRaw = 40_000_000.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 300_000_000L,
      fetchedAtMillis = 1_000L
    )
    assertEquals(null, dust)

    // 100 SOL + 100M tokens @ $150/SOL -> token price = $0.00015, MC = $150,000, liq = $30,000
    val valid = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 100_000_000_000.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 300_000_001L,
      fetchedAtMillis = 2_000L
    )
    assertNotNull(valid)
    assertEquals(0.00015, valid!!.priceUsd, 1e-9)
    assertEquals(150_000.0, valid.marketCapUsd!!, 1.0)
    assertEquals(30_000.0, valid.liquidityUsd!!, 1.0)
    assertEquals("PumpSwap", valid.venue)
    assertEquals("RPC_PUMPSWAP", valid.sourceTag)

    // 5-decimal SPL token must scale with 10^5 instead of hardcoded 10^6 (prevents 10x phantom price)
    val meta5Dec = SolanaOnChainRiskClient.MintChainMeta(decimals = 5, totalSupply = 1_000_000_000.0, fromChain = true)
    val fiveDecSnap = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 10_000_000_000_000.0, // 100M tokens @ 5 decimals
      quoteRaw = 100_000_000_000.0,   // 100 SOL
      meta = meta5Dec,
      solPriceUsd = 150.0,
      slot = 300_000_002L,
      fetchedAtMillis = 3_000L
    )
    assertNotNull(fiveDecSnap)
    assertEquals(0.00015, fiveDecSnap!!.priceUsd, 1e-9)
  }
}
