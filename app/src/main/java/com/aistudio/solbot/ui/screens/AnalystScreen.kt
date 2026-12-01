package com.aistudio.solbot.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.AnalystAuditRecord
import com.aistudio.solbot.model.AnalystDecision
import com.aistudio.solbot.ui.components.ConnectionChip
import com.aistudio.solbot.ui.components.StatCell
import com.aistudio.solbot.ui.components.TerminalCard
import com.aistudio.solbot.ui.components.TokenAvatar
import com.aistudio.solbot.ui.theme.TerminalPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AnalystScreen(
    audits: List<AnalystAuditRecord>,
    wsConnected: Boolean,
    solPriceUsd: Double,
    onNotify: (String) -> Unit
) {
    var topTab by remember { mutableIntStateOf(0) } // 0 = COIN AUDITS, 1 = MARKET INTEL
    var filter by remember { mutableStateOf<AnalystDecision?>(null) }
    val clipboard = LocalClipboardManager.current
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    val filtered = remember(audits, filter) {
        if (filter == null) audits else audits.filter { it.decision == filter }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background)
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "GMGN ANALYST",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = TerminalPalette.TextPrimary
                    )
                    Text(
                        text = "GMGN on-demand snapshot • 5 endpoints • 10s deadline",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = TerminalPalette.TextMuted
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ConnectionChip(label = "WSS", active = wsConnected)
                    ConnectionChip(label = "GMGN", active = true, activeColor = TerminalPalette.CyanAccent)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(0 to "COIN AUDITS", 1 to "MARKET INTEL").forEach { (idx, title) ->
                    val selected = topTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) TerminalPalette.SurfaceElevated else TerminalPalette.Surface)
                            .border(
                                width = 1.dp,
                                color = if (selected) TerminalPalette.LavenderAccent else TerminalPalette.Border,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { topTab = idx }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = title,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) TerminalPalette.TextPrimary else TerminalPalette.TextMuted
                        )
                    }
                }
            }

            if (topTab == 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val options: List<Pair<String, AnalystDecision?>> = listOf(
                        "ALL (${audits.size})" to null,
                        "PASS" to AnalystDecision.PASS,
                        "PENDING" to AnalystDecision.PENDING,
                        "REJECT" to AnalystDecision.REJECTED
                    )
                    options.forEach { (label, decision) ->
                        val selected = filter == decision
                        Text(
                            text = label,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) TerminalPalette.CyanAccent else TerminalPalette.TextMuted,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) TerminalPalette.CyanSoft else TerminalPalette.Surface)
                                .clickable { filter = decision }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        if (topTab == 1) {
            item {
                val passCount = audits.count { it.decision == AnalystDecision.PASS }
                val pendingCount = audits.count { it.decision == AnalystDecision.PENDING }
                val rejectCount = audits.count { it.decision == AnalystDecision.REJECTED }
                val passRate = if (audits.isNotEmpty()) (passCount.toDouble() / audits.size.toDouble()) * 100.0 else 0.0

                TerminalCard {
                    Text(
                        text = "SWARM TELEMETRY SUMMARY",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = TerminalPalette.CyanAccent
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatCell("SOL / USD", "$${"%.2f".format(solPriceUsd)}", TerminalPalette.ProfitGreen, Modifier.weight(1f))
                        StatCell("PASS RATE", "${"%.0f".format(passRate)}%", TerminalPalette.CyanAccent, Modifier.weight(1f))
                        StatCell("PENDING", "$pendingCount", TerminalPalette.WarnAmber, Modifier.weight(1f))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatCell("PASSED", "$passCount", TerminalPalette.ProfitGreen, Modifier.weight(1f))
                        StatCell("REJECTED", "$rejectCount", TerminalPalette.DangerRed, Modifier.weight(1f))
                        StatCell("JUP POLL", "1,050 ms", TerminalPalette.LavenderAccent, Modifier.weight(1f))
                    }
                }
            }
            val quantItems = audits.filter { it.decision == AnalystDecision.PASS || it.probabilityProfit != null }
            items(quantItems, key = { "intel_${it.mint}" }) { audit ->
                TerminalCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${audit.symbol} • ${audit.marketRegime ?: "CALIBRATING"}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = TerminalPalette.TextPrimary
                        )
                        Text(
                            text = if (audit.orderFlowAvailable) "FLOW LIVE" else "PRICE MODEL",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = TerminalPalette.CyanAccent
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatCell(
                            "P(PROFIT)",
                            audit.probabilityProfit?.let { "${"%.1f".format(it * 100.0)}%" } ?: "-",
                            TerminalPalette.ProfitGreen,
                            Modifier.weight(1f)
                        )
                        StatCell(
                            "NET EV",
                            audit.expectedNetReturnPct?.let { "${if (it >= 0) "+" else ""}${"%.1f".format(it)}%" } ?: "-",
                            if ((audit.expectedNetReturnPct ?: 0.0) >= 0.0) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed,
                            Modifier.weight(1f)
                        )
                        StatCell(
                            "CONF",
                            audit.quantConfidence?.let { "${"%.0f".format(it * 100.0)}%" } ?: "-",
                            TerminalPalette.LavenderAccent,
                            Modifier.weight(1f)
                        )
                    }
                }
            }
        } else if (filtered.isEmpty()) {
            item {
                TerminalCard {
                    Text(
                        text = "Listening for PumpPortal migrations • GMGN starts only when SCOUT detects a mint",
                        color = TerminalPalette.TextSecondary,
                        fontSize = 13.sp
                    )
                }
            }
        } else {
            items(filtered, key = { "${it.mint}_${it.checkedAtMillis}" }) { audit ->
                val badgeBg = when (audit.decision) {
                    AnalystDecision.PASS -> TerminalPalette.ProfitGreenSoft
                    AnalystDecision.PENDING -> TerminalPalette.WarnAmberSoft
                    AnalystDecision.REJECTED, AnalystDecision.SKIPPED -> TerminalPalette.DangerRedSoft
                }
                val badgeFg = when (audit.decision) {
                    AnalystDecision.PASS -> TerminalPalette.ProfitGreen
                    AnalystDecision.PENDING -> TerminalPalette.WarnAmber
                    AnalystDecision.REJECTED, AnalystDecision.SKIPPED -> TerminalPalette.DangerRed
                }

                val displayTitle = if (!audit.tokenName.isNullOrBlank() &&
                    !audit.tokenName.equals(audit.symbol, ignoreCase = true)
                ) {
                    "${audit.symbol} • ${audit.tokenName}"
                } else {
                    audit.symbol
                }

                TerminalCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            TokenAvatar(audit.symbol)
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "$displayTitle • ${audit.pool}",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    color = TerminalPalette.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${audit.mint.take(6)}...${audit.mint.takeLast(6)} • ${timeFmt.format(Date(audit.checkedAtMillis))} (tap copy)",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = TerminalPalette.TextMuted,
                                    modifier = Modifier.clickable {
                                        clipboard.setText(AnnotatedString(audit.mint))
                                        onNotify("Copied ${audit.symbol} mint")
                                    }
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = audit.decision.name,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = badgeFg,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(badgeBg)
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    if (audit.decision == AnalystDecision.PENDING) {
                        Spacer(modifier = Modifier.height(10.dp))
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(999.dp)),
                            color = TerminalPalette.WarnAmber,
                            trackColor = TerminalPalette.Background
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = audit.reasons.firstOrNull() ?: "Waiting for validated PumpSwap pool • background retry",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = TerminalPalette.WarnAmber
                        )
                    } else {
                        if (audit.liquidityUsd != null || audit.marketCapUsd != null || audit.top10HoldersPct != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                StatCell(
                                    label = "LIQUIDITY",
                                    value = audit.liquidityUsd?.let { "$${"%.0f".format(it)}" } ?: "-",
                                    valueColor = TerminalPalette.CyanAccent,
                                    modifier = Modifier.weight(1f)
                                )
                                StatCell(
                                    label = "MCAP",
                                    value = audit.marketCapUsd?.let { "$${"%.0f".format(it)}" } ?: "-",
                                    modifier = Modifier.weight(1f)
                                )
                                StatCell(
                                    label = "TOP 10",
                                    value = audit.top10HoldersPct?.let { "${"%.1f".format(it)}%" } ?: "-",
                                    valueColor = if ((audit.top10HoldersPct ?: 0.0) > 25.0) TerminalPalette.WarnAmber else TerminalPalette.ProfitGreen,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                StatCell(
                                    label = "DEV / TOP1",
                                    value = audit.devHoldingPct?.let { "${"%.1f".format(it)}%" } ?: "-",
                                    modifier = Modifier.weight(1f)
                                )
                                StatCell(
                                    label = "RISK",
                                    value = audit.riskLevel,
                                    valueColor = when (audit.riskLevel) {
                                        "Good" -> TerminalPalette.ProfitGreen
                                        "Warn" -> TerminalPalette.WarnAmber
                                        else -> TerminalPalette.DangerRed
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                StatCell(
                                    label = "P(WIN)",
                                    value = audit.probabilityProfit?.let { "${"%.0f".format(it * 100.0)}%" } ?: "-",
                                    valueColor = TerminalPalette.LavenderAccent,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        val gmgnDiagnostics = audit.reasons.filter { it.startsWith("GMGN_DIAG •") }
                        val analystReasons = audit.reasons.filterNot { it.startsWith("GMGN_DIAG •") }
                        if (analystReasons.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            analystReasons.forEach { reason ->
                                Text(
                                    text = "• $reason",
                                    fontSize = 11.sp,
                                    color = if (audit.decision == AnalystDecision.PASS) TerminalPalette.ProfitGreen else TerminalPalette.TextSecondary
                                )
                            }
                        }
                        if (gmgnDiagnostics.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(TerminalPalette.Surface)
                                    .border(1.dp, TerminalPalette.Border, RoundedCornerShape(8.dp))
                                    .padding(9.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "GMGN ENDPOINT DIAGNOSTICS",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TerminalPalette.CyanAccent
                                )
                                gmgnDiagnostics.forEach { diagnostic ->
                                    Text(
                                        text = diagnostic.removePrefix("GMGN_DIAG • ").take(320),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 9.sp,
                                        color = if (diagnostic.contains("DATA OK")) TerminalPalette.ProfitGreen else TerminalPalette.WarnAmber,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clickable {
                                            clipboard.setText(AnnotatedString(diagnostic))
                                            onNotify("Copied full GMGN ${diagnostic.substringAfter("GMGN_DIAG • ").substringBefore(" • ")} response diagnostic")
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(14.dp)) }
    }
}
