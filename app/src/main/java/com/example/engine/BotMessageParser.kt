package com.example.engine

import java.util.Locale

data class NewPairSignal(
  val contractAddress: String,
  val symbol: String,
  val liquidityUsd: Double,
  val marketCapUsd: Double,
  val pool: String
)

data class RickAuditReport(
  val contractAddress: String,
  val symbol: String,
  val marketCapUsd: Double,
  val liquidityUsd: Double,
  val top10HoldersPct: Double,
  val devHoldingPct: Double,
  val insiderBundlePct: Double,
  val snipersCount: Int,
  val mintDisabled: Boolean,
  val freezeDisabled: Boolean,
  val solPriceUsd: Double? = null
)

sealed class TrojanEvent {
  data class BuyConfirmation(
    val contractAddress: String?,
    val symbol: String?,
    val spentSol: Double?,
    val entryMarketCapUsd: Double?,
    val walletBalanceSol: Double?
  ) : TrojanEvent()

  data class SellReceipt(
    val contractAddress: String?,
    val symbol: String?,
    val pnlPct: Double?,
    val pnlSol: Double?,
    val receivedSol: Double?,
    val walletBalanceSol: Double?
  ) : TrojanEvent()
}

object BotMessageParser {

  private val SYSTEM_ADDRESSES = setOf(
    "So11111111111111111111111111111111111111112",
    "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
    "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB",
    "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
    "11111111111111111111111111111111"
  )

  private val CA_REGEX = Regex("""\b([1-9A-HJ-NP-Za-km-z]{32,44})\b""")
  private val SYMBOL_REGEX = Regex("""(?:\$([A-Za-z0-9_]{2,14})\b|Ticker:\s*([A-Za-z0-9_]{2,14})|Token:\s*\$?([A-Za-z0-9_]{2,14}))""", RegexOption.IGNORE_CASE)

  private val LIQUIDITY_REGEX = Regex("""(?:Liq(?:uidity)?|LP)\s*[:\-]?\s*\$?([\d,]+(?:\.\d+)?)\s*([KMB])?""", RegexOption.IGNORE_CASE)
  private val MARKET_CAP_REGEX = Regex("""(?:MC|Mcap|Market\s*Cap|FDV)\s*[:\-]?\s*\$?([\d,]+(?:\.\d+)?)\s*([KMB])?""", RegexOption.IGNORE_CASE)

  private val TOP10_REGEX = Regex("""(?:Top\s*10|T10|TH|Holders?)\s*[:\-]?\s*([\d.]+)\s*%""", RegexOption.IGNORE_CASE)
  private val DEV_REGEX = Regex("""(?:Dev|Creator)\s*(?:Hold(?:ing)?s?)?\s*[:\-]?\s*([\d.]+)\s*%""", RegexOption.IGNORE_CASE)
  private val BUNDLE_REGEX = Regex("""(?:Bundle|Bundled|Insider|Insiders)\s*[:\-]?\s*([\d.]+)\s*%""", RegexOption.IGNORE_CASE)
  private val SNIPERS_REGEX = Regex("""(?:Snipers?|Fresh)\s*[:\-]?\s*(\d+)""", RegexOption.IGNORE_CASE)

  private val MINT_DISABLED_REGEX = Regex("""Mint(?:\s*Auth(?:ority)?)?\s*[:\-]?\s*(?:Disabled|Revoked|Off|No|False|✅|🟢|❌\s*Mint)""", RegexOption.IGNORE_CASE)
  private val MINT_ENABLED_REGEX = Regex("""Mint(?:\s*Auth(?:ority)?)?\s*[:\-]?\s*(?:Enabled|Active|Mintable|⚠️|🔴)""", RegexOption.IGNORE_CASE)
  private val FREEZE_DISABLED_REGEX = Regex("""Freeze(?:\s*Auth(?:ority)?)?\s*[:\-]?\s*(?:Disabled|Revoked|Off|No|False|✅|🟢|❌\s*Freeze)""", RegexOption.IGNORE_CASE)
  private val FREEZE_ENABLED_REGEX = Regex("""Freeze(?:\s*Auth(?:ority)?)?\s*[:\-]?\s*(?:Enabled|Active|⚠️|🔴)""", RegexOption.IGNORE_CASE)

