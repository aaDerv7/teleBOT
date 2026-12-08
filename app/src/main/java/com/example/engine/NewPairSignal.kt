package com.example.engine

data class NewPairSignal(
  val contractAddress: String,
  val symbol: String,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val pool: String,
  val migrationSignature: String? = null,
  val firstSeenAtMs: Long = System.currentTimeMillis(),
  val poolAddressHint: String? = null,
  val isPumpPortalMigration: Boolean = false,
  val priceUsd: Double = 0.0,
  val buysCount: Int = 0,
  val sellsCount: Int = 0,
  val priceChange5mPct: Double = 0.0,
  val volumeUsd: Double = 0.0
)
