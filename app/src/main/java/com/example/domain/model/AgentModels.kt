package com.example.domain.model

enum class TargetPool(val label: String) {
  RAYDIUM("Raydium"),
  PUMPSWAP("PumpSwap"),
  ALL("All Pools")
}

enum class Timeframe(val label: String, val durationMillis: Long) {
  LIVE("• LIVE", 15L * 60L * 1000L),
  ONE_HOUR("1H", 60L * 60L * 1000L),
  FOUR_HOURS("4H", 4L * 60L * 60L * 1000L),
  ONE_DAY("1D", 24L * 60L * 60L * 1000L),
  ONE_WEEK("1W", 7L * 24L * 60L * 60L * 1000L),
  ALL("ALL", Long.MAX_VALUE)
}

enum class AgentStatus(val label: String) {
  WATCHING("watching"),
  READY("ready"),
  ARMED("armed"),
  IDLE("idle")
}

enum class PositionStatus {
  OPEN,
  PENDING_SELL,
  CLOSED
}

enum class AgentType {
  SCOUT,
  ANALYST,
  SNIPER,
  RISK,
  BANK,
  TDLIB
}

enum class LogLevel {
  INFO,
  PASS,
  WARN,
  EXEC,
  ERROR
}

data class AgentConfig(
  // Mode & Engine
  val isLiveMode: Boolean = false,
  val engineEnabled: Boolean = false,
  val solPriceUsd: Double = 144.78,

  // Telegram Auth Session Params
  val apiId: Int = 0,
  val apiHash: String = "",
  val phoneNumber: String = "",

  // 1. Scout
  val minLiquidityUsd: Double = 10_000.0,
  val maxMarketCapUsd: Double = 100_000.0,
  val sourceBotUsername: String = "@gmgnsignals",

  // 2. Analyst
  val maxTop10HoldersPct: Double = 25.0,
  val maxDevHoldingPct: Double = 5.0,
  val maxInsiderBundlePct: Double = 10.0,
  val maxSnipersCount: Int = 5,
  val requireMintDisabled: Boolean = true,
  val requireFreezeDisabled: Boolean = true,

  // 3. Sniper
  val tradeSizeSol: Double = 0.5,
  val maxConcurrentPositions: Int = 3,
  val slippagePct: Double = 15.0,
  val priorityFeeSol: Double = 0.005,
  val targetPool: TargetPool = TargetPool.ALL,

  // 4. Risk
  val takeProfitPct: Double = 100.0,
  val stopLossPct: Double = 30.0,
  val trailingStopPct: Double = 15.0,

  // 5. Bank
  val sellPercentagePerSignal: Double = 100.0,
  val autoCompoundEnabled: Boolean = true,
  val profitReinvestRatePct: Double = 50.0,
)

sealed class TelegramAuthState {
  data object Disconnected : TelegramAuthState()
  data object Initializing : TelegramAuthState()
  data object WaitingTdlibParameters : TelegramAuthState()
  data object WaitPhoneNumber : TelegramAuthState()
  data class WaitCode(val phoneNumberHint: String = "") : TelegramAuthState()
  data class WaitPassword(val passwordHint: String = "") : TelegramAuthState()
  data object Ready : TelegramAuthState()
  data class Error(val message: String) : TelegramAuthState()
}

data class IncomingTelegramMessage(
  val chatId: Long,
  val senderUsername: String,
  val text: String,
  val timestampMillis: Long = System.currentTimeMillis()
)
