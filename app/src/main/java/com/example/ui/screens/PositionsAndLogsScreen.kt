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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.LayersClear
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.AgentLogEntity
import com.example.data.local.PositionEntity
import com.example.data.local.TradeExecutionEntity
import com.example.domain.model.PositionStatus
import com.example.ui.TradeSnapshotInfo
import com.example.ui.components.TerminalCard
import com.example.ui.components.TokenAvatar
import com.example.ui.theme.AnalystTint
import com.example.ui.theme.BankTint
import com.example.ui.theme.LossRed
import com.example.ui.theme.LossRedMuted
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.ProfitGreenMuted
import com.example.ui.theme.RiskTint
import com.example.ui.theme.ScoutTint
import com.example.ui.theme.SniperTint
import com.example.ui.theme.TerminalBackground
import com.example.ui.theme.TerminalBorder
import com.example.ui.theme.TerminalSurface
import com.example.ui.theme.TerminalSurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PositionsAndLogsScreen(
  activePositions: List<PositionEntity>,
  closedPositions: List<PositionEntity>,
  logs: List<AgentLogEntity>,
  executions: List<TradeExecutionEntity>,
  snapshots: Map<Long, TradeSnapshotInfo>,
  onPanicSell: (PositionEntity) -> Unit,
  onClearLogs: () -> Unit,
  onShowFeedback: (String) -> Unit,
  modifier: Modifier = Modifier,
  onReconcilePendingSell: (PositionEntity) -> Unit = {}
) {
  var selectedTab by rememberSaveable { mutableIntStateOf(0) }
  val clipboardManager = LocalClipboardManager.current
  val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
  val executionsByPosition = remember(executions) { executions.groupBy { it.positionId } }

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(TerminalBackground),
    contentAlignment = Alignment.TopCenter
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .widthIn(max = 600.dp)
        .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
      // Segmented Control
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = TerminalSurface,
        border = BorderStroke(1.dp, TerminalBorder),
        modifier = Modifier.fillMaxWidth()
      ) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(4.dp)
        ) {
          SegmentedTabItem(
            title = "${stringResource(R.string.tab_active_positions)} (${activePositions.size})",
            selected = selectedTab == 0,
            onClick = { selectedTab = 0 },
            tag = "tab_positions",
            modifier = Modifier.weight(1f)
          )
          SegmentedTabItem(
            title = "${stringResource(R.string.tab_live_logs)} (${logs.size})",
            selected = selectedTab == 1,
            onClick = { selectedTab = 1 },
            tag = "tab_logs",
            modifier = Modifier.weight(1f)
          )
        }
      }

      Spacer(modifier = Modifier.height(12.dp))

      if (selectedTab == 0) {
        if (activePositions.isEmpty() && closedPositions.isEmpty()) {
          EmptyTerminalState(
            icon = Icons.Rounded.LayersClear,
            title = stringResource(R.string.empty_positions_title),
            subtitle = stringResource(R.string.empty_positions_subtitle)
          )
        } else {
          LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            if (activePositions.isNotEmpty()) {
              items(activePositions, key = { it.id }) { pos ->
                ActivePositionCard(
                  position = pos,
                  onCopyCa = {
                    clipboardManager.setText(AnnotatedString(pos.contractAddress))
                    onShowFeedback("Copied CA ${pos.contractAddress.take(6)}...")
                  },
                  onPanicSell = { onPanicSell(pos) },
                  onReconcilePendingSell = { onReconcilePendingSell(pos) }
                )
              }
            }

            if (closedPositions.isNotEmpty()) {
              item {
                Text(
                  text = "Recent Closed Trades",
                  style = MaterialTheme.typography.titleMedium,
                  color = TextSecondary,
                  modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                )
              }
              items(closedPositions, key = { "closed_${it.id}" }) { closed ->
                ClosedPositionRow(
                  position = closed,
                  timeFormatter = timeFormatter,
                  executions = executionsByPosition[closed.id].orEmpty(),
                  snapshot = snapshots[closed.id],
                  onCopyCa = {
                    clipboardManager.setText(AnnotatedString(closed.contractAddress))
                    onShowFeedback("Copied CA ${closed.contractAddress.take(6)}...")
                  }
                )
              }
            }
          }
        }
      } else {
        if (logs.isNotEmpty()) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = "Last ${logs.size} pipeline events",
              style = MaterialTheme.typography.bodySmall,
              color = TextMuted
            )
            Surface(
              shape = RoundedCornerShape(8.dp),
              color = TerminalSurface,
              border = BorderStroke(1.dp, TerminalBorder),
              modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClearLogs)
            ) {
              Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
                Icon(
                  imageVector = Icons.Rounded.DeleteOutline,
                  contentDescription = "Clear logs",
                  tint = TextSecondary,
                  modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                  text = "Clear",
                  style = MaterialTheme.typography.labelSmall,
                  color = TextSecondary
                )
              }
            }
          }
        }

        if (logs.isEmpty()) {
          EmptyTerminalState(
            icon = Icons.Outlined.Terminal,
            title = stringResource(R.string.empty_logs_title),
            subtitle = stringResource(R.string.empty_logs_subtitle)
          )
        } else {
          LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            items(logs, key = { it.id }) { log ->
              AgentLogRow(log = log, timeFormatter = timeFormatter)
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SegmentedTabItem(
  title: String,
  selected: Boolean,
  onClick: () -> Unit,
  tag: String,
  modifier: Modifier = Modifier
) {
  Box(
    modifier = modifier
      .minimumInteractiveComponentSize()
      .clip(RoundedCornerShape(9.dp))
      .background(if (selected) TerminalSurfaceElevated else Color.Transparent)
      .clickable(onClick = onClick)
      .testTag(tag)
      .padding(vertical = 10.dp, horizontal = 8.dp),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.labelLarge,
      color = if (selected) TextPrimary else TextMuted,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

@Composable
private fun ActivePositionCard(
  position: PositionEntity,
  onCopyCa: () -> Unit,
  onPanicSell: () -> Unit,
  onReconcilePendingSell: () -> Unit = {}
) {
  val isProfit = position.pnlPct >= 0.0
  val pnlColor = if (isProfit) ProfitGreen else LossRed
  val isPendingSell = position.status == PositionStatus.PENDING_SELL.name

  TerminalCard {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        TokenAvatar(
          imageUrl = position.tokenImageUrl,
          tokenName = position.tokenName ?: position.symbol,
          modifier = Modifier.size(38.dp)
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = position.tokenName?.takeIf { it.isNotBlank() } ?: position.symbol,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = TextPrimary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
          )
          Text(
            text = position.symbol,
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
        Text(
          text = String.format(Locale.US, "%+.2f%%", position.pnlPct),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.Bold,
          color = pnlColor,
          maxLines = 1
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Surface(
          shape = RoundedCornerShape(6.dp),
          color = TerminalSurfaceElevated,
          border = BorderStroke(1.dp, TerminalBorder)
        ) {
          Text(
            text = position.pool,
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
          )
        }
        Surface(
          shape = RoundedCornerShape(6.dp),
          color = if (position.isPaper) ProfitGreenMuted else Color(0x1AF59E0B)
        ) {
          Text(
            text = if (position.isPaper) "PAPER" else "LIVE",
            style = MaterialTheme.typography.labelSmall,
            color = if (position.isPaper) ProfitGreen else WarningAmber,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
          )
        }
        Spacer(modifier = Modifier.weight(1f))
        Text(
          text = String.format(Locale.US, "%+.3f SOL", position.pnlSol),
          style = MaterialTheme.typography.labelMedium,
          fontWeight = FontWeight.SemiBold,
          color = pnlColor,
          maxLines = 1
        )
      }

      // CA Row
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text(
          text = "${position.contractAddress.take(10)}...${position.contractAddress.takeLast(8)}",
          style = MaterialTheme.typography.bodySmall,
          color = TextMuted
        )
        IconButton(
          onClick = onCopyCa,
          modifier = Modifier.minimumInteractiveComponentSize()
        ) {
          Icon(
            imageVector = Icons.Rounded.ContentCopy,
            contentDescription = "Copy Contract Address",
            tint = TextSecondary,
            modifier = Modifier.size(15.dp)
          )
        }
      }

      // Metrics Row
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        MetricColumn("Entry MC", "$${formatCompactNumber(position.entryMarketCapUsd)}")
        MetricColumn("Current MC", "$${formatCompactNumber(position.currentMarketCapUsd)}")
        MetricColumn("Size", "${String.format(Locale.US, "%.4f", position.investedSol)} SOL")
      }
      Text(
        text = if (position.initialTokenAmount != null && position.initialTokenAmount > 0.0) {
          "HARVEST • SOLD ${String.format(Locale.US, "%.1f", position.cumulativeSoldPct)}% • REMAINING ${String.format(Locale.US, "%.1f", position.remainingPct)}% • TARGET ${String.format(Locale.US, "%.1f", position.lastQuantSellTargetPct)}%"
        } else {
          "HARVEST • WAITING FOR CONFIRMED BUY TOKEN AMOUNT"
        },
        style = MaterialTheme.typography.labelSmall,
        color = TextSecondary,
        maxLines = 2
      )

      OutlinedButton(
        onClick = onPanicSell,
        enabled = !isPendingSell,
        modifier = Modifier
          .fillMaxWidth()
          .minimumInteractiveComponentSize()
          .testTag("panic_sell_${position.id}"),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, LossRed.copy(alpha = 0.55f)),
        colors = ButtonDefaults.outlinedButtonColors(
          containerColor = LossRedMuted,
          contentColor = LossRed
        )
      ) {
        Text(
          text = if (isPendingSell) "Closing..." else stringResource(R.string.action_panic_sell),
          style = MaterialTheme.typography.labelLarge
        )
      }
      if (isPendingSell) {
        OutlinedButton(
          onClick = onReconcilePendingSell,
          modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .testTag("reconcile_sell_${position.id}"),
          shape = RoundedCornerShape(10.dp),
          border = BorderStroke(1.dp, WarningAmber.copy(alpha = 0.55f)),
          colors = ButtonDefaults.outlinedButtonColors(
            contentColor = WarningAmber
          )
        ) {
          Text(
            text = "Reconcile / Unlock",
            style = MaterialTheme.typography.labelLarge
          )
        }
      }
    }
  }
}

@Composable
private fun ClosedPositionRow(
  position: PositionEntity,
  timeFormatter: SimpleDateFormat,
  executions: List<TradeExecutionEntity>,
  snapshot: TradeSnapshotInfo?,
  onCopyCa: () -> Unit
) {
  var expanded by remember(position.id) { androidx.compose.runtime.mutableStateOf(false) }
  val lastSell = executions.filter { it.side.equals("SELL", ignoreCase = true) }.maxByOrNull { it.timestampMillis }
  val isProfit = position.pnlSol >= 0.0
  val pnlColor = if (isProfit) ProfitGreen else LossRed
  TerminalCard {
    Column(
      modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { expanded = !expanded }.padding(horizontal = 14.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
          TokenAvatar(imageUrl = position.tokenImageUrl, tokenName = position.tokenName ?: position.symbol, modifier = Modifier.size(30.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(text = "${position.tokenName?.takeIf { it.isNotBlank() } ?: position.symbol} • ${position.symbol} • ${position.closeReason ?: "CLOSED"}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = TextPrimary)
            val entryTime = timeFormatter.format(Date(position.openedAtMillis))
            val exitTime = position.closedAtMillis?.let { timeFormatter.format(Date(it)) } ?: "N/A"
            Text(
              text = "In $entryTime ($${formatCompactNumber(position.entryMarketCapUsd)}) → Out $exitTime",
              style = MaterialTheme.typography.bodySmall,
              color = TextMuted
            )
          }
        }
        Column(horizontalAlignment = Alignment.End) {
          Text(text = String.format(Locale.US, "%+.1f%%", position.pnlPct), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = pnlColor)
          Text(text = String.format(Locale.US, "%+.6f SOL", position.pnlSol), style = MaterialTheme.typography.labelSmall, color = pnlColor)
        }
      }
      Text(if (expanded) "HIDE TRADE DETAILS ▲" else "TRADE DETAILS ▼", style = MaterialTheme.typography.labelSmall, color = TextSecondary, fontWeight = FontWeight.Bold)
      if (expanded) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Text(
            text = "CA ${position.contractAddress.take(10)}...${position.contractAddress.takeLast(8)}",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
          )
          IconButton(
            onClick = onCopyCa,
            modifier = Modifier
              .minimumInteractiveComponentSize()
              .testTag("copy_closed_ca_${position.id}")
          ) {
            Icon(
              imageVector = Icons.Rounded.ContentCopy,
              contentDescription = "Copy Contract Address",
              tint = TextSecondary,
              modifier = Modifier.size(16.dp)
            )
          }
        }
        androidx.compose.material3.HorizontalDivider(color = TerminalBorder)
        Text("LAST SELL", style = MaterialTheme.typography.labelSmall, color = WarningAmber, fontWeight = FontWeight.Bold)
        if (lastSell == null) {
          Text("No SELL execution recorded.", style = MaterialTheme.typography.bodySmall, color = TextMuted)
        } else {
          ForensicMetric("Time", timeFormatter.format(Date(lastSell.timestampMillis)))
          ForensicMetric("Mode / Status", "${lastSell.mode} • ${lastSell.status}")
          lastSell.walletDeltaSol?.let {
            ForensicMetric("Wallet received", String.format(Locale.US, "%+.8f SOL", it))
          }
          lastSell.networkFeeSol?.let {
            ForensicMetric(if (lastSell.mode == "PAPER") "Estimated fee" else "Network fee", String.format(Locale.US, "%.8f SOL", it))
          }
          lastSell.tokenAmountDelta?.let {
            ForensicMetric("Token sold", String.format(Locale.US, "%.9f", kotlin.math.abs(it)))
          }
          lastSell.transactionSignature?.let {
            ForensicMetric("Transaction", "${it.take(8)}…${it.takeLast(8)}")
          }
          lastSell.notes?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = TextMuted)
          }
        }

        androidx.compose.material3.HorizontalDivider(color = TerminalBorder)
        Text("LAST SNAPSHOT INFO", style = MaterialTheme.typography.labelSmall, color = WarningAmber, fontWeight = FontWeight.Bold)
        if (snapshot == null) {
          Text("No lifecycle market snapshot was stored for this trade.", style = MaterialTheme.typography.bodySmall, color = TextMuted)
        } else {
          ForensicMetric("Snapshot event", snapshot.eventType)
          ForensicMetric("Data status", snapshot.dataStatus)
          ForensicMetric("Quote fetched", snapshot.marketTimestampMillis?.let { timeFormatter.format(Date(it)) } ?: "N/A")
          ForensicMetric("Solana block", snapshot.blockId?.toString() ?: "N/A")
          ForensicMetric("Captured", timeFormatter.format(Date(snapshot.capturedAtMillis)))
          ForensicMetric("Market cap", snapshot.marketCapUsd?.takeIf { it.isFinite() && it > 0.0 }?.let { "$" + formatCompactNumber(it) } ?: "N/A")
          ForensicMetric("Token price", snapshot.marketPriceUsd?.takeIf { it.isFinite() && it > 0.0 }?.let { String.format(Locale.US, "$%.10g", it) } ?: "N/A")
          ForensicMetric("Liquidity", snapshot.liquidityUsd?.takeIf { it.isFinite() && it > 0.0 }?.let { "$" + formatCompactNumber(it) } ?: "N/A")
        }

        androidx.compose.material3.HorizontalDivider(color = TerminalBorder)
        Text("HARVEST & EXIT QUALITY", style = MaterialTheme.typography.labelSmall, color = WarningAmber, fontWeight = FontWeight.Bold)
        ForensicMetric("Peak MC", if (position.peakMarketCapUsd > 0.0) "$" + formatCompactNumber(position.peakMarketCapUsd) else "N/A")
        ForensicMetric("Last SELL MC", position.lastSellMarketCapUsd?.takeIf { it > 0.0 }?.let { "$" + formatCompactNumber(it) } ?: "N/A")
        if (position.initialTokenAmount != null && position.initialTokenAmount > 0.0) {
          ForensicMetric("Cumulative sold", String.format(Locale.US, "%.2f%%", position.cumulativeSoldPct))
          ForensicMetric("Remaining token", String.format(Locale.US, "%.2f%%", position.remainingPct))
        } else {
          ForensicMetric("Harvest tracking", "Unavailable • no confirmed initial token amount")
        }
        position.profitCaptureEfficiencyPct?.let {
          ForensicMetric("Profit capture efficiency", String.format(Locale.US, "%.1f%%", it))
        }
        position.missedUpsideSol?.let {
          ForensicMetric("Estimated missed upside at peak", String.format(Locale.US, "%.6f SOL", it))
        }

        androidx.compose.material3.HorizontalDivider(color = TerminalBorder)
        Text("EXECUTION LEDGER", style = MaterialTheme.typography.labelSmall, color = WarningAmber, fontWeight = FontWeight.Bold)
        val orderedExecutions = executions.sortedWith(compareBy<TradeExecutionEntity> { it.timestampMillis }.thenBy { it.id })
        if (orderedExecutions.isEmpty()) {
          Text("No execution records stored for this trade.", style = MaterialTheme.typography.bodySmall, color = TextMuted)
        } else {
          orderedExecutions.forEach { execution ->
            ExecutionLedgerRow(execution = execution, timeFormatter = timeFormatter)
          }
        }
      }
    }
  }
}

