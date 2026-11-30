package com.aistudio.solbot.ui.screens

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.AgentConfig
import com.aistudio.solbot.model.DashboardUiState
import com.aistudio.solbot.model.Timeframe
import com.aistudio.solbot.ui.components.AgentRowCard
import com.aistudio.solbot.ui.components.ConnectionChip
import com.aistudio.solbot.ui.components.ModeTogglePill
import com.aistudio.solbot.ui.components.PortfolioPerformanceChart
import com.aistudio.solbot.ui.components.StatCell
import com.aistudio.solbot.ui.components.TerminalCard
import com.aistudio.solbot.ui.components.TokenAvatar
import com.aistudio.solbot.ui.theme.TerminalPalette

@Composable
fun DashboardScreen(
    uiState: DashboardUiState,
    wsConnected: Boolean,
    quickNodeConfigured: Boolean,
    onToggleMode: (Boolean) -> Unit,
    onToggleEngine: () -> Unit,
    onSelectTimeframe: (Timeframe) -> Unit,
    onResetPaper: () -> Unit,
    onUpdateConfig: ((AgentConfig) -> AgentConfig) -> Unit,
    onQuickSell: (Long) -> Unit,
    onNotify: (String) -> Unit
) {
    val cfg = uiState.config
    val isProfit = uiState.totalPnlSol >= 0.0
    val pnlColor = if (isProfit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
    val clipboard = LocalClipboardManager.current

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background)
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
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
                        text = "SOLBOT TERMINAL",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = TerminalPalette.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ConnectionChip(
                            label = "SOL $${"%.2f".format(cfg.solPriceUsd)}",
                            active = true,
                            activeColor = TerminalPalette.CyanAccent
                        )
                        ConnectionChip(label = "WSS", active = wsConnected)
                        ConnectionChip(
                            label = "QN",
                            active = quickNodeConfigured,
                            activeColor = TerminalPalette.LavenderAccent
                        )
                    }
                }
                ModeTogglePill(
                    isLiveMode = cfg.isLiveMode,
                    onToggle = onToggleMode
                )
            }
        }

        item {
            TerminalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Column {
                        Text(
                            text = if (cfg.isLiveMode) "LIVE PORTFOLIO" else "PAPER PORTFOLIO",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = TerminalPalette.TextMuted
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "$${"%.2f".format(uiState.totalBalanceUsd)}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            color = TerminalPalette.TextPrimary
                        )
                        Text(
                            text = "${"%.4f".format(uiState.wallet.solBalance)} SOL free • ${"%.2f".format(uiState.multiplier)}x",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = TerminalPalette.TextSecondary
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "${if (isProfit) "+" else ""}${"%.2f".format(uiState.totalPnlPct)}%",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = pnlColor
                        )
                        Text(
                            text = "${if (isProfit) "+" else ""}${"%.2f".format(uiState.totalPnlUsd)} USD",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = pnlColor
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatCell(
                        label = "ACTIVE",
                        value = "${uiState.activePositions.size} open",
                        valueColor = TerminalPalette.CyanAccent,
                        modifier = Modifier.weight(1f)
                    )
                    StatCell(
                        label = "CLOSED",
                        value = "${uiState.closedPositions.size} trades",
                        modifier = Modifier.weight(1f)
                    )
                    StatCell(
                        label = "REALIZED",
                        value = "${if (uiState.wallet.realizedPnlSol >= 0) "+" else ""}${"%.3f".format(uiState.wallet.realizedPnlSol)} SOL",
                        valueColor = if (uiState.wallet.realizedPnlSol >= 0) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                PortfolioPerformanceChart(
                    points = uiState.chartPoints,
                    isProfit = isProfit
                )
                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Timeframe.entries.forEach { tf ->
                        val selected = tf == uiState.selectedTimeframe
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) TerminalPalette.SurfaceElevated else TerminalPalette.Background)
                                .clickable { onSelectTimeframe(tf) }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = tf.label,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) TerminalPalette.CyanAccent else TerminalPalette.TextMuted
                            )
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onToggleEngine,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (uiState.isServiceRunning) TerminalPalette.DangerRed else TerminalPalette.ProfitGreen,
                        contentColor = TerminalPalette.Background
                    )
                ) {
                    Text(
                        text = if (uiState.isServiceRunning) "STOP ENGINE" else "ARM ENGINE",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (!cfg.isLiveMode) {
                    OutlinedButton(
                        onClick = onResetPaper,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong)
                    ) {
                        Text(
                            text = "RESET 10 SOL",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = TerminalPalette.TextSecondary
                        )
                    }
                }
            }
        }

        item {
            TerminalCard {
                Text(
                    text = "MULTI-AGENT SWARM",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.TextMuted
                )
                Spacer(modifier = Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AgentRowCard(
                        name = "Scout",
                        subtitle = "PumpPortal WSS Migration Listener",
                        status = uiState.orchestratorStatus.scoutStatus,
                        enabled = cfg.scoutAutoEnabled,
                        onToggle = { enabled -> onUpdateConfig { it.copy(scoutAutoEnabled = enabled) } }
                    )
                    AgentRowCard(
                        name = "Analyst",
                        subtitle = "QuickNode Pool + Vault + Token-2022 Audit (${uiState.orchestratorStatus.pendingAudits} pending)",
                        status = uiState.orchestratorStatus.analystStatus,
                        enabled = cfg.analystAutoEnabled,
                        onToggle = { enabled -> onUpdateConfig { it.copy(analystAutoEnabled = enabled) } }
                    )
                    AgentRowCard(
                        name = "Sniper",
                        subtitle = if (cfg.isLiveMode) "PumpPortal Lightning API Executor" else "Paper Execution Simulator",
                        status = uiState.orchestratorStatus.sniperStatus,
                        enabled = cfg.sniperAutoEnabled,
                        onToggle = { enabled -> onUpdateConfig { it.copy(sniperAutoEnabled = enabled) } }
                    )
                    AgentRowCard(
                        name = "Risk & Harvest",
                        subtitle = "1.05s Jup Poll + Dynamic Exit & Liquidity Guard",
                        status = uiState.orchestratorStatus.riskStatus,
                        enabled = cfg.riskAutoEnabled,
                        onToggle = { enabled -> onUpdateConfig { it.copy(riskAutoEnabled = enabled) } }
                    )
                }
            }
        }

        if (uiState.activePositions.isNotEmpty()) {
            item {
                Text(
                    text = "ACTIVE POSITIONS (${uiState.activePositions.size})",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.TextMuted
                )
            }
            items(uiState.activePositions, key = { it.id }) { pos ->
                val posProfit = pos.pnlSol >= 0.0
                TerminalCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            TokenAvatar(pos.symbol)
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "${pos.symbol} • ${pos.pool}",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    color = TerminalPalette.TextPrimary
                                )
                                Text(
                                    text = "${"%.3f".format(pos.investedSol)} SOL • MC $${"%.0f".format(pos.currentMarketCapUsd)} (tap copy)",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = TerminalPalette.TextMuted,
                                    modifier = Modifier.clickable {
                                        clipboard.setText(AnnotatedString(pos.contractAddress))
                                        onNotify("Copied ${pos.symbol} mint")
                                    }
                                )
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "${if (posProfit) "+" else ""}${"%.1f".format(pos.pnlPct)}%",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = if (posProfit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
                            )
                            Text(
                                text = "SELL 100%",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = TerminalPalette.DangerRed,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(TerminalPalette.DangerRedSoft)
                                    .clickable { onQuickSell(pos.id) }
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(14.dp)) }
    }
}
