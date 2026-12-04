package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.engine.LightningWalletStore
import com.example.engine.PumpPortalLightningClient
import com.example.engine.SolanaWithdrawalService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SolanaWithdrawalServiceTest {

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
}
