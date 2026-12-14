package com.example.engine

/**
 * Deterministic recovery gate for a mint whose latest completed entry closed at a net loss.
 * Normal Analyst/entry validation and RISK vetoes remain mandatory at the call site.
 */
internal object SequentialEntryRecoveryPolicy {
  const val COOLDOWN_MS = 60_000L

  data class Decision(val allowed: Boolean, val reason: String)

  fun evaluate(
    previousClosedAtMillis: Long?,
    closeReason: String?,
    netEvPct: Double?,
    nowMillis: Long
  ): Decision {
    val reason = closeReason.orEmpty().uppercase()
    if (reason in TERMINAL_EXIT_REASONS) return Decision(false, "terminal RISK exit: $reason")
    val closedAt = previousClosedAtMillis
      ?: return Decision(false, "previous close timestamp unavailable")
    val elapsed = (nowMillis - closedAt).coerceAtLeast(0L)
    if (elapsed < COOLDOWN_MS) {
      return Decision(false, "cooldown ${((COOLDOWN_MS - elapsed + 999L) / 1_000L)}s remaining")
    }
    val ev = netEvPct?.takeIf { it.isFinite() }
      ?: return Decision(false, "recovery Net EV unavailable")
    if (ev <= 0.0) return Decision(false, "recovery Net EV not positive")
    return Decision(true, "recovery conditions passed")
  }

  private val TERMINAL_EXIT_REASONS = setOf(
    "SL", "STOP_LOSS", "MAX_DRAWDOWN", "LIQUIDITY_COLLAPSE", "PANIC_SELL", "BOT_STOP"
  )
}
