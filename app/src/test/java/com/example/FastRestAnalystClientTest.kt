package com.example

import com.example.domain.model.AgentConfig
import com.example.domain.model.TargetPool
import com.example.engine.AnalystDecision
import com.example.engine.FastRestAnalystClient
import com.example.engine.GmgnSignalMapper
import kotlinx.coroutines.runBlocking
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

  private fun sampleGmgnJson(
    mint: String,
    symbol: String = "ZOOM",
    priceChange1mPct: Double = 16.4,
    devRisk: String? = null
  ): String {
    val devRiskField = if (devRisk != null) "\"dev_risk_status\": \"$devRisk\"," else ""
    return """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "address": "$mint",
          "symbol": "$symbol",
          "name": "Zoom Sol",
          "price": "0.00005",
          "liquidity": "24000.0",
          "total_supply": "1000000000",
          "volume_24h": "95000.0",
          "buys_1m": 74,
          "sells_1m": 16,
          "holder_count": 320,
          "price_change_percent1m": $priceChange1mPct,
          "pool_info": {
            "address": "PoolPump1111111111111111111111111111111111",
            "dex_name": "pump_amm",
            "liquidity": "24000.0"
          },
          "security": {
            $devRiskField
            "renounced_mint": true,
            "renounced_freeze_account": true,
            "top_10_holder_rate": 0.14,
            "rug_ratio": 0.04,
            "burn_status": "burn"
          },
          "dev": {
            "creator_address": "Creator1111111111111111111111111111111111",
            "creator_token_status": "creator_close",
            "creator_token_balance": "0"
          }
        }
      }
    """.trimIndent()
  }

  @Test
  fun singleGmgnTokenInfoRequestParsesInfoPoolSecurityAnd1mChange() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    var requestCount = 0
    var requestedUrl = ""
    var capturedHeaders: Map<String, String> = emptyMap()

    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ): FastRestAnalystClient.HttpOutcome {
        requestCount++
        requestedUrl = url
        capturedHeaders = headers
        return FastRestAnalystClient.HttpOutcome(
          body = sampleGmgnJson(mint, symbol = "ZOOM", priceChange1mPct = 16.4),
          httpCode = 200
        )
      }
    }

    val client = FastRestAnalystClient(customTransport = transport)
    val outcome = client.analyzeToken(mint = mint, fallbackSymbol = "ZOOM", fallbackPool = "PumpSwap")

    assertEquals(1, requestCount)
    assertEquals("https://gmgn.ai/api/v1/token_info/sol/$mint", requestedUrl)
    assertEquals("https://gmgn.ai", capturedHeaders["Origin"])
    assertEquals("https://gmgn.ai/sol/token/$mint", capturedHeaders["Referer"])
    assertTrue(capturedHeaders["User-Agent"].orEmpty().isNotBlank())

    assertFalse(outcome.didError)
    assertFalse(outcome.isEmpty200)
    assertEquals(2, outcome.completedModules)
    assertEquals(2, outcome.totalModules)
    assertEquals("ZOOM", outcome.result.info.symbol)
    assertEquals("PumpSwap", outcome.result.pool.dexName)
    assertEquals("PoolPump1111111111111111111111111111111111", outcome.result.pool.poolAddress)
    assertEquals(16.4, outcome.result.info.priceChange1mPct ?: 0.0, 0.01)
    assertEquals(0.0, outcome.result.info.devHoldingPercent, 0.01)
    assertEquals("SAFE", outcome.result.security.devRiskStatus)
    assertEquals(14.0, outcome.result.security.top10HolderPercent, 0.01)
    assertTrue(outcome.result.security.top10DataAvailable)
    assertTrue(outcome.result.security.isLpBurned)
    assertFalse(outcome.result.security.isMintable)
    assertFalse(outcome.result.security.isFreezable)

    val passEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "ZOOM",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(fastScalpEnabled = false)
    )
    assertEquals(AnalystDecision.PASS, passEval.decision)
    assertEquals("BUY", passEval.signalAction)
    assertTrue(passEval.snapshotComplete)
    assertEquals("GMGN", passEval.security?.source)
    assertEquals(16.4, passEval.priceChange1mPct ?: 0.0, 0.01)

    // Negative price_change_percent1m must parse cleanly and reject active dumps
    val dumpTransport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ) = FastRestAnalystClient.HttpOutcome(
        body = sampleGmgnJson(mint, symbol = "DUMP", priceChange1mPct = -16.5),
        httpCode = 200
      )
    }
    val dumpOutcome = FastRestAnalystClient(customTransport = dumpTransport).analyzeToken(mint = mint)
    assertEquals(-16.5, dumpOutcome.result.info.priceChange1mPct ?: 0.0, 0.01)
    val dumpEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "DUMP",
      fallbackPool = "PumpSwap",
      outcome = dumpOutcome,
      config = AgentConfig(fastScalpEnabled = true)
    )
    assertEquals(AnalystDecision.REJECTED, dumpEval.decision)
    assertEquals("SKIP", dumpEval.signalAction)
    assertTrue(dumpEval.reasons.any { it.contains("1m change", ignoreCase = true) })
  }

  @Test
  fun http403TriggersRefreshSessionAndRetriesOnce() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    var requestCount = 0
    var refreshCount = 0

    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ): FastRestAnalystClient.HttpOutcome {
        requestCount++
        return if (requestCount == 1) {
          FastRestAnalystClient.HttpOutcome(body = "Forbidden", httpCode = 403)
        } else {
          FastRestAnalystClient.HttpOutcome(
            body = sampleGmgnJson(mint, symbol = "RETRYOK", priceChange1mPct = 11.2),
            httpCode = 200
          )
        }
      }

      override suspend fun refreshSession() {
        refreshCount++
      }
    }

    val outcome = FastRestAnalystClient(customTransport = transport).analyzeToken(mint = mint)
    assertEquals(1, refreshCount)
    assertEquals(2, requestCount)
    assertFalse(outcome.didError)
    assertEquals(2, outcome.completedModules)
    assertEquals("RETRYOK", outcome.result.info.symbol)
  }

  @Test
  fun http429Applies12SecondCooldownWithoutInternalRetry() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    var requestCount = 0
    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ): FastRestAnalystClient.HttpOutcome {
        requestCount++
        return FastRestAnalystClient.HttpOutcome(body = "Too Many Requests", httpCode = 429)
      }
    }

    val client = FastRestAnalystClient(customTransport = transport)
    val outcome = client.analyzeToken(mint = mint)

    assertEquals(1, requestCount)
    assertTrue(outcome.didError)
    assertEquals(SnapshotStatus.ERROR, outcome.result.snapshotStatus)
    assertEquals(429, outcome.endpointStatuses.first().httpStatus)
    assertTrue(client.currentCooldownRemainingMs() in 10_000L..FastRestAnalystClient.RATE_LIMIT_429_COOLDOWN_MS)

    // Consecutive 429 escalates to 24s to stop repeated GMGN burst-recovery loops
    client.analyzeToken(mint = mint)
    assertTrue(client.currentCooldownRemainingMs() in 20_000L..24_000L)
  }

  @Test
  fun http200EmptyNullAndCloudflareHtmlPayloadsMapTo200EmptySkipped() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val emptyBodies = listOf(
      "",
      "{\"code\":0,\"msg\":\"success\",\"data\":null}",
      "{\"code\":0,\"msg\":\"success\",\"data\":{}}",
      "<!DOCTYPE html><html><head><title>Just a moment...</title></head><body>cf_chl_opt</body></html>"
    )

    for (emptyBody in emptyBodies) {
      val transport = object : FastRestAnalystClient.GmgnTokenTransport {
        override suspend fun fetchTokenInfo(
          mint: String,
          url: String,
          headers: Map<String, String>
        ) = FastRestAnalystClient.HttpOutcome(body = emptyBody, httpCode = 200)
      }

      val outcome = FastRestAnalystClient(customTransport = transport).analyzeToken(mint = mint)
      assertTrue("Expected isEmpty200 for body=$emptyBody", outcome.isEmpty200)
      assertTrue(outcome.didError)
      assertEquals(0, outcome.completedModules)
      assertEquals(SnapshotStatus.ERROR, outcome.result.snapshotStatus)
      assertTrue(outcome.endpointStatuses.all { it.statusText.contains("200 EMPTY") })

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
      assertTrue(mapped.reasons.any { it.contains("200 EMPTY", ignoreCase = true) })
    }
  }

  @Test
  fun scoutFallbacksNeverFakeTokenInfoReadyWhenGmgnReturnsErrorCodeOrEmpty() = runBlocking {
    val mint = "2eqFvLZT11111111111111111111111111111VgETCH"
    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ) = FastRestAnalystClient.HttpOutcome(
        body = """{"code":40010000,"msg":"token info unavailable","data":""}""",
        httpCode = 200
      )
    }

    val outcome = FastRestAnalystClient(customTransport = transport).analyzeToken(
      mint = mint,
      fallbackSymbol = "BROK",
      fallbackPool = "PumpSwap",
      fallbackPriceUsd = 0.0004077,
      fallbackLiquidityUsd = 67_900.0,
      fallbackMarketCapUsd = 407_700.0,
      fallbackBuysCount = 45,
      fallbackSellsCount = 12,
      fallbackPriceChange1mPct = 5.0
    )

    assertTrue(outcome.isEmpty200)
    assertTrue(outcome.didError)
    assertEquals(0, outcome.completedModules)
    assertEquals(SnapshotStatus.ERROR, outcome.result.snapshotStatus)
    assertEquals(0.0, outcome.result.info.price, 0.0)
    assertEquals(0.0, outcome.result.info.liquidity, 0.0)

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "BROK",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(fastScalpEnabled = true)
    )
    assertEquals(AnalystDecision.SKIPPED, mapped.decision)
    assertEquals("200_EMPTY", mapped.snapshotStatusLabel)
    assertEquals(0.0, mapped.market.liquidityUsd, 0.0)
    assertEquals(null, mapped.priceChange1mPct)
  }

  @Test
  fun quotationTokenPayloadAndNotBurnStatusParseCleanly() = runBlocking {
    val mint = "2eqFvLZT11111111111111111111111111111VgETCH"
    val quotationJson = """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "token": {
            "address": "$mint",
            "symbol": "BROK",
            "name": "Brok",
            "price": 0.0004077,
            "price_1m": 0.00037,
            "liquidity": 67900.0,
            "total_supply": 1000000000,
            "buys_1m": 42,
            "sells_1m": 10,
            "top_10_holder_rate": 0.16,
            "renounced_mint": true,
            "renounced_freeze_account": true,
            "burn_status": "not_burn",
            "dev": {
              "creator_token_status": "creator_close",
              "creator_token_balance": "0"
            },
            "pool_info": {
              "address": "PoolBrok1111111111111111111111111111111111",
              "dex_name": "pump_amm",
              "liquidity": 67900.0
            }
          }
        }
      }
    """.trimIndent()
    val parsed = GmgnJsonAnalystParser.parseAndMerge(
      current = TokenAnalysisResult(contractAddress = mint),
      url = "https://gmgn.ai/defi/quotation/v1/tokens/sol/$mint",
      rawJson = quotationJson,
      previousPrice = 0.0
    )
    assertEquals("BROK", parsed.info.symbol)
    assertEquals(0.0004077, parsed.info.price, 1e-9)
    assertEquals(67900.0, parsed.info.liquidity, 0.1)
    assertEquals(10.189, parsed.info.priceChange1mPct ?: 0.0, 0.05)
    assertEquals(16.0, parsed.security.top10HolderPercent, 0.05)
    assertTrue(parsed.security.top10DataAvailable)
    assertFalse(parsed.security.isLpBurned)
    assertFalse(parsed.security.isMintable)
    assertFalse(parsed.security.isFreezable)
    assertTrue(parsed.security.mintAuthorityChecked)
    assertTrue(parsed.security.freezeAuthorityChecked)
  }

  @Test
  fun mutilWindowIsRenouncedPopulatesBothMintAndFreezeDisabled() = runBlocking {
    val mint = "2eqFvLZT11111111111111111111111111111VgETCH"
    val mutilJson = """
      {
        "code": 0,
        "msg": "success",
        "data": [
          {
            "address": "$mint",
            "symbol": "BROK",
            "name": "Brok",
            "liquidity": "45000",
            "total_supply": "1000000000",
            "price": {
              "price": "0.00005",
              "price_1m": "0.000044",
              "buys_1m": 32,
              "sells_1m": 8
            },
            "pool": {
              "address": "PoolBrok1111111111111111111111111111111111",
              "dex": "pump_amm",
              "liquidity": "45000"
            },
            "dev": {
              "creator_token_status": "creator_close",
              "creator_token_balance": "0"
            },
            "security": {
              "is_show_alert": false,
              "top_10_holder_rate": "0.14",
              "burn_ratio": "1",
              "burn_status": "burn",
              "is_renounced": true
            }
          }
        ]
      }
    """.trimIndent()
    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ) = FastRestAnalystClient.HttpOutcome(body = mutilJson, httpCode = 200)
    }

    val outcome = FastRestAnalystClient(customTransport = transport).analyzeToken(mint = mint)
    assertEquals(2, outcome.completedModules)
    assertTrue(outcome.result.security.mintAuthorityChecked)
    assertTrue(outcome.result.security.freezeAuthorityChecked)

    val mapped = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "BROK",
      fallbackPool = "PumpSwap",
      outcome = outcome,
      config = AgentConfig(requireMintDisabled = true, requireFreezeDisabled = true)
    )
    assertEquals(AnalystDecision.PASS, mapped.decision)
    assertEquals(true, mapped.security?.mintDisabled)
    assertEquals(true, mapped.security?.freezeDisabled)
    assertFalse(mapped.reasons.any { it.contains("Mint authority data unavailable", ignoreCase = true) })
    assertFalse(mapped.reasons.any { it.contains("Freeze authority data unavailable", ignoreCase = true) })
  }

  @Test
  fun warnSecurityPassesWhenNetEvIsPositiveAndRejectsExcludedPools() {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val statuses = listOf(
      EndpointFetchStatus("info", "GMGN Info & Pool", "https://gmgn.ai/api/v1/token_info/sol/$mint", 200, ok = true, hasData = true, contractAddress = mint),
      EndpointFetchStatus("security", "GMGN Security", "https://gmgn.ai/api/v1/token_info/sol/$mint", 200, ok = true, hasData = true, contractAddress = mint)
    )
    val baseResult = TokenAnalysisResult(
      contractAddress = mint,
      info = TokenInfo(
        symbol = "WARNOK",
        name = "Warn Good",
        price = 0.00005,
        liquidity = 28_000.0,
        totalSupply = 1_000_000_000.0,
        volume24h = 95_000.0,
        buysCount = 75,
        sellsCount = 15,
        priceChange1mPct = 14.0
      ),
      pool = TokenPool(poolAddress = "7PumpFun111111111111111111111111111111111111", dexName = "Pump.fun", liquidityDepthUsd = 28_000.0),
      security = TokenSecurity(
        rugRatio = 25.0,
        top10HolderPercent = 18.0,
        devRiskStatus = "WARN",
        isMintable = false,
        isFreezable = false,
        isLpBurned = false
      ),
      analysisSource = "GMGN_DIRECT",
      snapshotStatus = SnapshotStatus.DONE,
      snapshotCompletedModules = 2,
      snapshotTotalModules = 2,
      snapshotElapsedMs = 210L,
      completedModuleNames = setOf("TokenInfo & Pool", "Security"),
      endpointStatuses = statuses
    )
    val outcome = SnapshotOutcome(
      mint = mint,
      result = baseResult,
      isTimeout = false,
      didError = false,
      elapsedMs = 210L,
      completedModules = 2,
      totalModules = 2,
      endpointStatuses = statuses
    )

    // Warn + positive EV + Pump.fun in allowedPools -> PASS (straight to Sniper)
    val warnPass = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "WARNOK",
      fallbackPool = "Pump.fun",
      outcome = outcome,
      config = AgentConfig(
        targetPool = TargetPool.PUMPFUN,
        allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN)
      )
    )
    assertEquals(AnalystDecision.PASS, warnPass.decision)
    assertEquals("BUY", warnPass.signalAction)
    assertTrue(warnPass.expectedEvPct > 0.0)

    // Pump.fun excluded when only Raydium + PumpSwap selected -> REJECTED before Sniper/Risk
    val excludedPoolEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "WARNOK",
      fallbackPool = "Pump.fun",
      outcome = outcome,
      config = AgentConfig(
        targetPool = TargetPool.PUMPSWAP,
        allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.RAYDIUM)
      )
    )
    assertEquals(AnalystDecision.REJECTED, excludedPoolEval.decision)
    assertEquals("SKIP", excludedPoolEval.signalAction)
    assertTrue(excludedPoolEval.reasons.any { it.contains("excluded by filter", ignoreCase = true) })

    // Warn with negative EV stays blocked
    val negEvOutcome = outcome.copy(
      result = baseResult.copy(
        info = baseResult.info.copy(priceChange1mPct = -9.0, buysCount = 12, sellsCount = 18)
      )
    )
    val warnBlocked = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "WARNOK",
      fallbackPool = "Pump.fun",
      outcome = negEvOutcome,
      config = AgentConfig(targetPool = TargetPool.PUMPFUN, allowedPools = setOf(TargetPool.PUMPFUN))
    )
    assertFalse(warnBlocked.decision == AnalystDecision.PASS)
  }

  @Test
  fun onChainAuthorityLookupResolvesMissingGmgnAuthorityInSingleRequest() = runBlocking {
    val mint = "2eqFvLZT11111111111111111111111111111VgETCH"
    val gmgnJsonWithoutAuthority = """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "address": "$mint",
          "symbol": "FAST",
          "name": "Fast Token",
          "price": "0.00005",
          "liquidity": "30000",
          "total_supply": "1000000000",
          "buys_1m": 40,
          "sells_1m": 10,
          "price_change_percent1m": 14.5,
          "pool_info": {
            "address": "PoolFast1111111111111111111111111111111111",
            "dex_name": "pump_amm",
            "liquidity": "30000"
          },
          "dev": {
            "creator_token_status": "creator_close",
            "creator_token_balance": "0"
          },
          "security": {
            "top_10_holder_rate": 0.14,
            "burn_status": "burn"
          }
        }
      }
    """.trimIndent()
    var gmgnCalls = 0
    var rpcCalls = 0
    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ): FastRestAnalystClient.HttpOutcome {
        gmgnCalls++
        return FastRestAnalystClient.HttpOutcome(body = gmgnJsonWithoutAuthority, httpCode = 200)
      }
    }

    val renouncedClient = FastRestAnalystClient(
      customTransport = transport,
      onChainAuthorityLookup = {
        rpcCalls++
        FastRestAnalystClient.OnChainAuthorityInfo(isMintable = false, isFreezable = false, totalSupply = 1_000_000_000.0)
      }
    )
    val passOutcome = renouncedClient.analyzeToken(mint = mint, fallbackSymbol = "FAST")
    assertEquals(1, gmgnCalls)
    assertEquals(1, rpcCalls)
    assertEquals(2, passOutcome.completedModules)
    assertTrue(passOutcome.result.security.mintAuthorityChecked)
    assertTrue(passOutcome.result.security.freezeAuthorityChecked)
    assertFalse(passOutcome.result.security.isMintable)
    assertFalse(passOutcome.result.security.isFreezable)

    val passMapped = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "FAST",
      fallbackPool = "PumpSwap",
      outcome = passOutcome,
      config = AgentConfig(requireMintDisabled = true, requireFreezeDisabled = true)
    )
    assertEquals(AnalystDecision.PASS, passMapped.decision)
    assertEquals(true, passMapped.security?.mintDisabled)
    assertEquals(true, passMapped.security?.freezeDisabled)
    assertFalse(passMapped.reasons.any { it.contains("Mint authority data unavailable", ignoreCase = true) })
    assertFalse(passMapped.reasons.any { it.contains("Freeze authority data unavailable", ignoreCase = true) })

    // Repeat call hits in-memory authority cache (0 extra RPC calls)
    renouncedClient.analyzeToken(mint = mint, fallbackSymbol = "FAST")
    assertEquals(1, rpcCalls)

    // Active Mint/Freeze authority on-chain rejects token cleanly
    val dangerClient = FastRestAnalystClient(
      customTransport = transport,
      onChainAuthorityLookup = {
        FastRestAnalystClient.OnChainAuthorityInfo(isMintable = true, isFreezable = true)
      }
    )
    val dangerOutcome = dangerClient.analyzeToken(mint = mint, fallbackSymbol = "FAST")
    val dangerMapped = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "FAST",
      fallbackPool = "PumpSwap",
      outcome = dangerOutcome,
      config = AgentConfig(requireMintDisabled = true, requireFreezeDisabled = true)
    )
    assertEquals(AnalystDecision.REJECTED, dangerMapped.decision)
    assertTrue(dangerMapped.reasons.any { it.contains("Mint authority active", ignoreCase = true) })
    assertTrue(dangerMapped.reasons.any { it.contains("Freeze authority active", ignoreCase = true) })
  }

  @Test
  fun parseSolanaMintAccountRpcDecodesAuthoritiesAndTotalSupply() {
    val renouncedBody = """
      {
        "jsonrpc": "2.0",
        "result": {
          "context": { "slot": 123456 },
          "value": {
            "data": {
              "parsed": {
                "info": {
                  "mintAuthority": null,
                  "freezeAuthority": null,
                  "supply": "1000000000000000",
                  "decimals": 6
                }
              }
            }
          }
        },
        "id": 1
      }
    """.trimIndent()
    val renounced = FastRestAnalystClient.parseSolanaMintAccountRpc(renouncedBody)
    assertEquals(false, renounced?.isMintable)
    assertEquals(false, renounced?.isFreezable)
    assertEquals(1_000_000_000.0, renounced?.totalSupply ?: 0.0, 0.01)

    val activeBody = """
      {
        "jsonrpc": "2.0",
        "result": {
          "value": {
            "data": {
              "parsed": {
                "info": {
                  "mintAuthority": "MintAuth1111111111111111111111111111111111",
                  "freezeAuthority": "FreezeAuth11111111111111111111111111111111",
                  "supply": "500000000000",
                  "decimals": 9
                }
              }
            }
          }
        },
        "id": 1
      }
    """.trimIndent()
    val active = FastRestAnalystClient.parseSolanaMintAccountRpc(activeBody)
    assertEquals(true, active?.isMintable)
    assertEquals(true, active?.isFreezable)
    assertEquals(500.0, active?.totalSupply ?: 0.0, 0.01)

    assertEquals(null, FastRestAnalystClient.parseSolanaMintAccountRpc("""{"error":{"code":429,"message":"Too many requests"}}"""))
    assertEquals(null, FastRestAnalystClient.parseSolanaMintAccountRpc(""))
    assertEquals("https://api.mainnet-beta.solana.com", FastRestAnalystClient.SOLANA_MAINNET_BETA_RPC_URL)
    assertEquals(200L, FastRestAnalystClient.RPC_MIN_INTERVAL_MS)
  }

  @Test
  fun parallelAuthorityLookupRunsConcurrentlyWithoutWaitingForGmgn() = runBlocking {
    val mint = "2eqFvLZT11111111111111111111111111111VgETCH"
    val gmgnJsonWithoutAuthority = """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "address": "$mint",
          "symbol": "PAR",
          "name": "Parallel Token",
          "price": "0.00005",
          "liquidity": "30000",
          "total_supply": "1000000000",
          "buys_1m": 40,
          "sells_1m": 10,
          "price_change_percent1m": 14.5,
          "pool_info": {
            "address": "PoolPar1111111111111111111111111111111111",
            "dex_name": "pump_amm",
            "liquidity": "30000"
          },
          "dev": {
            "creator_token_status": "creator_close",
            "creator_token_balance": "0"
          },
          "security": {
            "top_10_holder_rate": 0.14,
            "burn_status": "burn"
          }
        }
      }
    """.trimIndent()
    var rpcStartedBeforeGmgnFinished = false
    var gmgnFinished = false
    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ): FastRestAnalystClient.HttpOutcome {
        kotlinx.coroutines.delay(50L)
        gmgnFinished = true
        return FastRestAnalystClient.HttpOutcome(body = gmgnJsonWithoutAuthority, httpCode = 200)
      }
    }

    val outcome = FastRestAnalystClient(
      customTransport = transport,
      onChainAuthorityLookup = {
        rpcStartedBeforeGmgnFinished = !gmgnFinished
        FastRestAnalystClient.OnChainAuthorityInfo(isMintable = false, isFreezable = false, totalSupply = 1_000_000_000.0)
      }
    ).analyzeToken(mint = mint, fallbackSymbol = "PAR")

    assertTrue(rpcStartedBeforeGmgnFinished)
    assertTrue(outcome.result.security.mintAuthorityChecked)
    assertTrue(outcome.result.security.freezeAuthorityChecked)
    assertFalse(outcome.result.security.isMintable)
    assertFalse(outcome.result.security.isFreezable)
  }

  @Test
  fun adaptivePacingSlowsDownOn429AndRecoversAfterClean2xx() = runBlocking {
    val mint = "2eqFvLZT11111111111111111111111111111VgETCH"
    var nextCode = 429
    val transport = object : FastRestAnalystClient.GmgnTokenTransport {
      override suspend fun fetchTokenInfo(
        mint: String,
        url: String,
        headers: Map<String, String>
      ) = if (nextCode == 429) {
        FastRestAnalystClient.HttpOutcome(body = "Too Many Requests", httpCode = 429)
      } else {
        FastRestAnalystClient.HttpOutcome(body = sampleGmgnJson(mint, symbol = "REC"), httpCode = 200)
      }
    }

    val client = FastRestAnalystClient(customTransport = transport)
    assertEquals(FastRestAnalystClient.MIN_PACING_DELAY_MS, client.currentMinPacingIntervalMs())

    client.analyzeToken(mint = mint)
    val slowedOnce = client.currentMinPacingIntervalMs()
    assertEquals(FastRestAnalystClient.MIN_PACING_DELAY_MS + FastRestAnalystClient.ADAPTIVE_PENALTY_STEP_MS, slowedOnce)
    assertTrue(client.recommendedPacingDelayMs() >= slowedOnce)

    nextCode = 200
    repeat(FastRestAnalystClient.ADAPTIVE_RECOVERY_SUCCESS_COUNT) {
      client.analyzeToken(mint = mint)
    }
    assertEquals(FastRestAnalystClient.MIN_PACING_DELAY_MS, client.currentMinPacingIntervalMs())
  }

  @Test
  fun missingDexDefaultsToUnknownInsteadOfPumpSwapAndDbcMapsToMeteora() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val jsonNoDex = """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "address": "$mint",
          "symbol": "NODEX",
          "price": 0.0001,
          "liquidity": 25000.0,
          "total_supply": 1000000000.0,
          "renounced_mint": true,
          "renounced_freeze_account": true
        }
      }
    """.trimIndent()
    val noDexClient = FastRestAnalystClient(
      customTransport = object : FastRestAnalystClient.GmgnTokenTransport {
        override suspend fun fetchTokenInfo(mint: String, url: String, headers: Map<String, String>) =
          FastRestAnalystClient.HttpOutcome(body = jsonNoDex, httpCode = 200)
      }
    )
    val noDexOutcome = noDexClient.analyzeToken(mint = mint, fallbackSymbol = "NODEX")
    assertEquals("Unknown", noDexOutcome.result.pool.dexName)

    val jsonDbc = """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "address": "$mint",
          "symbol": "DBC",
          "price": 0.0001,
          "liquidity": 35000.0,
          "total_supply": 1000000000.0,
          "launchpad": "pump",
          "renounced_mint": true,
          "renounced_freeze_account": true,
          "pool_info": {
            "pool_address": "DbcPool11111111111111111111111111111111111",
            "dex_type": "meteora_dbc",
            "liquidity": 35000.0
          }
        }
      }
    """.trimIndent()
    val dbcClient = FastRestAnalystClient(
      customTransport = object : FastRestAnalystClient.GmgnTokenTransport {
        override suspend fun fetchTokenInfo(mint: String, url: String, headers: Map<String, String>) =
          FastRestAnalystClient.HttpOutcome(body = jsonDbc, httpCode = 200)
      }
    )
    val dbcOutcome = dbcClient.analyzeToken(mint = mint, fallbackSymbol = "DBC")
    assertEquals("Meteora", dbcOutcome.result.pool.dexName)

    val strictPumpConfig = AgentConfig(
      targetPool = TargetPool.PUMPSWAP,
      allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN)
    )
    val dbcEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "DBC",
      fallbackPool = "",
      outcome = dbcOutcome,
      config = strictPumpConfig,
      securityJson = jsonDbc,
      infoJson = jsonDbc
    )
    assertEquals("Meteora", dbcEval.market.pool)
    assertEquals(AnalystDecision.REJECTED, dbcEval.decision)
    assertEquals("SKIP", dbcEval.signalAction)
    assertTrue(dbcEval.reasons.any { it.contains("excluded by filter", ignoreCase = true) })

    val noDexEval = GmgnSignalMapper.mapOutcome(
      mint = mint,
      fallbackSymbol = "NODEX",
      fallbackPool = "",
      outcome = noDexOutcome,
      config = strictPumpConfig,
      securityJson = jsonNoDex,
      infoJson = jsonNoDex
    )
    assertEquals("Unknown", noDexEval.market.pool)
    assertEquals(AnalystDecision.REJECTED, noDexEval.decision)
    assertEquals("SKIP", noDexEval.signalAction)
  }

  @Test
  fun analyzeTokensBatchSendsSingleGmgnRequestIsolatesTokensAndRejectsMeteora() = runBlocking {
    val pumpMint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val meteoraMint = "9zMMvK3P111111111111111111111111111111111Met"
    val missingMint = "3mSSing111111111111111111111111111111111Miss"

    val batchJson = """
      {
        "code": 0,
        "msg": "success",
        "data": [
          {
            "address": "$pumpMint",
            "symbol": "PUMPOK",
            "name": "Pump Okay",
            "price": "0.00005",
            "liquidity": "32000",
            "total_supply": "1000000000",
            "buys_1m": 60,
            "sells_1m": 12,
            "price_change_percent1m": 14.5,
            "pool": {
              "address": "PoolPump1111111111111111111111111111111111",
              "dex": "pump_amm",
              "liquidity": "32000"
            },
            "dev": {
              "creator_token_status": "creator_close",
              "creator_token_balance": "0"
            },
            "security": {
              "top_10_holder_rate": "0.14",
              "burn_status": "burn"
            }
          },
          {
            "address": "$meteoraMint",
            "symbol": "METBAD",
            "name": "Meteora Coin",
            "price": "0.00009",
            "liquidity": "55000",
            "total_supply": "1000000000",
            "buys_1m": 80,
            "sells_1m": 15,
            "price_change_percent1m": 22.0,
            "launchpad": "pump",
            "pool": {
              "address": "PoolMet11111111111111111111111111111111111",
              "dex": "meteora_dlmm",
              "liquidity": "55000"
            },
            "dev": {
              "creator_token_status": "creator_close",
              "creator_token_balance": "0"
            },
            "security": {
              "top_10_holder_rate": "0.12",
              "burn_status": "burn",
              "renounced_mint": true,
              "renounced_freeze_account": true
            }
          }
        ]
      }
    """.trimIndent()

    var gmgnRequests = 0
    var requestedUrl = ""
    val authorityCalls = mutableListOf<String>()

    val client = FastRestAnalystClient(
      customTransport = object : FastRestAnalystClient.GmgnTokenTransport {
        override suspend fun fetchTokenInfo(
          mint: String,
          url: String,
          headers: Map<String, String>
        ): FastRestAnalystClient.HttpOutcome {
          gmgnRequests++
          requestedUrl = url
          return FastRestAnalystClient.HttpOutcome(body = batchJson, httpCode = 200)
        }
      },
      onChainAuthorityLookup = { m ->
        authorityCalls += m
        FastRestAnalystClient.OnChainAuthorityInfo(
          isMintable = false,
          isFreezable = false,
          totalSupply = 1_000_000_000.0
        )
      }
    )

    val outcomes = client.analyzeTokensBatch(
      listOf(
        FastRestAnalystClient.BatchTokenRequest(mint = pumpMint, fallbackSymbol = "PUMPOK", fallbackPool = "PumpSwap"),
        FastRestAnalystClient.BatchTokenRequest(mint = meteoraMint, fallbackSymbol = "METBAD", fallbackPool = "Pump.fun"),
        FastRestAnalystClient.BatchTokenRequest(mint = missingMint, fallbackSymbol = "MISS", fallbackPool = "PumpSwap")
      )
    )

    assertEquals(1, gmgnRequests)
    assertTrue(requestedUrl.contains("mutil_window_token_info"))
    assertEquals(3, outcomes.size)
    assertTrue(authorityCalls.contains(pumpMint))

    val pumpOutcome = outcomes[pumpMint.lowercase(java.util.Locale.US)]!!
    assertFalse(pumpOutcome.didError)
    assertEquals("PumpSwap", pumpOutcome.result.pool.dexName)
    assertEquals(32_000.0, pumpOutcome.result.info.liquidity, 0.1)
    assertEquals(14.5, pumpOutcome.result.info.priceChange1mPct ?: 0.0, 0.01)
    assertTrue(pumpOutcome.result.security.mintAuthorityChecked)
    assertTrue(pumpOutcome.result.security.freezeAuthorityChecked)

    val metOutcome = outcomes[meteoraMint.lowercase(java.util.Locale.US)]!!
    assertFalse(metOutcome.didError)
    assertEquals("Meteora", metOutcome.result.pool.dexName)
    assertEquals(55_000.0, metOutcome.result.info.liquidity, 0.1)
    assertEquals(22.0, metOutcome.result.info.priceChange1mPct ?: 0.0, 0.01)

    val missingOutcome = outcomes[missingMint.lowercase(java.util.Locale.US)]!!
    assertTrue(missingOutcome.isEmpty200)
    assertTrue(missingOutcome.didError)
    assertEquals(0, missingOutcome.completedModules)

    val strictConfig = AgentConfig(
      targetPool = TargetPool.PUMPSWAP,
      allowedPools = setOf(TargetPool.PUMPSWAP, TargetPool.PUMPFUN)
    )
    val pumpEval = GmgnSignalMapper.mapOutcome(
      mint = pumpMint,
      fallbackSymbol = "PUMPOK",
      fallbackPool = "PumpSwap",
      outcome = pumpOutcome,
      config = strictConfig,
      securityJson = pumpOutcome.rawPayloadJson,
      infoJson = pumpOutcome.rawPayloadJson
    )
    assertEquals(AnalystDecision.PASS, pumpEval.decision)

    val metEval = GmgnSignalMapper.mapOutcome(
      mint = meteoraMint,
      fallbackSymbol = "METBAD",
      fallbackPool = "Pump.fun",
      outcome = metOutcome,
      config = strictConfig,
      securityJson = metOutcome.rawPayloadJson,
      infoJson = metOutcome.rawPayloadJson
    )
    assertEquals("Meteora", metEval.market.pool)
    assertEquals(AnalystDecision.REJECTED, metEval.decision)
    assertTrue(metEval.reasons.any { it.contains("excluded by filter", ignoreCase = true) })
  }

  @Test
  fun analyzeTokensBatchHandles429CooldownAndMintKeyedPayloads() = runBlocking {
    val mintA = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val mintB = "9zMMvK3P111111111111111111111111111111111Met"

    // Verify mint-keyed map splitting does not cross-contaminate sibling pools
    val mapPayload = """
      {
        "code": 0,
        "msg": "success",
        "data": {
          "$mintA": {
            "symbol": "AAAA",
            "price": 0.0001,
            "liquidity": 25000,
            "pool": { "dex": "pump_amm", "liquidity": 25000 }
          },
          "$mintB": {
            "symbol": "BBBB",
            "price": 0.0002,
            "liquidity": 45000,
            "pool": { "dex": "meteora_dbc", "liquidity": 45000 }
          }
        }
      }
    """.trimIndent()
    val split = GmgnJsonAnalystParser.extractBatchTokenPayloads(mapPayload, listOf(mintA, mintB))
    assertEquals(2, split.size)
    val parsedA = GmgnJsonAnalystParser.parseAndMerge(
      TokenAnalysisResult(contractAddress = mintA),
      "https://gmgn.ai/api/v1/mutil_window_token_info",
      split[mintA.lowercase(java.util.Locale.US)]!!,
      0.0
    )
    val parsedB = GmgnJsonAnalystParser.parseAndMerge(
      TokenAnalysisResult(contractAddress = mintB),
      "https://gmgn.ai/api/v1/mutil_window_token_info",
      split[mintB.lowercase(java.util.Locale.US)]!!,
      0.0
    )
    assertEquals("PumpSwap", parsedA.pool.dexName)
    assertEquals("Meteora", parsedB.pool.dexName)

    var requests = 0
    val client429 = FastRestAnalystClient(
      customTransport = object : FastRestAnalystClient.GmgnTokenTransport {
        override suspend fun fetchTokenInfo(mint: String, url: String, headers: Map<String, String>): FastRestAnalystClient.HttpOutcome {
          requests++
          return FastRestAnalystClient.HttpOutcome(body = "Too Many Requests", httpCode = 429)
        }
      }
    )
    val out429 = client429.analyzeTokensBatch(
      listOf(
        FastRestAnalystClient.BatchTokenRequest(mint = mintA, fallbackSymbol = "AAAA"),
        FastRestAnalystClient.BatchTokenRequest(mint = mintB, fallbackSymbol = "BBBB")
      )
    )
    assertEquals(1, requests)
    assertEquals(2, out429.size)
    assertTrue(out429.values.all { it.didError && it.endpointStatuses.any { st -> st.httpStatus == 429 } })
    assertEquals(1, client429.currentAdaptivePenaltyLevel())
    assertTrue(client429.currentCooldownRemainingMs() in 10_000L..FastRestAnalystClient.RATE_LIMIT_429_COOLDOWN_MS)
  }

  @Test
  fun parseSolanaMintsBatchRpcDecodesMultipleAccountsAndNullSlots() {
    val mintA = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val mintMissing = "3mSSing111111111111111111111111111111111Miss"
    val mintB = "9zMMvK3P111111111111111111111111111111111Met"
    val rpcBody = """
      {
        "jsonrpc": "2.0",
        "result": {
          "context": { "slot": 123456 },
          "value": [
            {
              "data": {
                "parsed": {
                  "info": {
                    "mintAuthority": null,
                    "freezeAuthority": null,
                    "supply": "1000000000000000",
                    "decimals": 6
                  }
                }
              }
            },
            null,
            {
              "data": {
                "parsed": {
                  "info": {
                    "mintAuthority": "MintAuth1111111111111111111111111111111111",
                    "freezeAuthority": null,
                    "supply": "500000000000",
                    "decimals": 9
                  }
                }
              }
            }
          ]
        },
        "id": 1
      }
    """.trimIndent()

    val decoded = FastRestAnalystClient.parseSolanaMintsBatchRpc(rpcBody, listOf(mintA, mintMissing, mintB))
    assertEquals(2, decoded.size)
    assertEquals(false, decoded[mintA]?.isMintable)
    assertEquals(false, decoded[mintA]?.isFreezable)
    assertEquals(1_000_000_000.0, decoded[mintA]?.totalSupply ?: 0.0, 0.01)
    assertFalse(decoded.containsKey(mintMissing))
    assertEquals(true, decoded[mintB]?.isMintable)
    assertEquals(false, decoded[mintB]?.isFreezable)
    assertEquals(500.0, decoded[mintB]?.totalSupply ?: 0.0, 0.01)
  }
}
