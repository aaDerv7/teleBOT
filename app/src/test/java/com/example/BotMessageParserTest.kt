package com.example

import com.example.engine.BotMessageParser
import com.example.engine.TrojanEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotMessageParserTest {

  @Test
  fun `parse DefinedBot new pair extracts CA liquidity mc and pool`() {
    val msg = """
      New Pair on Raydium
      Token: ${'$'}WIFCAT
      CA: 7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU
      Liquidity: ${'$'}14.5K
      MC: ${'$'}62.3K
    """.trimIndent()

    val signal = BotMessageParser.parseNewPairMessage(msg)
    assertNotNull(signal)
    assertEquals("7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU", signal!!.contractAddress)
    assertEquals("WIFCAT", signal.symbol)
    assertEquals(14_500.0, signal.liquidityUsd, 0.1)
    assertEquals(62_300.0, signal.marketCapUsd, 0.1)
    assertEquals("Raydium", signal.pool)
  }

  @Test
  fun `parse RickBurpBot audit extracts metrics and authority flags`() {
    val msg = """
      ${'$'}BONKAI • 9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin
      MC: ${'$'}48.2K • Liq: ${'$'}19.4K
      Top 10: 18.5% | Dev: 1.2% | Bundle: 3.0% | Snipers: 2
      Mint: Disabled ✅ | Freeze: Disabled ✅
      SOL: ${'$'}152.40
    """.trimIndent()

    val report = BotMessageParser.parseRickAuditReport(msg)
    assertNotNull(report)
    assertEquals("BONKAI", report!!.symbol)
    assertEquals(48_200.0, report.marketCapUsd, 0.1)
    assertEquals(19_400.0, report.liquidityUsd, 0.1)
    assertEquals(18.5, report.top10HoldersPct, 0.01)
    assertEquals(1.2, report.devHoldingPct, 0.01)
    assertEquals(3.0, report.insiderBundlePct, 0.01)
    assertEquals(2, report.snipersCount)
    assertTrue(report.mintDisabled)
    assertTrue(report.freezeDisabled)
    assertEquals(152.40, report.solPriceUsd!!, 0.01)
  }

  @Test
  fun `parse RickBurpBot flags active mint authority`() {
    val msg = """
      ${'$'}RUGME • 5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d
      MC: ${'$'}25K • Liq: ${'$'}11K
      Top 10: 42.0%
      Mint: Enabled ⚠️ | Freeze: Disabled ✅
    """.trimIndent()

    val report = BotMessageParser.parseRickAuditReport(msg)
    assertNotNull(report)
    assertFalse(report!!.mintDisabled)
    assertTrue(report.freezeDisabled)
  }

  @Test
  fun `parse Trojan sell receipt extracts PnL and wallet balance`() {
    val msg = """
      Sell Success! ${'$'}WIFCAT
      7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU
      PnL: +114.5%
      Profit: +0.572 SOL
      Received: 1.072 SOL
      Wallet Balance: 15.42 SOL
    """.trimIndent()

    val event = BotMessageParser.parseTrojanMessage(msg) as? TrojanEvent.SellReceipt
    assertNotNull(event)
    assertEquals("WIFCAT", event!!.symbol)
    assertEquals(114.5, event.pnlPct!!, 0.01)
    assertEquals(0.572, event.pnlSol!!, 0.001)
    assertEquals(1.072, event.receivedSol!!, 0.001)
    assertEquals(15.42, event.walletBalanceSol!!, 0.01)
  }
}
