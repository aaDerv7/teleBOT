package com.example

import com.example.domain.model.TargetPool
import com.example.engine.SolanaTrendingFeedClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SolanaTrendingFeedClientTest {

  @Test
  fun parsesSolanaBoostMintsAndFiltersNonSolanaOrWrappedSol() {
    val mintA = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val mintB = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val raw = """
      [
        {"chainId":"ethereum","tokenAddress":"0x1234"},
        {"chainId":"solana","tokenAddress":"So11111111111111111111111111111111111111112"},
        {"chainId":"solana","tokenAddress":"$mintA"},
        {"chainId":"solana","tokenAddress":"$mintA"},
        {"chainId":"solana","tokenAddress":"$mintB"}
      ]
    """.trimIndent()

    val mints = SolanaTrendingFeedClient.parseDexScreenerBoostMints(raw)
    assertEquals(listOf(mintA, mintB), mints)
  }

  @Test
  fun parsesAndRanksDexScreenerSolanaPairs() {
    val strongMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val steadyMint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val overMcMint = "6xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsY"
    val dumpMint = "5xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsX"

    val raw = """
      [
        {
          "chainId": "solana",
          "dexId": "pumpswap",
          "pairAddress": "PairSteady11111111111111111111111111111111",
          "baseToken": {"address": "$steadyMint", "symbol": "steady"},
          "liquidity": {"usd": 14000.0},
          "marketCap": 42000.0,
          "priceChange": {"m5": 3.0, "h1": 8.0},
          "txns": {"m5": {"buys": 20, "sells": 15}},
          "volume": {"m5": 3000.0}
        },
        {
          "chainId": "solana",
          "dexId": "pumpswap",
          "pairAddress": "PairStrong11111111111111111111111111111111",
          "baseToken": {"address": "$strongMint", "symbol": "turbo"},
          "liquidity": {"usd": 22000.0},
          "marketCap": 68000.0,
          "priceChange": {"m5": 19.0, "h1": 40.0},
          "txns": {"m5": {"buys": 65, "sells": 10}},
          "volume": {"m5": 16000.0}
        },
        {
          "chainId": "solana",
          "dexId": "pumpswap",
          "baseToken": {"address": "$overMcMint", "symbol": "big"},
          "liquidity": {"usd": 80000.0},
          "marketCap": 250000.0,
          "priceChange": {"m5": 15.0}
        },
        {
          "chainId": "solana",
          "dexId": "pumpswap",
          "baseToken": {"address": "$dumpMint", "symbol": "rug"},
          "liquidity": {"usd": 12000.0},
          "marketCap": 30000.0,
          "priceChange": {"m5": -18.0}
        }
      ]
    """.trimIndent()

    val candidates = SolanaTrendingFeedClient.parseDexScreenerPairs(
      rawJson = raw,
      targetPool = TargetPool.PUMPSWAP,
      maxMarketCapUsd = 100_000.0,
      maxResults = 6,
      nowMillis = 55_000L
    )

    assertEquals(2, candidates.size)
    assertEquals(strongMint, candidates[0].signal.contractAddress)
    assertEquals("TURBO", candidates[0].signal.symbol)
    assertEquals("PumpSwap", candidates[0].signal.pool)
    assertTrue(candidates[0].score > candidates[1].score)
  }

  @Test
  fun parsesAndRanksGeckoTerminalTrendingPools() {
    val winnerMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val steadyMint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val overMcMint = "6xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsY"
    val dumpMint = "5xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsX"

    val raw = """
      {
        "data": [
          {
            "id": "solana_pool0",
            "attributes": {
              "name": "SOL / USDC",
              "address": "PairSo2111111111111111111111111111111111111",
              "reserve_in_usd": "50000000.0",
              "market_cap_usd": "90000000000.0",
              "price_change_percentage": {"m5": "1.2", "h1": "2.0"},
              "transactions": {"m5": {"buys": 500, "sells": 400}},
              "volume_usd": {"m5": "180000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_So11111111111111111111111111111111111111112"}},
              "dex": {"data": {"id": "raydium"}}
            }
          },
          {
            "id": "solana_pool1",
            "attributes": {
              "name": "STEADY / SOL",
              "address": "9SteadyPair33333333333333333333333333333333",
              "reserve_in_usd": "14000.0",
              "fdv_usd": "42000.0",
              "price_change_percentage": {"m5": "3.0", "h1": "8.0"},
              "transactions": {"m5": {"buys": 18, "sells": 12}},
              "volume_usd": {"m5": "3000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$steadyMint"}},
              "dex": {"data": {"id": "pump-fun"}}
            }
          },
          {
            "id": "solana_pool2",
            "attributes": {
              "name": "${'$'}geckocat / SOL",
              "address": "7GeckoPair222222222222222222222222222222222",
              "reserve_in_usd": "25000.0",
              "market_cap_usd": "64000.0",
              "price_change_percentage": {"m5": "18.5", "h1": "32.0"},
              "transactions": {"m5": {"buys": 58, "sells": 14}},
              "volume_usd": {"m5": "12000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$winnerMint"}},
              "dex": {"data": {"id": "pumpswap"}}
            }
          },
          {
            "id": "solana_pool3",
            "attributes": {
              "name": "MEGA / SOL",
              "address": "6MegaPool4444444444444444444444444444444444",
              "reserve_in_usd": "90000.0",
              "market_cap_usd": "250000.0",
              "price_change_percentage": {"m5": "25.0"},
              "transactions": {"m5": {"buys": 120, "sells": 30}},
              "volume_usd": {"m5": "50000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$overMcMint"}},
              "dex": {"data": {"id": "pumpswap"}}
            }
          },
          {
            "id": "solana_pool4",
            "attributes": {
              "name": "RUGCAT / SOL",
              "address": "5RugPool55555555555555555555555555555555555",
              "reserve_in_usd": "11000.0",
              "market_cap_usd": "28000.0",
              "price_change_percentage": {"m5": "-16.0"},
              "transactions": {"m5": {"buys": 8, "sells": 40}},
              "volume_usd": {"m5": "4900.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$dumpMint"}},
              "dex": {"data": {"id": "pumpswap"}}
            }
          }
        ]
      }
    """.trimIndent()

    val candidates = SolanaTrendingFeedClient.parseGeckoTrendingPools(
      rawJson = raw,
      targetPool = TargetPool.PUMPSWAP,
      maxMarketCapUsd = 100_000.0,
      maxResults = 6,
      nowMillis = 77_000L,
      allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN)
    )

    assertEquals(2, candidates.size)
    assertEquals(winnerMint, candidates[0].signal.contractAddress)
    assertEquals("GECKOCAT", candidates[0].signal.symbol)
    assertEquals("PumpSwap", candidates[0].signal.pool)
    assertEquals("7GeckoPair222222222222222222222222222222222", candidates[0].signal.poolAddressHint)
    assertEquals(72, candidates[0].swapsCount)
    assertEquals("Pump.fun", candidates[1].signal.pool)
    assertTrue(candidates[0].score > candidates[1].score)
  }

  @Test
  fun blocksMeteoraAndOrcaWhenThreeSpecificPoolsSelected() {
    val pumpMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val meteoraMint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val orcaMint = "6xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsY"

    val raw = """
      {
        "data": [
          {
            "id": "solana_p1",
            "attributes": {
              "name": "PUMPY / SOL",
              "address": "7GeckoPair222222222222222222222222222222222",
              "reserve_in_usd": "20000.0",
              "market_cap_usd": "45000.0",
              "price_change_percentage": {"m5": "10.0"},
              "transactions": {"m5": {"buys": 30, "sells": 8}},
              "volume_usd": {"m5": "6000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$pumpMint"}},
              "dex": {"data": {"id": "pumpswap"}}
            }
          },
          {
            "id": "solana_p2",
            "attributes": {
              "name": "DOLLY / SOL",
              "address": "8MetPair33333333333333333333333333333333333",
              "reserve_in_usd": "22000.0",
              "market_cap_usd": "48000.0",
              "price_change_percentage": {"m5": "14.0"},
              "transactions": {"m5": {"buys": 40, "sells": 10}},
              "volume_usd": {"m5": "7000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$meteoraMint"}},
              "dex": {"data": {"id": "meteora-dbc"}}
            }
          },
          {
            "id": "solana_p3",
            "attributes": {
              "name": "ORCACAT / SOL",
              "address": "9OrcaPair4444444444444444444444444444444444",
              "reserve_in_usd": "25000.0",
              "market_cap_usd": "50000.0",
              "price_change_percentage": {"m5": "16.0"},
              "transactions": {"m5": {"buys": 45, "sells": 9}},
              "volume_usd": {"m5": "8000.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$orcaMint"}},
              "dex": {"data": {"id": "orca"}}
            }
          }
        ]
      }
    """.trimIndent()

    val specificThree = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN, TargetPool.RAYDIUM)
    val filtered = SolanaTrendingFeedClient.parseGeckoTrendingPools(
      rawJson = raw,
      targetPool = TargetPool.PUMPSWAP,
      maxMarketCapUsd = 100_000.0,
      maxResults = 6,
      nowMillis = 77_000L,
      allowedPools = specificThree
    )
    assertEquals(listOf(pumpMint), filtered.map { it.signal.contractAddress })

    val allAllowed = SolanaTrendingFeedClient.parseGeckoTrendingPools(
      rawJson = raw,
      targetPool = TargetPool.ALL,
      maxMarketCapUsd = 100_000.0,
      maxResults = 6,
      nowMillis = 77_000L,
      allowedPools = setOf(TargetPool.ALL)
    )
    assertEquals(3, allAllowed.size)
  }
}
