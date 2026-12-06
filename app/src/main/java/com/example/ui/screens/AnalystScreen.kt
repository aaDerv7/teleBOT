package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.engine.AnalystAuditRecord
import com.example.engine.AnalystDecision
import com.example.engine.MarketIntelligenceSummary
import com.example.engine.OrchestratorStatus
import com.example.data.local.AgentLogEntity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.example.ui.components.TerminalCard
import com.example.ui.components.TokenAvatar
import com.example.ui.theme.AnalystTint
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TerminalBackground
import com.example.ui.theme.TerminalBorder
import com.example.ui.theme.TerminalSurface
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import android.content.ClipData
import android.content.Context
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AnalystScreen(
  audits: List<AnalystAuditRecord>,
  logs: List<AgentLogEntity> = emptyList(),
  orchestratorStatus: OrchestratorStatus = OrchestratorStatus(),
  modifier: Modifier = Modifier,
  marketIntelligence: MarketIntelligenceSummary = MarketIntelligenceSummary()
) {
  var selectedSection by remember { mutableIntStateOf(0) }
  val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)
  Column(
    modifier = modifier
      .fillMaxSize()
      .background(TerminalBackground)
      .padding(horizontal = 16.dp, vertical = 14.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Column {
        Text("HYBRID ANALYST", style = MaterialTheme.typography.titleLarge, color = TextPrimary, fontWeight = FontWeight.Bold)
        Text("Fast REST (DexScreener + RugCheck) • GMGN PumpPortal", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
      }
      Surface(
        color = TerminalSurface,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, TerminalBorder)
      ) {
        Text(
          "${audits.size} / 50",
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
          color = AnalystTint,
          style = MaterialTheme.typography.labelMedium,
          fontWeight = FontWeight.Bold
        )
      }
    }
    Spacer(Modifier.height(10.dp))
    // Live Semaphore(2) GMGN Snapshot Status Banner
    Surface(
      color = TerminalSurface,
      shape = RoundedCornerShape(10.dp),
      border = BorderStroke(1.dp, if (orchestratorStatus.activeSnapshotCount > 0) AnalystTint.copy(alpha = 0.6f) else TerminalBorder),
      modifier = Modifier.fillMaxWidth()
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = if (orchestratorStatus.activeSnapshotCount > 0) {
              "AUDITING ${orchestratorStatus.activeSnapshotSymbol ?: "Token"} • ${orchestratorStatus.activeSnapshotProgressText ?: "Checking..."}"
            } else {
              orchestratorStatus.latestGmgnSummary ?: "Standby • Waiting for Scout or PumpPortal signal"
            },
            color = if (orchestratorStatus.activeSnapshotCount > 0) AnalystTint else TextPrimary,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold
          )
          Text(
            text = "Workers: ${orchestratorStatus.activeSnapshotCount}/4 active • ${orchestratorStatus.queuedSnapshotCount} queued",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall
          )
        }
        Surface(
          color = if (orchestratorStatus.activeSnapshotCount > 0) ProfitGreen.copy(alpha = 0.14f) else TerminalBackground,
          shape = RoundedCornerShape(6.dp)
        ) {
          Text(
            text = if (orchestratorStatus.activeSnapshotCount > 0) "LIVE" else "READY",
            color = if (orchestratorStatus.activeSnapshotCount > 0) ProfitGreen else TextMuted,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
          )
        }
      }
    }
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      listOf("COIN AUDITS", "MARKET INTELLIGENCE").forEachIndexed { index, label ->
        Surface(
          modifier = Modifier.weight(1f).clickable { selectedSection = index },
          color = if (selectedSection == index) AnalystTint.copy(alpha = 0.16f) else TerminalSurface,
          shape = RoundedCornerShape(9.dp),
          border = BorderStroke(1.dp, if (selectedSection == index) AnalystTint else TerminalBorder)
        ) {
          Text(label, modifier = Modifier.padding(vertical = 11.dp, horizontal = 8.dp),
            color = if (selectedSection == index) AnalystTint else TextSecondary,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
      }
    }
    Spacer(Modifier.height(12.dp))
    if (selectedSection == 1) {
      MarketIntelligenceDashboard(audits = audits, logs = logs, marketIntelligence = marketIntelligence)
    } else if (audits.isEmpty()) {
      Surface(
        color = TerminalSurface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TerminalBorder),
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text("Belum ada hasil audit", color = TextPrimary, fontWeight = FontWeight.SemiBold)
          Text("Saat Scout atau PumpPortal mendeteksi kandidat baru, hasil Security Engine dan data market akan muncul di sini.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      }
    } else {
      LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        items(audits, key = { it.mint }) { audit ->
          AnalystAuditCard(audit = audit, timeLabel = formatter.format(Date(audit.checkedAtMillis)))
        }
      }
    }
  }
}

