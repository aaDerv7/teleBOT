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
  STALE_BLOCK_REJECTED
}

/**
 * Manages the active RISK mint pool (max 30 distinct mints) for the fixed
 * 1,000ms (1 RPS) RISK polling loop, while retaining each mint's last valid
 * snapshot & totalSupply after exit so closed trades and re-entries retain context.
 */
class RiskMintPool(
  private val maxPoolSize: Int = SolanaOnChainRiskClient.MAX_MINTS_PER_BATCH
) {
  private val activePool = linkedMapOf<String, String>() // lowercase mint -> canonical mint
  private val watchPool = linkedMapOf<String, String>()  // lowercase mint -> canonical mint
  private val totalSupplyByMint = linkedMapOf<String, Double>()
  private val lastQuoteByMint = linkedMapOf<String, CachedRiskQuote>()
  private val lastBlockIdByMint = linkedMapOf<String, Long>()
  // Tracks per-source reported liquidity per mint so switching sources or GMGN entry
  // liquidity never skews LiquidityAwareExitEngine's collapse baseline.
  private val jupiterLiquiditySeriesByMint = linkedMapOf<String, MutableList<Double>>()
  private val lastLiquiditySourceByMint = linkedMapOf<String, String>()
  private val entryLiquidityBaselineByMint = linkedMapOf<String, Double>()

  @Synchronized
  fun enrollActivePosition(mint: String, totalSupply: Double? = null) {
    val clean = mint.trim()
    if (clean.isEmpty()) return
    val key = clean.lowercase(Locale.US)
    if (totalSupply != null && totalSupply.isFinite() && totalSupply > 0.0) {
      totalSupplyByMint[key] = totalSupply
    }
    watchPool.remove(key)
    if (!activePool.containsKey(key) && activePool.size < maxPoolSize) {
      activePool[key] = clean
    } else if (activePool.containsKey(key)) {
      activePool[key] = clean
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
  fun cacheTotalSupply(mint: String, totalSupply: Double?) {
    if (totalSupply == null || !totalSupply.isFinite() || totalSupply <= 0.0) return
    val key = mint.trim().lowercase(Locale.US)
    if (key.isNotEmpty()) totalSupplyByMint[key] = totalSupply
  }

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
    if (snapshot.blockId != null && previousBlockId != null && snapshot.blockId < previousBlockId) {
      return RiskPoolAcceptStatus.STALE_BLOCK_REJECTED to lastQuoteByMint[key]
    }
    if (snapshot.blockId != null) {
      lastBlockIdByMint[key] = snapshot.blockId
    }
    val previousQuote = lastQuoteByMint[key]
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
