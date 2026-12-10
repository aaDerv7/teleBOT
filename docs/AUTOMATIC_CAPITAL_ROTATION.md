# Automatic Capital Rotation — Design Specification

## Status and rollout

This document specifies the next stage after Capital Opportunity Score v1 (WATCH ONLY).
It is a design contract, not an implementation or authorization for LIVE automatic rotation.

Rollout:
1. WATCH ONLY: calculate and log candidate-vs-holding comparisons.
2. PAPER AUTO-ROTATION: execute the full simulated SELL-confirm-BUY lifecycle and persist outcomes.
3. LIVE GUARDRAILED: only after PAPER evidence and explicit approval; begin with a strict per-session rotation limit and retain a kill switch.

## Objective

Use occupied capital more productively when a newly validated candidate has a materially better risk-adjusted, fee-adjusted opportunity than the weakest eligible open position. Avoid churn: a higher raw score alone is never sufficient to rotate.

## Responsibilities

- SCOUT discovers candidates; it does not decide rotation.
- ANALYST must produce a complete PASS snapshot for a candidate.
- QUANT ranks opportunities and requests a rotation.
- RISK is the final authority for whether the old position may be sold and whether the new candidate may be bought. RISK can veto either leg.
- SNIPER executes the approved SELL/BUY workflow.
- BANK reconciles proceeds and wallet balance; it does not invent available funds.

RISK continues managing every open position regardless of SCOUT, ANALYST, SNIPER, or BANK automation switches.

## Candidate queue

Maintain a bounded, deduplicated pending-candidate queue keyed by normalized mint.

A candidate is eligible only when:
- it has a fresh, complete ANALYST PASS;
- its required QUANT fields are present (expected net return, probability of profit, confidence);
- its latest market snapshot is fresh (initial target: <= 5 seconds at decision time);
- its security and liquidity checks pass;
- it has not expired (initial queue TTL: 30 seconds);
- it is not already open, pending BUY, pending SELL, or under rotation.

Keep the best eligible candidate per mint and rank the queue by opportunity score. Expire stale entries; never execute a stale queued candidate merely because a slot became free.

## Selecting the position to replace

When all configured position slots are occupied:
1. Score every eligible open position using fresh Jupiter RISK data and sufficient market history.
2. Exclude positions with pending transactions, active exit confirmation, an existing rotation lock, or unavailable/stale market data.
3. Exclude positions protected by a stronger active market thesis (for example, strong momentum with improving liquidity) unless a hard RISK exit independently requires action.
4. Select the lowest-scoring remaining eligible position as the replacement candidate.

If no position is safely eligible, do not rotate. Continue managing all positions normally.

## Rotation decision

A rotation request requires all of the following:
- candidate score exceeds the selected holding score by at least 15 points (existing v1 threshold);
- candidate expected net return is positive and its probability/confidence inputs are valid;
- fee- and slippage-adjusted incremental value of switching is positive after both SELL and BUY costs, priority fees, and a configurable uncertainty buffer;
- the advantage persists across at least two fresh decision snapshots (hysteresis; no one-tick flips);
- candidate and holding snapshots remain fresh at execution time;
- RISK approves the SELL and later independently approves the BUY.

The 15-point score margin is a ranking guard, not a substitute for net-value calculation. Do not double-count fees if QUANT expected net return already includes them; document the cost basis used by each input.

## State machine

`IDLE -> CANDIDATE_QUEUED -> COMPARING -> ROTATION_RESERVED -> SELL_REQUESTED -> SELL_CONFIRMED -> CANDIDATE_REVALIDATED -> BUY_REQUESTED -> BUY_CONFIRMED -> COMPLETE`

Abort paths:
- Any RISK veto, stale snapshot, expired candidate, lost score advantage, failed SELL, or failed reconciliation transitions to `ABORTED`.
- If SELL has not been confirmed, do not submit BUY.
- If SELL is confirmed but candidate revalidation or BUY fails, retain proceeds as SOL; do not force a different purchase.
- Release rotation locks only after transaction reconciliation and state persistence.

## Execution and accounting invariants

- One rotation lock per old position and one pending rotation per candidate mint.
- One SELL transaction at a time for the selected position.
- Confirm actual on-chain token delta and actual SOL proceeds; request acceptance is not settlement.
- Use confirmed proceeds and wallet balance for BUY sizing; account for network/priority fees and reserve required SOL.
- Never sell more than the remaining token amount. Preserve the existing cumulative-harvest invariant: confirmed cumulative sold amount is the source of truth.
- Do not allow rotation to bypass stop-loss, drawdown, liquidity-collapse, trailing, breakeven, or other RISK protections.
- Rotation is not a reason to suppress a valid hard-risk exit.
- Persist each transition, score inputs, timestamps, market snapshot identifiers, transaction signatures, fees, and abort reason for auditability.

## PAPER validation

PAPER must simulate the entire lifecycle, not merely print ROTATION ADVANTAGE:
- queue and expire candidates;
- reserve a selected holding;
- simulate SELL settlement and proceeds;
- revalidate the queued candidate;
- simulate BUY using available proceeds;
- record counterfactual hold-vs-rotate outcomes.

Track at minimum:
- realized net PnL after simulated costs;
- slippage and fee assumptions;
- rotation frequency and churn;
- time spent in SOL after SELL;
- candidate price movement between decision and simulated BUY;
- outcomes versus holding the original position;
- veto, abort, and failed-leg rates;
- score calibration by score bucket.

Do not promote to LIVE based on a handful of profitable rotations. Require a meaningful sample, positive net incremental expectancy versus hold, and no material deterioration in drawdown or tail loss. Thresholds and sample requirements must be set from collected PAPER data, not assumed in advance.

## Initial operational guardrails

- PAPER only by default.
- Global Automatic Rotation enable switch defaults OFF.
- Separate per-session maximum rotation count and cooldown.
- A manual emergency disable must stop new rotations immediately while leaving RISK protection active.
- No simultaneous rotation chains; complete reconciliation before another rotation.
- No forced BUY after SELL.
- No LIVE enablement without explicit user approval after reviewing PAPER evidence.

## Acceptance criteria

1. Full slots plus a superior fresh candidate creates a queued rotation proposal, not an immediate SELL.
2. A candidate advantage below 15 points never triggers a rotation.
3. A stale candidate or stale holding snapshot cannot trigger a rotation.
4. A single transient score spike cannot trigger a rotation.
5. RISK veto prevents SELL; BUY is impossible before confirmed SELL settlement.
6. Candidate losing eligibility after SELL leaves funds in SOL.
7. Actual confirmed proceeds, fees, and remaining token amount reconcile correctly.
8. Existing open-position RISK polling and hard exits continue throughout every rotation state.
9. PAPER logs and persisted records allow replay of every decision and comparison against holding the original position.
