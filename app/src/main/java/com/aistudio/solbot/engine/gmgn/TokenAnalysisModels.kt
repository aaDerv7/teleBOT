package com.aistudio.solbot.engine.gmgn

import kotlin.math.abs

data class TokenInfo(
    val symbol: String = "",
    val name: String = "",
    val price: Double = 0.0,
    val liquidity: Double = 0.0,
    val totalSupply: Double = 0.0,
    val marketCapUsd: Double = 0.0,
    val volume24h: Double = 0.0,
    val buysCount: Int = 0,
    val sellsCount: Int = 0,
    val holderCount: Int = 0,
    val devAddress: String = "",
    val devHoldingPercent: Double = 0.0,
    val devHoldingDataKnown: Boolean = false
)

data class TokenPool(
    val poolAddress: String = "",
    val dexName: String = "Unknown",
    val baseReserve: Double = 0.0,
    val quoteReserve: Double = 0.0,
    val liquidityDepthUsd: Double = 0.0
)

data class TokenSecurity(
    val rugRatio: Double = 0.0,
    val top10HolderPercent: Double = 0.0,
    val devRiskStatus: String = "UNKNOWN",
    val isMintable: Boolean = false,
    val isFreezable: Boolean = false,
    val isLpBurned: Boolean = false,
    val rugRatioKnown: Boolean = false,
    val top10HolderDataKnown: Boolean = false,
    val mintAuthorityKnown: Boolean = false,
    val freezeAuthorityKnown: Boolean = false
)

data class Candle(
    val timestamp: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val isInProgress: Boolean = false
)

data class MarketKline(
    val candles: List<Candle> = emptyList()
) {
    fun calculateMomentumPercent(lookbackCount: Int = 15): Double {
        if (candles.isEmpty()) return 0.0
        val window = candles.takeLast(lookbackCount.coerceAtLeast(1))
        val startOpen = window.first().open
        val endClose = window.last().close
        if (startOpen <= 0.0) return 0.0
        return ((endClose - startOpen) / startOpen) * 100.0
    }

    fun calculateVolatilityRangePercent(lookbackCount: Int = 15): Double {
        if (candles.isEmpty()) return 0.0
        val window = candles.takeLast(lookbackCount.coerceAtLeast(1))
        val minLow = window.minOf { it.low }.takeIf { it > 0.0 } ?: return 0.0
        val maxHigh = window.maxOf { it.high }
        return ((maxHigh - minLow) / minLow) * 100.0
    }

    fun latestCandle(): Candle? = candles.lastOrNull()
}

enum class SignalType {
    SMART_MONEY_BUY,
    LARGE_BUY,
    PRICE_SPIKE
}

