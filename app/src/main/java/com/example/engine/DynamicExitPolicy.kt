package com.example.engine

import com.example.domain.model.HarvestProfile
import kotlin.math.roundToInt

enum class DynamicExitTrigger {
  LIQUIDITY_COLLAPSE,
  MAX_DRAWDOWN,
  STOP_LOSS,
  BREAKEVEN_STOP,
  TRAILING_STOP,
  TIME_STOP,
  TAKE_PROFIT
}

data class DynamicExitPlan(
  val trigger: DynamicExitTrigger,
  val sellPercent: Int,
  val effectiveMaxDrawdownPct: Double? = null,
  val requireImmediateExecution: Boolean = false,
  val detailReason: String? = null
)

/**
 * Deterministic exit arbitration. Emergency and capital-protection exits always
 * close the remaining position; only a first take-profit event may be partial.
 */
object DynamicExitPolicy {
  private const val BREAKEVEN_ACTIVATION_MFE_PCT = 20.0
  private const val FAST_SCALP_BREAKEVEN_MFE_PCT = 12.0
  private const val BREAKEVEN_FLOOR_PNL_PCT = 0.5
  private const val FAST_SCALP_BREAKEVEN_FLOOR_PNL_PCT = 1.0
  private const val TIME_STOP_SOFT_REVIEW_MS = 45_000L
  private const val TIME_STOP_FAST_HOLD_MS = 60_000L
  private const val TIME_STOP_BASE_HOLD_MS = 90_000L
  private const val TIME_STOP_EXTENDED_HOLD_MS = 3L * 60_000L
  private const val TIME_STOP_RUNNER_HOLD_MS = 5L * 60_000L
  private const val TIME_STOP_MAX_PNL_PCT = 2.0
  private const val TIME_STOP_MAX_MOMENTUM_PCT = 1.0
  private const val NEAR_TP_RATIO = 0.90
  private const val NEAR_TP_MIN_PNL_PCT = 10.0
  private const val NEAR_TP_STALL_FAST_MS = 15_000L
  private const val NEAR_TP_STALL_DEFAULT_MS = 20_000L
  private const val PROFIT_STALL_TRAIL_MS = 25_000L
  private const val DEAD_TAPE_FAST_MS = 10_000L
  private const val DEAD_TAPE_ADAPTIVE_MS = 12_000L
  private const val DEAD_TAPE_DEFAULT_MS = 15_000L
  private const val EXTREME_DUMP_MULTIPLIER = 1.35
  private const val ADAPTIVE_STRESSED_BREAKEVEN_MFE_PCT = 15.0

