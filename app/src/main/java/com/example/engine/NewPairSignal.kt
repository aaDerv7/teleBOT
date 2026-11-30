package com.example.engine

data class NewPairSignal(
  val contractAddress: String,
  val symbol: String,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val pool: String,
  val migrationSignature: String? = null,
  val firstSeenAtMs: Long = System.currentTimeMillis(),
  val poolAddressHint: String? = null
)
