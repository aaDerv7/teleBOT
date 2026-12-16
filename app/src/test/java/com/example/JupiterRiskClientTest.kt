package com.example

import com.example.engine.JupiterRiskClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JupiterRiskClientTest {

  private val client = JupiterRiskClient { "test-key" }

  @Test
  fun enforcesFixed1000msOneRpsIntervalAndParsesPriceV3TopLevelMintMap() {
    assertEquals(1_000L, JupiterRiskClient.MIN_REQUEST_INTERVAL_MS)
    val raw = """
      {
        "8zuhABCpump": {
          "usdPrice": 0.00002875,
          "liquidity": 14500.25,
          "blockId": 391234567,
          "decimals": 6,
          "priceChange24h": 42.5,
          "createdAt": "2026-12-04T16:23:18Z"
        },
        "BadZeroMint": {
          "usdPrice": 0.0,
          "liquidity": 1000.0,
          "blockId": 391234568
        }
      }
    """.trimIndent()
    val requested = mapOf(
      "8zuhabcpump" to "8zuhABCpump",
      "badzeromint" to "BadZeroMint"
    )
    val parsed = client.parsePriceV3Response(raw, requested, fetchedAtMillis = 1_796_401_400_000L)
    assertEquals(1, parsed.size)
    val snap = parsed["8zuhabcpump"]
    assertNotNull(snap)
    assertEquals("8zuhABCpump", snap!!.mint)
    assertEquals(0.00002875, snap.priceUsd, 1e-12)
    assertEquals(14500.25, snap.liquidityUsd!!, 1e-6)
    assertEquals(391234567L, snap.blockId)
    assertEquals(42.5, snap.priceChange24hPct!!, 1e-6)
    assertNotNull(snap.quoteCreatedAtMillis)
    assertNull(parsed["badzeromint"])
  }

  @Test
  fun toleratesMissingLiquidityAndDataEnvelopeInPriceV3() {
    val raw = """
      {
        "data": {
          "MintNoLiq111": {
            "usdPrice": 0.00125,
            "blockId": 400000001
          }
        }
      }
    """.trimIndent()
    val requested = mapOf("mintnoliq111" to "MintNoLiq111")
    val parsed = client.parsePriceV3Response(raw, requested, fetchedAtMillis = 123_456L)
    assertTrue(parsed.containsKey("mintnoliq111"))
    val snap = parsed["mintnoliq111"]!!
    assertEquals(0.00125, snap.priceUsd, 1e-12)
    assertNull(snap.liquidityUsd)
    assertEquals(400000001L, snap.blockId)
  }
}
