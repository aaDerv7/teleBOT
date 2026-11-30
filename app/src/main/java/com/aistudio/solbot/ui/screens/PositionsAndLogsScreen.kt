package com.aistudio.solbot.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.AgentLogEntity
import com.aistudio.solbot.model.PositionEntity
import com.aistudio.solbot.model.TradeExecutionEntity
import com.aistudio.solbot.ui.components.StatCell
import com.aistudio.solbot.ui.components.TerminalCard
import com.aistudio.solbot.ui.components.TokenAvatar
import com.aistudio.solbot.ui.theme.TerminalPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PositionsAndLogsScreen(
    activePositions: List<PositionEntity>,
    closedPositions: List<PositionEntity>,
    executions: List<TradeExecutionEntity>,
    logs: List<AgentLogEntity>,
    onSellPosition: (Long, Double) -> Unit,
    onClearLogs: () -> Unit,
    onNotify: (String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var logFilter by remember { mutableStateOf("ALL") }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val clipboard = LocalClipboardManager.current

    val filteredLogs = remember(logs, logFilter) {
        if (logFilter == "ALL") logs else logs.filter { it.level == logFilter }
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
                Text(
                    text = "POSITIONS & LOGS",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.TextPrimary
                )
                if (selectedTab == 2) {
                    OutlinedButton(
                        onClick = onClearLogs,
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong)
                    ) {
                        Text("CLEAR", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TerminalPalette.TextSecondary)
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    0 to "ACTIVE (${activePositions.size})",
                    1 to "HISTORY (${closedPositions.size})",
                    2 to "LOGS (${logs.size})"
                ).forEach { (idx, title) ->
                    val selected = selectedTab == idx
                    Text(
                        text = title,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (selected) TerminalPalette.CyanAccent else TerminalPalette.TextMuted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) TerminalPalette.CyanSoft else TerminalPalette.Surface)
                            .clickable { selectedTab = idx }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
            if (selectedTab == 2) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ALL", "EXEC", "WARN", "ERROR").forEach { lvl ->
                        val selected = logFilter == lvl
                        Text(
                            text = lvl,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) TerminalPalette.LavenderAccent else TerminalPalette.TextMuted,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) TerminalPalette.LavenderSoft else TerminalPalette.Surface)
                                .clickable { logFilter = lvl }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        when (selectedTab) {
            0 -> {
                if (activePositions.isEmpty()) {
                    item {
                        TerminalCard {
                            Text("No active positions open.", color = TerminalPalette.TextSecondary, fontSize = 13.sp)
                        }
                    }
                } else {
                    items(activePositions, key = { it.id }) { pos ->
                        val profit = pos.pnlSol >= 0.0
                        TerminalCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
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
                                            text = "${pos.contractAddress.take(6)}...${pos.contractAddress.takeLast(6)} (tap copy)",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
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
                                        text = "${if (profit) "+" else ""}${"%.1f".format(pos.pnlPct)}%",
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        color = if (profit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
                                    )
                                    Text(
                                        text = "${if (profit) "+" else ""}${"%.4f".format(pos.pnlSol)} SOL",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = if (profit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                StatCell("ENTRY MC", "$${"%.0f".format(pos.entryMarketCapUsd)}", modifier = Modifier.weight(1f))
                                StatCell("NOW MC", "$${"%.0f".format(pos.currentMarketCapUsd)}", modifier = Modifier.weight(1f))
                                StatCell("REMAIN", "${"%.0f".format(pos.remainingPct)}%", TerminalPalette.CyanAccent, Modifier.weight(1f))
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = "SELL 25%",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = TerminalPalette.CyanAccent,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(TerminalPalette.CyanSoft)
                                            .clickable { onSellPosition(pos.id, 25.0) }
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                    Text(
                                        text = "SELL 50%",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = TerminalPalette.WarnAmber,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(TerminalPalette.WarnAmberSoft)
                                            .clickable { onSellPosition(pos.id, 50.0) }
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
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
                                            .clickable { onSellPosition(pos.id, 100.0) }
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                if (closedPositions.isEmpty() && executions.isEmpty()) {
                    item {
                        TerminalCard {
                            Text("No closed trades recorded yet.", color = TerminalPalette.TextSecondary, fontSize = 13.sp)
                        }
                    }
                } else {
                    items(closedPositions, key = { it.id }) { pos ->
                        val profit = pos.realizedPnlSol >= 0.0
                        TerminalCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = "${pos.symbol} • ${pos.closeReason ?: "CLOSED"}",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp,
                                        color = TerminalPalette.TextPrimary
                                    )
                                    Text(
                                        text = "Invested ${"%.3f".format(pos.originalInvestedSol)} SOL • Tap copy mint",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = TerminalPalette.TextMuted,
                                        modifier = Modifier.clickable {
                                            clipboard.setText(AnnotatedString(pos.contractAddress))
                                            onNotify("Copied ${pos.symbol} mint")
                                        }
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = "${if (profit) "+" else ""}${"%.4f".format(pos.realizedPnlSol)} SOL",
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (profit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
                                    )
                                    Text(
                                        text = "${if (profit) "+" else ""}${"%.1f".format(pos.pnlPct)}%",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = if (profit) TerminalPalette.ProfitGreen else TerminalPalette.DangerRed
                                    )
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                if (filteredLogs.isEmpty()) {
                    item {
                        TerminalCard {
                            Text("Terminal log buffer is empty for $logFilter.", color = TerminalPalette.TextSecondary, fontSize = 13.sp)
                        }
                    }
                } else {
                    items(filteredLogs, key = { it.id }) { log ->
                        val levelColor = when (log.level) {
                            "EXEC", "PASS" -> TerminalPalette.ProfitGreen
                            "WARN" -> TerminalPalette.WarnAmber
                            "ERROR" -> TerminalPalette.DangerRed
                            else -> TerminalPalette.CyanAccent
                        }
                        TerminalCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "[${log.agentName}] ${log.level}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = levelColor
                                )
                                Text(
                                    text = timeFmt.format(Date(log.timestampMillis)),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = TerminalPalette.TextMuted
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = log.message,
                                fontSize = 12.sp,
                                color = TerminalPalette.TextPrimary
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(14.dp)) }
    }
}
