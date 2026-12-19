package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.repository.TradingRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PanicSellReentryLockTest {

  private lateinit var db: AppDatabase
  private lateinit var repository: TradingRepository

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    repository = TradingRepository(db)
    runBlocking { repository.ensureInitialized(150.0) }
  }

  @After
  fun tearDown() {
    db.close()
  }

  @Test
  fun `panic sell permanently blocks re-entry even when closed in profit`() = runBlocking {
    val mint = "7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU"
    val opened = repository.openPosition(
      contractAddress = mint,
      symbol = "PANIC",
      pool = "PumpSwap",
      entryMarketCapUsd = 20_000.0,
      investedSol = 0.01,
      isPaper = true,
      solPriceUsd = 150.0,
      maxEntriesPerMint = 3,
      maxExposurePerMintSol = 1.0,
      principalSol = 0.01
    ).getOrThrow()

    val closed = repository.closePosition(
      positionId = opened.id,
      exitPnlPct = 25.0,
      exitPnlSol = 0.0025,
      sellFraction = 1.0,
      reason = "PANIC_SELL",
      solPriceUsd = 150.0
    )!!

    assertEquals("PANIC_SELL", closed.closeReason)
    assertTrue(repository.hasTerminalExitForMint(mint, isPaper = true))

    val reentryAttempt = repository.openPosition(
      contractAddress = mint,
      symbol = "PANIC",
      pool = "PumpSwap",
      entryMarketCapUsd = 21_000.0,
      investedSol = 0.01,
      isPaper = true,
      solPriceUsd = 150.0,
      maxEntriesPerMint = 3,
      maxExposurePerMintSol = 1.0,
      principalSol = 0.01
    )
    assertTrue(reentryAttempt.isFailure)
  }

  @Test
  fun `normal profitable TP close still permits sequential re-entry`() = runBlocking {
    val mint = "9xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsV"
    val opened = repository.openPosition(
      contractAddress = mint,
      symbol = "TAKE",
      pool = "PumpSwap",
      entryMarketCapUsd = 20_000.0,
      investedSol = 0.01,
      isPaper = true,
      solPriceUsd = 150.0,
      maxEntriesPerMint = 3,
      maxExposurePerMintSol = 1.0,
      principalSol = 0.01
    ).getOrThrow()

    val closed = repository.closePosition(
      positionId = opened.id,
      exitPnlPct = 30.0,
      exitPnlSol = 0.003,
      sellFraction = 1.0,
      reason = "TP",
      solPriceUsd = 150.0
    )!!

    assertEquals("TP", closed.closeReason)
    assertFalse(repository.hasTerminalExitForMint(mint, isPaper = true))

    val reentryAttempt = repository.openPosition(
      contractAddress = mint,
      symbol = "TAKE",
      pool = "PumpSwap",
      entryMarketCapUsd = 22_000.0,
      investedSol = 0.01,
      isPaper = true,
      solPriceUsd = 150.0,
      maxEntriesPerMint = 3,
      maxExposurePerMintSol = 1.0,
      principalSol = 0.01
    )
    assertTrue(reentryAttempt.isSuccess)
  }

  @Test
  fun `time stop and breakeven stop permanently block re-entry`() = runBlocking {
    val timeStopMint = "TimeStopMint1111111111111111111111111111111"
    val openedTs = repository.openPosition(
      contractAddress = timeStopMint, symbol = "TSTOP", pool = "Pump.fun",
      entryMarketCapUsd = 5_000.0, investedSol = 0.01, isPaper = true,
      solPriceUsd = 100.0, maxEntriesPerMint = 3, maxExposurePerMintSol = 1.0, principalSol = 0.01
    ).getOrThrow()
    repository.closePosition(
      positionId = openedTs.id, exitPnlPct = -1.0, exitPnlSol = -0.0001,
      sellFraction = 1.0, reason = "TIME_STOP", solPriceUsd = 100.0
    )
    assertTrue(repository.hasTerminalExitForMint(timeStopMint, isPaper = true))
    assertTrue(
      repository.openPosition(
        contractAddress = timeStopMint, symbol = "TSTOP", pool = "Pump.fun",
        entryMarketCapUsd = 5_100.0, investedSol = 0.01, isPaper = true,
        solPriceUsd = 100.0, maxEntriesPerMint = 3, maxExposurePerMintSol = 1.0, principalSol = 0.01
      ).isFailure
    )

    val beMint = "BreakevenMint111111111111111111111111111111"
    val openedBe = repository.openPosition(
      contractAddress = beMint, symbol = "BESTOP", pool = "PumpSwap",
      entryMarketCapUsd = 10_000.0, investedSol = 0.01, isPaper = true,
      solPriceUsd = 100.0, maxEntriesPerMint = 3, maxExposurePerMintSol = 1.0, principalSol = 0.01
    ).getOrThrow()
    repository.closePosition(
      positionId = openedBe.id, exitPnlPct = 0.5, exitPnlSol = 0.00005,
      sellFraction = 1.0, reason = "BREAKEVEN_STOP", solPriceUsd = 100.0
    )
    assertTrue(repository.hasTerminalExitForMint(beMint, isPaper = true))
    assertTrue(
      repository.openPosition(
        contractAddress = beMint, symbol = "BESTOP", pool = "PumpSwap",
        entryMarketCapUsd = 10_200.0, investedSol = 0.01, isPaper = true,
        solPriceUsd = 100.0, maxEntriesPerMint = 3, maxExposurePerMintSol = 1.0, principalSol = 0.01
      ).isFailure
    )
  }
}