@Composable
private fun ExecutionLedgerRow(
  execution: TradeExecutionEntity,
  timeFormatter: SimpleDateFormat
) {
  val isBuy = execution.side.equals("BUY", ignoreCase = true)
  val sideColor = if (isBuy) ProfitGreen else LossRed
  Column(
    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    verticalArrangement = Arrangement.spacedBy(3.dp)
  ) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(
        "${execution.side} • ${execution.mode} • ${execution.status}",
        style = MaterialTheme.typography.labelSmall,
        color = sideColor,
        fontWeight = FontWeight.Bold
      )
      Text(timeFormatter.format(Date(execution.timestampMillis)), style = MaterialTheme.typography.labelSmall, color = TextMuted)
    }
    ForensicMetric("Requested", String.format(Locale.US, "%.6f SOL", execution.requestedAmountSol))
    execution.walletDeltaSol?.let { ForensicMetric("Wallet delta", String.format(Locale.US, "%+.8f SOL", it)) }
    execution.networkFeeSol?.let { ForensicMetric("Fee", String.format(Locale.US, "%.8f SOL", it)) }
    execution.tokenAmountDelta?.let { ForensicMetric("Token delta", String.format(Locale.US, "%+.9f", it)) }
    execution.transactionSignature?.let {
      ForensicMetric("Signature", "${it.take(8)}…${it.takeLast(8)}")
    }
    execution.notes?.takeIf { it.isNotBlank() }?.let {
      Text(it, style = MaterialTheme.typography.bodySmall, color = TextMuted)
    }
    androidx.compose.material3.HorizontalDivider(color = TerminalBorder.copy(alpha = 0.55f))
  }
}

