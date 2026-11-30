package com.aistudio.solbot.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aistudio.solbot.data.SettingsStore
import com.aistudio.solbot.data.TradingRepository
import com.aistudio.solbot.data.WalletCredentialsStore
import com.aistudio.solbot.engine.AgentOrchestrator
import com.aistudio.solbot.engine.QuickNodeRpcClient
import com.aistudio.solbot.engine.SolanaCrypto
import com.aistudio.solbot.engine.SolanaWithdrawalClient
import com.aistudio.solbot.model.AgentConfig
import com.aistudio.solbot.model.AgentLogEntity
import com.aistudio.solbot.model.AnalystAuditRecord
import com.aistudio.solbot.model.AppRoute
import com.aistudio.solbot.model.DashboardUiState
import com.aistudio.solbot.model.OrchestratorStatus
import com.aistudio.solbot.model.PortfolioSnapshotEntity
import com.aistudio.solbot.model.PositionEntity
import com.aistudio.solbot.model.PositionStatus
import com.aistudio.solbot.model.Timeframe
import com.aistudio.solbot.model.TradeExecutionEntity
import com.aistudio.solbot.model.WalletBalanceEntity
import com.aistudio.solbot.model.WalletUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.math.max

data class SettingsCredentialsSnapshot(
    val jupiterApiKey: String = "",
    val quickNodeRpcUrl: String = "",
    val quickNodeAuthToken: String = "",
    val quickNodeConfigured: Boolean = false,
    val quickNodeTestBusy: Boolean = false,
    val quickNodeTestMessage: String? = null,
    val quickNodeTestOk: Boolean? = null
)

class SolBotViewModel(application: Application) : AndroidViewModel(application) {
    private val walletStore = WalletCredentialsStore(application)
    private val settingsStore = SettingsStore(application)
    private val repository = TradingRepository(application, settingsStore)
    private val orchestrator = AgentOrchestrator(settingsStore, repository, walletStore)
    private val withdrawalClient = SolanaWithdrawalClient()

    private val _selectedRoute = MutableStateFlow(AppRoute.DASHBOARD)
    val selectedRoute: StateFlow<AppRoute> = _selectedRoute.asStateFlow()

    private val _selectedTimeframe = MutableStateFlow(Timeframe.LIVE)
    val selectedTimeframe: StateFlow<Timeframe> = _selectedTimeframe.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    private val _credentialsState = MutableStateFlow(
        SettingsCredentialsSnapshot(
            jupiterApiKey = walletStore.getJupiterApiKey(),
            quickNodeRpcUrl = walletStore.getQuickNodeRpcUrl(),
            quickNodeAuthToken = walletStore.getQuickNodeAuthToken(),
            quickNodeConfigured = walletStore.isQuickNodeConfigured()
        )
    )
    val credentialsState: StateFlow<SettingsCredentialsSnapshot> = _credentialsState.asStateFlow()

    private val _walletUiState = MutableStateFlow(
        WalletUiState(
            publicAddress = walletStore.getPublicAddress(),
            apiKeySaved = walletStore.getApiKey().isNotBlank(),
            balanceSol = null,
            isRefreshing = false,
            recipientAddress = walletStore.getWithdrawalRecipient(),
            withdrawalKeySaved = walletStore.getWithdrawalPrivateKey().isNotBlank()
        )
    )
    val walletUiState: StateFlow<WalletUiState> = _walletUiState.asStateFlow()

    val configFlow: StateFlow<AgentConfig> = settingsStore.config
    val logsFlow: StateFlow<List<AgentLogEntity>> = repository.logsFlow
    val executionsFlow: StateFlow<List<TradeExecutionEntity>> = repository.executionsFlow
    val auditsFlow: StateFlow<List<AnalystAuditRecord>> = repository.auditsFlow
    val orchestratorStatusFlow: StateFlow<OrchestratorStatus> = orchestrator.status
    val wsStatusFlow = orchestrator.wsStatus

    private val baseStateFlow = combine(
        settingsStore.config,
        repository.walletsFlow,
        repository.positionsFlow,
        repository.snapshotsFlow,
        _selectedTimeframe
    ) { cfg, wallets, positions, snapshots, timeframe ->
        Quintet(cfg, wallets, positions, snapshots, timeframe)
    }

