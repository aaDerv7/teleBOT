package com.example

import com.example.engine.SolanaTransactionParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SolanaTransactionParserTest {
  @Test fun parsesWalletAndOwnedMintDeltas() {
    val json = JSONObject("""{"result":{"slot":123,"blockTime":456,
      "transaction":{"message":{"accountKeys":[{"pubkey":"wallet-1"}]}},
      "meta":{"err":null,"fee":5000,"preBalances":[1000000000],"postBalances":[900000000],
      "preTokenBalances":[],"postTokenBalances":[{"mint":"mint-1","owner":"wallet-1","uiTokenAmount":{"amount":"2500000","decimals":6}}]}}}""")
    val parsed = SolanaTransactionParser.parse(json, "wallet-1", "mint-1")
    assertNotNull(parsed)
    assertEquals(-0.1, parsed!!.walletDeltaSol, 1e-12)
    assertEquals(0.000005, parsed.networkFeeSol, 1e-12)
    assertEquals(2.5, parsed.tokenAmountDelta!!, 1e-12)
    assertEquals(0.039998, parsed.effectivePriceSolPerToken!!, 1e-12)
    assertEquals(123L, parsed.slot)
    assertEquals(456L, parsed.blockTime)
  }

  @Test fun ignoresTokenBalancesOwnedByAnotherWallet() {
    val json = JSONObject("""{"result":{"transaction":{"message":{"accountKeys":[{"pubkey":"wallet-1"}]}},"meta":{"err":null,"fee":5000,"preBalances":[1000000000],"postBalances":[900000000],"preTokenBalances":[],"postTokenBalances":[{"mint":"mint-1","owner":"other","uiTokenAmount":{"amount":"1000000","decimals":6}}]}}}""")
    val parsed = SolanaTransactionParser.parse(json, "wallet-1", "mint-1")
    assertNotNull(parsed)
    assertNull(parsed!!.tokenAmountDelta)
  }

  @Test fun rejectsFailedTransaction() {
    val json = JSONObject("""{"result":{"transaction":{"message":{"accountKeys":[{"pubkey":"wallet-1"}]}},"meta":{"err":{"InstructionError":[0,"Custom"]},"fee":5000,"preBalances":[1000000000],"postBalances":[900000000]}}}""")
    assertNull(SolanaTransactionParser.parse(json, "wallet-1", "mint-1"))
  }
}