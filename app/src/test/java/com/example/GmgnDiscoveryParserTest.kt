package com.example

import com.example.domain.model.TargetPool
import com.example.engine.GmgnDiscoveryParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GmgnDiscoveryParserTest {

  @Test
  fun candidateFeedUrlMatcherRecognizesFrontpageEndpointsOnly() {
    assertTrue(GmgnDiscoveryParser.isCandidateFeedUrl("https://gmgn.ai/defi/quotation/v1/rank/sol/swaps/1m?orderby=volume"))
    assertTrue(GmgnDiscoveryParser.isCandidateFeedUrl("https://gmgn.ai/defi/quotation/v1/trenches/sol/list"))
    assertTrue(GmgnDiscoveryParser.isCandidateFeedUrl("https://gmgn.ai/api/v1/pump_rank/sol"))
    assertFalse(GmgnDiscoveryParser.isCandidateFeedUrl("https://gmgn.ai/api/v1/token_security_sol/So111"))
    assertFalse(GmgnDiscoveryParser.isCandidateFeedUrl("https://gmgn.ai/defi/quotation/v1/tokens/kline/sol/So111"))
  }

  @Test
  fun parserExtractsFiltersAndRanksFrontpageCandidates() {
    val strongMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val steadyMint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val honeypotMint = "4xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsW"
    val dumpingMint = "5xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsX"
    val highMcMint = "6xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsY"
    val raydiumMint = "8xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsZ"

    val payload = """
      {
        "code": 0,
        "data": {
          "rank": [
            {
              "address": "$steadyMint",
              "symbol": "steady",
              "launchpad": "pump_swap",
              "liquidity": 18000.0,
              "market_cap": 45000.0,
              "price_change_percent1m": 3.0,
              "price_change_percent5m": 8.0,
              "buys_1m": 25,
              "sells_1m": 15,
              "volume_1m": 4000.0,
              "smart_degen_count": 0
            },
            {
              "address": "$strongMint",
              "symbol": "rocket",
              "launchpad": "PumpSwap",
              "liquidity": 24000.0,
              "usd_market_cap": 65000.0,
              "price_change_percent1m": 18.0,
              "price_change_percent5m": 35.0,
              "buys_1m": 70,
              "sells_1m": 12,
              "volume_1m": 15000.0,
              "smart_degen_count": 3,
              "pool_address": "PoolHintRocket1111111111111111111111111111"
            },
            {
              "address": "$honeypotMint",
              "symbol": "scam",
              "launchpad": "PumpSwap",
              "is_honeypot": 1,
              "liquidity": 50000.0,
              "market_cap": 40000.0,
              "price_change_percent1m": 25.0
            },
            {
              "address": "$dumpingMint",
              "symbol": "dump",
              "launchpad": "PumpSwap",
              "liquidity": 20000.0,
              "market_cap": 30000.0,
              "price_change_percent1m": -15.0
            },
            {
              "address": "$highMcMint",
              "symbol": "whale",
              "launchpad": "PumpSwap",
              "liquidity": 120000.0,
              "market_cap": 250000.0,
              "price_change_percent1m": 12.0
            },
            {
              "address": "$raydiumMint",
              "symbol": "ray",
              "dex": "Raydium",
              "liquidity": 30000.0,
              "market_cap": 50000.0,
              "price_change_percent1m": 10.0
            },
            {
              "address": "So11111111111111111111111111111111111111112",
              "symbol": "SOL",
              "liquidity": 9999999.0,
              "market_cap": 10000.0
            }
          ]
        }
      }
    """.trimIndent()

    val candidates = GmgnDiscoveryParser.parseCandidates(
      rawJson = payload,
      targetPool = TargetPool.PUMPSWAP,
      maxMarketCapUsd = 100_000.0,
      maxResults = 5,
      nowMillis = 123_456L
    )

    assertEquals(2, candidates.size)
    assertEquals(strongMint, candidates[0].signal.contractAddress)
    assertEquals("ROCKET", candidates[0].signal.symbol)
    assertEquals("PumpSwap", candidates[0].signal.pool)
    assertEquals("PoolHintRocket1111111111111111111111111111", candidates[0].signal.poolAddressHint)
    assertEquals(123_456L, candidates[0].signal.firstSeenAtMs)
    assertEquals(steadyMint, candidates[1].signal.contractAddress)
    assertTrue(candidates[0].score > candidates[1].score)
  }
}