  fun evaluate(
    pnlPct: Double,
    drawdownFromPeakPct: Double,
    peakAboveEntry: Boolean,
    liquidityCollapsed: Boolean,
    stopLossPct: Double,
    maxDrawdownPct: Double,
    trailingStopPct: Double,
    takeProfitPct: Double,
    takeProfitAlreadyTaken: Boolean,
    configuredTakeProfitSellPct: Double,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityDropPct: Double,
    cumulativeSoldPct: Double = 0.0,
    maxFavorableExcursionPct: Double = 0.0,
    holdDurationMillis: Long = 0L,
    fastScalp: Boolean = false,
    exitProfile: HarvestProfile? = null,
    autoHarvestEnabled: Boolean = true,
    stagnantDurationMillis: Long = 0L
  ): DynamicExitPlan? {
    if (liquidityCollapsed) return DynamicExitPlan(DynamicExitTrigger.LIQUIDITY_COLLAPSE, 100)

    val dynamicMaxDrawdown = dynamicMaximumDrawdownThreshold(
      hardCeilingPct = maxDrawdownPct,
      volatilityPct = volatilityPct,
      momentumPct = momentumPct,
      liquidityDropPct = liquidityDropPct,
      cumulativeSoldPct = cumulativeSoldPct
    )
    if (dynamicMaxDrawdown > 0.0 && drawdownFromPeakPct >= dynamicMaxDrawdown) {
      val extremeDump = drawdownFromPeakPct >= dynamicMaxDrawdown * EXTREME_DUMP_MULTIPLIER
      return DynamicExitPlan(
        trigger = DynamicExitTrigger.MAX_DRAWDOWN,
        sellPercent = 100,
        effectiveMaxDrawdownPct = dynamicMaxDrawdown,
        requireImmediateExecution = extremeDump,
        detailReason = if (extremeDump) "EXTREME_DD" else null
      )
    }
    if (pnlPct <= -stopLossPct) {
      val extremeDump = stopLossPct > 0.0 && pnlPct <= -stopLossPct * EXTREME_DUMP_MULTIPLIER
      return DynamicExitPlan(
        trigger = DynamicExitTrigger.STOP_LOSS,
        sellPercent = 100,
        requireImmediateExecution = extremeDump,
        detailReason = if (extremeDump) "EXTREME_SL" else null
      )
    }

    // The selected exit profile remains active independently of Auto Harvest.
    // Auto Harvest controls cumulative QUANT harvesting, not protective exit behavior.
    val selectedProfile = exitProfile ?: if (fastScalp) HarvestProfile.FAST_SCALP else HarvestProfile.ADAPTIVE
    val breakevenActivationMfe = when (selectedProfile) {
      HarvestProfile.FAST_SCALP -> FAST_SCALP_BREAKEVEN_MFE_PCT
      HarvestProfile.ADAPTIVE -> if (momentumPct <= -5.0 || liquidityDropPct >= 15.0) {
        ADAPTIVE_STRESSED_BREAKEVEN_MFE_PCT
      } else {
        BREAKEVEN_ACTIVATION_MFE_PCT
      }
      HarvestProfile.MOMENTUM -> BREAKEVEN_ACTIVATION_MFE_PCT
      HarvestProfile.TREND_RIDE -> 25.0
    }
    val breakevenFloorPnl = when (selectedProfile) {
      HarvestProfile.FAST_SCALP -> FAST_SCALP_BREAKEVEN_FLOOR_PNL_PCT
      HarvestProfile.MOMENTUM, HarvestProfile.ADAPTIVE -> BREAKEVEN_FLOOR_PNL_PCT
      HarvestProfile.TREND_RIDE -> 0.25
    }
    if (maxFavorableExcursionPct.isFinite() &&
      maxFavorableExcursionPct >= breakevenActivationMfe &&
      pnlPct <= breakevenFloorPnl
    ) {
      return DynamicExitPlan(DynamicExitTrigger.BREAKEVEN_STOP, 100)
    }

    val baseTrailingThreshold = dynamicTrailingThreshold(
      trailingStopPct, maxDrawdownPct, volatilityPct, momentumPct, liquidityDropPct
    )
    val profileTrailingMultiplier = when (selectedProfile) {
      HarvestProfile.FAST_SCALP -> 0.80
      HarvestProfile.MOMENTUM -> when {
        momentumPct >= 5.0 -> 1.15
        momentumPct <= -10.0 -> 0.85
        else -> 1.0
      }
      HarvestProfile.TREND_RIDE -> 1.25
      HarvestProfile.ADAPTIVE -> 1.0
    }
    val trailingHardCeiling = maxDrawdownPct.takeIf { it.isFinite() && it > 0.0 } ?: baseTrailingThreshold
    val rawTrailingThreshold = (baseTrailingThreshold * profileTrailingMultiplier)
      .coerceIn(3.0, trailingHardCeiling.coerceAtLeast(3.0))
    val stalledInProfit = stagnantDurationMillis >= PROFIT_STALL_TRAIL_MS &&
      pnlPct.isFinite() && pnlPct >= 15.0 &&
      momentumPct.isFinite() && momentumPct <= 0.5
    val trailingThreshold = if (stalledInProfit) {
      minOf(rawTrailingThreshold, 5.0).coerceAtLeast(3.0)
    } else {
      rawTrailingThreshold
    }
    if (peakAboveEntry && drawdownFromPeakPct >= trailingThreshold) {
      return DynamicExitPlan(
        trigger = DynamicExitTrigger.TRAILING_STOP,
        sellPercent = 100,
        detailReason = if (stalledInProfit) "STALLED_PROFIT_TRAIL" else null
      )
    }

    // Dead-Tape exit: if a flat/losing coin has essentially zero meaningful price movement
    // (< 0.5%) for 10-15s straight and flat/weak momentum (<= 1.0%), cut/sell immediately
    // to free capital instead of leaving it stuck waiting for a rug or 5m expiry.
    val deadTapeThresholdMs = deadTapeThresholdMillis(selectedProfile)
    if (stagnantDurationMillis >= deadTapeThresholdMs &&
      holdDurationMillis >= deadTapeThresholdMs &&
      pnlPct <= TIME_STOP_MAX_PNL_PCT &&
      momentumPct.isFinite() &&
      momentumPct <= TIME_STOP_MAX_MOMENTUM_PCT
    ) {
      return DynamicExitPlan(
        trigger = DynamicExitTrigger.TIME_STOP,
        sellPercent = 100,
        detailReason = "DEAD_TAPE"
      )
    }

    // Time is a review signal, never an unconditional kill switch.
    // Soft review starts at 45s; flat/stalled coins exit at 60-90s so they
    // aren't left exposed to slow rugs, while coins with prior upside or strong
    // momentum receive 3m–5m windows.
    val timeStopReviewDue = isTimeStopReviewDue(holdDurationMillis)
    val adaptiveTimeStopDeadline = adaptiveTimeStopThresholdMillis(
      maxFavorableExcursionPct = maxFavorableExcursionPct,
      pnlPct = pnlPct,
      momentumPct = momentumPct,
      liquidityDropPct = liquidityDropPct,
      fastScalp = selectedProfile == HarvestProfile.FAST_SCALP
    )
    if (timeStopReviewDue &&
      holdDurationMillis >= adaptiveTimeStopDeadline &&
      pnlPct <= TIME_STOP_MAX_PNL_PCT &&
      momentumPct.isFinite() &&
      momentumPct <= TIME_STOP_MAX_MOMENTUM_PCT
    ) {
      return DynamicExitPlan(DynamicExitTrigger.TIME_STOP, 100)
    }

    val nearTpThresholdPct = if (takeProfitPct.isFinite() && takeProfitPct > 0.0) {
      maxOf(takeProfitPct * NEAR_TP_RATIO, NEAR_TP_MIN_PNL_PCT)
    } else Double.POSITIVE_INFINITY
    val nearTpStallMs = if (selectedProfile == HarvestProfile.FAST_SCALP) {
      NEAR_TP_STALL_FAST_MS
    } else {
      NEAR_TP_STALL_DEFAULT_MS
    }
    val nearTpStalled = !takeProfitAlreadyTaken &&
      takeProfitPct.isFinite() && takeProfitPct > 0.0 &&
      pnlPct >= nearTpThresholdPct &&
      momentumPct.isFinite() && momentumPct <= 2.0 &&
      stagnantDurationMillis >= nearTpStallMs

    if (!takeProfitAlreadyTaken && (pnlPct >= takeProfitPct || nearTpStalled)) {
      return DynamicExitPlan(
        trigger = DynamicExitTrigger.TAKE_PROFIT,
        sellPercent = if (autoHarvestEnabled) {
          dynamicTakeProfitSellPercent(
            configuredTakeProfitSellPct, momentumPct, volatilityPct, liquidityDropPct
          )
        } else {
          // Manual mode must honor the user's exact Sell % / Signal setting.
          configuredTakeProfitSellPct.takeIf { it.isFinite() }?.roundToInt()?.coerceIn(1, 100) ?: 100
        },
        detailReason = if (nearTpStalled && pnlPct < takeProfitPct) "NEAR_TP_STALL" else null
      )
    }
    return null
  }

