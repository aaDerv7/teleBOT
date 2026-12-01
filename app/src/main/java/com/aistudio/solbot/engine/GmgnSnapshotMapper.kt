package com.aistudio.solbot.engine

import com.aistudio.solbot.engine.gmgn.TokenAnalysisResult
import com.aistudio.solbot.engine.gmgn.Candle
import com.aistudio.solbot.model.AnalystSecurityData
import kotlin.math.max

data class GmgnMarketSnapshot(
    val mint: String,
    val poolAddress: String,
    val poolType: String,
    val priceUsd: Double,
    val liquidityUsd: Double,
    val marketCapUsd: Double,
    val baseReserve: Double,
    val quoteReserve: Double,
    val mintDisabled: Boolean?,
    val freezeDisabled: Boolean?,
    val tokenName: String?,
    val tokenSymbol: String?,
    val fetchedAtMs: Long,
    val candles: List<Candle>,
    val security: AnalystSecurityData,
    val securityFieldsComplete: Boolean
)

object GmgnSnapshotMapper {
    fun map(analysis: TokenAnalysisResult, mint: String, scoutPool: String, scoutPoolAddress: String? = null): GmgnMarketSnapshot {
        val info = analysis.info
        val pool = analysis.pool
        val sec = analysis.security
        val parsedCandles = analysis.kline.candles
        val snapshotCandles = parsedCandles.mapIndexed { index, candle ->
            candle.copy(isInProgress = index == parsedCandles.lastIndex)
        }
        val liquidity = max(info.liquidity, pool.liquidityDepthUsd).coerceAtLeast(0.0)
        val marketCap = info.marketCapUsd.takeIf { it.isFinite() && it > 0.0 }
            ?: (info.price * info.totalSupply).takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
        val mintDisabled = if (sec.mintAuthorityKnown) !sec.isMintable else null
        val freezeDisabled = if (sec.freezeAuthorityKnown) !sec.isFreezable else null
        val insiderPct = analysis.holders.filter { it.isInsider }.sumOf { it.holdingPercent }.takeIf { analysis.holders.isNotEmpty() }
        val riskLevel = when {
            sec.rugRatioKnown && sec.rugRatio >= 50.0 -> "Danger"
            sec.mintAuthorityKnown && sec.isMintable -> "Danger"
            sec.freezeAuthorityKnown && sec.isFreezable -> "Danger"
            sec.top10HolderDataKnown && sec.top10HolderPercent >= 35.0 -> "Warn"
            sec.devRiskStatus.contains("danger", true) || sec.devRiskStatus.contains("risk", true) -> "Warn"
            !sec.rugRatioKnown || !sec.top10HolderDataKnown -> "Unknown"
            else -> "Safe"
        }
        val risks = buildList {
            if (sec.rugRatioKnown && sec.rugRatio >= 50.0) add("GMGN rug risk score is high")
            if (mintDisabled == false) add("Mint authority is still active")
            if (freezeDisabled == false) add("Freeze authority is still active")
            if (sec.top10HolderDataKnown && sec.top10HolderPercent >= 35.0) add("Top 10 holder concentration is high")
            if (!sec.mintAuthorityKnown) add("Mint authority status unavailable")
            if (!sec.freezeAuthorityKnown) add("Freeze authority status unavailable")
            if (!sec.top10HolderDataKnown) add("Top 10 holder concentration unavailable")
        }
        val security = AnalystSecurityData(
            name = info.name.ifBlank { info.symbol },
            symbol = info.symbol,
            riskLevel = riskLevel,
            riskScore = sec.rugRatio.takeIf { sec.rugRatioKnown },
            mintDisabled = mintDisabled,
            freezeDisabled = freezeDisabled,
            top10HoldersPct = sec.top10HolderPercent.takeIf { sec.top10HolderDataKnown },
            devHoldingPct = info.devHoldingPercent.takeIf { info.devHoldingDataKnown },
            insiderPct = insiderPct,
            risks = risks,
            source = "GMGN on-demand WebView snapshot"
        )
        return GmgnMarketSnapshot(
            mint = mint,
            poolAddress = pool.poolAddress.takeIf { SolanaCrypto.isValidAddress(it) }
                ?: scoutPoolAddress?.takeIf { SolanaCrypto.isValidAddress(it) }.orEmpty(),
            poolType = scoutPool.ifBlank { pool.dexName.takeIf { it.isNotBlank() && !it.equals("Unknown", true) } ?: "Unknown" },
            priceUsd = info.price,
            liquidityUsd = liquidity,
            marketCapUsd = marketCap,
            baseReserve = pool.baseReserve,
            quoteReserve = pool.quoteReserve,
            mintDisabled = mintDisabled,
            freezeDisabled = freezeDisabled,
            tokenName = info.name.takeIf { it.isNotBlank() },
            tokenSymbol = info.symbol.takeIf { it.isNotBlank() },
            fetchedAtMs = analysis.lastUpdatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
            candles = snapshotCandles,
            security = security,
            securityFieldsComplete = sec.rugRatioKnown && sec.top10HolderDataKnown &&
                sec.mintAuthorityKnown && sec.freezeAuthorityKnown
        )
    }

    fun marketFeatures(snapshot: GmgnMarketSnapshot): MarketFeatures {
        val candles = snapshot.candles.filter {
            it.open > 0.0 && it.high > 0.0 && it.low > 0.0 && it.close > 0.0 &&
                it.high >= it.low && it.volume >= 0.0
        }.sortedBy { it.timestamp }
        if (candles.isEmpty()) return MarketIntelligenceEngine.emptyFeatures(1_800_000L)
        val first = candles.first()
        val last = candles.last()
        val elapsedRaw = (last.timestamp - first.timestamp).coerceAtLeast(0L)
        val elapsedMs = if (elapsedRaw in 1L..86_400L) elapsedRaw * 1_000L else elapsedRaw
        val momentum = if (first.open > 0.0) ((last.close / first.open) - 1.0) * 100.0 else 0.0
        val minLow = candles.minOf { it.low }.coerceAtLeast(1e-12)
        val volatility = ((candles.maxOf { it.high } - minLow) / minLow) * 100.0
        val regime = when {
            candles.size < 4 -> MarketRegime.INSUFFICIENT_DATA
            volatility >= 8.0 -> MarketRegime.HIGH_VOLATILITY
            momentum >= 1.5 -> MarketRegime.BULLISH_MOMENTUM
            momentum <= -1.5 -> MarketRegime.BEARISH_MOMENTUM
            else -> MarketRegime.SIDEWAYS
        }
        return MarketFeatures(
            sampleCount = candles.size,
            ageMillis = elapsedMs,
            momentumPct = momentum.takeIf { it.isFinite() } ?: 0.0,
            buyPressurePct = null,
            liquidityChangePct = 0.0,
            volatilityPct = volatility.takeIf { it.isFinite() } ?: 0.0,
            tradeCount = 0,
            regime = regime,
            windowMillis = 1_800_000L,
            dataQualityPct = (candles.size / 30.0 * 100.0).coerceIn(0.0, 100.0),
            liquidityDataAvailable = snapshot.liquidityUsd > 0.0,
            orderFlowAvailable = false
        )
    }
}
