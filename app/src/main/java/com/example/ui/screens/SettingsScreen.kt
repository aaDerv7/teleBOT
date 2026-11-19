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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.AgentConfig
import com.example.domain.model.TargetPool
import com.example.ui.components.TerminalCard
import com.example.ui.theme.AnalystTint
import com.example.ui.theme.BankTint
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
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

@Composable
fun SettingsScreen(
  config: AgentConfig,
  onSaveSettings: (AgentConfig) -> Unit,
  onResetPaperAccount: () -> Unit,
  onShowFeedback: (String) -> Unit,
  modifier: Modifier = Modifier
) {
  // Local form states synchronized when DataStore updates
  var scoutAuto by remember { mutableStateOf(config.scoutAutoEnabled) }
  var analystAuto by remember { mutableStateOf(config.analystAutoEnabled) }
  var riskAuto by remember { mutableStateOf(config.riskAutoEnabled) }
  var bankAuto by remember { mutableStateOf(config.bankAutoEnabled) }
  var sniperAuto by remember { mutableStateOf(config.sniperAutoEnabled) }
  var minLiq by remember { mutableStateOf(config.minLiquidityUsd.toInt().toString()) }
  var maxMc by remember { mutableStateOf(config.maxMarketCapUsd.toInt().toString()) }

  var maxTop10 by remember { mutableStateOf(config.maxTop10HoldersPct.toString()) }
  var maxDev by remember { mutableStateOf(config.maxDevHoldingPct.toString()) }
  var maxBundle by remember { mutableStateOf(config.maxInsiderBundlePct.toString()) }
  var maxSnipers by remember { mutableStateOf(config.maxSnipersCount.toString()) }
  var requireMintDisabled by remember { mutableStateOf(config.requireMintDisabled) }
  var requireFreezeDisabled by remember { mutableStateOf(config.requireFreezeDisabled) }

  var tradeSizeSol by remember { mutableStateOf(config.tradeSizeSol.toString()) }
  var autoSizing by remember { mutableStateOf(config.autoSizingEnabled) }
  var walletReserveSol by remember { mutableStateOf(config.walletReserveSol.toString()) }
  var maxTradeSizeSol by remember { mutableStateOf(config.maxTradeSizeSol.toString()) }
  var riskPerTradePct by remember { mutableStateOf(config.riskPerTradePct.toString()) }
  var liquidityUsageCapPct by remember { mutableStateOf(config.liquidityUsageCapPct.toString()) }
  var maxPositions by remember { mutableStateOf(config.maxConcurrentPositions.toString()) }
  var slippagePct by remember { mutableStateOf(config.slippagePct.toString()) }
  var priorityFeeSol by remember { mutableStateOf(config.priorityFeeSol.toString()) }
  var targetPool by remember { mutableStateOf(config.targetPool) }

  var takeProfitPct by remember { mutableStateOf(config.takeProfitPct.toString()) }
  var maxDrawdownPct by remember { mutableStateOf(config.maxDrawdownPct.toString()) }
  var emergencyExit by remember { mutableStateOf(config.emergencyExitEnabled) }
  var stopLossPct by remember { mutableStateOf(config.stopLossPct.toString()) }
  var trailingStopPct by remember { mutableStateOf(config.trailingStopPct.toString()) }

  var sellPct by remember { mutableStateOf(config.sellPercentagePerSignal.toString()) }
  var autoCompound by remember { mutableStateOf(config.autoCompoundEnabled) }
  var reinvestRate by remember { mutableStateOf(config.profitReinvestRatePct.toString()) }

  LaunchedEffect(config) {
    scoutAuto = config.scoutAutoEnabled
    analystAuto = config.analystAutoEnabled
    riskAuto = config.riskAutoEnabled
    bankAuto = config.bankAutoEnabled
    sniperAuto = config.sniperAutoEnabled
    minLiq = config.minLiquidityUsd.toInt().toString()
    maxMc = config.maxMarketCapUsd.toInt().toString()
    maxTop10 = config.maxTop10HoldersPct.toString()
    maxDev = config.maxDevHoldingPct.toString()
    maxBundle = config.maxInsiderBundlePct.toString()
    maxSnipers = config.maxSnipersCount.toString()
    requireMintDisabled = config.requireMintDisabled
    requireFreezeDisabled = config.requireFreezeDisabled
    tradeSizeSol = config.tradeSizeSol.toString()
    autoSizing = config.autoSizingEnabled
    walletReserveSol = config.walletReserveSol.toString()
    maxTradeSizeSol = config.maxTradeSizeSol.toString()
    riskPerTradePct = config.riskPerTradePct.toString()
    liquidityUsageCapPct = config.liquidityUsageCapPct.toString()
    maxPositions = config.maxConcurrentPositions.toString()
    slippagePct = config.slippagePct.toString()
    priorityFeeSol = config.priorityFeeSol.toString()
    targetPool = config.targetPool
    takeProfitPct = config.takeProfitPct.toString()
    maxDrawdownPct = config.maxDrawdownPct.toString()
    emergencyExit = config.emergencyExitEnabled
    stopLossPct = config.stopLossPct.toString()
    trailingStopPct = config.trailingStopPct.toString()
    sellPct = config.sellPercentagePerSignal.toString()
    autoCompound = config.autoCompoundEnabled
    reinvestRate = config.profitReinvestRatePct.toString()
  }

  val savedMsg = stringResource(R.string.settings_save_success)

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
      item {
        Text(
          text = stringResource(R.string.settings_title),
          style = MaterialTheme.typography.headlineMedium,
          color = TextPrimary
        )
      }

      // 1. Scout — discovery only; no market filters here.
      item {
        AgentConfigSection(title = "1. Scout • Discovery", accentColor = ScoutTint) {
          TerminalSwitchRow(label = "Auto Mode • Continuous Discovery", checked = scoutAuto, onCheckedChange = { scoutAuto = it })
          Text(if (scoutAuto) "Automatic PumpPortal migration-only monitoring is enabled." else "Automatic discovery is paused; existing records remain available.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("Source: PumpPortal WebSocket", color = TextPrimary, style = MaterialTheme.typography.bodyMedium)
          Text("Migration-only discovery • PumpSwap candidates", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("Connection status: managed by Scout runtime", color = ProfitGreen, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 2. Analyst
      item {
        AgentConfigSection(title = "2. Analyst • Contract Audit", accentColor = AnalystTint) {
          TerminalSwitchRow(label = "Auto Mode • Security & Market Audit", checked = analystAuto, onCheckedChange = { analystAuto = it })
          Text(if (analystAuto) "Automatic audit and eligibility decisions are enabled." else "Automatic audit-to-entry approval is disabled; candidates require manual review.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(label = "Minimum Liquidity ($)", value = minLiq, onValueChange = { minLiq = it }, enabled = !analystAuto, modifier = Modifier.weight(1f))
            TerminalNumberField(label = "Maximum Market Cap ($)", value = maxMc, onValueChange = { maxMc = it }, enabled = !analystAuto, modifier = Modifier.weight(1f))
          }
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Max Top 10 (%)",
              value = maxTop10,
              onValueChange = { maxTop10 = it },
              enabled = !analystAuto,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Dev (%)",
              value = maxDev,
              onValueChange = { maxDev = it },
              enabled = !analystAuto,
              modifier = Modifier.weight(1f)
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Max Bundle (%)",
              value = maxBundle,
              onValueChange = { maxBundle = it },
              enabled = !analystAuto,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Snipers",
              value = maxSnipers,
              onValueChange = { maxSnipers = it },
              enabled = !analystAuto,
              modifier = Modifier.weight(1f)
            )
          }
          TerminalSwitchRow(
            label = "Require Mint Authority Disabled",
            checked = requireMintDisabled,
            onCheckedChange = { requireMintDisabled = it },
            enabled = !analystAuto
          )
          TerminalSwitchRow(
            label = "Require Freeze Authority Disabled",
            checked = requireFreezeDisabled,
            onCheckedChange = { requireFreezeDisabled = it },
            enabled = !analystAuto
          )
        }
      }

      // 3. Sniper
      item {
        AgentConfigSection(title = "3. Sniper • Execution", accentColor = SniperTint) {
          TerminalSwitchRow(label = "AUTO BUY • Execute Analyst PASS", checked = sniperAuto, onCheckedChange = { sniperAuto = it })
          Text(if (sniperAuto) "Sniper may buy automatically after Analyst PASS. Every LIVE buy first verifies the wallet on-chain SOL balance." else "Auto-buy disabled; Analyst PASS waits for manual entry.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalSwitchRow(label = "AUTO SIZING • Risk-based", checked = autoSizing, onCheckedChange = { autoSizing = it })
          Text(if (autoSizing) "Entry = risk budget ÷ stop-loss distance, capped by liquidity, max order and spendable wallet balance." else "Fixed manual size; still blocked if it exceeds spendable wallet balance.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Trade Size (SOL)",
              value = tradeSizeSol,
              onValueChange = { tradeSizeSol = it },
              enabled = !autoSizing,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Auto Trade (SOL)",
              value = maxTradeSizeSol,
              onValueChange = { maxTradeSizeSol = it },
              modifier = Modifier.weight(1f)
            )
          }
          TerminalNumberField(label = "Wallet Reserve (SOL)", value = walletReserveSol, onValueChange = { walletReserveSol = it }, modifier = Modifier.fillMaxWidth())
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Risk / Trade (%)",
              value = riskPerTradePct,
              onValueChange = { riskPerTradePct = it },
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Liquidity Usage Cap (%)",
              value = liquidityUsageCapPct,
              onValueChange = { liquidityUsageCapPct = it },
              modifier = Modifier.weight(1f)
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Max Positions",
              value = maxPositions,
              onValueChange = { maxPositions = it },
              modifier = Modifier.weight(1f)
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Slippage (%)",
              value = slippagePct,
              onValueChange = { slippagePct = it },
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Priority Fee (SOL)",
              value = priorityFeeSol,
              onValueChange = { priorityFeeSol = it },
              modifier = Modifier.weight(1f)
            )
          }
          Text(
            text = "Target Pool",
            style = MaterialTheme.typography.labelMedium,
            color = TextSecondary
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            TargetPool.entries.forEach { pool ->
              val selected = pool == targetPool
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (selected) TerminalSurfaceElevated else TerminalBackground,
                border = BorderStroke(
                  1.dp,
                  if (selected) SniperTint.copy(alpha = 0.6f) else TerminalBorder
                ),
                modifier = Modifier
                  .weight(1f)
                  .clip(RoundedCornerShape(10.dp))
                  .clickable { targetPool = pool }
              ) {
                Box(
                  modifier = Modifier.padding(vertical = 10.dp),
                  contentAlignment = Alignment.Center
                ) {
                  Text(
                    text = pool.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) TextPrimary else TextMuted
                  )
                }
              }
            }
          }
          Text("PumpPortal Lightning API • connection managed in Wallet", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 4. Risk
      item {
        AgentConfigSection(title = "4. Risk • Position Guardian", accentColor = RiskTint) {
          TerminalSwitchRow(label = "Auto Mode • Position Protection", checked = riskAuto, onCheckedChange = { riskAuto = it })
          Text(if (riskAuto) "Automatic stop-loss, take-profit and trailing protection are enabled." else "Automatic risk-triggered exits are paused; monitor open positions manually.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TerminalNumberField(label = "Stop Loss (%)", value = stopLossPct, onValueChange = { stopLossPct = it }, enabled = !riskAuto, modifier = Modifier.weight(1f))
            TerminalNumberField(label = "Trailing Stop (%)", value = trailingStopPct, onValueChange = { trailingStopPct = it }, enabled = !riskAuto, modifier = Modifier.weight(1f))
          }
          TerminalNumberField(label = "Maximum Drawdown (%)", value = maxDrawdownPct, onValueChange = { maxDrawdownPct = it }, enabled = !riskAuto, modifier = Modifier.fillMaxWidth())
          TerminalSwitchRow(label = "Emergency Exit", checked = emergencyExit, onCheckedChange = { emergencyExit = it }, enabled = !riskAuto)
        }
      }

      // 5. Bank
      item {
        AgentConfigSection(title = "5. Bank • Treasury & Compounding", accentColor = BankTint) {
          TerminalSwitchRow(label = "Auto Mode • Exit & Treasury", checked = bankAuto, onCheckedChange = { bankAuto = it })
          Text(if (bankAuto) "Automatic treasury actions are enabled; ledger recording remains active in every mode." else "Automatic treasury actions are paused; ledger recording remains active.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(label = "Take Profit (%)", value = takeProfitPct, onValueChange = { takeProfitPct = it }, enabled = !bankAuto, modifier = Modifier.fillMaxWidth())
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Sell % / Signal",
              value = sellPct,
              onValueChange = { sellPct = it },
              enabled = !bankAuto,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Reinvest Rate (%)",
              value = reinvestRate,
              onValueChange = { reinvestRate = it },
              modifier = Modifier.weight(1f)
            )
          }
          TerminalSwitchRow(
            label = "Enable Auto-Compound",
            checked = autoCompound,
            onCheckedChange = { autoCompound = it }
          )
        }
      }

      // Actions
      item {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Button(
            onClick = {
              val next = config.copy(
                scoutAutoEnabled = scoutAuto,
                analystAutoEnabled = analystAuto,
                riskAutoEnabled = riskAuto,
                bankAutoEnabled = bankAuto,
                sniperAutoEnabled = sniperAuto,
                minLiquidityUsd = minLiq.toDoubleOrNull()?.coerceAtLeast(0.0) ?: config.minLiquidityUsd,
                maxMarketCapUsd = maxMc.toDoubleOrNull()?.coerceAtLeast(100.0) ?: config.maxMarketCapUsd,
                maxTop10HoldersPct = maxTop10.toDoubleOrNull()?.coerceIn(1.0, 100.0) ?: config.maxTop10HoldersPct,
                maxDevHoldingPct = maxDev.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: config.maxDevHoldingPct,
                maxInsiderBundlePct = maxBundle.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: config.maxInsiderBundlePct,
                maxSnipersCount = maxSnipers.toIntOrNull()?.coerceAtLeast(0) ?: config.maxSnipersCount,
                requireMintDisabled = requireMintDisabled,
                requireFreezeDisabled = requireFreezeDisabled,
                tradeSizeSol = tradeSizeSol.toDoubleOrNull()?.coerceAtLeast(0.01) ?: config.tradeSizeSol,
                autoSizingEnabled = autoSizing,
                walletReserveSol = walletReserveSol.toDoubleOrNull()?.coerceIn(0.0, 10.0) ?: config.walletReserveSol,
                maxTradeSizeSol = maxTradeSizeSol.toDoubleOrNull()?.coerceIn(0.01, 100.0) ?: config.maxTradeSizeSol,
                riskPerTradePct = riskPerTradePct.toDoubleOrNull()?.coerceIn(0.1, 10.0) ?: config.riskPerTradePct,
                liquidityUsageCapPct = liquidityUsageCapPct.toDoubleOrNull()?.coerceIn(0.1, 20.0) ?: config.liquidityUsageCapPct,
                maxConcurrentPositions = maxPositions.toIntOrNull()?.coerceIn(1, 20) ?: config.maxConcurrentPositions,
                slippagePct = slippagePct.toDoubleOrNull()?.coerceIn(0.5, 99.0) ?: config.slippagePct,
                priorityFeeSol = priorityFeeSol.toDoubleOrNull()?.coerceAtLeast(0.0) ?: config.priorityFeeSol,
                targetPool = targetPool,
                takeProfitPct = takeProfitPct.toDoubleOrNull()?.coerceAtLeast(1.0) ?: config.takeProfitPct,
                stopLossPct = stopLossPct.toDoubleOrNull()?.coerceIn(1.0, 99.0) ?: config.stopLossPct,
                trailingStopPct = trailingStopPct.toDoubleOrNull()?.coerceIn(1.0, 95.0) ?: config.trailingStopPct,
                maxDrawdownPct = maxDrawdownPct.toDoubleOrNull()?.coerceIn(1.0, 100.0) ?: config.maxDrawdownPct,
                emergencyExitEnabled = emergencyExit,
                sellPercentagePerSignal = sellPct.toDoubleOrNull()?.coerceIn(5.0, 100.0) ?: config.sellPercentagePerSignal,
                autoCompoundEnabled = autoCompound,
                profitReinvestRatePct = reinvestRate.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: config.profitReinvestRatePct
              )
              onSaveSettings(next)
              onShowFeedback(savedMsg)
            },
            modifier = Modifier
              .fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("save_settings_button"),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
              containerColor = ProfitGreen,
              contentColor = TerminalBackground
            )
          ) {
            Text(
              text = "Apply Agent Parameters",
              style = MaterialTheme.typography.labelLarge
            )
          }

          OutlinedButton(
            onClick = {
              onResetPaperAccount()
              onShowFeedback("Paper account reset to 14.85 SOL")
            },
            modifier = Modifier
              .fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("reset_paper_button"),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, LossRed.copy(alpha = 0.45f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = LossRed)
          ) {
            Text(
              text = stringResource(R.string.settings_reset_paper),
              style = MaterialTheme.typography.labelLarge
            )
          }
        }
      }

      item { Spacer(modifier = Modifier.height(8.dp)) }
    }
  }
}

