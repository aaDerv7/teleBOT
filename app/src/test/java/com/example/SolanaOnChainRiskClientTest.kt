package com.example

import com.example.engine.OnChainRiskSnapshot
import com.example.engine.SolanaOnChainRiskClient
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.sol4k.Base58
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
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
    assertEquals("https://solana-rpc.publicnode.com", SolanaOnChainRiskClient.PUBLICNODE_RPC_URL)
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

  @Test
  fun routesMultipleOpenMintsIndependentlyOverWebSocketStream() = runBlocking {
    val wsClient = SolanaOnChainRiskClient(
      base64Decoder = { raw -> Base64.getDecoder().decode(raw) }
    )
    wsClient.seedSolPriceUsd(150.0)

    val mintA = "MintAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    val mintB = "MintBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    val curveA = "CurveAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    val poolB = "PoolBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    val baseVaultB = "BaseBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    val quoteVaultB = "QuotBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"

    wsClient.seedVerifiedMintMetaForTest(mintA, decimals = 6, totalSupply = 1_000_000_000.0)
    wsClient.seedVerifiedMintMetaForTest(mintB, decimals = 5, totalSupply = 1_000_000_000.0)
    wsClient.seedPumpSwapPoolForTest(mintB, poolB, baseVaultB, quoteVaultB, quoteIsUsdc = false)

    wsClient.registerSubscriptionForTest(11L, curveA, mintA, SolanaOnChainRiskClient.SubscribedRole.PUMPFUN_CURVE)
    wsClient.registerSubscriptionForTest(12L, baseVaultB, mintB, SolanaOnChainRiskClient.SubscribedRole.PUMPSWAP_BASE_VAULT)
    wsClient.registerSubscriptionForTest(13L, quoteVaultB, mintB, SolanaOnChainRiskClient.SubscribedRole.PUMPSWAP_QUOTE_VAULT)

    val emitted = mutableListOf<OnChainRiskSnapshot>()
    val collector = launch {
      wsClient.realtimeUpdates.collect { snap ->
        emitted.add(snap)
      }
    }
    yield()

    // Mint A BondingCurve update at slot 400_000_001: 1B tokens, 50 SOL -> price = 50e-9 * 150 = 7.5e-6
    val curveBuf = ByteBuffer.allocate(49).order(ByteOrder.LITTLE_ENDIAN).apply {
      putLong(0x1122334455667788L)
      putLong(1_000_000_000_000_000L)
      putLong(50_000_000_000L)
      putLong(793_100_000_000_000L)
      putLong(0L)
      putLong(1_000_000_000_000_000L)
      put(0.toByte())
    }
    val curveB64 = Base64.getEncoder().encodeToString(curveBuf.array())
    wsClient.processAccountNotification(11L, 400_000_001L, Base64.getDecoder().decode(curveB64))

    // Mint B PumpSwap vaults at slot 400_000_002 (5 decimals): 100M tokens + 100 SOL -> $0.00015
    val baseBuf = ByteBuffer.allocate(165).order(ByteOrder.LITTLE_ENDIAN).apply {
      position(64)
      putLong(10_000_000_000_000L)
    }
    val quoteBuf = ByteBuffer.allocate(165).order(ByteOrder.LITTLE_ENDIAN).apply {
      position(64)
      putLong(100_000_000_000L)
    }

    // Half-swap frame (only base vault) must wait for matching slot on quote vault
    wsClient.processAccountNotification(12L, 400_000_002L, baseBuf.array())
    yield()
    assertEquals(1, emitted.size)

    // Matching quote vault on slot 400_000_002 emits MintB independently alongside MintA
    wsClient.processAccountNotification(13L, 400_000_002L, quoteBuf.array())
    yield()

    assertEquals(2, emitted.size)
    val snapA = emitted.first { it.mint == mintA }
    val snapB = emitted.first { it.mint == mintB }
    assertEquals("RPC_PUMPFUN", snapA.sourceTag)
    assertEquals(400_000_001L, snapA.slot)
    assertEquals(0.0000075, snapA.priceUsd, 1e-10)
    assertEquals("RPC_PUMPSWAP", snapB.sourceTag)
    assertEquals(400_000_002L, snapB.slot)
    assertEquals(0.00015, snapB.priceUsd, 1e-9)

    // Evicting MintA on SELL must NOT disrupt MintB's pool/metadata or live WebSocket stream
    wsClient.evictMint(mintA)
    wsClient.processAccountNotification(12L, 400_000_003L, baseBuf.array())
    wsClient.processAccountNotification(13L, 400_000_003L, quoteBuf.array())
    yield()
    assertEquals(3, emitted.size)
    assertEquals(mintB, emitted.last().mint)
    assertEquals(400_000_003L, emitted.last().slot)

    collector.cancel()
  }

  @Test
  fun emitsEmergencySnapshotWhenPreviouslyHealthyPoolDrainsAndResetsOnEvict() {
    val mint = "DrainMint1111111111111111111111111111111111"
    val pool = SolanaOnChainRiskClient.PumpSwapVaultPair(
      poolAddress = "DrainPool1111111111111111111111111111111111",
      baseVault = "DrainBase1111111111111111111111111111111111",
      quoteVault = "DrainQuot1111111111111111111111111111111111",
      quoteIsUsdc = false
    )
    val meta = SolanaOnChainRiskClient.MintChainMeta(decimals = 6, totalSupply = 1_000_000_000.0, fromChain = true)

    // Brand-new dust pool (0.01 SOL) must still be ignored
    val brandNewDust = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 10_000_000.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 500_000_001L,
      fetchedAtMillis = 1_000L
    )
    assertEquals(null, brandNewDust)

    // Healthy pool (50 SOL) registers the mint as previously healthy
    val healthy = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 50_000_000_000.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 500_000_002L,
      fetchedAtMillis = 2_000L
    )
    assertNotNull(healthy)
    assertEquals(15_000.0, healthy!!.liquidityUsd!!, 1.0)

    // Sudden rug drain to 0.01 SOL emits an emergency low-liquidity snapshot
    val drainedPartial = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 10_000_000.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 500_000_003L,
      fetchedAtMillis = 3_000L
    )
    assertNotNull(drainedPartial)
    assertEquals(3.0, drainedPartial!!.liquidityUsd!!, 0.01)

    // Complete drain to 0 SOL still emits sentinel floor liquidity so RISK triggers collapse
    val drainedZero = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 0.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 500_000_004L,
      fetchedAtMillis = 4_000L
    )
    assertNotNull(drainedZero)
    assertEquals(0.01, drainedZero!!.liquidityUsd!!, 0.001)

    // Evicting the mint clears healthyPoolSeenByMint so a dust pool is ignored again
    client.evictMint(mint)
    val afterEvictDust = client.buildPumpSwapSnapshot(
      mint = mint,
      pool = pool,
      baseRaw = 100_000_000_000_000.0,
      quoteRaw = 10_000_000.0,
      meta = meta,
      solPriceUsd = 150.0,
      slot = 500_000_005L,
      fetchedAtMillis = 5_000L
    )
    assertEquals(null, afterEvictDust)
  }

  @Test
  fun rejectsNonSolPumpFunBondingCurvesAndRequiresVerifiedMintMeta() {
    val normieMint = "BbpdSQ6FT3xVrC1tYugzciKzC3kHwWrD66Fnphhopump"
    val walterQuoteMint = "Huz7Gpt3PEc3EZk1agjJ4hyFCSZssay62MLXkzJuNfKm"
    val curveAddr = "9W79P2FpzvtB1nkjFLs4a12XptuUnwndz6zmirq3qJwL"

    // 206-byte BondingCurve with custom quote_mint = WALTER (6 decimals) at bytes 83..115
    val walterCurve = ByteBuffer.allocate(206).order(ByteOrder.LITTLE_ENDIAN)
    walterCurve.putLong(0x60acd86037f8b717L)
    walterCurve.putLong(706_612_607_608_023L) // virtualTokenReserves
    walterCurve.putLong(10_753_336_787_121L)  // virtualQuoteReserves (10.75M WALTER, NOT SOL!)
    walterCurve.putLong(426_712_607_608_023L)
    walterCurve.putLong(3_671_842_521_465L)
    walterCurve.putLong(1_000_000_000_000_000L)
    walterCurve.put(0.toByte()) // complete = false
    System.arraycopy(Base58.decode(walterQuoteMint), 0, walterCurve.array(), 83, 32)
    walterCurve.put(147, 6.toByte())

    val decodedWalter = client.decodePumpFunBondingCurve(walterCurve.array())
    assertNotNull(decodedWalter)
    assertEquals(walterQuoteMint, decodedWalter!!.quoteMint)
    assertEquals(6, decodedWalter.quoteDecimals)
    assertFalse(client.isSupportedBondingCurveQuote(decodedWalter.quoteMint))

    val verifiedMeta = SolanaOnChainRiskClient.MintChainMeta(decimals = 6, totalSupply = 1_000_000_000.0, fromChain = true)
    assertEquals(
      null,
      client.buildPumpFunSnapshot(
        mint = normieMint,
        curveAddress = curveAddr,
        decodedCurve = decodedWalter,
        meta = verifiedMeta,
        solPriceUsd = 57.35,
        slot = 483_090_375L,
        fetchedAtMillis = 1_000L
      )
    )
    assertEquals(walterQuoteMint, client.unsupportedQuoteMint(normieMint))

    // 206-byte native SOL curve has all-zero bytes (System Program) at bytes 83..115
    val solCurve = ByteBuffer.allocate(206).order(ByteOrder.LITTLE_ENDIAN)
    solCurve.putLong(0x60acd86037f8b717L)
    solCurve.putLong(1_000_000_000_000_000L)
    solCurve.putLong(50_000_000_000L) // 50 SOL
    solCurve.putLong(793_100_000_000_000L)
    solCurve.putLong(20_000_000_000L)
    solCurve.putLong(1_000_000_000_000_000L)
    solCurve.put(0.toByte())
    val decodedSol = client.decodePumpFunBondingCurve(solCurve.array())!!
    assertEquals(SolanaOnChainRiskClient.SYSTEM_PROGRAM_ID, decodedSol.quoteMint)
    assertTrue(client.isSupportedBondingCurveQuote(decodedSol.quoteMint))

    // Unverified metadata (fromChain = false) must NOT price BondingCurve
    val unverifiedMeta = SolanaOnChainRiskClient.MintChainMeta(decimals = 6, totalSupply = 1_000_000_000.0, fromChain = false)
    assertEquals(
      null,
      client.buildPumpFunSnapshot(
        mint = "SolCurveMint1111111111111111111111111111111",
        curveAddress = curveAddr,
        decodedCurve = decodedSol,
        meta = unverifiedMeta,
        solPriceUsd = 150.0,
        slot = 483_090_376L,
        fetchedAtMillis = 2_000L
      )
    )

    val validSolSnap = client.buildPumpFunSnapshot(
      mint = "SolCurveMint1111111111111111111111111111111",
      curveAddress = curveAddr,
      decodedCurve = decodedSol,
      meta = verifiedMeta,
      solPriceUsd = 150.0,
      slot = 483_090_376L,
      fetchedAtMillis = 2_000L
    )
    assertNotNull(validSolSnap)
    assertEquals(0.0000075, validSolSnap!!.priceUsd, 1e-10)
    assertEquals(7_500.0, validSolSnap.marketCapUsd!!, 1.0)
    assertEquals(15_000.0, validSolSnap.liquidityUsd!!, 1.0)

    // USDC-quoted 206-byte curve must NOT multiply by solPriceUsd
    val usdcCurve = ByteBuffer.allocate(206).order(ByteOrder.LITTLE_ENDIAN)
    usdcCurve.putLong(0x60acd86037f8b717L)
    usdcCurve.putLong(1_000_000_000_000_000L) // 1B tokens @ 6 dec
    usdcCurve.putLong(10_000_000_000L)        // 10,000 USDC @ 6 dec
    usdcCurve.putLong(793_100_000_000_000L)
    usdcCurve.putLong(2_000_000_000L)
    usdcCurve.putLong(1_000_000_000_000_000L)
    usdcCurve.put(0.toByte())
    System.arraycopy(Base58.decode(SolanaOnChainRiskClient.USDC_MINT), 0, usdcCurve.array(), 83, 32)
    usdcCurve.put(147, 6.toByte())
    val decodedUsdc = client.decodePumpFunBondingCurve(usdcCurve.array())!!
    val validUsdcSnap = client.buildPumpFunSnapshot(
      mint = "UsdcCurveMint111111111111111111111111111111",
      curveAddress = curveAddr,
      decodedCurve = decodedUsdc,
      meta = verifiedMeta,
      solPriceUsd = 150.0,
      slot = 483_090_377L,
      fetchedAtMillis = 3_000L
    )
    assertNotNull(validUsdcSnap)
    assertEquals(0.00001, validUsdcSnap!!.priceUsd, 1e-10)
    assertEquals(10_000.0, validUsdcSnap.marketCapUsd!!, 1.0)
    assertEquals(20_000.0, validUsdcSnap.liquidityUsd!!, 1.0)
  }

  @Test
  fun rejectsNonPumpProgramOwnedAccountsFromPublicNodeGetMultipleAccounts() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val seededMeteoraPool = "9W79P2FpzvtB1nkjFLs4a12XptuUnwndz6zmirq3qJwL"
    val curvePda = client.deriveBondingCurvePda(mint)!!

    val mintBuf = ByteBuffer.allocate(82).order(ByteOrder.LITTLE_ENDIAN).apply {
      position(36)
      putLong(1_000_000_000_000_000L)
      put(6.toByte())
    }
    val completedCurveBuf = ByteBuffer.allocate(49).order(ByteOrder.LITTLE_ENDIAN).apply {
      putLong(0x60acd86037f8b717L)
      putLong(1_000_000_000_000_000L)
      putLong(50_000_000_000L)
      putLong(0L)
      putLong(0L)
      putLong(1_000_000_000_000_000L)
      put(1.toByte()) // complete = true
    }
    val fakePoolOwnedByMeteora = ByteArray(211).also { buf ->
      System.arraycopy(Base58.decode(mint), 0, buf, 43, 32)
      System.arraycopy(Base58.decode(SolanaOnChainRiskClient.WSOL_MINT), 0, buf, 75, 32)
      System.arraycopy(ByteArray(32) { 4 }, 0, buf, 139, 32)
      System.arraycopy(ByteArray(32) { 5 }, 0, buf, 171, 32)
    }

    val mintB64 = Base64.getEncoder().encodeToString(mintBuf.array())
    val curveB64 = Base64.getEncoder().encodeToString(completedCurveBuf.array())
    val fakePoolB64 = Base64.getEncoder().encodeToString(fakePoolOwnedByMeteora)
    val meteoraProgramOwner = "LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo"

    val fakeRpcHttp = okhttp3.OkHttpClient.Builder()
      .addInterceptor { chain ->
        val reqBody = org.json.JSONObject(
          okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
        )
        val keys = reqBody.getJSONArray("params").getJSONArray(0)
        val valueArr = org.json.JSONArray()
        for (i in 0 until keys.length()) {
          val k = keys.getString(i)
          val item = when (k) {
            mint -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(mintB64).put("base64"))
            }
            curvePda -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.PUMP_FUN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(curveB64).put("base64"))
            }
            seededMeteoraPool -> org.json.JSONObject().apply {
              put("owner", meteoraProgramOwner)
              put("data", org.json.JSONArray().put(fakePoolB64).put("base64"))
            }
            else -> org.json.JSONObject.NULL
          }
          valueArr.put(item)
        }
        val respJson = org.json.JSONObject().apply {
          put("jsonrpc", "2.0")
          put("id", 1)
          put("result", org.json.JSONObject().apply {
            put("context", org.json.JSONObject().put("slot", 500_000_123L))
            put("value", valueArr)
          })
        }.toString()
        okhttp3.Response.Builder()
          .request(chain.request())
          .protocol(okhttp3.Protocol.HTTP_1_1)
          .code(200)
          .message("OK")
          .body(okhttp3.ResponseBody.create(null, respJson))
          .build()
      }
      .build()

    val guardedClient = SolanaOnChainRiskClient(
      http = fakeRpcHttp,
      base64Decoder = { raw -> Base64.getDecoder().decode(raw) }
    )
    guardedClient.seedPumpSwapPoolAddress(mint, seededMeteoraPool)

    val batch = guardedClient.fetchMarketsBatch(
      mints = listOf(mint),
      knownSolPriceUsd = 150.0,
      includeSolPrice = false
    )

    assertEquals(null, batch.errorMessage)
    assertFalse(batch.rateLimited)
    assertTrue("Meteora-owned account must NEVER produce a PumpSwap snapshot", batch.snapshots.isEmpty())
    assertTrue(batch.missingMints.contains(mint))
  }

  @Test
  fun usesConfirmedCommitmentAndPrefersDeepCanonicalPumpSwapPoolOverSkewedSeededSidePool() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val canonicalPool = client.deriveCanonicalPumpSwapPoolPda(mint)!!
    val skewedSeededPool = "9W79P2FpzvtB1nkjFLs4a12XptuUnwndz6zmirq3qJwL"
    val curvePda = client.deriveBondingCurvePda(mint)!!

    val canonBaseVault = Base58.encode(ByteArray(32) { 10 })
    val canonQuoteVault = Base58.encode(ByteArray(32) { 11 })
    val sideBaseVault = Base58.encode(ByteArray(32) { 12 })
    val sideQuoteVault = Base58.encode(ByteArray(32) { 13 })

    val mintBuf = ByteBuffer.allocate(82).order(ByteOrder.LITTLE_ENDIAN).apply {
      position(36)
      putLong(1_000_000_000_000_000L) // 1B @ 6 decimals
      put(6.toByte())
    }
    val completedCurveBuf = ByteBuffer.allocate(49).order(ByteOrder.LITTLE_ENDIAN).apply {
      putLong(0x60acd86037f8b717L)
      putLong(1_000_000_000_000_000L)
      putLong(50_000_000_000L)
      putLong(0L)
      putLong(0L)
      putLong(1_000_000_000_000_000L)
      put(1.toByte()) // graduated
    }

    fun encodePool(baseVault: String, quoteVault: String): String {
      val buf = ByteArray(211)
      System.arraycopy(Base58.decode(mint), 0, buf, 43, 32)
      System.arraycopy(Base58.decode(SolanaOnChainRiskClient.WSOL_MINT), 0, buf, 75, 32)
      System.arraycopy(Base58.decode(baseVault), 0, buf, 139, 32)
      System.arraycopy(Base58.decode(quoteVault), 0, buf, 171, 32)
      return Base64.getEncoder().encodeToString(buf)
    }

    fun encodeVault(amountRaw: Long): String {
      val buf = ByteBuffer.allocate(165).order(ByteOrder.LITTLE_ENDIAN).apply {
        position(64)
        putLong(amountRaw)
      }
      return Base64.getEncoder().encodeToString(buf.array())
    }

    val mintB64 = Base64.getEncoder().encodeToString(mintBuf.array())
    val curveB64 = Base64.getEncoder().encodeToString(completedCurveBuf.array())
    val canonPoolB64 = encodePool(canonBaseVault, canonQuoteVault)
    val sidePoolB64 = encodePool(sideBaseVault, sideQuoteVault)

    // Canonical pool: 100M tokens + 50 SOL @ $150 = $75,000 MC ($15,000 liq)
    val canonBaseB64 = encodeVault(100_000_000_000_000L)
    val canonQuoteB64 = encodeVault(50_000_000_000L)
    // Skewed side pool: 20,000 tokens + 0.1 SOL @ $150 -> $750,000 fake MC (10x) on $30 liq
    val sideBaseB64 = encodeVault(20_000_000_000L)
    val sideQuoteB64 = encodeVault(100_000_000L)

    val observedCommitments = mutableListOf<String>()
    val fakeRpcHttp = okhttp3.OkHttpClient.Builder()
      .addInterceptor { chain ->
        val reqBody = org.json.JSONObject(
          okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
        )
        val params = reqBody.getJSONArray("params")
        observedCommitments += params.getJSONObject(1).getString("commitment")
        val keys = params.getJSONArray(0)
        val valueArr = org.json.JSONArray()
        for (i in 0 until keys.length()) {
          val k = keys.getString(i)
          val item = when (k) {
            mint -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(mintB64).put("base64"))
            }
            curvePda -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.PUMP_FUN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(curveB64).put("base64"))
            }
            canonicalPool -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.PUMP_AMM_PROGRAM_ID)
              put("data", org.json.JSONArray().put(canonPoolB64).put("base64"))
            }
            skewedSeededPool -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.PUMP_AMM_PROGRAM_ID)
              put("data", org.json.JSONArray().put(sidePoolB64).put("base64"))
            }
            canonBaseVault -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(canonBaseB64).put("base64"))
            }
            canonQuoteVault -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(canonQuoteB64).put("base64"))
            }
            sideBaseVault -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(sideBaseB64).put("base64"))
            }
            sideQuoteVault -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(sideQuoteB64).put("base64"))
            }
            else -> org.json.JSONObject.NULL
          }
          valueArr.put(item)
        }
        val respJson = org.json.JSONObject().apply {
          put("jsonrpc", "2.0")
          put("id", 1)
          put("result", org.json.JSONObject().apply {
            put("context", org.json.JSONObject().put("slot", 500_000_200L))
            put("value", valueArr)
          })
        }.toString()
        okhttp3.Response.Builder()
          .request(chain.request())
          .protocol(okhttp3.Protocol.HTTP_1_1)
          .code(200)
          .message("OK")
          .body(okhttp3.ResponseBody.create(null, respJson))
          .build()
      }
      .build()

    val rpcClient = SolanaOnChainRiskClient(
      http = fakeRpcHttp,
      base64Decoder = { raw -> Base64.getDecoder().decode(raw) }
    )
    // Analyst/GMGN seeds the skewed shallow side pool; client must STILL discover & choose canonical deep pool
    rpcClient.seedPumpSwapPoolAddress(mint, skewedSeededPool)

    val batch = rpcClient.fetchMarketsBatch(
      mints = listOf(mint),
      knownSolPriceUsd = 150.0,
      includeSolPrice = false
    )

    assertTrue(observedCommitments.isNotEmpty())
    assertTrue(observedCommitments.all { it == "confirmed" })
    val snap = batch.snapshots[mint.lowercase()]
    assertNotNull(snap)
    assertEquals(canonicalPool, snap!!.poolAddress)
    assertEquals(75_000.0, snap.marketCapUsd!!, 5.0)
    assertEquals(15_000.0, snap.liquidityUsd!!, 5.0)
  }

  @Test
  fun normalizesPumpFunMayhemMode2BSupplyToUniversal1BBasisAndPreservesNonMayhem2B() {
    val mayhemMint = "MayhemMint111111111111111111111111111111111"
    val regularMint = "RegularMint11111111111111111111111111111111"
    val curveAddr = "Curve11111111111111111111111111111111111111"

    // Build a 166-byte Pump.fun BondingCurve account with is_mayhem_mode = true at byte 81
    val mayhemBytes = ByteArray(166)
    val mayhemBuf = java.nio.ByteBuffer.wrap(mayhemBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    mayhemBuf.putLong(8, 1_000_000_000_000_000L) // 1B virtual tokens (6 dec)
    mayhemBuf.putLong(16, 35_000_000_000L) // 35 SOL virtual quote (9 dec)
    mayhemBuf.putLong(24, 800_000_000_000_000L)
    mayhemBuf.putLong(32, 5_000_000_000L)
    mayhemBuf.putLong(40, 2_000_000_000_000_000L) // 2B Mayhem total supply
    mayhemBytes[48] = 0 // active curve
    mayhemBytes[81] = 1 // is_mayhem_mode = true

    val decodedMayhem = client.decodePumpFunBondingCurve(mayhemBytes)
    assertNotNull(decodedMayhem)
    assertTrue(decodedMayhem!!.isMayhemMode)

    // Non-Mayhem 49-byte legacy curve must decode isMayhemMode = false
    val legacyBytes = ByteArray(49)
    val legacyBuf = java.nio.ByteBuffer.wrap(legacyBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    legacyBuf.putLong(8, 1_000_000_000_000_000L)
    legacyBuf.putLong(16, 35_000_000_000L)
    legacyBuf.putLong(40, 2_000_000_000_000_000L)
    val decodedLegacy = client.decodePumpFunBondingCurve(legacyBytes)
    assertNotNull(decodedLegacy)
    assertFalse(decodedLegacy!!.isMayhemMode)

    val chainMeta2B = SolanaOnChainRiskClient.MintChainMeta(
      decimals = 6,
      totalSupply = 2_000_000_000.0,
      fromChain = true
    )

    // Mayhem Mode token: SOL = $58.58 -> priceUsd = 35 / 1B * 58.58 = $2.0503e-6
    // Universal-chart MC MUST be ~$2,050.30 (1B basis), NOT $4,100.60 (2B raw)!
    val mayhemSnap = client.buildPumpFunSnapshot(
      mint = mayhemMint,
      curveAddress = curveAddr,
      decodedCurve = decodedMayhem,
      meta = chainMeta2B,
      solPriceUsd = 58.58,
      slot = 483_310_956L,
      fetchedAtMillis = 1_000L,
      confirmed = true
    )
    assertNotNull(mayhemSnap)
    assertTrue(client.isMayhemModeMint(mayhemMint))
    assertEquals(1_000_000_000.0, mayhemSnap!!.totalSupply!!, 1.0)
    assertEquals(2_050.30, mayhemSnap.marketCapUsd!!, 1.0)

    // Graduated Mayhem Mode token on PumpSwap keeps 1B basis automatically
    val mayhemPool = SolanaOnChainRiskClient.PumpSwapVaultPair(
      poolAddress = "PoolMayhem111111111111111111111111111111111",
      baseVault = "BaseMayhem111111111111111111111111111111111",
      quoteVault = "QuoteMayhem11111111111111111111111111111111",
      quoteIsUsdc = false
    )
    val mayhemSwapSnap = client.buildPumpSwapSnapshot(
      mint = mayhemMint,
      pool = mayhemPool,
      baseRaw = 1_000_000_000_000_000.0,
      quoteRaw = 35_000_000_000.0,
      meta = chainMeta2B,
      solPriceUsd = 58.58,
      slot = 483_310_960L,
      fetchedAtMillis = 2_000L,
      confirmed = true
    )
    assertNotNull(mayhemSwapSnap)
    assertEquals(1_000_000_000.0, mayhemSwapSnap!!.totalSupply!!, 1.0)
    assertEquals(2_050.30, mayhemSwapSnap.marketCapUsd!!, 1.0)

    // Non-Mayhem token with real 2B supply keeps its authentic 2B MC untouched
    val regularSnap = client.buildPumpFunSnapshot(
      mint = regularMint,
      curveAddress = curveAddr,
      decodedCurve = decodedLegacy,
      meta = chainMeta2B,
      solPriceUsd = 58.58,
      slot = 483_310_956L,
      fetchedAtMillis = 1_000L,
      confirmed = true
    )
    assertNotNull(regularSnap)
    assertFalse(client.isMayhemModeMint(regularMint))
    assertEquals(2_000_000_000.0, regularSnap!!.totalSupply!!, 1.0)
    assertEquals(4_100.60, regularSnap.marketCapUsd!!, 1.0)

    // Evicting the mint clears the Mayhem cache flag
    client.evictMint(mayhemMint)
    assertFalse(client.isMayhemModeMint(mayhemMint))
  }

  @Test
  fun olderConfirmedHttpSlotDoesNotOverwriteNewerWsVaultReading() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val poolAddr = "9W79P2FpzvtB1nkjFLs4a12XptuUnwndz6zmirq3qJwL"
    val baseVault = Base58.encode(ByteArray(32) { 21 })
    val quoteVault = Base58.encode(ByteArray(32) { 22 })

    fun encodeVault(amountRaw: Long): ByteArray =
      ByteBuffer.allocate(165).order(ByteOrder.LITTLE_ENDIAN).apply {
        position(64)
        putLong(amountRaw)
      }.array()

    fun encodeVaultB64(amountRaw: Long): String = Base64.getEncoder().encodeToString(encodeVault(amountRaw))

    val baseB64AtOldSlot = encodeVaultB64(100_000_000_000_000L) // 100M tokens
    val quoteB64AtOldSlot = encodeVaultB64(50_000_000_000L)      // 50 SOL

    val fakeHttp = okhttp3.OkHttpClient.Builder()
      .addInterceptor { chain ->
        val reqBody = org.json.JSONObject(
          okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
        )
        val keys = reqBody.getJSONArray("params").getJSONArray(0)
        val values = org.json.JSONArray()
        for (i in 0 until keys.length()) {
          val k = keys.getString(i)
          val item = when (k) {
            baseVault -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(baseB64AtOldSlot).put("base64"))
            }
            quoteVault -> org.json.JSONObject().apply {
              put("owner", SolanaOnChainRiskClient.TOKEN_PROGRAM_ID)
              put("data", org.json.JSONArray().put(quoteB64AtOldSlot).put("base64"))
            }
            else -> org.json.JSONObject.NULL
          }
          values.put(item)
        }
        val respJson = org.json.JSONObject().apply {
          put("jsonrpc", "2.0")
          put("id", 1)
          put("result", org.json.JSONObject().apply {
            // Older confirmed HTTP slot (999) arrives right between WS baseVault(1000) & quoteVault(1000)
            put("context", org.json.JSONObject().put("slot", 999L))
            put("value", values)
          })
        }.toString()
        okhttp3.Response.Builder()
          .request(chain.request())
          .protocol(okhttp3.Protocol.HTTP_1_1)
          .code(200)
          .message("OK")
          .body(respJson.toResponseBody(null))
          .build()
      }
      .build()

    val raceClient = SolanaOnChainRiskClient(
      http = fakeHttp,
      base64Decoder = { raw -> Base64.getDecoder().decode(raw) }
    )
    raceClient.seedSolPriceUsd(100.0)
    raceClient.seedVerifiedMintMetaForTest(mint, decimals = 6, totalSupply = 1_000_000_000.0)
    raceClient.seedPumpSwapPoolForTest(mint, poolAddr, baseVault, quoteVault, quoteIsUsdc = false)
    raceClient.registerSubscriptionForTest(1L, baseVault, mint, SolanaOnChainRiskClient.SubscribedRole.PUMPSWAP_BASE_VAULT)
    raceClient.registerSubscriptionForTest(2L, quoteVault, mint, SolanaOnChainRiskClient.SubscribedRole.PUMPSWAP_QUOTE_VAULT)

    val emitted = mutableListOf<OnChainRiskSnapshot>()
    val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
      raceClient.realtimeUpdates.collect { emitted += it }
    }

    // Step 1: WS delivers baseVault at slot 1000 (100M tokens)
    raceClient.processAccountNotification(subId = 1L, slot = 1000L, bytes = encodeVault(100_000_000_000_000L))
    assertTrue(emitted.isEmpty())

    // Step 2: HTTP reconciler finishes with older slot 999 — must NOT downgrade baseVault from 1000 -> 999
    val batch = raceClient.fetchMarketsBatch(mints = listOf(mint), knownSolPriceUsd = 100.0, includeSolPrice = false)
    assertEquals(999L, batch.snapshots[mint.lowercase()]?.slot)

    // Step 3: WS delivers matching quoteVault at slot 1000 (60 SOL) -> MUST match slot 1000 & emit!
    raceClient.processAccountNotification(subId = 2L, slot = 1000L, bytes = encodeVault(60_000_000_000L))
    collector.cancel()

    assertEquals(1, emitted.size)
    assertEquals(1000L, emitted.first().slot)
    assertEquals(60_000.0, emitted.first().marketCapUsd!!, 5.0)
  }

  @Test
  fun chunkedBatchStopsImmediatelyOnHttp429() = runBlocking {
    val mints = (1..30).map { i ->
      Base58.encode(ByteArray(32) { idx -> if (idx == 0) i.toByte() else (idx + 7).toByte() })
    }
    var httpCalls = 0
    val rateLimitedHttp = okhttp3.OkHttpClient.Builder()
      .addInterceptor { chain ->
        httpCalls++
        okhttp3.Response.Builder()
          .request(chain.request())
          .protocol(okhttp3.Protocol.HTTP_1_1)
          .code(429)
          .message("Too Many Requests")
          .body("{\"error\":{\"code\":429,\"message\":\"rate limit\"}}".toResponseBody(null))
          .build()
      }
      .build()

    val chunkClient = SolanaOnChainRiskClient(
      http = rateLimitedHttp,
      base64Decoder = { raw -> Base64.getDecoder().decode(raw) }
    )
    val result = chunkClient.fetchMarketsBatch(mints = mints, knownSolPriceUsd = 100.0, includeSolPrice = true)
    assertTrue(result.rateLimited)
    assertEquals(1, httpCalls)
  }

  @Test
  fun staleAheadOfChainWsVaultSlotHealsAfterAgeThreshold() {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val poolAddr = "9W79P2FpzvtB1nkjFLs4a12XptuUnwndz6zmirq3qJwL"
    val baseVault = Base58.encode(ByteArray(32) { 31 })
    val quoteVault = Base58.encode(ByteArray(32) { 32 })

    fun encodeVault(amountRaw: Long): ByteArray =
      ByteBuffer.allocate(165).order(ByteOrder.LITTLE_ENDIAN).apply {
        position(64)
        putLong(amountRaw)
      }.array()

    val healClient = SolanaOnChainRiskClient(base64Decoder = { raw -> Base64.getDecoder().decode(raw) })
    healClient.seedSolPriceUsd(100.0)
    healClient.seedVerifiedMintMetaForTest(mint, decimals = 6, totalSupply = 1_000_000_000.0)
    healClient.seedPumpSwapPoolForTest(mint, poolAddr, baseVault, quoteVault, quoteIsUsdc = false)
    healClient.registerSubscriptionForTest(1L, baseVault, mint, SolanaOnChainRiskClient.SubscribedRole.PUMPSWAP_BASE_VAULT)
    healClient.registerSubscriptionForTest(2L, quoteVault, mint, SolanaOnChainRiskClient.SubscribedRole.PUMPSWAP_QUOTE_VAULT)

    val now = System.currentTimeMillis()
    // Simulate a stray rolled-back WS reading at slot 2000 from 3 seconds ago
    healClient.recordVaultReadingIfNewer(baseVault, 100_000_000_000_000.0, slot = 2000L, updatedAtMs = now - 3_000L)
    // Fresh confirmed slot 1998 arriving > 2.5s later MUST heal baseVault back to 1998
    healClient.recordVaultReadingIfNewer(baseVault, 100_000_000_000_000.0, slot = 1998L, updatedAtMs = now)

    val emitted = mutableListOf<OnChainRiskSnapshot>()
    runBlocking {
      val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
        healClient.realtimeUpdates.collect { emitted += it }
      }
      healClient.processAccountNotification(subId = 2L, slot = 1998L, bytes = encodeVault(55_000_000_000L))
      collector.cancel()
    }

    assertEquals(1, emitted.size)
    assertEquals(1998L, emitted.first().slot)
    assertEquals(55_000.0, emitted.first().marketCapUsd!!, 5.0)
  }
}
