package com.example.engine

import java.util.Locale

data class CachedRiskQuote(
  val mint: String,
  val priceUsd: Double,
  val marketCapUsd: Double,
  val liquidityUsd: Double?,
  val blockId: Long?,
  val quoteCreatedAtMillis: Long?,
  val fetchedAtMillis: Long
)

enum class RiskPoolAcceptStatus {
  ACCEPTED,
  STALE_BLOCK_REJECTED,
  SPIKE_CONFIRMATION_PENDING
}

/**
 * Manages the active RISK mint pool (max 30 distinct mints) for the fixed
 * 1,000ms (1 RPS) RISK polling loop, while retaining each mint's last valid
 * snapshot & totalSupply after exit so closed trades and re-entries retain context.
 */
class RiskMintPool(
  private val maxPoolSize: Int = SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH
) {
  companion object {
    const val SPIKE_JUMP_MULTIPLIER = 1.25
    const val SPIKE_CONFIRM_HOLD_RATIO = 0.80
    const val SPIKE_MAX_AGE_MS = 10_000L
    const val MIN_NULL_BLOCK_CONFIRM_DELAY_MS = 350L
  }

  private data class PendingMcSpike(
    val marketCapUsd: Double,
    val blockId: Long?,
    val fetchedAtMillis: Long,
    val isConfirmed: Boolean
  )

  private val activePool = linkedMapOf<String, String>() // lowercase mint -> canonical mint
  private val watchPool = linkedMapOf<String, String>()  // lowercase mint -> canonical mint
  private val totalSupplyByMint = linkedMapOf<String, Double>()
  private val totalSupplyFromChainByMint = linkedMapOf<String, Boolean>()
  private val baselineMarketCapByMint = linkedMapOf<String, Double>()
  private val lastQuoteByMint = linkedMapOf<String, CachedRiskQuote>()
  private val lastBlockIdByMint = linkedMapOf<String, Long>()
  private val lastConfirmedBlockIdByMint = linkedMapOf<String, Long>()
  private val pendingSpikeByMint = linkedMapOf<String, PendingMcSpike>()
  // Tracks per-source reported liquidity per mint so switching sources or GMGN entry
  // liquidity never skews LiquidityAwareExitEngine's collapse baseline.
  private val jupiterLiquiditySeriesByMint = linkedMapOf<String, MutableList<Double>>()
  private val lastLiquiditySourceByMint = linkedMapOf<String, String>()
  private val entryLiquidityBaselineByMint = linkedMapOf<String, Double>()

  @Synchronized
  fun enrollActivePosition(
    mint: String,
    totalSupply: Double? = null,
    baselineMarketCapUsd: Double? = null,
    supplyFromChain: Boolean = false
  ) {
    val clean = mint.trim()
    if (clean.isEmpty()) return
    val key = clean.lowercase(Locale.US)
    if (totalSupply != null && totalSupply.isFinite() && totalSupply > 0.0) {
      if (supplyFromChain || totalSupplyFromChainByMint[key] != true) {
        totalSupplyByMint[key] = totalSupply
        if (supplyFromChain) {
          totalSupplyFromChainByMint[key] = true
        }
      }
    }
    if (baselineMarketCapUsd != null && baselineMarketCapUsd.isFinite() && baselineMarketCapUsd > 0.0) {
      baselineMarketCapByMint[key] = baselineMarketCapUsd
      pendingSpikeByMint.remove(key)
    }
    watchPool.remove(key)
    if (!activePool.containsKey(key) && activePool.size < maxPoolSize) {
      activePool[key] = clean
    } else if (activePool.containsKey(key)) {
      activePool[key] = clean
    }
  }

  @Synchronized
  fun seedBaselineMarketCapIfAbsent(mint: String, baselineMarketCapUsd: Double?) {
    if (baselineMarketCapUsd == null || !baselineMarketCapUsd.isFinite() || baselineMarketCapUsd <= 0.0) return
    val key = mint.trim().lowercase(Locale.US)
    if (key.isEmpty()) return
    if (!baselineMarketCapByMint.containsKey(key)) {
      baselineMarketCapByMint[key] = baselineMarketCapUsd
    }
  }

  @Synchronized
  fun syncPool(activeMints: List<String>, watchMints: List<String> = emptyList()): List<String> {
    val nextActive = linkedMapOf<String, String>()
    for (mint in activeMints) {
      val clean = mint.trim()
      if (clean.isEmpty()) continue
      val key = clean.lowercase(Locale.US)
      if (!nextActive.containsKey(key)) {
        nextActive[key] = clean
      }
      if (nextActive.size >= maxPoolSize) break
    }
    activePool.clear()
    activePool.putAll(nextActive)

    val nextWatch = linkedMapOf<String, String>()
    val remainingCapacity = (maxPoolSize - activePool.size).coerceAtLeast(0)
    if (remainingCapacity > 0) {
      for (mint in watchMints) {
        val clean = mint.trim()
        if (clean.isEmpty()) continue
        val key = clean.lowercase(Locale.US)
        if (activePool.containsKey(key) || nextWatch.containsKey(key)) continue
        nextWatch[key] = clean
        if (nextWatch.size >= remainingCapacity) break
      }
    }
    watchPool.clear()
    watchPool.putAll(nextWatch)
    return currentBatchMints()
  }

  @Synchronized
  fun removeOnExit(mint: String, stillOpenOnSameMint: Boolean = false) {
    if (stillOpenOnSameMint) return
    val key = mint.trim().lowercase(Locale.US)
    activePool.remove(key)
    jupiterLiquiditySeriesByMint.remove(key)
    lastLiquiditySourceByMint.remove(key)
    entryLiquidityBaselineByMint.remove(key)
    baselineMarketCapByMint.remove(key)
    pendingSpikeByMint.remove(key)
    // Intentionally keep lastQuoteByMint[key], totalSupplyByMint[key], and lastBlockIdByMint[key]
    // so closed position snapshots and re-entry calculations can use the last confirmed snapshot.
  }

  @Synchronized
  fun seedEntryLiquidityBaseline(mint: String, entryLiquidityUsd: Double) {
    if (!entryLiquidityUsd.isFinite() || entryLiquidityUsd <= 0.0) return
    val key = mint.trim().lowercase(Locale.US)
    if (key.isNotEmpty()) entryLiquidityBaselineByMint[key] = entryLiquidityUsd
  }

  @Synchronized
  fun entryLiquidityBaseline(mint: String): Double =
    entryLiquidityBaselineByMint[mint.trim().lowercase(Locale.US)] ?: 0.0

  @Synchronized
  fun recordLiquiditySample(
    mint: String,
    reportedLiquidityUsd: Double?,
    sourceTag: String = "JUPITER_V3"
  ): List<Double> {
    val key = mint.trim().lowercase(Locale.US)
    if (key.isEmpty()) return emptyList()
    val series = jupiterLiquiditySeriesByMint.getOrPut(key) { mutableListOf() }
    val prevSource = lastLiquiditySourceByMint[key]
    if (prevSource != null && prevSource != sourceTag) {
      series.clear()
    }
    lastLiquiditySourceByMint[key] = sourceTag
    val sample = reportedLiquidityUsd?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    series.add(sample)
    while (series.size > 12) series.removeAt(0)
    return series.toList()
  }

  @Synchronized
  fun liquiditySeries(mint: String): List<Double> =
    jupiterLiquiditySeriesByMint[mint.trim().lowercase(Locale.US)]?.toList() ?: emptyList()

  @Synchronized
  fun currentBatchMints(): List<String> {
    if (activePool.isEmpty() && watchPool.isEmpty()) return emptyList()
    val combined = ArrayList<String>(minOf(maxPoolSize, activePool.size + watchPool.size))
    combined.addAll(activePool.values)
    for (watch in watchPool.values) {
      if (combined.size >= maxPoolSize) break
      combined.add(watch)
    }
    return combined
  }

  @Synchronized
  fun activeSize(): Int = activePool.size

  @Synchronized
  fun totalPooledSize(): Int = (activePool.size + watchPool.size).coerceAtMost(maxPoolSize)

  @Synchronized
  fun cacheTotalSupply(mint: String, totalSupply: Double?, fromChain: Boolean = false) {
    if (totalSupply == null || !totalSupply.isFinite() || totalSupply <= 0.0) return
    val key = mint.trim().lowercase(Locale.US)
    if (key.isEmpty()) return
    if (fromChain || totalSupplyFromChainByMint[key] != true) {
      totalSupplyByMint[key] = totalSupply
      if (fromChain) {
        totalSupplyFromChainByMint[key] = true
      }
    }
  }

  @Synchronized
  fun hasOnChainTotalSupply(mint: String): Boolean =
    totalSupplyFromChainByMint[mint.trim().lowercase(Locale.US)] == true

  @Synchronized
  fun getCachedTotalSupply(mint: String): Double? =
    totalSupplyByMint[mint.trim().lowercase(Locale.US)]

  @Synchronized
  fun acceptQuote(
    snapshot: JupiterRiskSnapshot,
    resolvedMarketCapUsd: Double
  ): Pair<RiskPoolAcceptStatus, CachedRiskQuote?> {
    val key = snapshot.mint.trim().lowercase(Locale.US)
    val previousBlockId = lastBlockIdByMint[key]
    val previousConfirmedBlockId = lastConfirmedBlockIdByMint[key]
    if (snapshot.blockId != null) {
      if (snapshot.isConfirmed) {
        if (previousConfirmedBlockId != null && snapshot.blockId < previousConfirmedBlockId) {
          return RiskPoolAcceptStatus.STALE_BLOCK_REJECTED to lastQuoteByMint[key]
        }
      } else {
        val floorBlock = maxOf(previousBlockId ?: Long.MIN_VALUE, previousConfirmedBlockId ?: Long.MIN_VALUE)
        if (floorBlock != Long.MIN_VALUE && snapshot.blockId < floorBlock) {
          return RiskPoolAcceptStatus.STALE_BLOCK_REJECTED to lastQuoteByMint[key]
        }
      }
    }

    val previousQuote = lastQuoteByMint[key]
    val referenceMc = previousQuote?.marketCapUsd ?: baselineMarketCapByMint[key]
    if (referenceMc != null && referenceMc.isFinite() && referenceMc > 0.0 &&
      resolvedMarketCapUsd > referenceMc * SPIKE_JUMP_MULTIPLIER
    ) {
      val pending = pendingSpikeByMint[key]
      if (!snapshot.isConfirmed) {
        // Processed WebSocket frames may never self-confirm an upward MC spike (guards microforks).
        // Record the candidate spike so a subsequent confirmed HTTP snapshot can confirm it promptly.
        if (pending == null ||
          !pending.isConfirmed ||
          (snapshot.fetchedAtMillis - pending.fetchedAtMillis) > SPIKE_MAX_AGE_MS
        ) {
          if (pending == null || !pending.isConfirmed) {
            pendingSpikeByMint[key] = PendingMcSpike(
              marketCapUsd = resolvedMarketCapUsd,
              blockId = snapshot.blockId,
              fetchedAtMillis = snapshot.fetchedAtMillis,
              isConfirmed = false
            )
          }
        }
        return RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING to previousQuote
      }

      if (pending == null || (snapshot.fetchedAtMillis - pending.fetchedAtMillis) > SPIKE_MAX_AGE_MS) {
        pendingSpikeByMint[key] = PendingMcSpike(
          marketCapUsd = resolvedMarketCapUsd,
          blockId = snapshot.blockId,
          fetchedAtMillis = snapshot.fetchedAtMillis,
          isConfirmed = true
        )
        return RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING to previousQuote
      }

      val isConfirmedFollowUp = if (!pending.isConfirmed) {
        // An unconfirmed WS spike is immediately verified once a confirmed RPC snapshot agrees
        // at the same or newer slot.
        snapshot.blockId == null || pending.blockId == null || snapshot.blockId >= pending.blockId
      } else if (snapshot.blockId != null && pending.blockId != null) {
        snapshot.blockId > pending.blockId
      } else {
        (snapshot.fetchedAtMillis - pending.fetchedAtMillis) >= MIN_NULL_BLOCK_CONFIRM_DELAY_MS
      }
      if (!isConfirmedFollowUp) {
        return RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING to previousQuote
      }
      val confirmFloor = minOf(pending.marketCapUsd * SPIKE_CONFIRM_HOLD_RATIO, referenceMc * SPIKE_JUMP_MULTIPLIER)
      if (resolvedMarketCapUsd < confirmFloor) {
        pendingSpikeByMint[key] = PendingMcSpike(
          marketCapUsd = resolvedMarketCapUsd,
          blockId = snapshot.blockId,
          fetchedAtMillis = snapshot.fetchedAtMillis,
          isConfirmed = true
        )
        return RiskPoolAcceptStatus.SPIKE_CONFIRMATION_PENDING to previousQuote
      }
      // Confirmed across cluster confirmation / distinct slot; clear pending spike and accept below.
      pendingSpikeByMint.remove(key)
    } else {
      pendingSpikeByMint.remove(key)
    }

    if (snapshot.blockId != null) {
      if (snapshot.isConfirmed) {
        lastConfirmedBlockIdByMint[key] = maxOf(previousConfirmedBlockId ?: snapshot.blockId, snapshot.blockId)
        lastBlockIdByMint[key] = maxOf(previousBlockId ?: snapshot.blockId, snapshot.blockId)
      } else {
        lastBlockIdByMint[key] = maxOf(previousBlockId ?: snapshot.blockId, snapshot.blockId)
      }
    }
    val quote = CachedRiskQuote(
      mint = snapshot.mint,
      priceUsd = snapshot.priceUsd,
      marketCapUsd = resolvedMarketCapUsd,
      liquidityUsd = snapshot.liquidityUsd ?: previousQuote?.liquidityUsd,
      blockId = snapshot.blockId ?: previousQuote?.blockId,
      quoteCreatedAtMillis = snapshot.quoteCreatedAtMillis,
      fetchedAtMillis = snapshot.fetchedAtMillis
    )
    lastQuoteByMint[key] = quote
    return RiskPoolAcceptStatus.ACCEPTED to quote
  }

  @Synchronized
  fun lastSnapshot(mint: String): CachedRiskQuote? =
    lastQuoteByMint[mint.trim().lowercase(Locale.US)]
}
