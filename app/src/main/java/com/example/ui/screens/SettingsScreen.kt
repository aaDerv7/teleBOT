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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import com.example.R
import com.example.domain.model.AgentConfig
import com.example.domain.model.KellyMode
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
  jupiterApiKeySaved: Boolean,
  onSaveJupiterApiKey: (String) -> Unit,
  quickNodeEndpoint: String,
  quickNodeCredentialsSaved: Boolean,
  onSaveQuickNodeCredentials: (String, String) -> Unit,
  modifier: Modifier = Modifier
) {
  // Local form states synchronized when DataStore updates
  var fullAutoMode by remember { mutableStateOf(config.fullAutoModeEnabled) }
  var scoutAuto by remember { mutableStateOf(config.scoutAutoEnabled) }
  var analystAuto by remember { mutableStateOf(config.analystAutoEnabled) }
  var riskAuto by remember { mutableStateOf(config.riskAutoEnabled) }
  var bankAuto by remember { mutableStateOf(config.bankAutoEnabled) }
  var sniperAuto by remember { mutableStateOf(config.sniperAutoEnabled) }
  var minLiq by remember { mutableStateOf(config.minLiquidityUsd.toInt().toString()) }
  var maxMc by remember { mutableStateOf(config.maxMarketCapUsd.toInt().toString()) }

  var maxTop10 by remember { mutableStateOf(formatNumberInput(config.maxTop10HoldersPct)) }
  var maxDev by remember { mutableStateOf(formatNumberInput(config.maxDevHoldingPct)) }
  var maxBundle by remember { mutableStateOf(formatNumberInput(config.maxInsiderBundlePct)) }
  var maxSnipers by remember { mutableStateOf(config.maxSnipersCount.toString()) }
  var requireMintDisabled by remember { mutableStateOf(config.requireMintDisabled) }
  var requireFreezeDisabled by remember { mutableStateOf(config.requireFreezeDisabled) }

  var tradeSizeSol by remember { mutableStateOf(formatNumberInput(config.tradeSizeSol)) }
  var autoSizing by remember { mutableStateOf(config.autoSizingEnabled) }
  var walletReserveSol by remember { mutableStateOf(formatNumberInput(config.walletReserveSol)) }
  var maxTradeSizeSol by remember { mutableStateOf(formatNumberInput(config.maxTradeSizeSol)) }
  var riskPerTradePct by remember { mutableStateOf(formatNumberInput(config.riskPerTradePct)) }
  var kellyMode by remember { mutableStateOf(config.kellyMode) }
  var maxPositions by remember { mutableStateOf(config.maxConcurrentPositions.toString()) }
  var autoMaxPositions by remember { mutableStateOf(config.autoMaxPositionsEnabled) }
  var maxPriceImpact by remember { mutableStateOf(formatNumberInput(config.maxPriceImpactPct)) }
  var maxEntriesPerMint by remember { mutableStateOf(config.maxEntriesPerMint.toString()) }
  var maxExposurePerMintSol by remember { mutableStateOf(formatNumberInput(config.maxExposurePerMintSol)) }
  var slippagePct by remember { mutableStateOf(formatNumberInput(config.slippagePct)) }
  var priorityFeeSol by remember { mutableStateOf(formatNumberInput(config.priorityFeeSol)) }
  var targetPool by remember { mutableStateOf(config.targetPool) }

  var takeProfitPct by remember { mutableStateOf(formatNumberInput(config.takeProfitPct)) }
  var maxDrawdownPct by remember { mutableStateOf(formatNumberInput(config.maxDrawdownPct)) }
  var emergencyExit by remember { mutableStateOf(config.emergencyExitEnabled) }
  var stopLossPct by remember { mutableStateOf(formatNumberInput(config.stopLossPct)) }
  var trailingStopPct by remember { mutableStateOf(formatNumberInput(config.trailingStopPct)) }

  var autoHarvest by remember { mutableStateOf(config.autoHarvestEnabled) }
  var sellPct by remember { mutableStateOf(formatNumberInput(config.sellPercentagePerSignal)) }
  var autoCompound by remember { mutableStateOf(config.autoCompoundEnabled) }
  var reinvestRate by remember { mutableStateOf(formatNumberInput(config.profitReinvestRatePct)) }
  var jupiterApiKeyInput by remember { mutableStateOf("") }
  var quickNodeEndpointInput by remember { mutableStateOf(quickNodeEndpoint) }
  var quickNodeTokenInput by remember { mutableStateOf("") }

  LaunchedEffect(config) {
    fullAutoMode = config.fullAutoModeEnabled
    scoutAuto = config.scoutAutoEnabled
    analystAuto = config.analystAutoEnabled
    riskAuto = config.riskAutoEnabled
    bankAuto = config.bankAutoEnabled
    sniperAuto = config.sniperAutoEnabled
    minLiq = config.minLiquidityUsd.toInt().toString()
    maxMc = config.maxMarketCapUsd.toInt().toString()
    maxTop10 = formatNumberInput(config.maxTop10HoldersPct)
    maxDev = formatNumberInput(config.maxDevHoldingPct)
    maxBundle = formatNumberInput(config.maxInsiderBundlePct)
    maxSnipers = config.maxSnipersCount.toString()
    requireMintDisabled = config.requireMintDisabled
    requireFreezeDisabled = config.requireFreezeDisabled
    tradeSizeSol = formatNumberInput(config.tradeSizeSol)
    autoSizing = config.autoSizingEnabled
    walletReserveSol = formatNumberInput(config.walletReserveSol)
    maxTradeSizeSol = formatNumberInput(config.maxTradeSizeSol)
    riskPerTradePct = formatNumberInput(config.riskPerTradePct)
    kellyMode = config.kellyMode
    maxPositions = config.maxConcurrentPositions.toString()
    autoMaxPositions = config.autoMaxPositionsEnabled
    maxPriceImpact = formatNumberInput(config.maxPriceImpactPct)
    maxEntriesPerMint = config.maxEntriesPerMint.toString()
    maxExposurePerMintSol = formatNumberInput(config.maxExposurePerMintSol)
    slippagePct = formatNumberInput(config.slippagePct)
    priorityFeeSol = formatNumberInput(config.priorityFeeSol)
    targetPool = config.targetPool
    takeProfitPct = formatNumberInput(config.takeProfitPct)
    maxDrawdownPct = formatNumberInput(config.maxDrawdownPct)
    emergencyExit = config.emergencyExitEnabled
    stopLossPct = formatNumberInput(config.stopLossPct)
    trailingStopPct = formatNumberInput(config.trailingStopPct)
    autoHarvest = config.autoHarvestEnabled
    sellPct = formatNumberInput(config.sellPercentagePerSignal)
    autoCompound = config.autoCompoundEnabled
    reinvestRate = formatNumberInput(config.profitReinvestRatePct)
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

      item {
        AgentConfigSection(title = "TRADING MODE", accentColor = SniperTint) {
          TerminalSwitchRow(label = if (fullAutoMode) "FULL AUTO • All agents managed" else "MANUAL • Individual controls", checked = fullAutoMode, onCheckedChange = { fullAutoMode = it })
          Text(if (fullAutoMode) "All five agents, auto sizing, balance-aware positions and auto-compound are enabled. Automation-managed parameters are locked; safety limits and wallet reserve remain editable." else "Manual mode restores individual agent switches and editable sizing/execution parameters. Risk protections and hard limits remain active.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 1. Scout — discovery only; no market filters here.
      item {
        AgentConfigSection(title = "1. Scout • Discovery", accentColor = ScoutTint) {
          TerminalSwitchRow(label = "Auto Mode • Continuous Discovery", checked = fullAutoMode || scoutAuto, onCheckedChange = { scoutAuto = it })
          Text("Scout Auto controls discovery behavior; already emitted signals are never blocked from downstream agents.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("Source: PumpPortal WebSocket", color = TextPrimary, style = MaterialTheme.typography.bodyMedium)
          Text("Migration-only discovery • PumpSwap candidates", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("Connection status: managed by Scout runtime", color = ProfitGreen, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 2. Analyst
      item {
        AgentConfigSection(title = "2. Analyst • Contract Audit", accentColor = AnalystTint) {
          TerminalSwitchRow(label = "Auto Mode • Security & Market Audit", checked = fullAutoMode || analystAuto, onCheckedChange = { analystAuto = it })
          Text("Analyst Auto controls its own audit automation; completed PASS results are forwarded to Sniper regardless of this switch.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(label = "Maximum Market Cap ($)", value = maxMc, onValueChange = { maxMc = it }, enabled = !fullAutoMode && !analystAuto, modifier = Modifier.fillMaxWidth())
          Text("Liquidity is no longer filtered by a fixed dollar threshold. Sniper calculates the order size first, then checks estimated entry and exit impact against the reported pool liquidity.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Max Top 10 (%)",
              value = maxTop10,
              onValueChange = { maxTop10 = it },
              enabled = !fullAutoMode && !analystAuto,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Dev (%)",
              value = maxDev,
              onValueChange = { maxDev = it },
              enabled = !fullAutoMode && !analystAuto,
              modifier = Modifier.weight(1f)
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Max Bundle (%)",
              value = maxBundle,
              onValueChange = { maxBundle = it },
              enabled = !fullAutoMode && !analystAuto,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Snipers",
              value = maxSnipers,
              onValueChange = { maxSnipers = it },
              enabled = !fullAutoMode && !analystAuto,
              modifier = Modifier.weight(1f)
            )
          }
          TerminalSwitchRow(
            label = "Require Mint Authority Disabled",
            checked = requireMintDisabled,
            onCheckedChange = { requireMintDisabled = it }
          )
          TerminalSwitchRow(
            label = "Require Freeze Authority Disabled",
            checked = requireFreezeDisabled,
            onCheckedChange = { requireFreezeDisabled = it }
          )
        }
      }

      // 3. Sniper
      item {
        AgentConfigSection(title = "3. Sniper • Execution", accentColor = SniperTint) {
          TerminalSwitchRow(label = "AUTO BUY • Execute Analyst PASS", checked = fullAutoMode || sniperAuto, onCheckedChange = { sniperAuto = it })
          Text("Sniper Auto is an execution preference; Analyst PASS routing remains active in both PAPER and LIVE modes.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalSwitchRow(label = "AUTO SIZING • Risk-based", checked = fullAutoMode || autoSizing, onCheckedChange = { autoSizing = it })
          Text(if (autoSizing) "Entry = risk budget ÷ stop-loss distance, capped by liquidity, price impact and spendable wallet balance. Auto Buy selects MICRO (<$20), SMALL ($20–100) or GROWTH ($100+) from wallet balance and adapts the priority-fee ceiling." else "Fixed manual size; still blocked if it exceeds spendable wallet balance.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("KELLY MODE • Fraction of calculated Full Kelly", color = TextSecondary, style = MaterialTheme.typography.labelMedium)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            KellyMode.values().forEach { mode ->
              if (kellyMode == mode) {
                Button(onClick = { kellyMode = mode }, enabled = !fullAutoMode, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) { Text(mode.label) }
              } else {
                OutlinedButton(onClick = { kellyMode = mode }, enabled = !fullAutoMode, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) { Text(mode.label) }
              }
            }
          }
          Text("Quarter = 25%, Half = 50%, Full = 100%. Risk / Trade, wallet balance, max trade size and exposure limits still cap every entry. Kelly only applies when AUTO SIZING is enabled.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("Auto-sized entries can start at 0.001 SOL. MICRO fee ceiling: 0.00005 SOL/side; SMALL: 0.0001 SOL/side; GROWTH: 0.0005 SOL/side. Estimates include PumpPortal Lightning's 1% service fee plus network/priority fees. Fee and reserve checks remain active.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Trade Size (SOL)",
              value = tradeSizeSol,
              onValueChange = { tradeSizeSol = it },
              enabled = !fullAutoMode && !autoSizing,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Auto Trade (SOL)",
              value = maxTradeSizeSol,
              onValueChange = { maxTradeSizeSol = it },
              enabled = !fullAutoMode && !autoSizing,
              modifier = Modifier.weight(1f)
            )
          }
          TerminalNumberField(label = "Wallet Reserve (SOL)", value = walletReserveSol, onValueChange = { walletReserveSol = it }, modifier = Modifier.fillMaxWidth())
          Text("Reserve is a fixed SOL amount, not a percentage. For a 20% reserve target, enter 20% of the wallet balance converted to SOL; the engine will keep this amount unavailable for entries.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(
            label = "Risk / Trade (%)",
            value = riskPerTradePct,
            onValueChange = { riskPerTradePct = it },
            modifier = Modifier.fillMaxWidth()
          )
          TerminalSwitchRow(label = "AUTO MAX POSITIONS • Balance-aware", checked = fullAutoMode || autoMaxPositions, onCheckedChange = { autoMaxPositions = it })
          Text(if (autoMaxPositions) "Active position capacity is recalculated from available balance, wallet reserve and estimated round-trip fees. Max Positions below is the hard ceiling." else "Uses the fixed global position limit below.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Max Positions Ceiling",
              value = maxPositions,
              onValueChange = { maxPositions = it },
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Max Entries / Coin",
              value = maxEntriesPerMint,
              onValueChange = { maxEntriesPerMint = it },
              modifier = Modifier.weight(1f)
            )
          }
          Text("Max Entries / Coin limits the full sequential profit-entry chain. A Stop Loss permanently halts further entries for that mint.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(label = "Max Estimated Price Impact (%)", value = maxPriceImpact, onValueChange = { maxPriceImpact = it }, modifier = Modifier.fillMaxWidth())
          Text("Dynamic sizing derives the maximum usable pool liquidity from this Max Price Impact setting. Sniper searches for the largest entry whose estimated buy and exit impact stay within the limit. This uses a pool-depth estimate, not a live execution quote.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(
            label = "Maximum Exposure Ceiling / Coin (SOL)",
            value = maxExposurePerMintSol,
            onValueChange = { maxExposurePerMintSol = it },
            modifier = Modifier.fillMaxWidth()
          )
          Text("This is the hard ceiling, not a fixed target. Effective exposure is dynamically capped by pool depth and Max Price Impact; Sniper subtracts existing exposure and blocks entries below 0.001 SOL. RISK continues tracking combined exposure and PnL.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Slippage (%)",
              value = slippagePct,
              onValueChange = { slippagePct = it },
              enabled = !fullAutoMode && !sniperAuto,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Priority Fee (SOL)",
              value = priorityFeeSol,
              onValueChange = { priorityFeeSol = it },
              enabled = !fullAutoMode && !sniperAuto,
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
          TerminalSwitchRow(label = "Auto Mode • Position Protection", checked = fullAutoMode || riskAuto, onCheckedChange = { riskAuto = it })
          Text("Risk Auto controls its own protection mode; position and exit events continue through the pipeline regardless of this switch.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TerminalNumberField(label = "Stop Loss (%)", value = stopLossPct, onValueChange = { stopLossPct = it }, enabled = !fullAutoMode && !riskAuto, modifier = Modifier.weight(1f))
            TerminalNumberField(label = "Trailing Stop (%)", value = trailingStopPct, onValueChange = { trailingStopPct = it }, enabled = !fullAutoMode && !riskAuto, modifier = Modifier.weight(1f))
          }
          TerminalNumberField(label = "Maximum Drawdown Hard Ceiling (%)", value = maxDrawdownPct, onValueChange = { maxDrawdownPct = it }, enabled = true, modifier = Modifier.fillMaxWidth())
          Text("QUANT dynamically selects a tighter or wider peak drawdown trigger using momentum, volatility, liquidity deterioration and confirmed harvested %. This setting is the absolute ceiling; it is never exceeded. Set 50% to allow a runner more room.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalSwitchRow(label = "Emergency Exit", checked = emergencyExit, onCheckedChange = { emergencyExit = it }, enabled = !fullAutoMode && !riskAuto)
        }
      }

      // 5. Bank
      item {
        AgentConfigSection(title = "5. Bank • Treasury & Compounding", accentColor = BankTint) {
          TerminalSwitchRow(label = "Auto Mode • Exit & Treasury", checked = fullAutoMode || bankAuto, onCheckedChange = { bankAuto = it })
          Text("Bank Auto controls treasury automation; every completed exit is still recorded and handed to Bank regardless of this switch.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalSwitchRow(label = "Auto Harvest • QUANT Dynamic Cumulative Sell", checked = autoHarvest, onCheckedChange = { autoHarvest = it })
          Text(if (autoHarvest) "QUANT controls cumulative sell targets against the original token amount. Manual Take Profit and Sell % / Signal are locked; RISK protections remain active." else "Manual harvest mode: configured Take Profit and Sell % / Signal control the one-shot take-profit exit. Stop Loss, trailing stop and emergency protections remain active.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(label = "Take Profit (%)", value = takeProfitPct, onValueChange = { takeProfitPct = it }, enabled = !fullAutoMode && !autoHarvest, modifier = Modifier.fillMaxWidth())
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Sell % / Signal",
              value = sellPct,
              onValueChange = { sellPct = it },
              enabled = !fullAutoMode && !autoHarvest,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Reinvest Rate (%)",
              value = reinvestRate,
              onValueChange = { reinvestRate = it },
              enabled = !fullAutoMode && !autoCompound,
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
                fullAutoModeEnabled = fullAutoMode,
                scoutAutoEnabled = fullAutoMode || scoutAuto,
                analystAutoEnabled = fullAutoMode || analystAuto,
                riskAutoEnabled = fullAutoMode || riskAuto,
                bankAutoEnabled = fullAutoMode || bankAuto,
                sniperAutoEnabled = fullAutoMode || sniperAuto,
                maxMarketCapUsd = maxMc.toDoubleOrNull()?.coerceAtLeast(100.0) ?: config.maxMarketCapUsd,
                maxTop10HoldersPct = maxTop10.toDoubleOrNull()?.coerceIn(1.0, 100.0) ?: config.maxTop10HoldersPct,
                maxDevHoldingPct = maxDev.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: config.maxDevHoldingPct,
                maxInsiderBundlePct = maxBundle.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: config.maxInsiderBundlePct,
                maxSnipersCount = maxSnipers.toIntOrNull()?.coerceAtLeast(0) ?: config.maxSnipersCount,
                requireMintDisabled = requireMintDisabled,
                requireFreezeDisabled = requireFreezeDisabled,
                tradeSizeSol = tradeSizeSol.toDoubleOrNull()?.coerceAtLeast(0.01) ?: config.tradeSizeSol,
                autoSizingEnabled = fullAutoMode || autoSizing,
                walletReserveSol = walletReserveSol.toDoubleOrNull()?.coerceIn(0.0, 10.0) ?: config.walletReserveSol,
                maxTradeSizeSol = maxTradeSizeSol.toDoubleOrNull()?.coerceIn(0.01, 100.0) ?: config.maxTradeSizeSol,
                riskPerTradePct = riskPerTradePct.toDoubleOrNull()?.coerceIn(0.1, 10.0) ?: config.riskPerTradePct,
                kellyMode = kellyMode,
                maxConcurrentPositions = maxPositions.toIntOrNull()?.coerceIn(1, 20) ?: config.maxConcurrentPositions,
                autoMaxPositionsEnabled = fullAutoMode || autoMaxPositions,
                maxPriceImpactPct = maxPriceImpact.toDoubleOrNull()?.coerceIn(0.5, 20.0) ?: config.maxPriceImpactPct,
                maxEntriesPerMint = maxEntriesPerMint.toIntOrNull()?.coerceIn(1, 20) ?: config.maxEntriesPerMint,
                maxExposurePerMintSol = maxExposurePerMintSol.toDoubleOrNull()?.coerceIn(0.01, 100.0) ?: config.maxExposurePerMintSol,
                slippagePct = slippagePct.toDoubleOrNull()?.coerceIn(0.5, 99.0) ?: config.slippagePct,
                priorityFeeSol = priorityFeeSol.toDoubleOrNull()?.coerceAtLeast(0.0) ?: config.priorityFeeSol,
                targetPool = targetPool,
                takeProfitPct = takeProfitPct.toDoubleOrNull()?.coerceAtLeast(1.0) ?: config.takeProfitPct,
                stopLossPct = stopLossPct.toDoubleOrNull()?.coerceIn(1.0, 99.0) ?: config.stopLossPct,
                trailingStopPct = trailingStopPct.toDoubleOrNull()?.coerceIn(1.0, 95.0) ?: config.trailingStopPct,
                maxDrawdownPct = maxDrawdownPct.toDoubleOrNull()?.coerceIn(1.0, 100.0) ?: config.maxDrawdownPct,
                emergencyExitEnabled = emergencyExit,
                autoHarvestEnabled = autoHarvest,
                sellPercentagePerSignal = sellPct.toDoubleOrNull()?.coerceIn(5.0, 100.0) ?: config.sellPercentagePerSignal,
                autoCompoundEnabled = fullAutoMode || autoCompound,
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
              onShowFeedback("Paper account reset to $10.00 USD")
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

      item {
        AgentConfigSection(title = "QUICKNODE RPC • ANALYST", accentColor = AnalystTint) {
          Text(
            text = if (quickNodeCredentialsSaved) "QuickNode endpoint and token saved securely on this device" else "QuickNode credentials required • Analyst entries remain blocked until configured",
            color = if (quickNodeCredentialsSaved) ProfitGreen else TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
          OutlinedTextField(
            value = quickNodeEndpointInput,
            onValueChange = { quickNodeEndpointInput = it },
            label = { Text("QuickNode Solana Mainnet HTTPS Endpoint") },
            placeholder = { Text("https://your-endpoint.solana-mainnet.quiknode.pro") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
            colors = terminalTextFieldColors(),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
          )
          OutlinedTextField(
            value = quickNodeTokenInput,
            onValueChange = { quickNodeTokenInput = it },
            label = { Text("QuickNode x-token") },
            placeholder = { Text("Paste QuickNode token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
            colors = terminalTextFieldColors(),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
          )
          Button(
            onClick = {
              val endpoint = quickNodeEndpointInput.trim()
              val token = quickNodeTokenInput.trim()
              if (endpoint.startsWith("https://") && token.isNotBlank()) {
                onSaveQuickNodeCredentials(endpoint, token)
                quickNodeTokenInput = ""
                onShowFeedback("QuickNode credentials saved securely")
              } else {
                onShowFeedback("Enter a valid HTTPS endpoint and token")
              }
            },
            enabled = quickNodeEndpointInput.startsWith("https://") && quickNodeTokenInput.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
          ) { Text("Save QuickNode Credentials") }
          Text(
            text = "Used only by ANALYST over HTTPS JSON-RPC. Token is encrypted with Android Keystore and sent in the x-token header. Jupiter remains reserved for RISK.",
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
        }
      }

      item {
        AgentConfigSection(title = "JUPITER API • RISK ONLY", accentColor = AnalystTint) {
          Text(
            text = if (jupiterApiKeySaved) "API key saved securely on this device • Free tier target: 1 request/second" else "No Jupiter API key saved • RISK uses keyless access",
            color = if (jupiterApiKeySaved) ProfitGreen else TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
          OutlinedTextField(
            value = jupiterApiKeyInput,
            onValueChange = { jupiterApiKeyInput = it },
            label = { Text("Jupiter Server API Key") },
            placeholder = { Text(if (jupiterApiKeySaved) "Enter a new key to replace saved key" else "Paste Jupiter API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
            colors = terminalTextFieldColors(),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
          )
          Button(
            onClick = {
              val key = jupiterApiKeyInput.trim()
              if (key.isNotBlank()) {
                onSaveJupiterApiKey(key)
                jupiterApiKeyInput = ""
                onShowFeedback("Jupiter API key saved securely")
              }
            },
            enabled = jupiterApiKeyInput.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
          ) { Text("Save Jupiter API Key") }
          Text(
            text = "The key is encrypted with Android Keystore and used only by RISK in the x-api-key request header. Do not share it or commit it to GitHub.",
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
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
  initiallyExpanded: Boolean = false,
  content: @Composable () -> Unit
) {
  var expanded by remember(title) { mutableStateOf(initiallyExpanded) }
  TerminalCard {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(10.dp))
          .clickable { expanded = !expanded }
          .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium,
          color = accentColor,
          modifier = Modifier.weight(1f)
        )
        Text(
          text = if (expanded) "▲" else "▼",
          style = MaterialTheme.typography.labelMedium,
          color = TextSecondary
        )
      }
      if (expanded) content()
    }
  }
}

private fun formatNumberInput(value: Double): String =
  BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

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
