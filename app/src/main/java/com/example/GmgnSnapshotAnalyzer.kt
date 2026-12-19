package com.example

/**
 * Result of analyzing one token snapshot via [com.example.engine.FastRestAnalystClient].
 */
data class SnapshotOutcome(
  val mint: String,
  val result: TokenAnalysisResult,
  val isTimeout: Boolean,
  val didError: Boolean,
  val elapsedMs: Long,
  val completedModules: Int,
  val totalModules: Int = 2,
  val endpointStatuses: List<EndpointFetchStatus>,
  val rawPayloadJson: String = "",
  val isEmpty200: Boolean = false
)