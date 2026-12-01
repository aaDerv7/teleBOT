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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.AgentConfig
import com.aistudio.solbot.model.KellyMode
import com.aistudio.solbot.model.TargetPool
import com.aistudio.solbot.ui.components.TerminalCard
import com.aistudio.solbot.ui.theme.TerminalPalette
import com.aistudio.solbot.viewmodel.SettingsCredentialsSnapshot

@Composable
fun SettingsScreen(
    config: AgentConfig,
    credentials: SettingsCredentialsSnapshot,
    onUpdateConfig: ((AgentConfig) -> AgentConfig) -> Unit,
    onSaveCredentials: (jupiterKey: String) -> Unit
) {
    var jupKey by remember(credentials.jupiterApiKey) { mutableStateOf(credentials.jupiterApiKey) }

    var minLiq by remember(config.minLiquidityUsd) { mutableStateOf(config.minLiquidityUsd.toInt().toString()) }
    var maxMcap by remember(config.maxMarketCapUsd) { mutableStateOf(config.maxMarketCapUsd.toInt().toString()) }
    var maxTop10 by remember(config.maxTop10HoldersPct) { mutableStateOf(config.maxTop10HoldersPct.toString()) }
    var tradeSol by remember(config.tradeSizeSol) { mutableStateOf(config.tradeSizeSol.toString()) }
    var slippage by remember(config.slippagePct) { mutableStateOf(config.slippagePct.toString()) }
    var priorityFee by remember(config.priorityFeeSol) { mutableStateOf(config.priorityFeeSol.toString()) }
    var tpPct by remember(config.takeProfitPct) { mutableStateOf(config.takeProfitPct.toString()) }
    var slPct by remember(config.stopLossPct) { mutableStateOf(config.stopLossPct.toString()) }
    var trailingPct by remember(config.trailingStopPct) { mutableStateOf(config.trailingStopPct.toString()) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background)
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "ANALYST & TRADING SETTINGS",
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = TerminalPalette.TextPrimary
            )
        }

        item {
            TerminalCard {
                Text(
                    text = "GMGN ANALYST • ON-DEMAND",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.CyanAccent
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "SCOUT triggers a temporary WebView snapshot per migrated mint. Info, security, holders, traders and 1m OHLCV are fetched in parallel. Hard timeout: 10 seconds; incomplete snapshots are blocked from entry.",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = TerminalPalette.TextSecondary
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "JUPITER API • RISK ONLY",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.LavenderAccent
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (credentials.jupiterApiKey.isNotBlank()) "Jupiter API key saved • used only for open-position monitoring" else "No Jupiter API key saved • RISK market updates are paused until a key is saved",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = TerminalPalette.TextSecondary
                )
                OutlinedTextField(
                    value = jupKey,
                    onValueChange = { jupKey = it },
                    label = { Text("Jupiter Server API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = { onSaveCredentials(jupKey) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TerminalPalette.ProfitGreen,
                        contentColor = TerminalPalette.Background
                    )
                ) {
                    Text("SAVE JUPITER KEY", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            }
        }

        item {
            TerminalCard {
                Text(
                    text = "DISCOVERY & SECURITY FILTERS",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.LavenderAccent
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minLiq,
                        onValueChange = {
                            minLiq = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(minLiquidityUsd = v) } }
                        },
                        label = { Text("Min Liq ($)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = maxMcap,
                        onValueChange = {
                            maxMcap = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(maxMarketCapUsd = v) } }
                        },
                        label = { Text("Max MC ($)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = maxTop10,
                    onValueChange = {
                        maxTop10 = it
                        it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(maxTop10HoldersPct = v) } }
                    },
                    label = { Text("Max Top 10 Holders (%)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                ToggleSettingRow("Require Mint Authority Disabled", config.requireMintDisabled) { v ->
                    onUpdateConfig { it.copy(requireMintDisabled = v) }
                }
                ToggleSettingRow("Require Freeze Authority Disabled", config.requireFreezeDisabled) { v ->
                    onUpdateConfig { it.copy(requireFreezeDisabled = v) }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Target Pool",
                    fontSize = 12.sp,
                    color = TerminalPalette.TextSecondary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TargetPool.entries.forEach { pool ->
                        val selected = config.targetPool == pool
                        Text(
                            text = pool.label,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) TerminalPalette.ProfitGreen else TerminalPalette.TextMuted,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) TerminalPalette.ProfitGreenSoft else TerminalPalette.SurfaceElevated)
                                .clickable { onUpdateConfig { it.copy(targetPool = pool) } }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        item {
            TerminalCard {
                Text(
                    text = "EXECUTION, KELLY & RISK MANAGEMENT",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.ProfitGreen
                )
                Spacer(modifier = Modifier.height(8.dp))
                ToggleSettingRow("Auto Kelly & Risk Sizing", config.autoSizingEnabled) { v ->
                    onUpdateConfig { it.copy(autoSizingEnabled = v) }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    KellyMode.entries.forEach { km ->
                        val selected = config.kellyMode == km
                        Text(
                            text = km.label,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) TerminalPalette.CyanAccent else TerminalPalette.TextMuted,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) TerminalPalette.CyanSoft else TerminalPalette.SurfaceElevated)
                                .clickable { onUpdateConfig { it.copy(kellyMode = km) } }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = tradeSol,
                        onValueChange = {
                            tradeSol = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(tradeSizeSol = v) } }
                        },
                        label = { Text("Base SOL") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = slippage,
                        onValueChange = {
                            slippage = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(slippagePct = v) } }
                        },
                        label = { Text("Slippage %") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = priorityFee,
                        onValueChange = {
                            priorityFee = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(priorityFeeSol = v) } }
                        },
                        label = { Text("Fee SOL") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = tpPct,
                        onValueChange = {
                            tpPct = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(takeProfitPct = v) } }
                        },
                        label = { Text("TP %") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = slPct,
                        onValueChange = {
                            slPct = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(stopLossPct = v) } }
                        },
                        label = { Text("SL %") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = trailingPct,
                        onValueChange = {
                            trailingPct = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig { c -> c.copy(trailingStopPct = v) } }
                        },
                        label = { Text("Trail %") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                ToggleSettingRow("Dynamic Net Harvest", config.autoHarvestEnabled) { v ->
                    onUpdateConfig { it.copy(autoHarvestEnabled = v) }
                }
                ToggleSettingRow("Emergency Liquidity Collapse Exit", config.emergencyExitEnabled) { v ->
                    onUpdateConfig { it.copy(emergencyExitEnabled = v) }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(14.dp)) }
    }
}

@Composable
private fun ToggleSettingRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = TerminalPalette.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
