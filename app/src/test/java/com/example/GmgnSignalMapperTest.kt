package com.example

import com.example.domain.model.AgentConfig
import com.example.domain.model.TargetPool
import com.example.engine.AnalystDecision
import com.example.engine.GmgnSignalMapper
import com.example.engine.MarketRegime
import org.junit.Assert.*
import org.junit.Test

class GmgnSignalMapperTest {

  private fun completeCleanResult(
    mint: String = "So11111111111111111111111111111111111111112",
    priceChange1mPct: Double? = 14.5
  ): TokenAnalysisResult {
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
        devHoldingPercent = 1.5,
        priceChange1mPct = priceChange1mPct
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
      analysisSource = "GMGN_DIRECT",
      snapshotStatus = SnapshotStatus.DONE,
      snapshotCompletedModules = 2,
      snapshotTotalModules = 2,
      snapshotElapsedMs = 340L,
      completedModuleNames = setOf("TokenInfo & Pool", "Security")
    )
  }

  private fun completeStatuses(mint: String) = listOf(
    EndpointFetchStatus("info", "GMGN Info & Pool", "https://gmgn.ai/api/v1/token_info/sol/$mint", 200, ok = true, hasData = true, contractAddress = mint),
    EndpointFetchStatus("security", "GMGN Security", "https://gmgn.ai/api/v1/token_info/sol/$mint", 200, ok = true, hasData = true, contractAddress = mint)
  )

  @Test
  fun cleanCompleteSnapshotMapsToBuyWithPositiveEvAndLowRisk() {
    val result = completeCleanResult()
    val outcome = SnapshotOutcome(
      mint = result.contractAddress,
      result = result,
      isTimeout = false,
      didError = false,
      elapsedMs = 340L,
      completedModules = 2,
      totalModules = 2,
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
    assertEquals(14.5, mapped.priceChange1mPct ?: 0.0, 0.01)
    assertEquals(MarketRegime.BULLISH_MOMENTUM, mapped.marketFeatures.regime)
    assertEquals(0, mapped.topTradersCount)
    assertEquals(null, mapped.topTradersNetPnlUsd)
    assertEquals(0, mapped.profitableTradersCount)
    assertEquals(0, mapped.smartMoneyTradersCount)
    assertTrue(mapped.compositeRiskScore < 20.0)
    assertTrue(mapped.expectedEvPct > 0.0)
  }

  @Test
  fun legacyHoldersSniperAndBundlerDataDoesNotGateTwoModuleSnapshot() {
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
      elapsedMs = 310L,
      completedModules = 2,
      totalModules = 2,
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
  fun partialSnapshotBlocksAutoEntry() {
    val base = completeCleanResult().copy(
      security = TokenSecurity(),
      traders = emptyList(),
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL,
      snapshotCompletedModules = 1,
      completedModuleNames = setOf("TokenInfo & Pool")
    )
    val statuses = completeStatuses(base.contractAddress).map { st ->
      if (st.key == "security") st.copy(ok = false, hasData = false, httpStatus = 200) else st
    }
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = true,
      didError = false,
      elapsedMs = 2_000L,
      completedModules = 1,
      totalModules = 2,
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
  fun fastScalpQualifiesCleanInfoAndSecurityWhenFlaggedTimeoutPartial() {
    val base = completeCleanResult().copy(
      traders = emptyList(),
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL,
      snapshotCompletedModules = 2
    )
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = true,
      didError = false,
      elapsedMs = 420L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(base.contractAddress)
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
      traders = emptyList(),
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL,
      snapshotCompletedModules = 2
    )
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = true,
      didError = false,
      elapsedMs = 420L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(base.contractAddress)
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
      elapsedMs = 260L,
      completedModules = 2,
      totalModules = 2,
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
  fun active1mDumpIsRejectedOnFirstEntry() {
    val base = completeCleanResult(priceChange1mPct = -16.5)
    val dumping = base.copy(
      info = base.info.copy(buysCount = 20, sellsCount = 85)
    )
    val outcome = SnapshotOutcome(
      mint = dumping.contractAddress,
      result = dumping,
      isTimeout = false,
      didError = false,
      elapsedMs = 240L,
      completedModules = 2,
      totalModules = 2,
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
    assertTrue(mapped.reasons.any { it.contains("1m change", ignoreCase = true) })
  }

  @Test
  fun nullTop10HolderRateInGmgnPayloadDoesNotBlockCleanEntry() {
    val base = completeCleanResult()
    val noTop10 = base.copy(
      security = base.security.copy(
        top10HolderPercent = 0.0,
        top10DataAvailable = false
      )
    )
    val rawJson = """{"code":0,"data":{"price":0.00005,"liquidity":25000,"total_supply":1000000000,"price_change_percent1m":14.5,"renounced_mint":true,"renounced_freeze_account":true,"top_10_holder_rate":null,"creator_token_status":"creator_close"}}"""
    val outcome = SnapshotOutcome(
      mint = noTop10.contractAddress,
      result = noTop10,
      isTimeout = false,
      didError = false,
      elapsedMs = 240L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(noTop10.contractAddress),
      rawPayloadJson = rawJson
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = noTop10.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(maxTop10HoldersPct = 30.0),
      securityJson = rawJson,
      infoJson = rawJson
    )

    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals("BUY", mapped.signalAction)
    assertNull(mapped.security?.top10HoldersPct)
    assertFalse(mapped.reasons.any { it.contains("Top 10 holder data unavailable", ignoreCase = true) })
  }

  @Test
  fun empty200PayloadMapsToSkippedWith200EmptyStatus() {
    val mint = "So11111111111111111111111111111111111111112"
    val statuses = listOf(
      EndpointFetchStatus("info", "GMGN Info & Pool", "https://gmgn.ai/api/v1/token_info/sol/$mint", 200, ok = false, hasData = false, contractAddress = mint),
      EndpointFetchStatus("security", "GMGN Security", "https://gmgn.ai/api/v1/token_info/sol/$mint", 200, ok = false, hasData = false, contractAddress = mint)
    )
    val outcome = SnapshotOutcome(
      mint = mint,
      result = TokenAnalysisResult(
        contractAddress = mint,
        snapshotStatus = SnapshotStatus.ERROR,
        snapshotCompletedModules = 0,
        snapshotTotalModules = 2,
        endpointStatuses = statuses
      ),
      isTimeout = false,
      didError = true,
      elapsedMs = 120L,
      completedModules = 0,
      totalModules = 2,
      endpointStatuses = statuses,
      isEmpty200 = true
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "EMPTY",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(fastScalpEnabled = true)
    )

    assertEquals(AnalystDecision.SKIPPED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertEquals("200_EMPTY", mapped.snapshotStatusLabel)
    assertFalse(mapped.snapshotComplete)
    assertTrue(mapped.reasons.any { it.contains("200 EMPTY", ignoreCase = true) })
  }

  @Test
  fun emptyAndNonZeroCodePayloadsAreDetectedAndMissing1mChangeStaysNull() {
    assertTrue(GmgnJsonAnalystParser.isEmptyOrNullGmgnPayload("""{"code":40010000,"msg":"not found","data":""}"""))
    assertTrue(GmgnJsonAnalystParser.isEmptyOrNullGmgnPayload("""{"code":-1,"msg":"error","data":{"price":1}}"""))
    assertFalse(GmgnJsonAnalystParser.isEmptyOrNullGmgnPayload("""{"code":0,"msg":"success","data":{"price":0.0001}}"""))

    val no1mResult = completeCleanResult(priceChange1mPct = null)
    val outcome = SnapshotOutcome(
      mint = no1mResult.contractAddress,
      result = no1mResult,
      isTimeout = false,
      didError = false,
      elapsedMs = 200L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(no1mResult.contractAddress)
    )
    val mapped = GmgnSignalMapper.mapOutcome(
      mint = no1mResult.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )
    assertNull(mapped.priceChange1mPct)
    assertNull(mapped.marketMomentumPct)
  }

  @Test
  fun isRenouncedAndAuthorityCheckedFlagsAvoidAuthorityDataUnavailable() {
    val base = completeCleanResult().copy(
      security = TokenSecurity(
        rugRatio = 2.0,
        top10HolderPercent = 14.0,
        devRiskStatus = "SAFE",
        isMintable = false,
        isFreezable = false,
        isLpBurned = true,
        top10DataAvailable = true,
        mintAuthorityChecked = true,
        freezeAuthorityChecked = true
      )
    )
    val rawJsonWithIsRenouncedOnly = """{"code":0,"data":{"price":0.00005,"liquidity":25000,"total_supply":1000000000,"price_change_percent1m":14.5,"is_renounced":true,"top_10_holder_rate":0.14,"creator_token_status":"creator_close"}}"""
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = false,
      didError = false,
      elapsedMs = 95L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(base.contractAddress),
      rawPayloadJson = rawJsonWithIsRenouncedOnly
    )
    val mapped = GmgnSignalMapper.mapOutcome(
      mint = base.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(requireMintDisabled = true, requireFreezeDisabled = true),
      securityJson = rawJsonWithIsRenouncedOnly,
      infoJson = rawJsonWithIsRenouncedOnly
    )
    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals(true, mapped.security?.mintDisabled)
    assertEquals(true, mapped.security?.freezeDisabled)
    assertFalse(mapped.reasons.any { it.contains("Mint authority data unavailable", ignoreCase = true) })
    assertFalse(mapped.reasons.any { it.contains("Freeze authority data unavailable", ignoreCase = true) })
  }

  @Test
  fun onChainAuthorityCheckedFlagsResolveWithoutGmgnAuthorityJsonKeys() {
    val base = completeCleanResult().copy(
      security = TokenSecurity(
        rugRatio = 2.0,
        top10HolderPercent = 14.0,
        devRiskStatus = "SAFE",
        isMintable = false,
        isFreezable = false,
        isLpBurned = true,
        top10DataAvailable = true,
        mintAuthorityChecked = true,
        freezeAuthorityChecked = true
      )
    )
    val rawJsonWithoutAuthorityKeys = """{"code":0,"data":{"price":0.00005,"liquidity":25000,"total_supply":1000000000,"price_change_percent1m":14.5,"top_10_holder_rate":0.14,"burn_status":"burn","creator_token_status":"creator_close"}}"""
    val outcome = SnapshotOutcome(
      mint = base.contractAddress,
      result = base,
      isTimeout = false,
      didError = false,
      elapsedMs = 88L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(base.contractAddress),
      rawPayloadJson = rawJsonWithoutAuthorityKeys
    )
    val mapped = GmgnSignalMapper.mapOutcome(
      mint = base.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(requireMintDisabled = true, requireFreezeDisabled = true),
      securityJson = rawJsonWithoutAuthorityKeys,
      infoJson = rawJsonWithoutAuthorityKeys
    )
    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals(true, mapped.security?.mintDisabled)
    assertEquals(true, mapped.security?.freezeDisabled)
    assertFalse(mapped.reasons.any { it.contains("Mint authority data unavailable", ignoreCase = true) })
    assertFalse(mapped.reasons.any { it.contains("Freeze authority data unavailable", ignoreCase = true) })
  }

  @Test
  fun meteoraPoolIsRejectedByStrictPumpOnlyFilter() {
    val base = completeCleanResult()
    val meteoraResult = base.copy(
      info = base.info.copy(symbol = "METE", liquidity = 45_000.0),
      pool = base.pool.copy(
        poolAddress = "MeteoraPool1111111111111111111111111111111",
        dexName = "Meteora",
        liquidityDepthUsd = 45_000.0
      )
    )
    val outcome = SnapshotOutcome(
      mint = meteoraResult.contractAddress,
      result = meteoraResult,
      isTimeout = false,
      didError = false,
      elapsedMs = 150L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(meteoraResult.contractAddress)
    )
    val strictPumpConfig = AgentConfig(
      targetPool = TargetPool.PUMPSWAP,
      allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = meteoraResult.contractAddress,
      fallbackSymbol = "METE",
      fallbackPool = "",
      outcome = outcome,
      config = strictPumpConfig
    )

    assertEquals("Meteora", mapped.market.pool)
    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertTrue(mapped.reasons.any { it.contains("excluded by filter", ignoreCase = true) })
  }

  @Test
  fun unknownPoolIsRejectedUnderStrictPumpOnlyFilter() {
    val base = completeCleanResult()
    val unknownPoolResult = base.copy(pool = base.pool.copy(dexName = "Unknown"))
    val outcome = SnapshotOutcome(
      mint = unknownPoolResult.contractAddress,
      result = unknownPoolResult,
      isTimeout = false,
      didError = false,
      elapsedMs = 140L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(unknownPoolResult.contractAddress)
    )
    val strictPumpConfig = AgentConfig(
      targetPool = TargetPool.PUMPSWAP,
      allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = unknownPoolResult.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "Unknown",
      outcome = outcome,
      config = strictPumpConfig
    )

    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertTrue(mapped.reasons.any { it.contains("excluded by filter", ignoreCase = true) })
  }

  @Test
  fun lowTotalTransactionCountIsRejected() {
    val base = completeCleanResult()
    val quiet = base.copy(
      info = base.info.copy(buysCount = 6, sellsCount = 5)
    )
    val outcome = SnapshotOutcome(
      mint = quiet.contractAddress,
      result = quiet,
      isTimeout = false,
      didError = false,
      elapsedMs = 150L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(quiet.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = quiet.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )

    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertTrue(mapped.reasons.any { it.contains("Low tx activity", ignoreCase = true) })
  }

  @Test
  fun lowBuyCountIsRejectedEvenWhenTotalTxMeetsMinimum() {
    val base = completeCleanResult()
    val sellHeavy = base.copy(
      info = base.info.copy(buysCount = 4, sellsCount = 10)
    )
    val outcome = SnapshotOutcome(
      mint = sellHeavy.contractAddress,
      result = sellHeavy,
      isTimeout = false,
      didError = false,
      elapsedMs = 150L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(sellHeavy.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = sellHeavy.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )

    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertTrue(mapped.reasons.any { it.contains("Low buy activity", ignoreCase = true) })
  }

  @Test
  fun zeroBuyTokenCannotBypassViaFastScalp() {
    val base = completeCleanResult().copy(
      snapshotStatus = SnapshotStatus.TIMEOUT_PARTIAL
    )
    val dead = base.copy(
      info = base.info.copy(buysCount = 0, sellsCount = 0)
    )
    val outcome = SnapshotOutcome(
      mint = dead.contractAddress,
      result = dead,
      isTimeout = true,
      didError = false,
      elapsedMs = 250L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(dead.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = dead.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(fastScalpEnabled = true)
    )

    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertTrue(mapped.reasons.any { it.contains("Low tx activity", ignoreCase = true) })
    assertTrue(mapped.reasons.any { it.contains("Low buy activity", ignoreCase = true) })
  }

  @Test
  fun flatTapeWithLowVolumeAndTinyMoveIsRejected() {
    val base = completeCleanResult(priceChange1mPct = 0.2)
    val flat = base.copy(
      info = base.info.copy(buysCount = 7, sellsCount = 5, volume24h = 120.0)
    )
    val outcome = SnapshotOutcome(
      mint = flat.contractAddress,
      result = flat,
      isTimeout = false,
      didError = false,
      elapsedMs = 150L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(flat.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = flat.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )

    assertEquals(AnalystDecision.REJECTED, mapped.decision)
    assertEquals("SKIP", mapped.signalAction)
    assertTrue(mapped.reasons.any { it.contains("Flat tape", ignoreCase = true) })
  }

  @Test
  fun boundaryActiveTokenWith12TxAnd5PlusBuysPasses() {
    val base = completeCleanResult(priceChange1mPct = 3.5)
    val boundary = base.copy(
      info = base.info.copy(buysCount = 7, sellsCount = 5, volume24h = 200.0)
    )
    val outcome = SnapshotOutcome(
      mint = boundary.contractAddress,
      result = boundary,
      isTimeout = false,
      didError = false,
      elapsedMs = 150L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = completeStatuses(boundary.contractAddress)
    )

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = boundary.contractAddress,
      fallbackSymbol = "PEPE",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig()
    )

    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals("BUY", mapped.signalAction)
    assertFalse(mapped.reasons.any { it.contains("Low tx activity", ignoreCase = true) })
    assertFalse(mapped.reasons.any { it.contains("Low buy activity", ignoreCase = true) })
    assertFalse(mapped.reasons.any { it.contains("Flat tape", ignoreCase = true) })
  }
}
