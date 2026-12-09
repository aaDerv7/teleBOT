package com.example

import android.os.Bundle
import android.widget.FrameLayout
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CandlestickChart
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.CandlestickChart
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.MainViewModel
import com.example.ui.navigation.AppRoute
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.AnalystScreen
import com.example.ui.screens.PositionsAndLogsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.WalletScreen
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.ProfitGreenMuted
import com.example.ui.theme.SolBotTheme
import com.example.ui.theme.TerminalBackground
import com.example.ui.theme.TerminalBorder
import com.example.ui.theme.TerminalSurface
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4105)
    }
    val app = application as SolBotApplication
    setContent {
      SolBotTheme {
        val viewModel: MainViewModel = viewModel(factory = MainViewModel.Factory(app))
        SolBotTerminalApp(viewModel = viewModel)
      }
    }
  }
}

private data class BottomNavTab(
  val route: AppRoute,
  val labelRes: Int,
  val selectedIcon: ImageVector,
  val unselectedIcon: ImageVector,
  val testTag: String
)

@Composable
fun SolBotTerminalApp(viewModel: MainViewModel) {
  val navController = rememberNavController()
  val backStackEntry by navController.currentBackStackEntryAsState()
  val currentDestination = backStackEntry?.destination

  val dashboardState by viewModel.dashboardState.collectAsStateWithLifecycle()
  val configState by viewModel.configState.collectAsStateWithLifecycle()
  val jupiterApiKeySaved by viewModel.jupiterApiKeySaved.collectAsStateWithLifecycle()
  val rugCheckApiKeySaved by viewModel.rugCheckApiKeySaved.collectAsStateWithLifecycle()
  val walletState by viewModel.walletUiState.collectAsStateWithLifecycle()
  val liveActivePositions by viewModel.liveActivePositionsState.collectAsStateWithLifecycle()
  val logsState by viewModel.logsState.collectAsStateWithLifecycle()
  val executionsState by viewModel.executionsState.collectAsStateWithLifecycle()
  val closedSnapshotInfo by viewModel.closedSnapshotInfoState.collectAsStateWithLifecycle()
  val analystAudits by viewModel.analystAudits.collectAsStateWithLifecycle()
  val marketIntelligence by viewModel.marketIntelligence.collectAsStateWithLifecycle()

  val snackbarHostState = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()

  val showFeedback: (String) -> Unit = remember {
    { message ->
      scope.launch {
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(message)
      }
    }
  }

  val tabs = remember {
    listOf(
      BottomNavTab(
        route = AppRoute.Dashboard,
        labelRes = R.string.nav_dashboard,
        selectedIcon = Icons.Rounded.Dashboard,
        unselectedIcon = Icons.Outlined.Dashboard,
        testTag = "nav_dashboard"
      ),
      BottomNavTab(
        route = AppRoute.Analyst,
        labelRes = R.string.nav_analyst,
        selectedIcon = Icons.Rounded.Security,
        unselectedIcon = Icons.Outlined.Security,
        testTag = "nav_analyst"
      ),
      BottomNavTab(
        route = AppRoute.Settings,
        labelRes = R.string.nav_settings,
        selectedIcon = Icons.Rounded.Tune,
        unselectedIcon = Icons.Outlined.Tune,
        testTag = "nav_settings"
      ),
      BottomNavTab(
        route = AppRoute.Positions,
        labelRes = R.string.nav_positions,
        selectedIcon = Icons.Rounded.CandlestickChart,
        unselectedIcon = Icons.Outlined.CandlestickChart,
        testTag = "nav_positions"
      ),
      BottomNavTab(
        route = AppRoute.Wallet,
        labelRes = R.string.nav_wallet,
        selectedIcon = Icons.Rounded.AccountBalanceWallet,
        unselectedIcon = Icons.Outlined.AccountBalanceWallet,
        testTag = "nav_wallet"
      )
    )
  }

  val navigateToRoute: (AppRoute) -> Unit = { route ->
    navController.navigate(route) {
      popUpTo(navController.graph.findStartDestination().id) {
        saveState = true
      }
      launchSingleTop = true
      restoreState = true
    }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    containerColor = TerminalBackground,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = {
      SnackbarHost(hostState = snackbarHostState) { data ->
        Snackbar(
          snackbarData = data,
          containerColor = TerminalSurface,
          contentColor = TextPrimary
        )
      }
    },
    bottomBar = {
      Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(thickness = 1.dp, color = TerminalBorder)
        NavigationBar(
          containerColor = TerminalSurface,
          tonalElevation = 0.dp
        ) {
          tabs.forEach { tab ->
            val selected = currentDestination?.hasRoute(tab.route::class) == true
            val label = stringResource(tab.labelRes)
            NavigationBarItem(
              selected = selected,
              onClick = { navigateToRoute(tab.route) },
              modifier = Modifier.testTag(tab.testTag),
              icon = {
                Icon(
                  imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                  contentDescription = label
                )
              },
              label = {
                Text(
                  text = label,
                  style = MaterialTheme.typography.labelSmall
                )
              },
              colors = NavigationBarItemDefaults.colors(
                selectedIconColor = ProfitGreen,
                selectedTextColor = TextPrimary,
                indicatorColor = ProfitGreenMuted,
                unselectedIconColor = TextMuted,
                unselectedTextColor = TextMuted
              )
            )
          }
        }
      }
    }
  ) { innerPadding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(TerminalBackground)
        .padding(innerPadding)
    ) {
      AndroidView(
        factory = { context ->
          FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
          }
        },
        modifier = Modifier.size(1.dp),
        update = { host -> viewModel.attachGmgnSnapshotHost(host.context, host) }
      )
      NavHost(
        navController = navController,
        startDestination = AppRoute.Dashboard
      ) {
        composable<AppRoute.Dashboard> {
          DashboardScreen(
            state = dashboardState,
            onSelectTimeframe = viewModel::selectTimeframe,
            onToggleMode = viewModel::toggleTradingMode,
            onToggleEngine = viewModel::toggleEngineService,
            onNavigateToSettings = { navigateToRoute(AppRoute.Settings) }
          )
        }
        composable<AppRoute.Analyst> {
          AnalystScreen(
            audits = analystAudits,
            logs = logsState,
            orchestratorStatus = dashboardState.orchestratorStatus,
            marketIntelligence = marketIntelligence
          )
        }
        composable<AppRoute.Settings> {
          SettingsScreen(
            config = configState,
            onSaveSettings = viewModel::saveAgentSettings,
            onResetPaperAccount = viewModel::resetPaperAccount,
            onShowFeedback = showFeedback,
            jupiterApiKeySaved = jupiterApiKeySaved,
            onSaveJupiterApiKey = viewModel::saveJupiterApiKey,
            rugCheckApiKeySaved = rugCheckApiKeySaved,
            onSaveRugCheckApiKey = viewModel::saveRugCheckApiKey,
          )
        }
        composable<AppRoute.Positions> {
          PositionsAndLogsScreen(
            activePositions = dashboardState.activePositions,
            closedPositions = dashboardState.closedPositions,
            logs = logsState,
            executions = executionsState,
            snapshots = closedSnapshotInfo,
            onPanicSell = viewModel::panicSell,
            onReconcilePendingSell = viewModel::reconcilePendingSell,
            onClearLogs = viewModel::clearLogs,
            onShowFeedback = showFeedback
          )
        }
        composable<AppRoute.Wallet> {
          WalletScreen(
            address = walletState.publicAddress,
            apiKeySaved = walletState.apiKeySaved,
            balanceSol = walletState.balanceSol,
            refreshing = walletState.isRefreshing,
            recipientAddress = walletState.recipientAddress,
            solPriceUsd = configState.solPriceUsd,
            withdrawalKeySaved = walletState.withdrawalKeySaved,
            withdrawalBusy = walletState.withdrawalBusy,
            withdrawalSignature = walletState.withdrawalSignature,
            withdrawalConfirmed = walletState.withdrawalConfirmed,
            withdrawalPendingOnChain = walletState.withdrawalPendingOnChain,
            withdrawalError = walletState.withdrawalError,
            withdrawalFeeSol = walletState.withdrawalFeeSol,
            withdrawalMaxSendableSol = walletState.withdrawalMaxSendableSol,
            canChangeWallet = !dashboardState.isServiceRunning && !dashboardState.orchestratorStatus.isRunning && liveActivePositions.isEmpty(),
            onSave = viewModel::saveLightningWallet,
            onSaveRecipient = viewModel::saveRecipientAddress,
            onVerifyWithdrawalKey = viewModel::verifyWithdrawalPrivateKey,
            onWithdraw = viewModel::withdrawSol,
            onResetWithdrawal = viewModel::clearWithdrawalFeedback,
            onCheckWithdrawalStatus = viewModel::checkPendingWithdrawalStatus,
            onRefresh = viewModel::refreshLightningBalance,
            onDisconnect = viewModel::disconnectLightningWallet,
            feedback = showFeedback
          )
        }
      }
    }
  }
}
