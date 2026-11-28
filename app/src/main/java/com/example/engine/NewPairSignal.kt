package com.example.engine

data class NewPairSignal(
  val contractAddress: String,
  val symbol: String,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val pool: String,
  val firstSeenAtMs: Long = System.currentTimeMillis()
)
