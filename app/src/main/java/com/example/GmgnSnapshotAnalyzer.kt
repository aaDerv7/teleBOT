package com.example

import com.example.engine.FastRestAnalystClient

data class SnapshotProgressUpdate(
    val mint: String,
    val partialResult: TokenAnalysisResult,
    val completedModules: Int,
    val totalModules: Int = 2,
    val elapsedMs: Long,
    val completedModuleNames: Set<String>,
    val endpointStatuses: List<EndpointFetchStatus>
)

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

interface SnapshotAnalyzer {
    suspend fun analyzeMintSnapshot(
        mint: String,
        initialResult: TokenAnalysisResult,
        onProgress: (SnapshotProgressUpdate) -> Unit,
        onEndpointCaptured: (CapturedApiEndpoint) -> Unit
    ): SnapshotOutcome
}

/**
 * Lightweight GMGN Snapshot adapter delegating directly to [FastRestAnalystClient]
 * (1 Coin = 1 Request via GMGN Direct HTTPS / single idle WebView `window.fetch()`).
 *
 * All per-coin WebView creation, JS Fetch/XHR/WSS interceptors, and Kline 1m polling
 * have been removed.
 */
class GmgnSnapshotAnalyzer(
    private val analystClient: FastRestAnalystClient
) : SnapshotAnalyzer {

    override suspend fun analyzeMintSnapshot(
        mint: String,
        initialResult: TokenAnalysisResult,
        onProgress: (SnapshotProgressUpdate) -> Unit,
        onEndpointCaptured: (CapturedApiEndpoint) -> Unit
    ): SnapshotOutcome {
        val outcome = analystClient.analyzeToken(
            mint = mint,
            fallbackSymbol = initialResult.info.symbol,
            fallbackPool = initialResult.pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }.orEmpty(),
            poolAddressHint = initialResult.pool.poolAddress.takeIf { it.isNotBlank() }
        )
        if (outcome.rawPayloadJson.isNotBlank()) {
            onEndpointCaptured(
                CapturedApiEndpoint(
                    id = "GMGN_${outcome.mint.take(6)}_${System.currentTimeMillis()}",
                    sourceType = outcome.result.analysisSource,
                    url = outcome.endpointStatuses.firstOrNull()?.url.orEmpty(),
                    payloadJson = outcome.rawPayloadJson.take(24_000),
                    summaryLabel = "GMGN Token Info (${outcome.mint.take(6)})",
                    httpStatus = outcome.endpointStatuses.firstOrNull()?.httpStatus,
                    contractAddress = outcome.mint
                )
            )
        }
        onProgress(
            SnapshotProgressUpdate(
                mint = outcome.mint,
                partialResult = outcome.result,
                completedModules = outcome.completedModules,
                totalModules = outcome.totalModules,
                elapsedMs = outcome.elapsedMs,
                completedModuleNames = outcome.result.completedModuleNames,
                endpointStatuses = outcome.endpointStatuses
            )
        )
        return outcome
    }
}