@Composable
private fun AnalystAuditCard(audit: AnalystAuditRecord, timeLabel: String) {
  val context = LocalContext.current
  val decisionColor = when (audit.decision) {
    AnalystDecision.PASS -> ProfitGreen
    AnalystDecision.REJECTED -> LossRed
    AnalystDecision.PENDING -> WarningAmber
    AnalystDecision.SKIPPED -> TextMuted
  }
  TerminalCard {
    Column(
      modifier = Modifier.fillMaxWidth().padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.weight(1f)) {
          TokenAvatar(imageUrl = audit.imageUrl, tokenName = audit.tokenName ?: audit.symbol, modifier = Modifier.size(38.dp))
          Column(modifier = Modifier.weight(1f)) {
          Text("${audit.tokenName?.takeIf { it.isNotBlank() } ?: audit.symbol} • ${audit.symbol} • ${audit.pool}", color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
              "${audit.mint.take(8)}…${audit.mint.takeLast(6)}",
              color = AnalystTint,
              style = MaterialTheme.typography.labelSmall,
              modifier = Modifier.clickable {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Mint address", audit.mint))
                Toast.makeText(context, "Address copied", Toast.LENGTH_SHORT).show()
              }
            )
            Text("• $timeLabel", color = TextMuted, style = MaterialTheme.typography.labelSmall)
          }
          }
        }
        Surface(color = decisionColor.copy(alpha = 0.13f), shape = RoundedCornerShape(7.dp)) {
          Text(
            when (audit.decision) {
              AnalystDecision.PASS -> "BUY • LOLOS"
              AnalystDecision.REJECTED -> "SKIP • DITOLAK"
              AnalystDecision.PENDING -> "SKIP • PENDING"
              AnalystDecision.SKIPPED -> "SKIP"
            },
            color = decisionColor,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
          )
        }
      }
      Text(
        text = "Snapshot: ${audit.completedModules}/${audit.totalModules} modules • ${String.format(Locale.US, "%.1fs", audit.snapshotElapsedMs / 1000.0)} • ${audit.snapshotStatusLabel}" +
          if (audit.completedModuleNames.isNotEmpty()) " (${audit.completedModuleNames.joinToString(", ")})" else "",
        color = AnalystTint,
        style = MaterialTheme.typography.labelSmall
      )
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Metric("Security", audit.riskLevel)
        Metric("Risk Score", audit.riskScore?.let { String.format(Locale.US, "%.0f/100", it) } ?: "—")
        Metric("LP Burned", audit.isLpBurned?.let { if (it) "YES" else "NO" } ?: "—")
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Metric("Top 10", audit.top10HoldersPct?.let { "${String.format(Locale.US, "%.1f", it)}%" } ?: "—")
        Metric("Dev", audit.devHoldingPct?.let { "${String.format(Locale.US, "%.1f", it)}%" } ?: "—")
        Metric("Regime", audit.marketRegime ?: "Collecting")
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Metric("Liquidity", audit.liquidityUsd?.let { "$${compact(it)}" } ?: "—")
        Metric("Market Cap", audit.marketCapUsd?.let { "$${compact(it)}" } ?: "—")
        Metric(
          if (audit.klineCandleCount > 0) "1m Kline" else "5m Change",
          when {
            audit.klineCandleCount > 0 -> "${audit.klineCandleCount} bars (${audit.klineMomentumPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "—"})"
            audit.momentumPct != null -> String.format(Locale.US, "%+.1f%%", audit.momentumPct)
            else -> "—"
          }
        )
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Metric("Est EV", audit.expectedNetReturnPct?.let { "${String.format(Locale.US, "%+.2f", it)}%" } ?: "—")
        Metric("P(profit)", audit.probabilityProfit?.let { "${String.format(Locale.US, "%.1f", it * 100)}%" } ?: "—")
        Metric("Confidence", audit.quantConfidence?.let { "${String.format(Locale.US, "%.0f", it * 100)}%" } ?: "—")
      }
      Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        audit.reasons.forEach { reason ->
          Text("• $reason", color = if (audit.decision == AnalystDecision.REJECTED) LossRed else TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      }
    }
  }
}

