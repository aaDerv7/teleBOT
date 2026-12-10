package com.example

import com.example.domain.model.AgentConfig
import com.example.domain.model.TargetPool
import com.example.engine.AnalystDecision
import com.example.engine.GmgnSignalMapper
import com.example.engine.MarketRegime
import org.junit.Assert.*
import org.junit.Test

class GmgnSignalMapperTest {

  private fun completeCleanResult(mint: String = "So11111111111111111111111111111111111111112"): TokenAnalysisResult {
    val now = 1_700_000_000_000L
    return TokenAnalysisResult(
      contractAddress = mint,
      info = TokenInfo(
        symbol = "PEPE",
        name = "Pepe Sol",
        price = 0.00005,
        liquidity = 25_000.0,
        totalSupply = 1_000_000_000.0,
        volume24h = 80_000.0,
        buysCount = 140,
        sellsCount = 60,
        holderCount = 420,
        devAddress = "DevWallet1111111111111111111111111111111111",
        devHoldingPercent = 1.5
      ),
      pool = TokenPool(
        poolAddress = "PoolAddr1111111111111111111111111111111111",
        dexName = "PumpSwap",
        baseReserve = 200_000_000.0,
        quoteReserve = 85.0,
        liquidityDepthUsd = 25_000.0
      ),
      security = TokenSecurity(
        rugRatio = 5.0,
        top10HolderPercent = 14.0,
        devRiskStatus = "SAFE",
        isMintable = false,
        isFreezable = false,
        isLpBurned = true
      ),
      kline = MarketKline(
        candles = (0 until 6).map { i ->
          val base = 0.0000500 + i * 0.0000004
          Candle(
            timestamp = now + i * 60_000L,
            open = base,
            high = base * 1.008,
            low = base * 0.998,
            close = base * 1.005,
            volume = 4_000.0 + i * 500.0
          )
        }
      ),
      signals = listOf(
        MarketSignal(
          id = "SM_1",
          type = SignalType.SMART_MONEY_BUY,
          title = "Smart Money Buy ($1.5K)",
          description = "Smart money entered",
          amountUsd = 1_500.0,
          price = 0.00005
        )
      ),
      holders = listOf(
        TokenHolder(address = "Holder1111111111111111111111111111111111111", holdingPercent = 3.5, isSmartMoney = true),
        TokenHolder(address = "Holder2222222222222222222222222222222222222", holdingPercent = 2.0, isSniper = true)
      ),
      traders = listOf(
        TokenTrader(address = "Trader1111111111111111111111111111111111111", realizedPnl = 1_200.0, unrealizedPnl = 800.0, isSmartMoney = true, txCount = 4),
        TokenTrader(address = "Trader2222222222222222222222222222222222222", realizedPnl = 300.0, unrealizedPnl = 100.0, isSmartMoney = false, txCount = 2)
      ),
      snapshotStatus = SnapshotStatus.DONE,
      snapshotCompletedModules = 3,
      snapshotTotalModules = 3,
      snapshotElapsedMs = 2_400L,
      completedModuleNames = setOf("TokenInfo & Pool", "Security", "Kline 1m")
    )
  }

  private fun completeStatuses(mint: String) = listOf(
    EndpointFetchStatus("info", "TokenInfo & Pool", "https://gmgn.ai", 200, ok = true, hasData = true, contractAddress = mint),
    EndpointFetchStatus("security", "Security", "https://gmgn.ai", 200, ok = true, hasData = true, contractAddress = mint),
    EndpointFetchStatus("kline", "Kline 1m", "https://gmgn.ai", 200, ok = true, hasData = true, contractAddress = mint)
  )