    val dashboardUiState: StateFlow<DashboardUiState> = combine(
        baseStateFlow,
        orchestrator.status
    ) { base, orchStatus ->
        val (cfg, wallets, allPositions, allSnapshots, timeframe) = base
        val isPaper = !cfg.isLiveMode
        val wallet = wallets[if (isPaper) "PAPER" else "LIVE"]
            ?: WalletBalanceEntity(if (isPaper) "PAPER" else "LIVE", 0.0, 0.0, 0.0, System.currentTimeMillis())

        val modePositions = allPositions.filter { it.isPaper == isPaper }
        val active = modePositions.filter { it.status != PositionStatus.CLOSED }
        val closed = modePositions.filter { it.status == PositionStatus.CLOSED }

        val activeValueSol = active.sumOf { max(0.0, it.currentValueSol) }
        val totalSol = max(0.0, wallet.solBalance + activeValueSol)
        val totalUsd = totalSol * cfg.solPriceUsd
        val baseSol = if (wallet.initialSolBalance > 0.0) wallet.initialSolBalance else totalSol.coerceAtLeast(1e-9)
        val pnlSol = if (wallet.initialSolBalance > 0.0) totalSol - wallet.initialSolBalance else active.sumOf { it.pnlSol } + wallet.realizedPnlSol
        val pnlUsd = pnlSol * cfg.solPriceUsd
        val pnlPct = if (wallet.initialSolBalance > 0.0) (pnlSol / baseSol) * 100.0 else 0.0
        val multiplier = if (wallet.initialSolBalance > 0.0) totalSol / baseSol else 1.0

        val now = System.currentTimeMillis()
        val filteredSnapshots = allSnapshots.filter {
            it.isPaper == isPaper && (timeframe.durationMillis == Long.MAX_VALUE || now - it.timestampMillis <= timeframe.durationMillis)
        }

        DashboardUiState(
            config = cfg,
            wallet = wallet,
            activePositions = active,
            closedPositions = closed,
            chartPoints = filteredSnapshots,
            selectedTimeframe = timeframe,
            orchestratorStatus = orchStatus,
            totalBalanceUsd = totalUsd,
            totalPnlUsd = pnlUsd,
            totalPnlPct = pnlPct,
            multiplier = multiplier,
            isServiceRunning = orchStatus.isRunning
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DashboardUiState(
            config = settingsStore.getConfig(),
            wallet = repository.getWallet(!settingsStore.getConfig().isLiveMode),
            activePositions = emptyList(),
            closedPositions = emptyList(),
            chartPoints = emptyList(),
            selectedTimeframe = Timeframe.LIVE,
            orchestratorStatus = OrchestratorStatus(),
            totalBalanceUsd = 0.0,
            totalPnlUsd = 0.0,
            totalPnlPct = 0.0,
            multiplier = 1.0,
            isServiceRunning = false
        )
    )

    fun selectRoute(route: AppRoute) {
        _selectedRoute.value = route
    }

    fun selectTimeframe(timeframe: Timeframe) {
        _selectedTimeframe.value = timeframe
    }

    fun notify(message: String) {
        _toastEvents.tryEmit(message)
    }

    fun toggleLiveMode(isLive: Boolean) {
        settingsStore.updateConfig { it.copy(isLiveMode = isLive) }
        if (isLive) refreshLiveWalletBalance()
    }

    fun toggleEngine() {
        val started = orchestrator.toggle()
        _toastEvents.tryEmit(if (started) "SolBot Engine ARMED" else "SolBot Engine STOPPED")
    }

    fun updateConfig(transform: (AgentConfig) -> AgentConfig) {
        settingsStore.updateConfig(transform)
    }

    fun resetPaperAccount() {
        repository.resetPaperAccount(10.0)
        _toastEvents.tryEmit("Paper portfolio reset to 10.00 SOL")
    }

    fun clearLogs() {
        repository.clearLogs()
        _toastEvents.tryEmit("Terminal logs cleared")
    }

    fun manualSellPosition(positionId: Long, sellPercent: Double = 100.0) {
        viewModelScope.launch(Dispatchers.IO) {
            orchestrator.manualSellPosition(positionId, sellPercent)
            _toastEvents.tryEmit("Submitted manual sell order")
        }
    }

    fun saveApiCredentials(jupiterKey: String, quickNodeUrl: String, quickNodeToken: String) {
        walletStore.setJupiterApiKey(jupiterKey)
        walletStore.setQuickNodeRpcUrl(quickNodeUrl)
        walletStore.setQuickNodeAuthToken(quickNodeToken)
        _credentialsState.value = SettingsCredentialsSnapshot(
            jupiterApiKey = walletStore.getJupiterApiKey(),
            quickNodeRpcUrl = walletStore.getQuickNodeRpcUrl(),
            quickNodeAuthToken = walletStore.getQuickNodeAuthToken(),
            quickNodeConfigured = walletStore.isQuickNodeConfigured()
        )
        _toastEvents.tryEmit("RPC & API credentials saved")
    }

    fun testQuickNodeConnection(urlOverride: String? = null, tokenOverride: String? = null) {
        val url = (urlOverride ?: walletStore.getQuickNodeRpcUrl()).trim()
        val token = (tokenOverride ?: walletStore.getQuickNodeAuthToken()).trim()
        _credentialsState.value = _credentialsState.value.copy(
            quickNodeTestBusy = true,
            quickNodeTestMessage = null,
            quickNodeTestOk = null
        )
        viewModelScope.launch(Dispatchers.IO) {
            val res = QuickNodeRpcClient(url, token).testConnection()
            _credentialsState.value = _credentialsState.value.copy(
                quickNodeTestBusy = false,
                quickNodeTestOk = res.ok,
                quickNodeTestMessage = if (res.ok) "QuickNode RPC connected" else (res.error ?: "Connection failed")
            )
        }
    }

    fun saveLiveWalletCredentials(publicAddress: String, pumpPortalApiKey: String) {
        val cleanAddr = publicAddress.trim()
        if (cleanAddr.isNotBlank() && !SolanaCrypto.isValidAddress(cleanAddr)) {
            _toastEvents.tryEmit("Invalid Solana wallet address")
            return
        }
        walletStore.setPublicAddress(cleanAddr)
        if (pumpPortalApiKey.isNotBlank()) {
            walletStore.setApiKey(pumpPortalApiKey.trim())
        }
        _walletUiState.value = _walletUiState.value.copy(
            publicAddress = walletStore.getPublicAddress(),
            apiKeySaved = walletStore.getApiKey().isNotBlank(),
            withdrawalError = ""
        )
        _toastEvents.tryEmit("PumpPortal Lightning wallet credentials saved")
        refreshLiveWalletBalance()
    }

    fun clearLiveWalletCredentials() {
        walletStore.clear()
        _walletUiState.value = WalletUiState()
        _toastEvents.tryEmit("Wallet credentials cleared")
    }

    fun refreshLiveWalletBalance() {
        val addr = walletStore.getPublicAddress()
        if (addr.isBlank()) return
        _walletUiState.value = _walletUiState.value.copy(isRefreshing = true)
        viewModelScope.launch(Dispatchers.IO) {
            orchestrator.syncLiveBalanceInternal()
            val bal = repository.getWallet(isPaper = false).solBalance
            _walletUiState.value = _walletUiState.value.copy(
                balanceSol = bal,
                isRefreshing = false
            )
        }
    }

    fun saveWithdrawalCredentials(privateKeyBase58: String, recipientAddress: String) {
        val cleanKey = privateKeyBase58.trim()
        val cleanRecipient = recipientAddress.trim()
        if (cleanRecipient.isNotBlank() && !SolanaCrypto.isValidAddress(cleanRecipient)) {
            _walletUiState.value = _walletUiState.value.copy(withdrawalError = "Invalid destination Solana address")
            return
        }
        if (cleanKey.isNotBlank()) {
            val check = runCatching {
                withdrawalClient.verifyKey(cleanKey, walletStore.getPublicAddress())
            }
            if (check.isFailure) {
                _walletUiState.value = _walletUiState.value.copy(
                    withdrawalError = check.exceptionOrNull()?.message ?: "Invalid Base58 private key"
                )
                return
            }
            walletStore.setWithdrawalPrivateKey(cleanKey)
        }
        walletStore.setWithdrawalRecipient(cleanRecipient)
        _walletUiState.value = _walletUiState.value.copy(
            recipientAddress = walletStore.getWithdrawalRecipient(),
            withdrawalKeySaved = walletStore.getWithdrawalPrivateKey().isNotBlank(),
            withdrawalError = ""
        )
        _toastEvents.tryEmit("Withdrawal configuration saved")
        quoteWithdrawal()
    }

    fun quoteWithdrawal() {
        val key = walletStore.getWithdrawalPrivateKey()
        if (key.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { withdrawalClient.quote(key) }.onSuccess { q ->
                _walletUiState.value = _walletUiState.value.copy(
                    balanceSol = q.currentBalanceSol,
                    withdrawalFeeSol = q.estimatedFeeSol,
                    withdrawalMaxSendableSol = q.maxSendableSol,
                    withdrawalError = ""
                )
            }.onFailure { err ->
                _walletUiState.value = _walletUiState.value.copy(
                    withdrawalError = err.message ?: "Failed to quote withdrawal fee"
                )
            }
        }
    }

    fun submitWithdrawal(recipientAddress: String, amountSol: Double, sendMax: Boolean) {
        val key = walletStore.getWithdrawalPrivateKey()
        if (key.isBlank()) {
            _walletUiState.value = _walletUiState.value.copy(withdrawalError = "Save withdrawal private key first")
            return
        }
        _walletUiState.value = _walletUiState.value.copy(
            withdrawalBusy = true,
            withdrawalError = "",
            withdrawalSignature = ""
        )
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                withdrawalClient.withdraw(key, recipientAddress, amountSol, sendMax)
            }.onSuccess { res ->
                _walletUiState.value = _walletUiState.value.copy(
                    withdrawalBusy = false,
                    withdrawalSignature = res.signature,
                    withdrawalError = ""
                )
                _toastEvents.tryEmit("Withdrew ${"%.4f".format(res.amountSol)} SOL")
                refreshLiveWalletBalance()
            }.onFailure { err ->
                _walletUiState.value = _walletUiState.value.copy(
                    withdrawalBusy = false,
                    withdrawalError = err.message ?: "Withdrawal failed"
                )
            }
        }
    }

    override fun onCleared() {
        orchestrator.stop()
        super.onCleared()
    }

    private data class Quintet<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )
}