data class MarketSignal(
    val id: String,
    val type: SignalType,
    val title: String,
    val description: String,
    val amountUsd: Double = 0.0,
    val price: Double = 0.0,
    val walletAddress: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

data class TokenHolder(
    val address: String,
    val holdingPercent: Double = 0.0,
    val amountTokens: Double = 0.0,
    val amountUsd: Double = 0.0,
    val isSniper: Boolean = false,
    val isBundler: Boolean = false,
    val isInsider: Boolean = false,
    val isSmartMoney: Boolean = false,
    val tags: List<String> = emptyList()
)

data class TokenTrader(
    val address: String,
    val realizedPnl: Double = 0.0,
    val unrealizedPnl: Double = 0.0,
    val buyVolume: Double = 0.0,
    val sellVolume: Double = 0.0,
    val isSmartMoney: Boolean = false,
    val txCount: Int = 0
)

data class PumpPortalWsLog(
    val id: String,
    val category: String,
    val rawMessage: String,
    val mint: String = "",
    val txType: String = "",
    val pool: String = "",
    val accepted: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

data class EndpointFetchStatus(
    val key: String,
    val label: String,
    val url: String,
    val httpStatus: Int,
    val ok: Boolean,
    val hasData: Boolean,
    val responsePreview: String = "",
    val contractAddress: String = "",
    val updatedAt: Long = System.currentTimeMillis()
) {
    val statusText: String
        get() = when {
            httpStatus == 200 && hasData -> "$label: 200 OK"
            httpStatus == 200 && !hasData -> "$label: 200 EMPTY"
            httpStatus in 201..299 -> "$label: $httpStatus OK"
            httpStatus == 403 -> "$label: 403 FORBIDDEN"
            httpStatus == 404 -> "$label: 404 NOT FOUND"
            httpStatus > 0 -> "$label: HTTP $httpStatus"
            else -> "$label: ERROR"
        }
}

data class CapturedApiEndpoint(
    val id: String,
    val sourceType: String,
    val url: String,
    val payloadJson: String,
    val summaryLabel: String,
    val capturedAt: Long = System.currentTimeMillis(),
    val httpStatus: Int? = null,
    val contractAddress: String = ""
)

enum class SnapshotStatus {
    IDLE, QUEUED, RUNNING, DONE, TIMEOUT_PARTIAL, ERROR
}

data class TokenAnalysisResult(
    val contractAddress: String = "",
    val info: TokenInfo = TokenInfo(),
    val pool: TokenPool = TokenPool(),
    val security: TokenSecurity = TokenSecurity(),
    val kline: MarketKline = MarketKline(),
    val signals: List<MarketSignal> = emptyList(),
    val holders: List<TokenHolder> = emptyList(),
    val traders: List<TokenTrader> = emptyList(),
    val isAnalyzing: Boolean = false,
    val detectedAt: Long = System.currentTimeMillis(),
    val lastUpdatedAt: Long = 0L,
    val migrationSignature: String = "",
    val analysisSource: String = "FAST_FETCH",
    val endpointStatuses: List<EndpointFetchStatus> = emptyList(),
    val snapshotStatus: SnapshotStatus = SnapshotStatus.IDLE,
    val snapshotCompletedModules: Int = 0,
    val snapshotTotalModules: Int = 5,
    val snapshotElapsedMs: Long = 0L,
    val completedModuleNames: Set<String> = emptySet()
) {
    val sniperCount: Int get() = holders.count { it.isSniper }
    val bundlerCount: Int get() = holders.count { it.isBundler }
    val insiderCount: Int get() = holders.count { it.isInsider }
    val smartMoneyHolderCount: Int get() = holders.count { it.isSmartMoney }

    val snapshotProgressText: String
        get() = when (snapshotStatus) {
            SnapshotStatus.IDLE -> "Idle"
            SnapshotStatus.QUEUED -> "Queued ($snapshotCompletedModules/$snapshotTotalModules)..."
            SnapshotStatus.RUNNING -> "Snapshot: $snapshotCompletedModules/$snapshotTotalModules modules (${snapshotElapsedMs / 1000L}s)..."
            SnapshotStatus.DONE -> String.format(java.util.Locale.US, "DONE (%.1fs)", snapshotElapsedMs / 1000.0)
            SnapshotStatus.TIMEOUT_PARTIAL -> "TIMEOUT 10s (Partial Data)"
            SnapshotStatus.ERROR -> "ERROR (Partial Data)"
        }

    val securityVerdict: String
        get() = when {
            contractAddress.isBlank() -> "IDLE"
            isAnalyzing -> "ANALYZING..."
            security.rugRatio >= 50.0 || security.isMintable || security.isFreezable -> "HIGH RISK"
            security.top10HolderPercent >= 35.0 || bundlerCount >= 3 || sniperCount >= 5 -> "CAUTION"
            security.isLpBurned || security.top10HolderPercent > 0.0 -> "CHECKED"
            else -> "READY"
        }

    val sniperBundlerStatus: String
        get() = when {
            isAnalyzing -> "Analyzing…"
            holders.isEmpty() -> "No holder data"
            sniperCount == 0 && bundlerCount == 0 -> "Clean (0S / 0B)"
            else -> "${sniperCount}S • ${bundlerCount}B • ${insiderCount}I"
        }
}

enum class AnalystTab {
    SECURITY_POOL,
    HOLDERS,
    TRADERS,
    SIGNALS,
    RAW_ENDPOINTS
}

data class AnalystConnectionState(
    val activeCa: String = "",
    val currentUrl: String = "https://gmgn.ai",
    val isGmgnSessionReady: Boolean = false,
    val isPageLoading: Boolean = true,
    val wsState: String = "IDLE",
    val capturedCount: Int = 0,
    val wsFrameCount: Int = 0,
    val isWebViewExpanded: Boolean = false,
    val rewarmNonce: Int = 0,
    val activeFallbackCa: String? = null,
    val activeSnapshotCount: Int = 0,
    val queuedSnapshotCount: Int = 0,
    val maxConcurrentSnapshots: Int = 2,
    val activeSnapshotCas: List<String> = emptyList(),
    val lastError: String? = null
)

fun formatSolanaPrice(price: Double): String {
    if (price <= 0.0) return "—"
    return when {
        price >= 1.0 -> String.format(java.util.Locale.US, "$%.4f", price)
        price >= 0.001 -> String.format(java.util.Locale.US, "$%.6f", price)
        else -> String.format(java.util.Locale.US, "$%.9f", price)
    }
}

fun formatSignedUsd(amount: Double): String {
    if (amount == 0.0) return "$0.00"
    val sign = if (amount > 0.0) "+" else "-"
    val absVal = abs(amount)
    val formatted = when {
        absVal >= 1_000_000.0 -> String.format(java.util.Locale.US, "$%.2fM", absVal / 1_000_000.0)
        absVal >= 1_000.0 -> String.format(java.util.Locale.US, "$%.1fK", absVal / 1_000.0)
        else -> String.format(java.util.Locale.US, "$%.2f", absVal)
    }
    return "$sign$formatted"
}
