package com.aistudio.solbot.engine.gmgn

import android.content.Context
import android.widget.FrameLayout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

data class GmgnSnapshotResult(
    val analysis: TokenAnalysisResult,
    val complete: Boolean,
    val elapsedMs: Long,
    val missingEndpoints: List<String>
)

/**
 * Adapter preserving the orchestrator API while routing each migration-triggered
 * request through the uploaded ephemeral GmgnSnapshotAnalyzer implementation.
 */
class GmgnOnDemandClient(context: Context) {
    companion object {
        const val HARD_TIMEOUT_MS = GmgnSnapshotAnalyzer.HARD_TIMEOUT_MS
    }

    private val appContext = context.applicationContext
    private val workerMutex = Mutex()

    suspend fun analyze(mint: String): GmgnSnapshotResult = workerMutex.withLock {
        require(mint.matches(Regex("[1-9A-HJ-NP-Za-km-z]{32,44}"))) {
            "Invalid Solana mint address"
        }
        val startedAt = System.currentTimeMillis()
        val outcome = withContext(Dispatchers.Main.immediate) {
            val host = FrameLayout(appContext)
            val analyzer = GmgnSnapshotAnalyzer(
                context = appContext,
                hostContainer = host
            )
            analyzer.analyzeMintSnapshot(
                mint = mint,
                initialResult = TokenAnalysisResult(contractAddress = mint),
                onProgress = {},
                onEndpointCaptured = {}
            )
        }

        val required = listOf("info", "security", "holders", "traders", "kline")
        val missing = required.filter { key ->
            outcome.endpointStatuses.none { status ->
                status.key == key && status.ok && status.hasData
            }
        }
        GmgnSnapshotResult(
            analysis = outcome.result,
            complete = !outcome.isTimeout && !outcome.didError && missing.isEmpty(),
            elapsedMs = outcome.elapsedMs.takeIf { it > 0L }
                ?: (System.currentTimeMillis() - startedAt),
            missingEndpoints = missing
        )
    }
}