  /**
   * Soft review begins at 45s; flat/stalled coins exit at 60-90s.
   * Positions that previously showed upside or remain profitable get 3m,
   * while strong liquid runners can use up to 5m.
   */
  fun isTimeStopReviewDue(holdDurationMillis: Long): Boolean =
    holdDurationMillis >= TIME_STOP_SOFT_REVIEW_MS

  fun deadTapeThresholdMillis(profile: HarvestProfile): Long = when (profile) {
    HarvestProfile.FAST_SCALP -> DEAD_TAPE_FAST_MS
    HarvestProfile.ADAPTIVE -> DEAD_TAPE_ADAPTIVE_MS
    HarvestProfile.MOMENTUM, HarvestProfile.TREND_RIDE -> DEAD_TAPE_DEFAULT_MS
  }

  fun adaptiveTimeStopThresholdMillis(
    maxFavorableExcursionPct: Double,
    pnlPct: Double,
    momentumPct: Double,
    liquidityDropPct: Double,
    fastScalp: Boolean = false
  ): Long {
    val mfe = maxFavorableExcursionPct.takeIf { it.isFinite() } ?: 0.0
    val pnl = pnlPct.takeIf { it.isFinite() } ?: 0.0
    val momentum = momentumPct.takeIf { it.isFinite() } ?: 0.0
    val liquidityDrop = liquidityDropPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0

    return when {
      momentum >= 10.0 && liquidityDrop < 10.0 -> TIME_STOP_RUNNER_HOLD_MS
      mfe >= 10.0 || pnl > TIME_STOP_MAX_PNL_PCT || momentum >= 2.0 ->
        TIME_STOP_EXTENDED_HOLD_MS
      fastScalp || momentum <= 0.0 -> TIME_STOP_FAST_HOLD_MS
      else -> TIME_STOP_BASE_HOLD_MS
    }
  }

