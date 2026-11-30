package com.aistudio.solbot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.ListAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.AppRoute
import com.aistudio.solbot.ui.screens.AnalystScreen
import com.aistudio.solbot.ui.screens.DashboardScreen
import com.aistudio.solbot.ui.screens.PositionsAndLogsScreen
import com.aistudio.solbot.ui.screens.SettingsScreen
import com.aistudio.solbot.ui.screens.WalletScreen
import com.aistudio.solbot.ui.theme.SolBotTheme
import com.aistudio.solbot.ui.theme.TerminalPalette
import com.aistudio.solbot.viewmodel.SolBotViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: SolBotViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SolBotTheme {
                val route by viewModel.selectedRoute.collectAsState()
                val dashboardUi by viewModel.dashboardUiState.collectAsState()
                val config by viewModel.configFlow.collectAsState()
                val credentials by viewModel.credentialsState.collectAsState()
                val walletUi by viewModel.walletUiState.collectAsState()
                val audits by viewModel.auditsFlow.collectAsState()
                val logs by viewModel.logsFlow.collectAsState()
                val executions by viewModel.executionsFlow.collectAsState()
                val wsStatus by viewModel.wsStatusFlow.collectAsState()

                val snackbarHostState = remember { SnackbarHostState() }
                LaunchedEffect(Unit) {
                    viewModel.toastEvents.collect { msg ->
                        snackbarHostState.showSnackbar(msg)
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = TerminalPalette.Background,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    bottomBar = {
                        Box {
                            HorizontalDivider(color = TerminalPalette.Border, thickness = 1.dp)
                            NavigationBar(
                                containerColor = TerminalPalette.Surface,
                                contentColor = TerminalPalette.TextPrimary
                            ) {
                                val navItems = listOf(
                                    Triple(AppRoute.DASHBOARD, "Dash", Icons.Rounded.ShowChart),
                                    Triple(AppRoute.ANALYST, "Analyst", Icons.Rounded.Analytics),
                                    Triple(AppRoute.POSITIONS, "Trades", Icons.Rounded.ListAlt),
                                    Triple(AppRoute.SETTINGS, "Config", Icons.Rounded.Settings),
                                    Triple(AppRoute.WALLET, "Wallet", Icons.Rounded.AccountBalanceWallet)
                                )
                                navItems.forEach { (itemRoute, label, icon) ->
                                    val selected = route == itemRoute
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { viewModel.selectRoute(itemRoute) },
                                        icon = { Icon(icon, contentDescription = label) },
                                        label = { Text(label, fontSize = 10.sp) },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = TerminalPalette.ProfitGreen,
                                            selectedTextColor = TerminalPalette.ProfitGreen,
                                            unselectedIconColor = TerminalPalette.TextMuted,
                                            unselectedTextColor = TerminalPalette.TextMuted,
                                            indicatorColor = TerminalPalette.ProfitGreenSoft
                                        )
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(modifier = Modifier.padding(innerPadding)) {
                        when (route) {
                            AppRoute.DASHBOARD -> DashboardScreen(
                                uiState = dashboardUi,
                                wsConnected = wsStatus.connected,
                                quickNodeConfigured = credentials.quickNodeConfigured,
                                onToggleMode = viewModel::toggleLiveMode,
                                onToggleEngine = viewModel::toggleEngine,
                                onSelectTimeframe = viewModel::selectTimeframe,
                                onResetPaper = viewModel::resetPaperAccount,
                                onUpdateConfig = viewModel::updateConfig,
                                onQuickSell = { posId -> viewModel.manualSellPosition(posId, 100.0) },
                                onNotify = viewModel::notify
                            )

                            AppRoute.ANALYST -> AnalystScreen(
                                audits = audits,
                                wsConnected = wsStatus.connected,
                                quickNodeConfigured = credentials.quickNodeConfigured,
                                solPriceUsd = config.solPriceUsd,
                                onNotify = viewModel::notify
                            )

                            AppRoute.POSITIONS -> PositionsAndLogsScreen(
                                activePositions = dashboardUi.activePositions,
                                closedPositions = dashboardUi.closedPositions,
                                executions = executions,
                                logs = logs,
                                onSellPosition = viewModel::manualSellPosition,
                                onClearLogs = viewModel::clearLogs,
                                onNotify = viewModel::notify
                            )

                            AppRoute.SETTINGS -> SettingsScreen(
                                config = config,
                                credentials = credentials,
                                onUpdateConfig = viewModel::updateConfig,
                                onSaveCredentials = viewModel::saveApiCredentials,
                                onTestQuickNode = viewModel::testQuickNodeConnection
                            )

                            AppRoute.WALLET -> WalletScreen(
                                walletUi = walletUi,
                                solPriceUsd = config.solPriceUsd,
                                onSaveWallet = viewModel::saveLiveWalletCredentials,
                                onClearWallet = viewModel::clearLiveWalletCredentials,
                                onRefreshBalance = viewModel::refreshLiveWalletBalance,
                                onSaveWithdrawal = viewModel::saveWithdrawalCredentials,
                                onQuoteWithdrawal = viewModel::quoteWithdrawal,
                                onSubmitWithdrawal = viewModel::submitWithdrawal
                            )
                        }
                    }
                }
            }
        }
    }
}
