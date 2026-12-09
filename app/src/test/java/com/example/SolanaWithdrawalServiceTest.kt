package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.engine.LightningWalletStore
import com.example.engine.PendingWithdrawalRecord
import com.example.engine.PumpPortalLightningClient
import com.example.engine.SignatureChainState
import com.example.engine.SolanaWithdrawalService
import com.example.engine.TxConfirmationState
import com.example.engine.WithdrawalQuote
import com.example.engine.WithdrawalRpcGateway
import com.example.engine.WithdrawalWalletPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.sol4k.Base58
import org.sol4k.Keypair
import org.sol4k.PublicKey
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SolanaWithdrawalServiceTest {

  private class FakeWithdrawalGateway : WithdrawalRpcGateway {
    val submitCount = AtomicInteger(0)
    var submitGate: CompletableDeferred<Unit>? = null
    var confirmState: TxConfirmationState = TxConfirmationState.CONFIRMED
    var chainState: SignatureChainState = SignatureChainState.CONFIRMED

    override suspend fun quote(sender: Keypair): WithdrawalQuote =
      WithdrawalQuote(BigDecimal("1.0"), BigDecimal("0.000005"), BigDecimal("0.999995"))

    override suspend fun submitTransfer(sender: Keypair, receiver: PublicKey, lamports: Long): String {
      submitGate?.await()
      val n = submitCount.incrementAndGet()
      return "5igPendingWithdrawalTest11111111111111111111111111111111111111$n"
    }

    override suspend fun awaitConfirmationState(signature: String, timeoutMs: Long): TxConfirmationState =
      confirmState

    override suspend fun getSignatureChainState(signature: String): SignatureChainState =
      chainState
  }

  private class TestWalletPort(
    private val realPendingStore: LightningWalletStore,
    private val pubKey: String,
    private var secretBase58: String
  ) : WithdrawalWalletPort {
    override fun publicAddress(): String? = pubKey
    override fun withdrawalPrivateKey(): String? = secretBase58
    override fun saveWithdrawalPrivateKey(privateKey: String) { secretBase58 = privateKey }
    override fun savePendingWithdrawal(record: PendingWithdrawalRecord) = realPendingStore.savePendingWithdrawal(record)
    override fun updatePendingWithdrawalStatus(status: String) = realPendingStore.updatePendingWithdrawalStatus(status)
    override fun pendingWithdrawal(): PendingWithdrawalRecord? = realPendingStore.pendingWithdrawal()
    override fun clearPendingWithdrawal() = realPendingStore.clearPendingWithdrawal()
  }

  private fun createConnectedTestPair(): Pair<LightningWalletStore, WithdrawalWalletPort> {
    val store = LightningWalletStore(ApplicationProvider.getApplicationContext())
    store.clear()
    val kp = Keypair.generate()
    return store to TestWalletPort(store, kp.publicKey.toString(), Base58.encode(kp.secret))
  }

  @Test
  fun verifyPrivateKeyRequiresConnectedWalletFirst() = runBlocking {
    val store = LightningWalletStore(ApplicationProvider.getApplicationContext())
    store.clear()
    val service = SolanaWithdrawalService(store, PumpPortalLightningClient())

    val (ok, error) = service.verifyAndStorePrivateKeyDetailed("invalid")
    assertFalse(ok)
    assertTrue(error?.contains("Connect trading wallet") == true)
  }

  @Test
  fun withdrawRejectsMoreThanNineDecimalPlaces() = runBlocking {
    val store = LightningWalletStore(ApplicationProvider.getApplicationContext())
    val service = SolanaWithdrawalService(store, PumpPortalLightningClient())

    val result = service.withdraw("So11111111111111111111111111111111111111112", "0.1234567891")
    assertNotNull(result.error)
    assertEquals("Maximum 9 decimal places allowed for SOL", result.error)
  }

  @Test
  fun withdrawRejectsInvalidDestinationAddress() = runBlocking {
    val store = LightningWalletStore(ApplicationProvider.getApplicationContext())
    val service = SolanaWithdrawalService(store, PumpPortalLightningClient())

    val result = service.withdraw("not-a-valid-address", "0.1")
    assertEquals("Invalid Solana destination address", result.error)
  }

  @Test
  fun timeoutPersistsPendingRecordAndBlocksRetryUntilOnChainFailureAllowsRetry() = runBlocking {
    val (store, port) = createConnectedTestPair()
    val gateway = FakeWithdrawalGateway().apply {
      confirmState = TxConfirmationState.TIMEOUT
      chainState = SignatureChainState.PENDING
    }
    val service = SolanaWithdrawalService(port, gateway)
    val dest = "So11111111111111111111111111111111111111112"

    val first = service.withdraw(dest, "0.25")
    assertFalse(first.confirmed)
    assertTrue(first.pendingOnChain)
    assertNotNull(first.signature)
    assertEquals(1, gateway.submitCount.get())
    assertNotNull(store.pendingWithdrawal())

    // Retrying while chain state is still PENDING must NOT submit a second tx
    val second = service.withdraw(dest, "0.25")
    assertFalse(second.confirmed)
    assertTrue(second.pendingOnChain)
    assertEquals(first.signature, second.signature)
    assertEquals(1, gateway.submitCount.get())

    // When chain state turns FAILED_ON_CHAIN, reconciliation clears the lock so retry is allowed
    gateway.chainState = SignatureChainState.FAILED_ON_CHAIN
    val reconciled = service.reconcilePendingWithdrawal()!!
    assertFalse(reconciled.confirmed)
    assertFalse(reconciled.pendingOnChain)
    assertNull(store.pendingWithdrawal())

    gateway.confirmState = TxConfirmationState.CONFIRMED
    val third = service.withdraw(dest, "0.25")
    assertTrue(third.confirmed)
    assertFalse(third.pendingOnChain)
    assertEquals(2, gateway.submitCount.get())
    assertNull(store.pendingWithdrawal())
  }

  @Test
  fun concurrentWithdrawalsPreventDoubleExecution() = runBlocking {
    val (_, port) = createConnectedTestPair()
    val gate = CompletableDeferred<Unit>()
    val gateway = FakeWithdrawalGateway().apply {
      submitGate = gate
      confirmState = TxConfirmationState.CONFIRMED
    }
    val service = SolanaWithdrawalService(port, gateway)
    val dest = "So11111111111111111111111111111111111111112"

    val job1 = async { service.withdraw(dest, "0.10") }
    delay(50)
    val secondConcurrent = service.withdraw(dest, "0.10")
    gate.complete(Unit)
    val first = job1.await()

    assertTrue(first.confirmed)
    assertFalse(secondConcurrent.confirmed)
    assertTrue(secondConcurrent.error?.contains("already in progress", ignoreCase = true) == true)
    assertEquals(1, gateway.submitCount.get())
  }
}