@Composable
private fun ForensicMetric(label: String, value: String) {
  Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
    Text(label, style = MaterialTheme.typography.bodySmall, color = TextMuted, modifier = Modifier.weight(1f))
    Text(value, style = MaterialTheme.typography.bodySmall, color = TextPrimary, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
  }
}
@Composable
private fun MetricColumn(label: String, value: String) {
  Column {
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = TextMuted
    )
    Text(
      text = value,
      style = MaterialTheme.typography.bodySmall,
      fontWeight = FontWeight.Medium,
      color = TextPrimary
    )
  }
}

@Composable
private fun AgentLogRow(
  log: AgentLogEntity,
  timeFormatter: SimpleDateFormat
) {
  val agentColor = when (log.agentName) {
    "SCOUT" -> ScoutTint
    "ANALYST" -> AnalystTint
    "SNIPER" -> SniperTint
    "RISK" -> RiskTint
    "BANK" -> BankTint
    else -> TextSecondary
  }
  val levelColor = when (log.level) {
    "PASS" -> ProfitGreen
    "EXEC" -> ProfitGreen
    "WARN" -> WarningAmber
    "ERROR" -> LossRed
    else -> TextSecondary
  }

  TerminalCard {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 9.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          Text(
            text = "[${log.agentName}]",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = agentColor
          )
          Text(
            text = log.level,
            style = MaterialTheme.typography.labelSmall,
            color = levelColor
          )
        }
        Text(
          text = timeFormatter.format(Date(log.timestampMillis)),
          style = MaterialTheme.typography.labelSmall,
          color = TextMuted
        )
      }
      Text(
        text = log.message,
        style = MaterialTheme.typography.bodySmall,
        color = TextPrimary
      )
    }
  }
}

@Composable
private fun EmptyTerminalState(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  title: String,
  subtitle: String
) {
  Box(
    modifier = Modifier
      .fillMaxSize()
      .padding(24.dp),
    contentAlignment = Alignment.Center
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = TextMuted,
        modifier = Modifier.size(36.dp)
      )
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = TextPrimary
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = TextSecondary
      )
    }
  }
}

private fun formatCompactNumber(value: Double): String {
  return when {
    value >= 1_000_000.0 -> String.format(Locale.US, "%.2fM", value / 1_000_000.0)
    value >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
    else -> String.format(Locale.US, "%.0f", value)
  }
}
