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
  fun parsesGeckoTerminalTrendingPoolsWithIncludedTokenSymbol() {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val raw = """
      {
        "data": [
          {
            "id": "solana_pool1",
            "attributes": {
              "address": "PoolGecko111111111111111111111111111111111",
              "name": "GECKO / SOL",
              "reserve_in_usd": "19500.5",
              "market_cap_usd": "58000.0",
              "price_change_percentage": {"m5": "14.5", "h1": "28.0"},
              "transactions": {"m5": {"buys": 44, "sells": 12}},
              "volume_usd": {"m5": "9200.0"}
            },
            "relationships": {
              "base_token": {"data": {"id": "solana_$mint"}},
              "dex": {"data": {"id": "pumpswap"}}
            }
          }
        ],
        "included": [
          {
            "id": "solana_$mint",
            "type": "token",
            "attributes": {"symbol": "gecko"}
          }
        ]
      }
    """.trimIndent()

    val candidates = SolanaTrendingFeedClient.parseGeckoTerminalPools(
      rawJson = raw,
      targetPool = TargetPool.PUMPSWAP,
      maxMarketCapUsd = 100_000.0
    )

    assertEquals(1, candidates.size)
    assertEquals(mint, candidates[0].signal.contractAddress)
    assertEquals("GECKO", candidates[0].signal.symbol)
    assertEquals("PumpSwap", candidates[0].signal.pool)
  }
}