@Composable
private fun AgentConfigSection(
  title: String,
  accentColor: Color,
  content: @Composable () -> Unit
) {
  TerminalCard {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = accentColor
      )
      content()
    }
  }
}

@Composable
private fun TerminalNumberField(
  label: String,
  value: String,
  onValueChange: (String) -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true
) {
  OutlinedTextField(
    value = value,
    onValueChange = { input ->
      if (input.isEmpty() || input.matches(Regex("""^\d*\.?\d*$"""))) {
        onValueChange(input)
      }
    },
    label = { Text(label, style = MaterialTheme.typography.labelMedium) },
    singleLine = true,
    enabled = enabled,
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
    colors = terminalTextFieldColors(),
    shape = RoundedCornerShape(10.dp),
    modifier = modifier
  )
}

@Composable
private fun TerminalTextField(
  label: String,
  value: String,
  onValueChange: (String) -> Unit,
  placeholder: String,
  modifier: Modifier = Modifier
) {
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(label, style = MaterialTheme.typography.labelMedium) },
    placeholder = { Text(placeholder, style = MaterialTheme.typography.bodySmall, color = TextMuted) },
    singleLine = true,
    textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
    colors = terminalTextFieldColors(),
    shape = RoundedCornerShape(10.dp),
    modifier = modifier.fillMaxWidth()
  )
}

@Composable
private fun TerminalSwitchRow(
  label: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  enabled: Boolean = true
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .clickable(enabled = enabled) { onCheckedChange(!checked) }
      .padding(vertical = 2.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = if (enabled) TextPrimary else TextMuted,
      modifier = Modifier.weight(1f)
    )
    Switch(
      checked = checked,
      onCheckedChange = if (enabled) onCheckedChange else null,
      enabled = enabled,
      colors = SwitchDefaults.colors(
        checkedThumbColor = TerminalBackground,
        checkedTrackColor = ProfitGreen,
        uncheckedThumbColor = TextSecondary,
        uncheckedTrackColor = TerminalSurfaceElevated,
        uncheckedBorderColor = TerminalBorder
      )
    )
  }
}

@Composable
fun terminalTextFieldColors() = OutlinedTextFieldDefaults.colors(
  focusedBorderColor = ProfitGreen,
  unfocusedBorderColor = TerminalBorder,
  focusedLabelColor = ProfitGreen,
  unfocusedLabelColor = TextSecondary,
  cursorColor = ProfitGreen,
  focusedContainerColor = TerminalBackground,
  unfocusedContainerColor = TerminalBackground,
  focusedTextColor = TextPrimary,
  unfocusedTextColor = TextPrimary
)