@Composable
private fun Metric(label: String, value: String) {
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(label, color = TextMuted, style = MaterialTheme.typography.labelSmall)
    Text(value, color = TextPrimary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
  }
}

private fun compact(value: Double): String = when {
  value >= 1_000_000 -> String.format(Locale.US, "%.2fM", value / 1_000_000)
  value >= 1_000 -> String.format(Locale.US, "%.1fK", value / 1_000)
  else -> String.format(Locale.US, "%.0f", value)
}


@Composable
private fun MarketIntelligenceDashboard(
  audits: List<AnalystAuditRecord>,
  logs: List<AgentLogEntity>,
  marketIntelligence: MarketIntelligenceSummary
) {
  val latest = audits.firstOrNull()
  val allQuantLogs = logs.filter { it.message.contains("QUANT", true) || it.message.contains("EXIT QUALITY", true) }
  val calibrationLogs = logs.filter {
    it.message.contains("INITIAL QUANT", true) ||
      it.message.contains("RE-ENTRY QUANT", true) ||
      it.message.contains("calibration n=", true)
  }
  val backtestLogs = logs.filter {
    it.message.contains("QUANT BACKTEST", true) ||
      it.message.contains("backtest n=", true) ||
      it.message.contains("champion ", true)
  }
  val latestCalibration = calibrationLogs.firstOrNull()?.message
  val latestBacktest = backtestLogs.firstOrNull()?.message
  val brierNumeric = marketIntelligence.calibrationBrierScore?.let {
    String.format(Locale.US, "%.4f", it)
  } ?: latestCalibration?.let { msg ->
    Regex("(?:holdout Brier |Brier=)([0-9.]+)", RegexOption.IGNORE_CASE).find(msg)?.groupValues?.getOrNull(1)
  }
  val sampleInt = marketIntelligence.resolvedSampleCount ?: latestCalibration?.let { msg ->
    Regex("(?:resolved samples |calibration n=)(\\d+)", RegexOption.IGNORE_CASE).find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
  }
  val sampleCount = sampleInt?.toString()
  val brierDisplay = when {
    brierNumeric != null -> brierNumeric
    sampleInt != null && sampleInt < 60 -> "Perlu 60+ ($sampleInt/60)"
    else -> "Belum ada"
  }
  val backtestCount = marketIntelligence.backtestTrades?.toString() ?: latestBacktest?.let {
    Regex("backtest n=(\\d+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1)
  }
  val profitFactor = marketIntelligence.profitFactor?.let { pf ->
    if (pf.isFinite()) String.format(Locale.US, "%.2f", pf) else "INF"
  } ?: latestBacktest?.let {
    Regex("PF=([0-9.]+|INF)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1)
  }
  val champion = marketIntelligence.championStrategyId?.takeIf { it.isNotBlank() } ?: latestBacktest?.let {
    Regex("champion ([^•]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1)?.trim()
  }
  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    item {
      IntelligenceSectionTitle("LIVE MARKET SNAPSHOT", "Data terbaru dari proses ANALYST")
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntelligenceMetric("REGIME", latest?.marketRegime ?: "Menunggu data", Modifier.weight(1f))
        IntelligenceMetric("P(PROFIT)", latest?.probabilityProfit?.let { String.format(Locale.US, "%.1f%%", it * 100) } ?: "—", Modifier.weight(1f))
        IntelligenceMetric("P(LOSS)", latest?.probabilityLoss?.let { String.format(Locale.US, "%.1f%%", it * 100) } ?: "—", Modifier.weight(1f))
      }
      Spacer(Modifier.height(8.dp))
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntelligenceMetric("NET EV", latest?.expectedNetReturnPct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—", Modifier.weight(1f))
        IntelligenceMetric("CONFIDENCE", latest?.quantConfidence?.let { String.format(Locale.US, "%.0f%%", it * 100) } ?: "—", Modifier.weight(1f))
      }
    }
    item {
      IntelligenceSectionTitle("MODEL CALIBRATION", "Confidence support dan akurasi probabilitas")
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntelligenceMetric("SAMPLES", sampleCount ?: "Belum ada", Modifier.weight(1f))
        IntelligenceMetric("BRIER SCORE", brierDisplay, Modifier.weight(1f))
      }
      Text("Brier Score makin rendah makin baik. Holdout Brier aktif setelah minimal 60 trade resolved terkumpul.", color = TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 7.dp))
    }
    item {
      IntelligenceSectionTitle("BACKTEST & TOURNAMENT", "Hasil replay historis lokal; bukan jaminan performa live")
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntelligenceMetric("BACKTEST N", backtestCount ?: "Belum ada", Modifier.weight(1f))
        IntelligenceMetric("PROFIT FACTOR", profitFactor ?: "Belum ada", Modifier.weight(1f))
      }
      Spacer(Modifier.height(8.dp))
      IntelligenceMetric("CHAMPION", champion ?: "Belum terpilih", Modifier.fillMaxWidth())
      Text("Champion/challenger merupakan evaluasi pasif di background dari histori tick; tidak memblokir entry pertama.", color = TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 7.dp))
    }
    item {
      IntelligenceSectionTitle("LATEST ENGINE SIGNALS", "QUANT, BACKTEST, dan EXIT QUALITY")
      val visible = allQuantLogs.sortedByDescending { it.timestampMillis }.take(6)
      if (visible.isEmpty()) {
        Surface(color = TerminalSurface, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TerminalBorder)) {
          Text("Menunggu aktivitas agent. Dashboard tetap bisa dibuka tanpa coin atau log.", modifier = Modifier.padding(14.dp), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          visible.forEach { log ->
            Surface(color = TerminalSurface, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, TerminalBorder)) {
              Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(log.agentName + " • " + log.level, color = AnalystTint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                Text(log.message, color = TextPrimary, style = MaterialTheme.typography.bodySmall)
                Text(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(log.timestampMillis)), color = TextMuted, style = MaterialTheme.typography.labelSmall)
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun IntelligenceSectionTitle(title: String, subtitle: String) {
  Column(verticalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.padding(bottom = 8.dp)) {
    Text(title, color = AnalystTint, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    Text(subtitle, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
  }
}

@Composable
private fun IntelligenceMetric(label: String, value: String, modifier: Modifier = Modifier) {
  Surface(modifier = modifier, color = TerminalSurface, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, TerminalBorder)) {
    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(label, color = TextMuted, style = MaterialTheme.typography.labelSmall)
      Text(value, color = TextPrimary, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
    }
  }
}
