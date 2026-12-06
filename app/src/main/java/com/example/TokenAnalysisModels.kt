package com.example

data class TokenInfo(
    val symbol: String = "",
    val name: String = "",
    val price: Double = 0.0,
    val liquidity: Double = 0.0,
    val totalSupply: Double = 0.0,
    val volume24h: Double = 0.0,
    val buysCount: Int = 0,
    val sellsCount: Int = 0,
    val holderCount: Int = 0,
    val devAddress: String = "",
    val devHoldingPercent: Double = 0.0,
    val priceChange5mPct: Double? = null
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
    val isLpBurned: Boolean = false
)

data class Candle(
    val timestamp: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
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
    IDLE,
    QUEUED,
    RUNNING,
    DONE,
    TIMEOUT_PARTIAL,
    ERROR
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
    val analysisSource: String = "SNAPSHOT",
    val endpointStatuses: List<EndpointFetchStatus> = emptyList(),
    val snapshotStatus: SnapshotStatus = SnapshotStatus.IDLE,
    val snapshotCompletedModules: Int = 0,
    val snapshotTotalModules: Int = 3,
    val snapshotElapsedMs: Long = 0L,
    val completedModuleNames: Set<String> = emptySet()
) {
    val sniperCount: Int get() = holders.count { it.isSniper }
    val bundlerCount: Int get() = holders.count { it.isBundler }
    val insiderCount: Int get() = holders.count { it.isInsider }
    val smartMoneyHolderCount: Int get() = holders.count { it.isSmartMoney }
}

fun formatSolanaPrice(price: Double): String {
    if (price <= 0.0) return "—"
    return when {
        price >= 1.0 -> String.format(java.util.Locale.US, "$%.4f", price)
        price >= 0.001 -> String.format(java.util.Locale.US, "$%.6f", price)
        else -> String.format(java.util.Locale.US, "$%.9f", price)
    }
}