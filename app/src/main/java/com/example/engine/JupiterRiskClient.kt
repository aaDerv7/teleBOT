package com.example.engine

/**
 * Normalized market snapshot consumed by [RiskMintPool] and [AgentOrchestrator].
 * Fed by [SolanaOnChainRiskClient] (PublicNode WS `processed` + HTTP `confirmed`).
 */
data class JupiterRiskSnapshot(
  val mint: String,
  val priceUsd: Double,
  val liquidityUsd: Double?,
  val blockId: Long?,
  val priceChange24hPct: Double?,
  val quoteCreatedAtMillis: Long?,
  val fetchedAtMillis: Long,
  val isConfirmed: Boolean = true
)