  @Test
  fun cleanCompleteSnapshotMapsToBuyWithPositiveEvAndLowRisk() {
    val result = completeCleanResult()
    val outcome = SnapshotOutcome(
      mint = result.contractAddress,
      result = result,
      isTimeout = false,
      didError = false,
      elapsedMs = 2_400L,
      completedModules = 3,
      totalModules = 3,
      endpointStatuses = completeStatuses(result.contractAddress)
    )
    val config = AgentConfig(targetPool = TargetPool.PUMPSWAP, maxMarketCapUsd = 100_000.0)

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = result.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = config
    )

    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals("BUY", mapped.signalAction)
    assertTrue(mapped.snapshotComplete)
    assertEquals(6, mapped.klineCandleCount)
    assertTrue((mapped.klineMomentumPct ?: 0.0) > 0.0)
    assertEquals(MarketRegime.BULLISH_MOMENTUM, mapped.marketFeatures.regime)
    assertEquals(0, mapped.topTradersCount)
    assertEquals(null, mapped.topTradersNetPnlUsd)
    assertEquals(0, mapped.profitableTradersCount)
    assertEquals(0, mapped.smartMoneyTradersCount)
    assertTrue(mapped.compositeRiskScore < 20.0)
    assertTrue(mapped.expectedEvPct > 0.0)
  }

  @Test
  fun legacyHoldersSniperAndBundlerDataDoesNotGateThreeModuleSnapshot() {
    val base = completeCleanResult()
    val holders = (1..7).map { i ->
      TokenHolder(
        address = "Sniper$i" + "11111111111111111111111111111111111",
        holdingPercent = 3.0,
        isSniper = true,
        isBundler = i <= 4
      )
    }
    val risky = base.copy(holders = holders)
    val outcome = SnapshotOutcome(
      mint = risky.contractAddress,
      result = risky,
      isTimeout = false,
      didError = false,
      elapsedMs = 3_100L,
      completedModules = 3,
      totalModules = 3,
      endpointStatuses = completeStatuses(risky.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = risky.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(maxSnipersCount = 5, maxInsiderBundlePct = 10.0)
    )

    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals("BUY", mapped.signalAction)
    assertFalse(mapped.reasons.any { it.contains("Snipers", ignoreCase = true) })
    assertFalse(mapped.reasons.any { it.contains("Bundler", ignoreCase = true) })
  }

  @Test
  fun timeoutPartialSnapshotBlocksAutoEntry() {
    val base = completeCleanResult().copy(
      kline = MarketKline(),
      traders = emptyList(),
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL,
      snapshotCompletedModules = 3
    )
    val statuses = completeStatuses(base.contractAddress).map { st ->
      if (st.key == "kline") st.copy(ok = false, hasData = false, httpStatus = 0) else st
    }
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = true,
      didError = false,
      elapsedMs = 10_000L,
      completedModules = 2,
      totalModules = 3,
      endpointStatuses = statuses
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = base.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(fastScalpEnabled = false)
    )

    assertEquals(AnalystDecision.PENDING, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertFalse(mapped.snapshotComplete)
    assertTrue(mapped.reasons.any { it.contains("incomplete", ignoreCase = true) })
  }

  @Test
  fun fastScalpQualifiesCleanInfoAndSecurityWhenKlineTimesOut() {
    val base = completeCleanResult().copy(
      kline = MarketKline(),
      traders = emptyList(),
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL,
      snapshotCompletedModules = 2
    )
    val statuses = completeStatuses(base.contractAddress).map { st ->
      if (st.key == "kline") st.copy(ok = false, hasData = false, httpStatus = 0) else st
    }
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = true,
      didError = false,
      elapsedMs = 4_200L,
      completedModules = 2,
      totalModules = 3,
      endpointStatuses = statuses
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = base.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(fastScalpEnabled = true)
    )

    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals("BUY", mapped.signalAction)
    assertFalse(mapped.snapshotComplete)
    assertTrue(mapped.expectedEvPct >= 0.0)
  }

  @Test
  fun fullAutoDoesNotEnableFastScalpWhenPreferenceIsOff() {
    val base = completeCleanResult().copy(
      kline = MarketKline(),
      traders = emptyList(),
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL,
      snapshotCompletedModules = 2
    )
    val statuses = completeStatuses(base.contractAddress).map { st ->
      if (st.key == "kline") st.copy(ok = false, hasData = false, httpStatus = 0) else st
    }
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = true,
      didError = false,
      elapsedMs = 4_200L,
      completedModules = 2,
      totalModules = 3,
      endpointStatuses = statuses
    )
    val config = AgentConfig(fullAutoModeEnabled = true)

    assertFalse(config.fastScalpEnabled)
    val mapped = GmgnSignalMapper.mapOutcome(
      mint = base.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = config
    )

    assertEquals(AnalystDecision.PENDING, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
  }

  @Test
  fun thinLiquidityWithPositiveMomentumStillPassesWithoutFixedDollarFloor() {
    val base = completeCleanResult()
    val thin = base.copy(
      info = base.info.copy(liquidity = 3_300.0),
      pool = base.pool.copy(liquidityDepthUsd = 3_300.0)
    )
    val outcome = SnapshotOutcome(
      mint = thin.contractAddress,
      result = thin,
      isTimeout = false,
      didError = false,
      elapsedMs = 2_600L,
      completedModules = 3,
      totalModules = 3,
      endpointStatuses = completeStatuses(thin.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = thin.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )

    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals("BUY", mapped.signalAction)
    assertFalse(mapped.reasons.any { it.contains("Liquidity", ignoreCase = true) })
  }

  @Test
  fun activeKlineDumpIsRejectedOnFirstEntry() {
    val now = 1_700_000_000_000L
    val base = completeCleanResult()
    val dumping = base.copy(
      info = base.info.copy(buysCount = 20, sellsCount = 85),
      kline = MarketKline(
        candles = listOf(
          Candle(now, 0.000050, 0.000051, 0.000046, 0.000046, 4_000.0),
          Candle(now + 60_000L, 0.000046, 0.000047, 0.000040, 0.000041, 6_000.0)
        )
      )
    )
    val outcome = SnapshotOutcome(
      mint = dumping.contractAddress,
      result = dumping,
      isTimeout = false,
      didError = false,
      elapsedMs = 2_400L,
      completedModules = 3,
      totalModules = 3,
      endpointStatuses = completeStatuses(dumping.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = dumping.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )

    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
  }
}
