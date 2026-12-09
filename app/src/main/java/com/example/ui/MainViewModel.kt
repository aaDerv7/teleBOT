package com.example.ui

import android.content.Context
import android.view.ViewGroup
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.SolBotApplication
import com.example.data.local.AgentLogEntity
import com.example.data.local.PortfolioSnapshotEntity
import com.example.data.local.PositionEntity
import com.example.data.local.WalletBalanceEntity
import com.example.data.local.TradeExecutionEntity
import org.json.JSONObject
import com.example.data.preferences.SettingsPreferencesRepository
import com.example.data.repository.TradingRepository
import com.example.domain.model.AgentConfig
import com.example.domain.model.AgentType
import com.example.domain.model.LogLevel
import com.example.domain.model.Timeframe
import com.example.engine.AgentOrchestrator
import com.example.engine.LightningWalletStore
import com.example.engine.PumpPortalLightningClient
import com.example.engine.SolanaWithdrawalService
import com.example.engine.OrchestratorStatus
import com.example.service.TradingForegroundService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DashboardUiState(
  val config: AgentConfig = AgentConfig(),
  val wallet: WalletBalanceEntity = WalletBalanceEntity("paper", 10.0 / 144.78, 10.0 / 144.78, 0.0),
  val activePositions: List<PositionEntity> = emptyList(),
  val closedPositions: List<PositionEntity> = emptyList(),
  val chartPoints: List<PortfolioSnapshotEntity> = emptyList(),
  val selectedTimeframe: Timeframe = Timeframe.LIVE,
  val orchestratorStatus: OrchestratorStatus = OrchestratorStatus(),
  val totalBalanceUsd: Double = 10.0,
  val totalPnlUsd: Double = 0.0,
  val totalPnlPct: Double = 0.0,
  val multiplier: Double = 1.0,
  val isServiceRunning: Boolean = false
)

data class TradeSnapshotInfo(
  val eventType: String,
  val capturedAtMillis: Long,
  val marketTimestampMillis: Long?,
  val blockId: Long? = null,
  val marketPriceUsd: Double?,
  val marketCapUsd: Double?,
  val liquidityUsd: Double?,
  val dataStatus: String
)