  private val SOL_PRICE_REGEX = Regex("""SOL\s*[:\-@]\s*\$?([\d,]+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

  private val TROJAN_BUY_REGEX = Regex("""(?:Buy\s*Success|Swap\s*Success(?:ful)?|Bought\b)""", RegexOption.IGNORE_CASE)
  private val TROJAN_SELL_REGEX = Regex("""(?:Sell\s*Success|Sold\b|Take\s*Profit|Stop\s*Loss|Position\s*Closed)""", RegexOption.IGNORE_CASE)
  private val PNL_PCT_REGEX = Regex("""(?:PnL|ROI|Return)\s*[:\-]?\s*([+-]?\d+(?:\.\d+)?)\s*%""", RegexOption.IGNORE_CASE)
  private val PNL_SOL_REGEX = Regex("""(?:Profit|PnL|Net)\s*[:\-]?\s*([+-]?\d+(?:\.\d+)?)\s*SOL""", RegexOption.IGNORE_CASE)
  private val SPENT_SOL_REGEX = Regex("""(?:Spent|Amount|Size|In)\s*[:\-]?\s*([\d.]+)\s*SOL""", RegexOption.IGNORE_CASE)
  private val RECEIVED_SOL_REGEX = Regex("""(?:Received|Out|Proceeds)\s*[:\-]?\s*([\d.]+)\s*SOL""", RegexOption.IGNORE_CASE)
  private val WALLET_SOL_REGEX = Regex("""(?:Wallet|Balance|Bal)\s*[:\-]?\s*([\d.]+)\s*SOL""", RegexOption.IGNORE_CASE)

  fun extractContractAddress(text: String): String? {
    return CA_REGEX.findAll(text)
      .map { it.groupValues[1] }
      .firstOrNull { candidate ->
        candidate !in SYSTEM_ADDRESSES &&
          candidate.any { it.isDigit() } &&
          candidate.any { it.isLetter() }
      }
  }

  fun extractSymbol(text: String, fallbackCa: String? = null): String {
    val match = SYMBOL_REGEX.find(text)
    val raw = match?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
    if (!raw.isNullOrBlank()) {
      val upper = raw.uppercase(Locale.US)
      if (upper != "SOL" && upper != "USD" && upper != "USDC") {
        return upper
      }
    }
    return fallbackCa?.take(4)?.uppercase(Locale.US) ?: "TOKEN"
  }

  fun detectPool(text: String): String {
    val lower = text.lowercase(Locale.US)
    return when {
      lower.contains("pumpswap") || lower.contains("pump.fun") || lower.contains("pumpfun") -> "PumpSwap"
      lower.contains("raydium") -> "Raydium"
      lower.contains("meteora") -> "Meteora"
      else -> "Raydium"
    }
  }

  fun parseNewPairMessage(text: String): NewPairSignal? {
    val ca = extractContractAddress(text) ?: return null
    val liq = parseShorthandDollar(LIQUIDITY_REGEX.find(text)) ?: 0.0
    val mc = parseShorthandDollar(MARKET_CAP_REGEX.find(text)) ?: 0.0
    val symbol = extractSymbol(text, ca)
    val pool = detectPool(text)
    return NewPairSignal(
      contractAddress = ca,
      symbol = symbol,
      liquidityUsd = liq,
      marketCapUsd = mc,
      pool = pool
    )
  }

  fun parseRickAuditReport(text: String): RickAuditReport? {
    val ca = extractContractAddress(text) ?: return null
    val mc = parseShorthandDollar(MARKET_CAP_REGEX.find(text)) ?: return null
    val liq = parseShorthandDollar(LIQUIDITY_REGEX.find(text)) ?: 0.0
    val top10 = TOP10_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 100.0
    val dev = DEV_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
    val bundle = BUNDLE_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
    val snipers = SNIPERS_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    val mintDisabled = when {
      MINT_ENABLED_REGEX.containsMatchIn(text) -> false
      MINT_DISABLED_REGEX.containsMatchIn(text) -> true
      else -> text.contains("Mint: ❌", ignoreCase = true) || text.contains("Mint: No", ignoreCase = true)
    }
    val freezeDisabled = when {
      FREEZE_ENABLED_REGEX.containsMatchIn(text) -> false
      FREEZE_DISABLED_REGEX.containsMatchIn(text) -> true
      else -> text.contains("Freeze: ❌", ignoreCase = true) || text.contains("Freeze: No", ignoreCase = true)
    }

    val solPrice = SOL_PRICE_REGEX.find(text)?.groupValues?.getOrNull(1)
      ?.replace(",", "")?.toDoubleOrNull()

    return RickAuditReport(
      contractAddress = ca,
      symbol = extractSymbol(text, ca),
      marketCapUsd = mc,
      liquidityUsd = liq,
      top10HoldersPct = top10,
      devHoldingPct = dev,
      insiderBundlePct = bundle,
      snipersCount = snipers,
      mintDisabled = mintDisabled,
      freezeDisabled = freezeDisabled,
      solPriceUsd = solPrice
    )
  }

  fun parseTrojanMessage(text: String): TrojanEvent? {
    val ca = extractContractAddress(text)
    val symbol = extractSymbol(text, ca)
    val walletSol = WALLET_SOL_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()

    if (TROJAN_SELL_REGEX.containsMatchIn(text)) {
      val pnlPct = PNL_PCT_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
      val pnlSol = PNL_SOL_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
      val receivedSol = RECEIVED_SOL_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
      return TrojanEvent.SellReceipt(
        contractAddress = ca,
        symbol = symbol,
        pnlPct = pnlPct,
        pnlSol = pnlSol,
        receivedSol = receivedSol,
        walletBalanceSol = walletSol
      )
    }

    if (TROJAN_BUY_REGEX.containsMatchIn(text)) {
      val spent = SPENT_SOL_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
      val entryMc = parseShorthandDollar(MARKET_CAP_REGEX.find(text))
      return TrojanEvent.BuyConfirmation(
        contractAddress = ca,
        symbol = symbol,
        spentSol = spent,
        entryMarketCapUsd = entryMc,
        walletBalanceSol = walletSol
      )
    }

    return null
  }

  private fun parseShorthandDollar(match: MatchResult?): Double? {
    if (match == null) return null
    val base = match.groupValues.getOrNull(1)?.replace(",", "")?.toDoubleOrNull() ?: return null
    val suffix = match.groupValues.getOrNull(2)?.uppercase(Locale.US)
    val multiplier = when (suffix) {
      "K" -> 1_000.0
      "M" -> 1_000_000.0
      "B" -> 1_000_000_000.0
      else -> 1.0
    }
    return base * multiplier
  }
}
