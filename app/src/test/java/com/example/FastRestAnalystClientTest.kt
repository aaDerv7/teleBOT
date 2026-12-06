package com.example

import com.example.domain.model.AgentConfig
import com.example.engine.AnalystDecision
import com.example.engine.FastRestAnalystClient
import com.example.engine.GmgnSignalMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FastRestAnalystClientTest {

  @Test
  fun parsesDexScreenerTokenSnapshotWithPumpSwapPriorityAnd5mChange() {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val json = """
      [
        {
          "chainId": "solana",
          "dexId": "meteora",
          "pairAddress": "PoolMeteora111",
          "baseToken": {"address": "$mint", "symbol": "fast", "name": "Fast Coin"},
          "priceUsd": "0.000045",
          "liquidity": {"usd": 20000.0},
          "marketCap": 45000.0,
          "txns": {"m5": {"buys": 55, "sells": 15}},
          "volume": {"h24": 120000.0},
          "priceChange": {"m5": 14.5}
        },
        {
          "chainId": "solana",
          "dexId": "pumpswap",
          "pairAddress": "PoolPump111",
          "baseToken": {"address": "$mint", "symbol": "fast", "name": "Fast Coin"},
          "priceUsd": "0.000048",
          "liquidity": {"usd": 19500.0},
          "marketCap": 48000.0,
          "txns": {"m5": {"buys": 68, "sells": 14}},
          "volume": {"h24": 150000.0},
          "priceChange": {"m5": 16.2}
        }
      ]
    """.trimIndent()

    val parsed = FastRestAnalystClient.parseDexScreenerTokenSnapshot(json, mint)!!
    assertEquals("FAST", parsed.info.symbol)
    assertEquals("PumpSwap", parsed.pool.dexName)
    assertEquals("PoolPump111", parsed.pool.poolAddress)
    assertEquals(19500.0, parsed.info.liquidity, 0.01)
    assertEquals(48000.0, parsed.marketCapUsd, 0.01)
    assertEquals(68, parsed.info.buysCount)
    assertEquals(14, parsed.info.sellsCount)
    assertEquals(16.2, parsed.info.priceChange5mPct ?: 0.0, 0.01)
  }

  @Test
  fun parsesSafeAndDangerRugCheckReports() {
    val safeJson = """
      {
        "mintAuthority": null,
        "freezeAuthority": null,
        "creatorBalance": 0,
        "score_normalised": 4,
        "token": {"supply": 1000000000000000, "decimals": 6},
        "topHolders": [
          {"address": "PoolPump111", "pct": 35.0},
          {"address": "HolderA", "pct": 5.5},
          {"address": "HolderB", "pct": 4.5}
        ],
        "markets": [
          {"lp": {"lpLockedPct": 98.5}}
        ],
        "risks": []
      }
    """.trimIndent()

    val safe = FastRestAnalystClient.parseRugCheckReport(safeJson, excludePoolAddress = "PoolPump111")!!
    assertTrue(safe.hasSecurityFields)
    assertEquals("SAFE", safe.security.devRiskStatus)
    assertFalse(safe.security.isMintable)
    assertFalse(safe.security.isFreezable)
    assertTrue(safe.security.isLpBurned)
    assertEquals(10.0, safe.security.top10HolderPercent, 0.01)
    assertEquals(0.0, safe.devHoldingPercent, 0.01)
    assertEquals(1_000_000_000.0, safe.totalSupply, 1.0)

    val dangerJson = """
      {
        "mintAuthority": "MintAuth111111111111111111111111111111111",
        "freezeAuthority": null,
        "score_normalised": 12,
        "token": {"supply": 1000000000000000, "decimals": 6},
        "topHolders": [{"address": "HolderA", "pct": 8.0}],
        "risks": [{"level": "danger", "name": "Mutable mint"}]
      }
    """.trimIndent()

    val danger = FastRestAnalystClient.parseRugCheckReport(dangerJson)!!
    assertTrue(danger.hasSecurityFields)
    assertTrue(danger.security.isMintable)
    assertEquals("DANGER", danger.security.devRiskStatus)
    assertTrue(danger.security.rugRatio >= 50.0)
  }

  @Test
  fun fastRestTwoModuleSnapshotMapsZeroKlineCleanTokenToBuyAndRejects5mDump() {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val cleanInfo = TokenInfo(
      symbol = "ZOOM",
      name = "Zoom Sol",
      price = 0.00005,
      liquidity = 22_000.0,
      totalSupply = 1_000_000_000.0,
      volume24h = 90_000.0,
      buysCount = 72,
      sellsCount = 18,
      devAddress = "",
      devHoldingPercent = 0.0,
      priceChange5mPct = 15.0
    )
    val statuses = listOf(
      EndpointFetchStatus("info", "TokenInfo & Pool", "https://api.dexscreener.com", 200, ok = true, hasData = true, contractAddress = mint),
      EndpointFetchStatus("security", "Security", "https://api.rugcheck.xyz", 200, ok = true, hasData = true, contractAddress = mint)
    )
    val cleanResult = TokenAnalysisResult(
      contractAddress = mint,
      info = cleanInfo,
      pool = TokenPool(poolAddress = "PoolPump111", dexName = "PumpSwap", liquidityDepthUsd = 22_000.0),
      security = TokenSecurity(
        rugRatio = 4.0,
        top10HolderPercent = 12.0,
        devRiskStatus = "SAFE",
        isMintable = false,
        isFreezable = false,
        isLpBurned = true
      ),
      analysisSource = "FAST_REST",
      snapshotStatus = SnapshotStatus.DONE,
      snapshotCompletedModules = 2,
      snapshotTotalModules = 2,
      snapshotElapsedMs = 340L,
      completedModuleNames = setOf("TokenInfo & Pool", "Security"),
      endpointStatuses = statuses
    )
    val cleanOutcome = SnapshotOutcome(
      mint = mint,
      result = cleanResult,
      isTimeout = false,
      didError = false,
      elapsedMs = 340L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = statuses
    )

    val passEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "ZOOM",
      fallbackPool = "PumpSwap",
      outcome = cleanOutcome,
      config = AgentConfig(fastScalpEnabled = false)
    )

    assertEquals(AnalystDecision.PASS, passEval.decision)
    assertEquals("BUY", passEval.signalAction)
    assertTrue(passEval.snapshotComplete)
    assertEquals("RugCheck", passEval.security?.source)
    assertEquals(0.0, passEval.security?.devHoldingPct ?: -1.0, 0.01)

    val dumpOutcome = cleanOutcome.copy(
      result = cleanResult.copy(info = cleanInfo.copy(priceChange5mPct = -16.5, buysCount = 15, sellsCount = 60))
    )
    val dumpEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "ZOOM",
      fallbackPool = "PumpSwap",
      outcome = dumpOutcome,
      config = AgentConfig(fastScalpEnabled = true)
    )

    assertEquals(AnalystDecision.REJECTED, dumpEval.decision)
    assertEquals("SKIP", dumpEval.signalAction)
    assertTrue(dumpEval.reasons.any { it.contains("5m momentum", ignoreCase = true) })
  }
}
