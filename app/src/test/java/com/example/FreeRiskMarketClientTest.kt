package com.example

import com.example.engine.FreeRiskMarketClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FreeRiskMarketClientTest {

  private val client = FreeRiskMarketClient()

  @Test
  fun enforces1RpsAndBatch30Limits() {
    assertEquals(1_000L, FreeRiskMarketClient.MIN_REQUEST_INTERVAL_MS)
    assertEquals(30, FreeRiskMarketClient.MAX_MINTS_PER_BATCH)
  }

  @Test
  fun parsesDexScreenerBatchPrioritizingPumpSwapAndPumpFun() {
    val raw = """
      [
        {
          "chainId": "solana",
          "dexId": "raydium",
          "pairAddress": "RayPair1",
          "baseToken": { "address": "MoneyCoinMint111", "symbol": "MONEYCOIN" },
          "priceUsd": "0.0000100",
          "liquidity": { "usd": 25000.0 },
          "marketCap": 10000.0
        },
        {
          "chainId": "solana",
          "dexId": "pumpswap",
          "pairAddress": "PumpSwapPair1",
          "baseToken": { "address": "MoneyCoinMint111", "symbol": "MONEYCOIN" },
          "priceUsd": "0.0000125",
          "liquidity": { "usd": 8240.0 },
          "marketCap": 12500.0
        },
        {
          "chainId": "solana",
          "dexId": "pumpfun",
          "pairAddress": "PumpFunPair2",
          "baseToken": { "address": "BondingMint222", "symbol": "BOND" },
          "priceUsd": "0.0000310",
          "liquidity": { "usd": 6500.0 },
          "fdv": 31000.0
        }
      ]
    """.trimIndent()

    val requested = mapOf(
      "moneycoinmint111" to "MoneyCoinMint111",
      "bondingmint222" to "BondingMint222"
    )
    val parsed = client.parseDexScreenerBatchResponse(
      rawJson = raw,
      requestedByLowercase = requested,
      fetchedAtMillis = 1_800_000_000_000L
    )
    assertEquals(2, parsed.size)

    val money = parsed["moneycoinmint111"]
    assertNotNull(money)
    assertEquals("PumpSwap", money!!.dexName)
    assertEquals(0.0000125, money.priceUsd, 1e-12)
    assertEquals(12_500.0, money.marketCapUsd!!, 0.01)
    assertEquals(8_240.0, money.liquidityUsd!!, 0.01)
    assertEquals(1_000_000_000.0, money.totalSupply!!, 1.0)

    val bond = parsed["bondingmint222"]
    assertNotNull(bond)
    assertEquals("Pump.fun", bond!!.dexName)
    assertEquals(31_000.0, bond.marketCapUsd!!, 0.01)
    assertEquals(1_000_000_000.0, bond.totalSupply!!, 1.0)
  }

  @Test
  fun parsesSolanaRpcMultipleMintSupplies() {
    val raw = """
      {
        "jsonrpc": "2.0",
        "result": {
          "value": [
            {
              "data": {
                "parsed": {
                  "type": "mint",
                  "info": {
                    "decimals": 6,
                    "supply": "1000000000000000"
                  }
                }
              }
            },
            null
          ]
        },
        "id": 1
      }
    """.trimIndent()

    val supplies = client.parseMultipleMintSuppliesRpc(
      rawJson = raw,
      requestedMints = listOf("MoneyCoinMint111", "MissingMint222")
    )
    assertEquals(1, supplies.size)
    assertTrue(supplies.containsKey("moneycoinmint111"))
    assertEquals(1_000_000_000.0, supplies["moneycoinmint111"]!!, 1.0)
  }
}
