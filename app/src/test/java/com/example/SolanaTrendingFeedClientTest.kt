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
  fun parsesAndRanksJupiterV2TrendingTokens() {
    val winnerMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val steadyMint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val overMcMint = "6xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsY"
    val dumpMint = "5xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsX"

    val raw = """
      [
        {
          "id": "So11111111111111111111111111111111111111112",
          "symbol": "SOL",
          "liquidity": 50000000.0,
          "mcap": 90000000000.0,
          "stats5m": {"priceChange": 1.2, "numBuys": 500, "numSells": 400, "buyVolume": 100000.0, "sellVolume": 80000.0}
        },
        {
          "id": "$steadyMint",
          "symbol": "steady",
          "liquidity": 14000.0,
          "mcap": 42000.0,
          "organicScore": 55.0,
          "firstPool": {"id": "9SteadyFirst33333333333333333333333333333333"},
          "stats5m": {"priceChange": 3.0, "numBuys": 18, "numSells": 12, "buyVolume": 2000.0, "sellVolume": 1000.0},
          "stats1h": {"priceChange": 8.0}
        },
        {
          "id": "$winnerMint",
          "symbol": "jupcat",
          "launchpad": "pump.fun",
          "graduatedPool": "7JupGrad222222222222222222222222222222222222",
          "liquidity": 25000.0,
          "mcap": 64000.0,
          "organicScore": 88.0,
          "stats5m": {"priceChange": 18.5, "numBuys": 58, "numSells": 14, "buyVolume": 9500.0, "sellVolume": 2500.0},
          "stats1h": {"priceChange": 32.0}
        },
        {
          "id": "$overMcMint",
          "symbol": "mega",
          "liquidity": 90000.0,
          "mcap": 250000.0,
          "stats5m": {"priceChange": 25.0, "numBuys": 120, "numSells": 30, "buyVolume": 40000.0, "sellVolume": 10000.0}
        },
        {
          "id": "$dumpMint",
          "symbol": "rugcat",
          "liquidity": 11000.0,
          "mcap": 28000.0,
          "stats5m": {"priceChange": -16.0, "numBuys": 8, "numSells": 40, "buyVolume": 400.0, "sellVolume": 4500.0}
        }
      ]
    """.trimIndent()

    val candidates = SolanaTrendingFeedClient.parseJupiterTrendingTokens(
      rawJson = raw,
      targetPool = TargetPool.PUMPSWAP,
      maxMarketCapUsd = 100_000.0,
      maxResults = 6,
      nowMillis = 77_000L
    )

    assertEquals(2, candidates.size)
    assertEquals(winnerMint, candidates[0].signal.contractAddress)
    assertEquals("JUPCAT", candidates[0].signal.symbol)
    assertEquals("PumpSwap", candidates[0].signal.pool)
    assertEquals("7JupGrad222222222222222222222222222222222222", candidates[0].signal.poolAddressHint)
    assertEquals(72, candidates[0].swapsCount)
    assertTrue(candidates[0].score > candidates[1].score)
  }
}