data class WalletUiState(
  val publicAddress: String = "",
  val apiKeySaved: Boolean = false,
  val balanceSol: Double? = null,
  val isRefreshing: Boolean = false,
  val recipientAddress: String = "",
  val withdrawalKeySaved: Boolean = false,
  val withdrawalBusy: Boolean = false,
  val withdrawalSignature: String = "",
  val withdrawalConfirmed: Boolean = false,
  val withdrawalPendingOnChain: Boolean = false,
  val withdrawalError: String = "",
  val withdrawalFeeSol: Double? = null,
  val withdrawalMaxSendableSol: Double? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(
  private val appContext: Context,
  private val preferences: SettingsPreferencesRepository,
  private val repository: TradingRepository,
  private val lightningWalletStore: LightningWalletStore,
  private val lightningClient: PumpPortalLightningClient,
  private val orchestrator: AgentOrchestrator
) : ViewModel() {

  private val withdrawalService = SolanaWithdrawalService(lightningWalletStore, lightningClient)
  private var gmgnSnapshotHost: ViewGroup? = null

  private val _selectedTimeframe = MutableStateFlow(Timeframe.LIVE)
  val selectedTimeframe: StateFlow<Timeframe> = _selectedTimeframe.asStateFlow()

  val configState: StateFlow<AgentConfig> = preferences.agentConfigFlow
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AgentConfig())


  val executionsState: StateFlow<List<TradeExecutionEntity>> = repository.observeExecutions()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  val logsState: StateFlow<List<AgentLogEntity>> = repository.observeLatestLogs()
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  val analystAudits = orchestrator.analystAudits
  val marketIntelligence = orchestrator.marketIntelligence

  private val _jupiterApiKeySaved = MutableStateFlow(lightningWalletStore.hasJupiterApiKey())
  val jupiterApiKeySaved: StateFlow<Boolean> = _jupiterApiKeySaved.asStateFlow()

  private val _rugCheckApiKeySaved = MutableStateFlow(lightningWalletStore.hasRugCheckApiKey())
  val rugCheckApiKeySaved: StateFlow<Boolean> = _rugCheckApiKeySaved.asStateFlow()

  private val initialPendingWithdrawal = withdrawalService.pendingWithdrawal()

  private val _walletUiState = MutableStateFlow(WalletUiState(
    publicAddress = lightningWalletStore.publicAddress().orEmpty(),
    apiKeySaved = lightningWalletStore.apiKey() != null,
    recipientAddress = lightningWalletStore.recipientAddress().orEmpty(),
    withdrawalKeySaved = lightningWalletStore.hasWithdrawalPrivateKey(),
    withdrawalSignature = initialPendingWithdrawal?.signature.orEmpty(),
    withdrawalPendingOnChain = initialPendingWithdrawal != null,
    withdrawalError = if (initialPendingWithdrawal != null) {
      "Pending withdrawal detected (${initialPendingWithdrawal.signature.take(10)}...). Checking on-chain status before allowing retry."
    } else ""
  ))
  val walletUiState: StateFlow<WalletUiState> = _walletUiState.asStateFlow()

  val liveActivePositionsState: StateFlow<List<PositionEntity>> = repository.observeActivePositions(isPaper = false)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

  init {
    refreshLightningBalance()
    if (initialPendingWithdrawal != null) {
      checkPendingWithdrawalStatus()
    }
    viewModelScope.launch {
      repository.observeWallet(isPaper = false).collect { liveWallet ->
        val current = _walletUiState.value
        if (current.apiKeySaved && current.publicAddress.isNotBlank() &&
          (current.balanceSol != null || liveWallet.solBalance > 0.0)
        ) {
          _walletUiState.value = current.copy(balanceSol = liveWallet.solBalance)
        }
      }
    }
    viewModelScope.launch {
      val cfg = preferences.agentConfigFlow.first()
      if (cfg.engineEnabled && !TradingForegroundService.isServiceRunning.value) {
        runCatching { TradingForegroundService.startService(appContext) }
      }
    }
  }



  fun saveJupiterApiKey(apiKey: String) {
    runCatching { lightningWalletStore.saveJupiterApiKey(apiKey) }.onSuccess {
      _jupiterApiKeySaved.value = true
    }
  }

  fun saveRugCheckApiKey(apiKey: String) {
    runCatching { lightningWalletStore.saveRugCheckApiKey(apiKey) }.onSuccess {
      _rugCheckApiKeySaved.value = true
    }
  }

  fun attachGmgnSnapshotHost(context: Context, hostContainer: ViewGroup) {
    if (gmgnSnapshotHost === hostContainer) return
    gmgnSnapshotHost = hostContainer
    orchestrator.attachGmgnSnapshotHost(context, hostContainer)
  }

  fun saveLightningWallet(publicAddress: String, apiKey: String) {
    runCatching { lightningWalletStore.save(publicAddress, apiKey) }.onSuccess {
      _walletUiState.value = _walletUiState.value.copy(publicAddress = publicAddress.trim(), apiKeySaved = true, balanceSol = null, isRefreshing = false)
      refreshLightningBalance()
    }
  }

  fun saveRecipientAddress(address: String) {
    runCatching { lightningWalletStore.saveRecipientAddress(address) }.onSuccess {
      _walletUiState.value = _walletUiState.value.copy(recipientAddress = address.trim())
    }
  }

  fun verifyWithdrawalPrivateKey(privateKey: String) {
    viewModelScope.launch {
      val (verified, errorMessage) = withdrawalService.verifyAndStorePrivateKeyDetailed(privateKey)
      val quote = if (verified) withdrawalService.quote() else null
      _walletUiState.value = _walletUiState.value.copy(
        withdrawalKeySaved = verified,
        withdrawalError = if (verified) "" else (errorMessage ?: "Private key tidak cocok dengan public address trading wallet."),
        withdrawalFeeSol = quote?.networkFeeSol?.toDouble(),
        withdrawalMaxSendableSol = quote?.maxSendableSol?.toDouble()
      )
      repository.addLog(AgentType.SYSTEM, if (verified) LogLevel.INFO else LogLevel.WARN,
        if (verified) "Withdrawal signing key verified against trading wallet" else "Withdrawal signing key verification failed: ${errorMessage.orEmpty()}")
    }
  }

  fun clearWithdrawalFeedback() {
    val persistedPending = withdrawalService.pendingWithdrawal()
    val current = _walletUiState.value
    if (persistedPending != null) {
      _walletUiState.value = current.copy(
        withdrawalSignature = persistedPending.signature,
        withdrawalConfirmed = false,
        withdrawalPendingOnChain = true,
        withdrawalError = "Pending on-chain withdrawal (${persistedPending.signature.take(10)}...) must be checked before starting a new withdrawal."
      )
      return
    }
    if (current.withdrawalSignature.isNotBlank() || current.withdrawalError.isNotBlank() || current.withdrawalConfirmed || current.withdrawalPendingOnChain) {
      _walletUiState.value = current.copy(
        withdrawalSignature = "",
        withdrawalConfirmed = false,
        withdrawalPendingOnChain = false,
        withdrawalError = ""
      )
    }
  }

  fun checkPendingWithdrawalStatus() {
    val persistedPending = withdrawalService.pendingWithdrawal()
    if (persistedPending == null) {
      _walletUiState.value = _walletUiState.value.copy(withdrawalPendingOnChain = false)
      return
    }
    if (_walletUiState.value.withdrawalBusy) return
    _walletUiState.value = _walletUiState.value.copy(
      withdrawalBusy = true,
      withdrawalSignature = persistedPending.signature,
      withdrawalPendingOnChain = true
    )
    viewModelScope.launch {
      val checked = withdrawalService.reconcilePendingWithdrawal()
      _walletUiState.value = _walletUiState.value.copy(
        withdrawalBusy = false,
        withdrawalSignature = checked?.signature ?: persistedPending.signature,
        withdrawalConfirmed = checked?.confirmed == true,
        withdrawalPendingOnChain = checked?.pendingOnChain == true || withdrawalService.pendingWithdrawal() != null,
        withdrawalError = checked?.error.orEmpty()
      )
      if (checked?.confirmed == true) refreshLightningBalance()
    }
  }

  fun withdrawSol(amountSol: String) {
    val destination = lightningWalletStore.recipientAddress() ?: return
    val current = _walletUiState.value
    if (current.withdrawalBusy) return
    if (withdrawalService.pendingWithdrawal() != null) {
      checkPendingWithdrawalStatus()
      return
    }
    _walletUiState.value = current.copy(
      withdrawalBusy = true,
      withdrawalSignature = "",
      withdrawalConfirmed = false,
      withdrawalPendingOnChain = false,
      withdrawalError = ""
    )
    viewModelScope.launch {
      val result = withdrawalService.withdraw(destination, amountSol)
      val pendingStillExists = result.pendingOnChain || withdrawalService.pendingWithdrawal() != null
      _walletUiState.value = _walletUiState.value.copy(
        withdrawalBusy = false,
        withdrawalSignature = result.signature.orEmpty(),
        withdrawalConfirmed = result.confirmed,
        withdrawalPendingOnChain = pendingStillExists,
        withdrawalError = result.error ?: if (!result.confirmed && result.signature != null) "Transaction submitted; confirmation is still pending. Do not retry until checked." else ""
      )
      if (result.signature != null) refreshLightningBalance()
    }
  }

  fun refreshLightningBalance() {
    val address = lightningWalletStore.publicAddress() ?: return
    _walletUiState.value = _walletUiState.value.copy(isRefreshing = true)
    viewModelScope.launch {
      if (withdrawalService.pendingWithdrawal() != null) {
        val checked = withdrawalService.reconcilePendingWithdrawal()
        if (checked != null) {
          _walletUiState.value = _walletUiState.value.copy(
            withdrawalSignature = checked.signature.orEmpty(),
            withdrawalConfirmed = checked.confirmed,
            withdrawalPendingOnChain = checked.pendingOnChain || withdrawalService.pendingWithdrawal() != null,
            withdrawalError = checked.error.orEmpty()
          )
        }
      }
      val rpcBalance = lightningClient.getSolBalance(address)
      val quote = if (lightningWalletStore.hasWithdrawalPrivateKey()) withdrawalService.quote() else null
      val resolvedBalance = rpcBalance ?: quote?.balanceSol?.toDouble()
      val current = _walletUiState.value
      _walletUiState.value = current.copy(
        balanceSol = resolvedBalance ?: current.balanceSol,
        isRefreshing = false,
        withdrawalFeeSol = quote?.networkFeeSol?.toDouble() ?: current.withdrawalFeeSol,
        withdrawalMaxSendableSol = quote?.maxSendableSol?.toDouble() ?: current.withdrawalMaxSendableSol
      )
      if (resolvedBalance != null) {
        repository.setLiveWalletBalance(resolvedBalance, configState.value.solPriceUsd)
      }
    }
  }

  fun disconnectLightningWallet() {
    lightningWalletStore.clear()
    _walletUiState.value = _walletUiState.value.copy(
      publicAddress = "", apiKeySaved = false, balanceSol = null, isRefreshing = false,
      withdrawalKeySaved = false, withdrawalBusy = false, withdrawalSignature = "",
      withdrawalConfirmed = false, withdrawalPendingOnChain = false, withdrawalError = "",
      withdrawalFeeSol = null, withdrawalMaxSendableSol = null
    )
  }


  private val activePositionsFlow = configState.flatMapLatest { cfg ->
    repository.observeActivePositions(isPaper = !cfg.isLiveMode)
  }

  private val closedPositionsFlow = configState.flatMapLatest { cfg ->
    repository.observeClosedPositions(isPaper = !cfg.isLiveMode)
  }

  val closedSnapshotInfoState: StateFlow<Map<Long, TradeSnapshotInfo>> = combine(
    closedPositionsFlow.distinctUntilChangedBy { positions -> positions.map { it.id to it.closedAtMillis } },
    repository.observeLatestLifecycleSnapshotId()
  ) { positions, _ -> positions }
    .mapLatest { positions ->
      if (positions.isEmpty()) return@mapLatest emptyMap()
      val snapshotsByPosition = repository.getLatestLifecycleSnapshotsForPositions(positions.map { it.id })
      val result = LinkedHashMap<Long, TradeSnapshotInfo>(snapshotsByPosition.size)
      for (position in positions) {
        val snapshot = snapshotsByPosition[position.id] ?: continue
        val parsedJson = runCatching { JSONObject(snapshot.snapshotJson) }.getOrNull()
        val marketTimestamp = parsedJson?.optLong("marketTimestampMillis")?.takeIf { it > 0L }
        val blockId = parsedJson?.optLong("blockId")?.takeIf { it > 0L }
        val hasPrice = snapshot.marketPriceUsd?.let { it.isFinite() && it > 0.0 } == true
        val hasMarketCap = snapshot.marketCapUsd?.let { it.isFinite() && it > 0.0 } == true
        val hasLiquidity = snapshot.liquidityUsd?.let { it.isFinite() && it > 0.0 } == true
        val ageMs = marketTimestamp?.let { (snapshot.timestampMillis - it).coerceAtLeast(0L) }
        val freshness = when {
          ageMs == null -> "TIME UNKNOWN"
          ageMs <= 15_000L -> "FRESH"
          ageMs <= 60_000L -> "DELAYED"
          else -> "STALE"
        }
        val status = when {
          hasPrice && hasMarketCap && hasLiquidity -> freshness
          hasPrice && hasMarketCap -> if (freshness == "TIME UNKNOWN") "PRICE/MC ONLY" else "$freshness (NO LIQ)"
          hasPrice || hasMarketCap || hasLiquidity -> "PARTIAL DATA"
          else -> "NO MARKET DATA"
        }
        result[position.id] = TradeSnapshotInfo(
          eventType = snapshot.eventType,
          capturedAtMillis = snapshot.timestampMillis,
          marketTimestampMillis = marketTimestamp,
          blockId = blockId,
          marketPriceUsd = snapshot.marketPriceUsd,
          marketCapUsd = snapshot.marketCapUsd,
          liquidityUsd = snapshot.liquidityUsd,
          dataStatus = status
        )
      }
      result
    }
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

  private val walletFlow = configState.flatMapLatest { cfg ->
    repository.observeWallet(isPaper = !cfg.isLiveMode)
  }

  private val snapshotsFlow = configState.flatMapLatest { cfg ->
    repository.observePortfolioSnapshots(isPaper = !cfg.isLiveMode)
  }

  val dashboardState: StateFlow<DashboardUiState> = combine(
    configState,
    walletFlow,
    activePositionsFlow,
    closedPositionsFlow,
    snapshotsFlow,
    _selectedTimeframe,
    orchestrator.status,
    TradingForegroundService.isServiceRunning
  ) { values ->
    @Suppress("UNCHECKED_CAST")
    val cfg = values[0] as AgentConfig
    val wallet = values[1] as WalletBalanceEntity
    val active = values[2] as List<PositionEntity>
    val closed = values[3] as List<PositionEntity>
    val snapshots = values[4] as List<PortfolioSnapshotEntity>
    val timeframe = values[5] as Timeframe
    val orchStatus = values[6] as OrchestratorStatus
    val serviceRunning = values[7] as Boolean

    val openValueSol = active.sumOf { it.currentValueSol }
    val totalSol = wallet.solBalance + openValueSol
    val totalUsd = totalSol * cfg.solPriceUsd

    val initialSol = wallet.initialSolBalance.takeIf { it > 0.0 } ?: totalSol
    val pnlSol = totalSol - initialSol
    val pnlUsd = pnlSol * cfg.solPriceUsd
    val pnlPct = if (initialSol > 0.0) (pnlSol / initialSol) * 100.0 else 0.0
    val multiplier = if (initialSol > 0.0) totalSol / initialSol else 1.0

    val now = System.currentTimeMillis()
    val filteredChart = if (timeframe == Timeframe.ALL) {
      snapshots
    } else {
      val cutoff = now - timeframe.durationMillis
      snapshots.filter { it.timestampMillis >= cutoff }.ifEmpty { snapshots.takeLast(12) }
    }.map { snap ->
      if (cfg.solPriceUsd.isFinite() && cfg.solPriceUsd > 0.0 && snap.totalValueSol.isFinite() && snap.totalValueSol > 0.0) {
        snap.copy(totalValueUsd = snap.totalValueSol * cfg.solPriceUsd)
      } else {
        snap
      }
    }

    DashboardUiState(
      config = cfg,
      wallet = wallet,
      activePositions = active,
      closedPositions = closed,
      chartPoints = filteredChart,
      selectedTimeframe = timeframe,
      orchestratorStatus = orchStatus,
      totalBalanceUsd = totalUsd,
      totalPnlUsd = pnlUsd,
      totalPnlPct = pnlPct,
      multiplier = multiplier,
      isServiceRunning = serviceRunning
    )
  }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DashboardUiState())

  fun selectTimeframe(timeframe: Timeframe) {
    _selectedTimeframe.value = timeframe
  }

  fun toggleTradingMode(isLive: Boolean) {
    viewModelScope.launch {
      preferences.setLiveMode(isLive)
      repository.addLog(
        AgentType.SCOUT,
        LogLevel.INFO,
        "Switched terminal to ${if (isLive) "LIVE MODE" else "PAPER MODE"}"
      )
    }
  }

  fun toggleEngineService() {
    if (orchestrator.status.value.isStopping) return
    if (TradingForegroundService.isServiceRunning.value) {
      TradingForegroundService.stopService(appContext)
    } else if (orchestrator.status.value.isRunning) {
      viewModelScope.launch {
        orchestrator.stopAndLiquidate()
        preferences.setEngineEnabled(false)
      }
    } else {
      TradingForegroundService.startService(appContext)
    }
  }

  fun saveAgentSettings(updated: AgentConfig) {
    viewModelScope.launch {
      preferences.updateAllAgentSettings(updated)
      repository.addLog(
        AgentType.SYSTEM,
        LogLevel.INFO,
        "Updated 5-agent configuration parameters"
      )
    }
  }

  fun resetPaperAccount() {
    viewModelScope.launch {
      repository.resetPaperAccount(configState.value.solPriceUsd)
    }
  }

  fun panicSell(position: PositionEntity) {
    viewModelScope.launch {
      orchestrator.panicSell(position)
    }
  }

  fun reconcilePendingSell(position: PositionEntity) {
    viewModelScope.launch {
      orchestrator.reconcileOrUnlockPendingSell(position)
    }
  }

  fun clearLogs() {
    viewModelScope.launch {
      repository.clearLogs()
    }
  }


  class Factory(private val application: SolBotApplication) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      return MainViewModel(
        appContext = application.applicationContext,
        preferences = application.preferences,
        repository = application.repository,
        lightningWalletStore = application.lightningWalletStore,
        lightningClient = application.lightningClient,
        orchestrator = application.orchestrator
      ) as T
    }
  }
}
