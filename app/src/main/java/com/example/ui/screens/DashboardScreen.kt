package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.ScoutDiscoveryMode
import com.example.domain.model.Timeframe
import com.example.ui.DashboardUiState
import com.example.ui.components.AgentRowCard
import com.example.ui.components.ModeTogglePill
import com.example.ui.components.PortfolioPerformanceChart
import com.example.ui.theme.AnalystContainer
import com.example.ui.theme.AnalystTint
import com.example.ui.theme.BankContainer
import com.example.ui.theme.BankTint
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.ProfitGreenMuted
import com.example.ui.theme.RiskContainer
import com.example.ui.theme.RiskTint
import com.example.ui.theme.ScoutContainer
import com.example.ui.theme.ScoutTint
import com.example.ui.theme.SniperContainer
import com.example.ui.theme.SniperTint
import com.example.ui.theme.TerminalBackground
import com.example.ui.theme.TerminalBorder
import com.example.ui.theme.TerminalSurface
import com.example.ui.theme.TerminalSurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DashboardScreen(
  state: DashboardUiState,
  onSelectTimeframe: (Timeframe) -> Unit,
  onToggleMode: (Boolean) -> Unit,
  onToggleEngine: () -> Unit,
  onNavigateToSettings: () -> Unit,
  modifier: Modifier = Modifier
) {
  val currencyFormatter = remember {
    NumberFormat.getCurrencyInstance(Locale.US).apply {
      minimumFractionDigits = 2
      maximumFractionDigits = 2
    }
  }

  val journeyPosition = state.activePositions.firstOrNull() ?: state.closedPositions.firstOrNull()
  val latestClosed = state.closedPositions.firstOrNull()
  val isPositive = state.totalPnlUsd >= 0.0
  val pnlColor = if (isPositive) ProfitGreen else LossRed
  val pnlArrow = if (isPositive) "▲" else "▼"
  val absPnlUsd = kotlin.math.abs(state.totalPnlUsd)
  val absPnlPct = kotlin.math.abs(state.totalPnlPct)

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(TerminalBackground),
    contentAlignment = Alignment.TopCenter
  ) {
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .widthIn(max = 600.dp),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      // Top Row: Network & free cash + Live Clock + Mode Toggle
      item {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = stringResource(R.string.dashboard_network_cash_fmt, state.wallet.solBalance),
              style = MaterialTheme.typography.bodySmall,
              color = TextSecondary
            )
            LiveClockText(modifier = Modifier.testTag("live_clock"))
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            ModeTogglePill(
              isLiveMode = state.config.isLiveMode,
              onToggle = onToggleMode
            )

            val orchStatus = state.orchestratorStatus
            val pillLabel = when {
              orchStatus.isStopping -> if (orchStatus.closingPositionsCount > 0) "STOPPING (${orchStatus.closingPositionsCount})" else "STOPPING"
              orchStatus.isRunning -> "ARMED"
              !orchStatus.stopStatusMessage.isNullOrBlank() -> "HALTED • CHECK POS"
              else -> "STANDBY"
            }
            val pillContainer = when {
              orchStatus.isStopping || !orchStatus.stopStatusMessage.isNullOrBlank() -> WarningAmber.copy(alpha = 0.14f)
              orchStatus.isRunning -> ProfitGreenMuted
              else -> TerminalSurface
            }
            val pillBorder = when {
              orchStatus.isStopping || !orchStatus.stopStatusMessage.isNullOrBlank() -> WarningAmber.copy(alpha = 0.45f)
              orchStatus.isRunning -> ProfitGreen.copy(alpha = 0.35f)
              else -> TerminalBorder
            }
            val pillDotColor = when {
              orchStatus.isStopping || !orchStatus.stopStatusMessage.isNullOrBlank() -> WarningAmber
              orchStatus.isRunning -> ProfitGreen
              else -> TextMuted
            }
            val pillTextColor = when {
              orchStatus.isStopping || !orchStatus.stopStatusMessage.isNullOrBlank() -> WarningAmber
              orchStatus.isRunning -> ProfitGreen
              else -> TextSecondary
            }

            Surface(
              shape = RoundedCornerShape(16.dp),
              color = pillContainer,
              border = BorderStroke(1.dp, pillBorder),
              modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .clickable(enabled = !orchStatus.isStopping, onClick = onToggleEngine)
                .testTag("engine_arm_toggle")
            ) {
              Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
                Box(
                  modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(pillDotColor)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = pillLabel,
                  style = MaterialTheme.typography.labelSmall,
                  color = pillTextColor
                )
              }
            }
          }

          val stopBanner = state.orchestratorStatus.stopStatusMessage
          if (!stopBanner.isNullOrBlank()) {
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = WarningAmber.copy(alpha = 0.12f),
              border = BorderStroke(1.dp, WarningAmber.copy(alpha = 0.45f)),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("engine_stop_status_banner")
            ) {
              Text(
                text = stopBanner,
                style = MaterialTheme.typography.bodySmall,
                color = WarningAmber,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
              )
            }
          }
        }
      }

      // Balance Display
      item {
        Column(modifier = Modifier.padding(top = 2.dp)) {
          Text(
            text = currencyFormatter.format(state.totalBalanceUsd),
            style = MaterialTheme.typography.displayLarge,
            color = TextPrimary,
            modifier = Modifier.testTag("portfolio_balance_text")
          )
          Spacer(modifier = Modifier.height(6.dp))
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Text(
              text = "$pnlArrow ${currencyFormatter.format(absPnlUsd)} (${String.format(Locale.US, "%.2f", absPnlPct)}%)",
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              color = pnlColor
            )
            Surface(
              shape = RoundedCornerShape(8.dp),
              color = TerminalSurfaceElevated,
              border = BorderStroke(1.dp, TerminalBorder)
            ) {
              Text(
                text = String.format(Locale.US, "%.2fx", state.multiplier),
                style = MaterialTheme.typography.labelSmall,
                color = TextPrimary,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
              )
            }
          }
        }
      }

      // Portfolio Chart + Timeframe Pills
      item {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          PortfolioPerformanceChart(
            points = state.chartPoints,
            isPositive = isPositive
          )

          LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
          ) {
            items(Timeframe.entries) { timeframe ->
              val selected = timeframe == state.selectedTimeframe
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (selected) TerminalSurfaceElevated else TerminalSurface,
                border = BorderStroke(
                  1.dp,
                  if (selected) ProfitGreen.copy(alpha = 0.45f) else TerminalBorder
                ),
                modifier = Modifier
                  .clip(RoundedCornerShape(10.dp))
                  .clickable { onSelectTimeframe(timeframe) }
                  .testTag("timeframe_${timeframe.name}")
              ) {
                Text(
                  text = timeframe.label,
                  style = MaterialTheme.typography.labelMedium,
                  color = if (selected) {
                    if (timeframe == Timeframe.LIVE) ProfitGreen else TextPrimary
                  } else {
                    TextMuted
                  },
                  modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                )
              }
            }
          }
        }
      }

      // Agents Header
      item {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            text = stringResource(R.string.agents_header),
            style = MaterialTheme.typography.headlineMedium,
            color = TextPrimary
          )
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = TerminalSurface,
            border = BorderStroke(1.dp, TerminalBorder),
            modifier = Modifier
              .clip(RoundedCornerShape(12.dp))
              .clickable(enabled = !state.orchestratorStatus.isStopping, onClick = onToggleEngine)
          ) {
            Text(
              text = when {
                state.orchestratorStatus.isStopping -> "stopping • closing ${state.orchestratorStatus.closingPositionsCount} pos"
                state.orchestratorStatus.isRunning -> stringResource(R.string.agents_running_fmt, state.orchestratorStatus.runningCount)
                else -> "0 running • tap to start"
              },
              style = MaterialTheme.typography.labelMedium,
              color = when {
                state.orchestratorStatus.isStopping -> WarningAmber
                state.orchestratorStatus.isRunning -> ProfitGreen
                else -> TextSecondary
              },
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
          }
        }
      }

      // 5 Stacked Agent Cards
      item {
        val cfg = state.config
        val orch = state.orchestratorStatus
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          val scoutSummary = if (!cfg.scoutAutoEnabled) {
            "MANUAL • monitoring paused"
          } else when (cfg.scoutDiscoveryMode) {
            ScoutDiscoveryMode.MIGRATION_ONLY -> "AUTO • PumpPortal migration feed"
            ScoutDiscoveryMode.GMGN_TRENDING -> "AUTO • Fast Trending Feed"
            ScoutDiscoveryMode.HYBRID -> "AUTO • Hybrid (PumpPortal + Trending)"
          }
          AgentRowCard(
            title = stringResource(R.string.agent_scout_title),
            summary = scoutSummary,
            status = orch.scoutStatus,
            icon = Icons.Rounded.Radar,
            iconTint = ScoutTint,
            iconContainer = ScoutContainer,
            onClick = onNavigateToSettings,
            modifier = Modifier.testTag("agent_card_scout")
          )
          val analystSummary = when {
            orch.activeSnapshotCount > 0 ->
              "AUDITING ${orch.activeSnapshotSymbol ?: ""} • ${orch.activeSnapshotProgressText ?: "Checking..."} (${orch.activeSnapshotCount}/4)"
            !orch.latestGmgnSummary.isNullOrBlank() ->
              orch.latestGmgnSummary
            cfg.analystAutoEnabled ->
              "AUTO • Fast REST (Dex + RugCheck) + PumpPortal GMGN"
            else ->
              "MANUAL • " + buildAnalystSummary(cfg.maxTop10HoldersPct, cfg.requireMintDisabled, cfg.requireFreezeDisabled)
          }
          AgentRowCard(
            title = stringResource(R.string.agent_analyst_title),
            summary = analystSummary,
            status = orch.analystStatus,
            icon = Icons.Rounded.Security,
            iconTint = AnalystTint,
            iconContainer = AnalystContainer,
            tokenName = journeyPosition?.tokenName ?: journeyPosition?.symbol,
            tokenImageUrl = journeyPosition?.tokenImageUrl,
            onClick = onNavigateToSettings,
            modifier = Modifier.testTag("agent_card_analyst")
          )
          AgentRowCard(
            title = stringResource(R.string.agent_sniper_title),
            summary = if (cfg.autoSizingEnabled) "AUTO • adaptive entry sizing" else "MANUAL • ${formatTrimmed(cfg.tradeSizeSol)} SOL / trade • max ${cfg.maxConcurrentPositions} pos",
            status = orch.sniperStatus,
            icon = Icons.Rounded.Bolt,
            iconTint = SniperTint,
            iconContainer = SniperContainer,
            tokenName = journeyPosition?.tokenName ?: journeyPosition?.symbol,
            tokenImageUrl = journeyPosition?.tokenImageUrl,
            onClick = onNavigateToSettings,
            modifier = Modifier.testTag("agent_card_sniper")
          )
          val riskTimeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
          val riskSummary = if (cfg.riskAutoEnabled) {
            val jupQuoteTime = orch.riskLastQuoteAtMs?.let { riskTimeFormatter.format(Date(it)) }
            when {
              !orch.riskLastError.isNullOrBlank() ->
                "AUTO • Jupiter V3: ${orch.riskLastError}"
              state.activePositions.isNotEmpty() ->
                "AUTO • ${state.activePositions.size} pos • Jup V3 ${jupQuoteTime ?: "polling"}${orch.riskLastBlockId?.let { " • blk $it" } ?: ""} • 1,050ms"
              jupQuoteTime != null ->
                "AUTO • idle (0 pos) • Jup V3 synced $jupQuoteTime"
              else ->
                "AUTO • automatic position protection (1,050ms)"
            }
          } else {
            state.activePositions.firstOrNull()?.let {
              "MANUAL • tracking ${it.symbol} • ${String.format(Locale.US, "%+.2f%%", it.pnlPct)} unrealized"
            } ?: "MANUAL • TP +${cfg.takeProfitPct.toInt()}% • SL -${cfg.stopLossPct.toInt()}% • trail ${cfg.trailingStopPct.toInt()}%"
          }
          AgentRowCard(
            title = stringResource(R.string.agent_risk_title),
            summary = riskSummary,
            status = orch.riskStatus,
            icon = Icons.Rounded.Shield,
            iconTint = RiskTint,
            iconContainer = RiskContainer,
            tokenName = journeyPosition?.tokenName ?: journeyPosition?.symbol,
            tokenImageUrl = journeyPosition?.tokenImageUrl,
            onClick = onNavigateToSettings,
            modifier = Modifier.testTag("agent_card_risk")
          )
          AgentRowCard(
            title = stringResource(R.string.agent_bank_title),
            summary = if (cfg.bankAutoEnabled) "AUTO • treasury automation" else latestClosed?.let { "MANUAL • last realized ${String.format(Locale.US, "%+.3f SOL", it.pnlSol)} • ${String.format(Locale.US, "%+.1f%%", it.pnlPct)}" } ?: "MANUAL • sell ${cfg.sellPercentagePerSignal.toInt()}% • compound ${if (cfg.autoCompoundEnabled) "on" else "off"}",
            status = orch.bankStatus,
            icon = Icons.Rounded.AccountBalance,
            iconTint = BankTint,
            iconContainer = BankContainer,
            tokenName = journeyPosition?.tokenName ?: journeyPosition?.symbol,
            tokenImageUrl = journeyPosition?.tokenImageUrl,
            onClick = onNavigateToSettings,
            modifier = Modifier.testTag("agent_card_bank")
          )
        }
      }

      item { Spacer(modifier = Modifier.height(6.dp)) }
    }
  }
}

@Composable
private fun LiveClockText(modifier: Modifier = Modifier) {
  var currentTimeMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      currentTimeMillis = System.currentTimeMillis()
      delay(1_000L)
    }
  }
  val clockFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
  Text(
    text = clockFormatter.format(Date(currentTimeMillis)),
    style = MaterialTheme.typography.bodySmall,
    color = TextMuted,
    modifier = modifier
  )
}

private fun formatTrimmed(value: Double): String {
  return if (value % 1.0 == 0.0) {
    value.toInt().toString()
  } else {
    String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
  }
}

private fun buildAnalystSummary(
  top10: Double,
  mintOff: Boolean,
  freezeOff: Boolean
): String {
  val authLabel = when {
    mintOff && freezeOff -> "mint/freeze off"
    mintOff -> "mint off"
    freezeOff -> "freeze off"
    else -> "auth open"
  }
  return "top 10 < ${formatTrimmed(top10)}% • $authLabel"
}