  /**
   * QUANT adapts the trigger below the user-configured hard ceiling.
   * Strong momentum, volatility and already-realized harvest allow more room;
   * deteriorating momentum/liquidity tighten protection. The threshold can
   * never exceed the configured ceiling, and missing/non-finite features are neutral.
   */
  fun dynamicMaximumDrawdownThreshold(
    hardCeilingPct: Double,
    volatilityPct: Double,
    momentumPct: Double,
    liquidityDropPct: Double,
    cumulativeSoldPct: Double
  ): Double {
    if (!hardCeilingPct.isFinite() || hardCeilingPct <= 0.0) return 0.0
    val ceiling = hardCeilingPct.coerceIn(1.0, 100.0)
    val volatility = volatilityPct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 0.0
    val momentum = momentumPct.takeIf { it.isFinite() } ?: 0.0
    val liquidityDrop = liquidityDropPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val harvested = cumulativeSoldPct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 0.0

    val volatilityRoom = (volatility / 100.0) * 0.10
    val momentumRoom = when {
      momentum >= 20.0 -> 0.10
      momentum >= 5.0 -> 0.05
      momentum <= -25.0 -> -0.20
      momentum <= -10.0 -> -0.05
      else -> 0.0
    }
    val liquidityPenalty = when {
      liquidityDrop >= 35.0 -> 0.35
      liquidityDrop >= 20.0 -> 0.20
      liquidityDrop >= 10.0 -> 0.10
      else -> 0.0
    }
    val realizedHarvestRoom = (harvested / 100.0) * 0.10
    val multiplier = (0.90 + volatilityRoom + momentumRoom + realizedHarvestRoom - liquidityPenalty)
      .coerceIn(0.35, 1.0)
    return (ceiling * multiplier).coerceIn(minOf(1.0, ceiling), ceiling)
  }

  fun dynamicTrailingThreshold(
    basePct: Double,
    maxDrawdownPct: Double,
    volatilityPct: Double,
    momentumPct: Double,
    liquidityDropPct: Double = 0.0
  ): Double {
    val volatilityAdjustment = (volatilityPct.coerceIn(0.0, 100.0) / 100.0) * 0.35
    val momentumAdjustment = when {
      momentumPct >= 20.0 -> 0.15
      momentumPct <= -10.0 -> -0.20
      else -> 0.0
    }
    val safeLiqDrop = liquidityDropPct.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val liquidityAdjustment = when {
      safeLiqDrop >= 35.0 -> -0.30
      safeLiqDrop >= 20.0 -> -0.20
      safeLiqDrop >= 10.0 -> -0.10
      else -> 0.0
    }
    val hardCeiling = maxDrawdownPct.takeIf { it.isFinite() && it > 0.0 } ?: basePct
    return (basePct.coerceAtLeast(3.0) * (1.0 + volatilityAdjustment + momentumAdjustment + liquidityAdjustment))
      .coerceIn(3.0, hardCeiling.coerceAtLeast(3.0))
  }

