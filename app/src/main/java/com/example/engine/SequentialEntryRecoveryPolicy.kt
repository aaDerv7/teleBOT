package com.example.engine

/**
 * Event-driven recovery gate for an ordinary losing close.
 *
 * It is evaluated only when a fresh, complete Scout -> Analyst candidate reaches Sniper.
 * No timer, background polling, or automatic BUY-after-wait is involved.
 * Thresholds reuse MarketIntelligenceEngine's existing regime boundaries.
 */
internal object SequentialEntryRecoveryPolicy {
  data class Decision(val allowed: Boolean, val reason: String)

  fun evaluate(
    closeReason: String?,
    marketRegime: String?,
    momentumPct: Double?,
    volatilityPct: Double?,
    liquidityChangePct: Double?,
    probabilityProfit: Double?,
    probabilityLoss: Double?,
    netEvPct: Double?
  ): Decision {
    val reason = closeReason.orEmpty().trim().uppercase()
    if (reason in TERMINAL_EXIT_REASONS) {
      return Decision(false, "terminal RISK exit: $reason")
    }

    val regime = marketRegime?.trim()?.uppercase()
      ?: return Decision(false, "market regime unavailable")
    if (regime != "BULLISH_MOMENTUM") {
      return Decision(false, "market regime $regime; waiting for bullish recovery")
    }

    val momentum = momentumPct?.takeIf { it.isFinite() }
      ?: return Decision(false, "recovery momentum unavailable")
    if (momentum < MarketIntelligenceEngine.MOMENTUM_THRESHOLD_PCT) {
      return Decision(false, "momentum below bullish threshold")
    }

    val volatility = volatilityPct?.takeIf { it.isFinite() && it >= 0.0 }
      ?: return Decision(false, "recovery volatility unavailable")
    if (volatility >= MarketIntelligenceEngine.HIGH_VOLATILITY_THRESHOLD_PCT) {
      return Decision(false, "volatility remains in high-risk regime")
    }

    val liquidityChange = liquidityChangePct?.takeIf { it.isFinite() }
      ?: return Decision(false, "liquidity trend unavailable")
    if (liquidityChange < 0.0) {
      return Decision(false, "liquidity is still declining")
    }

    val pWin = probabilityProfit?.takeIf { it.isFinite() && it in 0.0..1.0 }
      ?: return Decision(false, "profit probability unavailable")
    val pLoss = probabilityLoss?.takeIf { it.isFinite() && it in 0.0..1.0 }
      ?: return Decision(false, "loss probability unavailable")
    if (pWin <= pLoss) {
      return Decision(false, "profit probability does not exceed loss probability")
    }

    val ev = netEvPct?.takeIf { it.isFinite() }
      ?: return Decision(false, "recovery Net EV unavailable")
    if (ev <= 0.0) {
      return Decision(false, "recovery Net EV is not positive")
    }

    return Decision(true, "bullish recovery confirmed by QUANT")
  }

  private val TERMINAL_EXIT_REASONS = setOf(
    "SL", "STOP_LOSS", "MAX_DRAWDOWN", "LIQUIDITY_COLLAPSE", "PANIC_SELL", "BOT_STOP"
  )
}