  fun dynamicTakeProfitSellPercent(
    configuredPct: Double,
    momentumPct: Double,
    volatilityPct: Double,
    liquidityDropPct: Double
  ): Int {
    val base = configuredPct.coerceIn(10.0, 100.0)
    val momentumFactor = when {
      momentumPct >= 20.0 -> 0.65
      momentumPct >= 5.0 -> 0.80
      momentumPct <= -10.0 -> 1.25
      else -> 1.0
    }
    val volatilityFactor = when {
      volatilityPct >= 50.0 -> 1.15
      volatilityPct >= 25.0 -> 1.05
      else -> 1.0
    }
    val liquidityFactor = if (liquidityDropPct >= 20.0) 1.25 else 1.0
    return (base * momentumFactor * volatilityFactor * liquidityFactor)
      .toInt().coerceIn(10, 100)
  }
}

sealed interface ExitConfirmationDecision {
  data class Confirmed(val plan: DynamicExitPlan, val confirmationTicks: Int) : ExitConfirmationDecision
  data class AwaitingConfirmation(
    val plan: DynamicExitPlan,
    val currentTicks: Int,
    val requiredTicks: Int
  ) : ExitConfirmationDecision
  data object Hold : ExitConfirmationDecision
}

/**
 * Prevents single-tick outlier swaps/quotes from falsely closing a position via
 * MAX_DRAWDOWN, STOP_LOSS, or TRAILING_STOP. Those triggers require 2 consecutive
 * valid RISK ticks. LIQUIDITY_COLLAPSE already requires 2 samples in LiquidityAwareExitEngine,
 * and TAKE_PROFIT executes immediately on target hit.
 */
class ExitConfirmationTracker(
  private val requiredDestructiveTicks: Int = 2
) {
  private val destructiveStreaks = mutableMapOf<Long, Int>()
  private val confirmedExitRequests = mutableSetOf<Long>()

  @Synchronized
  fun recordEvaluation(positionId: Long, plan: DynamicExitPlan?): ExitConfirmationDecision {
    if (plan == null) {
      destructiveStreaks.remove(positionId)
      return ExitConfirmationDecision.Hold
    }
    if (plan.requireImmediateExecution) {
      destructiveStreaks.remove(positionId)
      confirmedExitRequests.add(positionId)
      return ExitConfirmationDecision.Confirmed(plan = plan, confirmationTicks = 1)
    }
    return when (plan.trigger) {
      DynamicExitTrigger.LIQUIDITY_COLLAPSE,
      DynamicExitTrigger.TAKE_PROFIT -> {
        destructiveStreaks.remove(positionId)
        confirmedExitRequests.add(positionId)
        ExitConfirmationDecision.Confirmed(plan = plan, confirmationTicks = 1)
      }
      DynamicExitTrigger.MAX_DRAWDOWN,
      DynamicExitTrigger.STOP_LOSS,
      DynamicExitTrigger.BREAKEVEN_STOP,
      DynamicExitTrigger.TRAILING_STOP,
      DynamicExitTrigger.TIME_STOP -> {
        val next = (destructiveStreaks[positionId] ?: 0) + 1
        destructiveStreaks[positionId] = next
        if (next >= requiredDestructiveTicks) {
          destructiveStreaks.remove(positionId)
          confirmedExitRequests.add(positionId)
          ExitConfirmationDecision.Confirmed(plan = plan, confirmationTicks = next)
        } else {
          ExitConfirmationDecision.AwaitingConfirmation(
            plan = plan,
            currentTicks = next,
            requiredTicks = requiredDestructiveTicks
          )
        }
      }
    }
  }

  /** Resets streak on missing/stale quotes so non-adjacent glitches never stack. */
  /** True while a destructive RISK trigger is awaiting its required consecutive ticks. */
  @Synchronized
  fun hasPendingDestructiveExit(positionId: Long): Boolean =
    (destructiveStreaks[positionId] ?: 0) > 0 || confirmedExitRequests.contains(positionId)

  @Synchronized
  fun resetOnInvalidQuote(positionId: Long) {
    destructiveStreaks.remove(positionId)
  }

  @Synchronized
  fun clear(positionId: Long) {
    destructiveStreaks.remove(positionId)
    confirmedExitRequests.remove(positionId)
  }

  @Synchronized
  fun clearAll() {
    destructiveStreaks.clear()
    confirmedExitRequests.clear()
  }
}

