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
import androidx.compose.foundation.layout.heightIn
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
import com.example.domain.model.HarvestProfile
import com.example.domain.model.ScoutDiscoveryMode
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
import com.example.ui.theme.TerminalSurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber

@Composable
fun SettingsScreen(
  config: AgentConfig,
  onSaveSettings: (AgentConfig) -> Unit,
  onResetPaperAccount: () -> Unit,
  onShowFeedback: (String) -> Unit,
  jupiterApiKeySaved: Boolean,
  onSaveJupiterApiKey: (String) -> Unit,
  rugCheckApiKeySaved: Boolean = false,
  onSaveRugCheckApiKey: (String) -> Unit = {},
  modifier: Modifier = Modifier
) {
  // Local form states synchronized when DataStore updates
  var fullAutoMode by remember { mutableStateOf(config.fullAutoModeEnabled) }
  var scoutAuto by remember { mutableStateOf(config.scoutAutoEnabled) }
  var scoutDiscoveryMode by remember { mutableStateOf(config.scoutDiscoveryMode) }
  var analystAuto by remember { mutableStateOf(config.analystAutoEnabled) }
  var bankAuto by remember { mutableStateOf(config.bankAutoEnabled) }
  var sniperAuto by remember { mutableStateOf(config.sniperAutoEnabled) }
  var maxMc by remember { mutableStateOf(config.maxMarketCapUsd.toInt().toString()) }

  var maxTop10 by remember { mutableStateOf(formatNumberInput(config.maxTop10HoldersPct)) }
  var maxDev by remember { mutableStateOf(formatNumberInput(config.maxDevHoldingPct)) }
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
  var allowedPools by remember { mutableStateOf(config.effectiveAllowedPools()) }

  var takeProfitPct by remember { mutableStateOf(formatNumberInput(config.takeProfitPct)) }
  var maxDrawdownPct by remember { mutableStateOf(formatNumberInput(config.maxDrawdownPct)) }
  var emergencyExit by remember { mutableStateOf(config.emergencyExitEnabled) }
  var stopLossPct by remember { mutableStateOf(formatNumberInput(config.stopLossPct)) }
  var trailingStopPct by remember { mutableStateOf(formatNumberInput(config.trailingStopPct)) }

  var autoHarvest by remember { mutableStateOf(config.autoHarvestEnabled) }
  var harvestProfile by remember { mutableStateOf(config.harvestProfile) }
  var sellPct by remember { mutableStateOf(formatNumberInput(config.sellPercentagePerSignal)) }
  var autoCompound by remember { mutableStateOf(config.autoCompoundEnabled) }
  var automaticCapitalRotation by remember { mutableStateOf(config.automaticCapitalRotationEnabled) }
  var reinvestRate by remember { mutableStateOf(formatNumberInput(config.profitReinvestRatePct)) }
  var jupiterApiKeyInput by remember { mutableStateOf("") }
  var rugCheckApiKeyInput by remember { mutableStateOf("") }
  var lastSyncedConfig by remember { mutableStateOf(config) }

  LaunchedEffect(config) {
    val prev = lastSyncedConfig
    if (config.fullAutoModeEnabled != prev.fullAutoModeEnabled && fullAutoMode == prev.fullAutoModeEnabled) {
      fullAutoMode = config.fullAutoModeEnabled
    }
    if (config.scoutAutoEnabled != prev.scoutAutoEnabled && scoutAuto == prev.scoutAutoEnabled) {
      scoutAuto = config.scoutAutoEnabled
    }
    if (config.scoutDiscoveryMode != prev.scoutDiscoveryMode && scoutDiscoveryMode == prev.scoutDiscoveryMode) {
      scoutDiscoveryMode = config.scoutDiscoveryMode
    }
    if (config.analystAutoEnabled != prev.analystAutoEnabled && analystAuto == prev.analystAutoEnabled) {
      analystAuto = config.analystAutoEnabled
    }
    if (config.bankAutoEnabled != prev.bankAutoEnabled && bankAuto == prev.bankAutoEnabled) {
      bankAuto = config.bankAutoEnabled
    }
    if (config.sniperAutoEnabled != prev.sniperAutoEnabled && sniperAuto == prev.sniperAutoEnabled) {
      sniperAuto = config.sniperAutoEnabled
    }
    if (config.maxMarketCapUsd != prev.maxMarketCapUsd && maxMc == prev.maxMarketCapUsd.toInt().toString()) {
      maxMc = config.maxMarketCapUsd.toInt().toString()
    }
    if (config.maxTop10HoldersPct != prev.maxTop10HoldersPct && maxTop10 == formatNumberInput(prev.maxTop10HoldersPct)) {
      maxTop10 = formatNumberInput(config.maxTop10HoldersPct)
    }
    if (config.maxDevHoldingPct != prev.maxDevHoldingPct && maxDev == formatNumberInput(prev.maxDevHoldingPct)) {
      maxDev = formatNumberInput(config.maxDevHoldingPct)
    }
    if (config.maxSnipersCount != prev.maxSnipersCount && maxSnipers == prev.maxSnipersCount.toString()) {
      maxSnipers = config.maxSnipersCount.toString()
    }
    if (config.requireMintDisabled != prev.requireMintDisabled && requireMintDisabled == prev.requireMintDisabled) {
      requireMintDisabled = config.requireMintDisabled
    }
    if (config.requireFreezeDisabled != prev.requireFreezeDisabled && requireFreezeDisabled == prev.requireFreezeDisabled) {
      requireFreezeDisabled = config.requireFreezeDisabled
    }
    if (config.tradeSizeSol != prev.tradeSizeSol && tradeSizeSol == formatNumberInput(prev.tradeSizeSol)) {
      tradeSizeSol = formatNumberInput(config.tradeSizeSol)
    }
    if (config.autoSizingEnabled != prev.autoSizingEnabled && autoSizing == prev.autoSizingEnabled) {
      autoSizing = config.autoSizingEnabled
    }
    if (config.walletReserveSol != prev.walletReserveSol && walletReserveSol == formatNumberInput(prev.walletReserveSol)) {
      walletReserveSol = formatNumberInput(config.walletReserveSol)
    }
    if (config.maxTradeSizeSol != prev.maxTradeSizeSol && maxTradeSizeSol == formatNumberInput(prev.maxTradeSizeSol)) {
      maxTradeSizeSol = formatNumberInput(config.maxTradeSizeSol)
    }
    if (config.riskPerTradePct != prev.riskPerTradePct && riskPerTradePct == formatNumberInput(prev.riskPerTradePct)) {
      riskPerTradePct = formatNumberInput(config.riskPerTradePct)
    }
    if (config.kellyMode != prev.kellyMode && kellyMode == prev.kellyMode) {
      kellyMode = config.kellyMode
    }
    if (config.maxConcurrentPositions != prev.maxConcurrentPositions && maxPositions == prev.maxConcurrentPositions.toString()) {
      maxPositions = config.maxConcurrentPositions.toString()
    }
    if (config.autoMaxPositionsEnabled != prev.autoMaxPositionsEnabled && autoMaxPositions == prev.autoMaxPositionsEnabled) {
      autoMaxPositions = config.autoMaxPositionsEnabled
    }
    if (config.maxPriceImpactPct != prev.maxPriceImpactPct && maxPriceImpact == formatNumberInput(prev.maxPriceImpactPct)) {
      maxPriceImpact = formatNumberInput(config.maxPriceImpactPct)
    }
    if (config.maxEntriesPerMint != prev.maxEntriesPerMint && maxEntriesPerMint == prev.maxEntriesPerMint.toString()) {
      maxEntriesPerMint = config.maxEntriesPerMint.toString()
    }
    if (config.maxExposurePerMintSol != prev.maxExposurePerMintSol && maxExposurePerMintSol == formatNumberInput(prev.maxExposurePerMintSol)) {
      maxExposurePerMintSol = formatNumberInput(config.maxExposurePerMintSol)
    }
    if (config.slippagePct != prev.slippagePct && slippagePct == formatNumberInput(prev.slippagePct)) {
      slippagePct = formatNumberInput(config.slippagePct)
    }
    if (config.priorityFeeSol != prev.priorityFeeSol && priorityFeeSol == formatNumberInput(prev.priorityFeeSol)) {
      priorityFeeSol = formatNumberInput(config.priorityFeeSol)
    }
    if (config.targetPool != prev.targetPool && targetPool == prev.targetPool) {
      targetPool = config.targetPool
    }
    if (config.allowedPools != prev.allowedPools && allowedPools == prev.effectiveAllowedPools()) {
      allowedPools = config.effectiveAllowedPools()
    }
    if (config.takeProfitPct != prev.takeProfitPct && takeProfitPct == formatNumberInput(prev.takeProfitPct)) {
      takeProfitPct = formatNumberInput(config.takeProfitPct)
    }
    if (config.maxDrawdownPct != prev.maxDrawdownPct && maxDrawdownPct == formatNumberInput(prev.maxDrawdownPct)) {
      maxDrawdownPct = formatNumberInput(config.maxDrawdownPct)
    }
    if (config.emergencyExitEnabled != prev.emergencyExitEnabled && emergencyExit == prev.emergencyExitEnabled) {
      emergencyExit = config.emergencyExitEnabled
    }
    if (config.stopLossPct != prev.stopLossPct && stopLossPct == formatNumberInput(prev.stopLossPct)) {
      stopLossPct = formatNumberInput(config.stopLossPct)
    }
    if (config.trailingStopPct != prev.trailingStopPct && trailingStopPct == formatNumberInput(prev.trailingStopPct)) {
      trailingStopPct = formatNumberInput(config.trailingStopPct)
    }
    if (config.autoHarvestEnabled != prev.autoHarvestEnabled && autoHarvest == prev.autoHarvestEnabled) {
      autoHarvest = config.autoHarvestEnabled
    }
    if (config.harvestProfile != prev.harvestProfile && harvestProfile == prev.harvestProfile) {
      harvestProfile = config.harvestProfile
    }
    if (config.sellPercentagePerSignal != prev.sellPercentagePerSignal && sellPct == formatNumberInput(prev.sellPercentagePerSignal)) {
      sellPct = formatNumberInput(config.sellPercentagePerSignal)
    }
    if (config.autoCompoundEnabled != prev.autoCompoundEnabled && autoCompound == prev.autoCompoundEnabled) {
      autoCompound = config.autoCompoundEnabled
    }
    if (config.automaticCapitalRotationEnabled != prev.automaticCapitalRotationEnabled && automaticCapitalRotation == prev.automaticCapitalRotationEnabled) {
      automaticCapitalRotation = config.automaticCapitalRotationEnabled
    }
    if (config.profitReinvestRatePct != prev.profitReinvestRatePct && reinvestRate == formatNumberInput(prev.profitReinvestRatePct)) {
      reinvestRate = formatNumberInput(config.profitReinvestRatePct)
    }
    lastSyncedConfig = config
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
          TerminalSwitchRow(label = if (fullAutoMode) "FULL AUTO • Master automation" else "MANUAL • Individual controls", checked = fullAutoMode, onCheckedChange = { fullAutoMode = it })
          Text(if (fullAutoMode) "Full Auto runs only the agents selected below. SCOUT, ANALYST, SNIPER and BANK remain independently configurable; RISK protection is always ON. Auto sizing and balance-aware position limits are managed automatically." else "Manual mode keeps agent choices independent and restores editable sizing/execution parameters. RISK protection remains active in both modes.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 1. Scout — discovery only; no market filters here.
      item {
        AgentConfigSection(title = "1. Scout • Discovery", accentColor = ScoutTint) {
          TerminalSwitchRow(label = "AUTO DISCOVERY • Find new coins", checked = scoutAuto, onCheckedChange = { scoutAuto = it }, enabled = true)
          Text(if (scoutAuto) "ON • PumpPortal migration feed and selected discovery sources can submit new candidates." else "OFF • New coin discovery is paused. Existing open positions remain protected by RISK.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("Discovery Source", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ScoutDiscoveryMode.entries.forEach { mode ->
              val selected = mode == scoutDiscoveryMode
              if (selected) {
                Button(onClick = { scoutDiscoveryMode = mode }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) { Text(mode.label) }
              } else {
                OutlinedButton(onClick = { scoutDiscoveryMode = mode }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) { Text(mode.label) }
              }
            }
          }
          Text(
            when (scoutDiscoveryMode) {
              ScoutDiscoveryMode.MIGRATION_ONLY -> "PumpPortal WebSocket • migration-only PumpSwap/Raydium feed."
              ScoutDiscoveryMode.GMGN_TRENDING -> "Trending Feed • 2.2s DexScreener Boosts + 12s GeckoTerminal trending pools."
              ScoutDiscoveryMode.HYBRID -> "Hybrid • real-time PumpPortal migrations (GMGN WebView) + DexScreener/GeckoTerminal feed."
            },
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
          Text("Connection status: managed by Scout runtime", color = ProfitGreen, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 2. Analyst
      item {
        AgentConfigSection(title = "2. Analyst • Contract Audit", accentColor = AnalystTint) {
          TerminalSwitchRow(label = "AUTO ANALYST • Security & Market Audit", checked = analystAuto, onCheckedChange = { analystAuto = it }, enabled = true)
          Text(if (analystAuto) "ON • New Scout candidates are audited and eligible PASS results can continue to Sniper." else "OFF • New audits are paused. Existing positions remain under RISK protection; no new BUY can originate from a paused audit.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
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
          TerminalSwitchRow(label = "AUTO BUY • Execute Analyst PASS", checked = sniperAuto, onCheckedChange = { sniperAuto = it }, enabled = true)
          Text(if (sniperAuto) "ON • Eligible Analyst PASS signals may open new positions." else "OFF • New BUY and automatic re-entry are blocked. RISK continues managing every open position.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          val effectiveAutoSizing = fullAutoMode || autoSizing
          TerminalSwitchRow(label = "AUTO SIZING • Risk-based", checked = effectiveAutoSizing, onCheckedChange = { autoSizing = it }, enabled = !fullAutoMode)
          Text(if (effectiveAutoSizing) "Entry = (risk budget - fixed fees) ÷ (stop-loss % + variable round-trip cost %), capped at 25% of spendable balance, remaining portfolio open-risk budget, liquidity depth and max trade size." else "Fixed manual size; still validated against spendable balance, fee viability, single-position cap and portfolio risk budget.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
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
          Text("Fees and slippage adapt dynamically to wallet balance, liquidity, urgency and congestion with hard ceilings (priority fee <= 0.002 SOL/side, slippage <= 25%, priority share <= 0.25% of order). Entries whose round-trip costs make expected edge unviable are rejected.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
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
              enabled = !fullAutoMode,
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
          Text("Risk / Trade (%) sets max stop-loss budget (e.g. 1% budget ÷ ~35% SL+cost ≈ 1.5–2.8% order size), not max position size. Use Max Auto Trade (SOL) above to set a hard SOL cap (min 0.001 SOL).", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          val effectiveAutoMaxPositions = fullAutoMode || autoMaxPositions
          TerminalSwitchRow(label = "AUTO MAX POSITIONS • Balance-aware", checked = effectiveAutoMaxPositions, onCheckedChange = { autoMaxPositions = it }, enabled = !fullAutoMode)
          Text(if (effectiveAutoMaxPositions) "Active position capacity is recalculated from available balance, wallet reserve and estimated round-trip fees. Max Positions below is the hard ceiling." else "Uses the fixed global position limit below.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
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
            text = "Coin Source Filter (DEX / Launchpad)",
            style = MaterialTheme.typography.labelMedium,
            color = TextSecondary
          )
          val allSelected = TargetPool.ALL in allowedPools
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TargetPool.entries.chunked(2).forEach { rowPools ->
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                rowPools.forEach { pool ->
                  val selected = if (pool == TargetPool.ALL) {
                    allSelected
                  } else {
                    !allSelected && pool in allowedPools
                  }
                  Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) TerminalSurfaceElevated else TerminalBackground,
                    border = BorderStroke(
                      1.dp,
                      if (selected) SniperTint.copy(alpha = 0.65f) else TerminalBorder
                    ),
                    modifier = Modifier
                      .weight(1f)
                      .heightIn(min = 48.dp)
                      .clip(RoundedCornerShape(10.dp))
                      .testTag("pool_filter_${pool.name.lowercase()}")
                      .clickable {
                        if (pool == TargetPool.ALL) {
                          allowedPools = setOf(TargetPool.ALL)
                          targetPool = TargetPool.ALL
                        } else {
                          val nextSpecific = if (allSelected) {
                            setOf(pool)
                          } else {
                            val currentSpecific = allowedPools.filter { it != TargetPool.ALL }.toMutableSet()
                            if (pool in currentSpecific) {
                              if (currentSpecific.size > 1) currentSpecific.remove(pool)
                            } else {
                              currentSpecific.add(pool)
                            }
                            currentSpecific
                          }
                          allowedPools = nextSpecific
                          targetPool = nextSpecific.first()
                        }
                      }
                  ) {
                    Box(
                      modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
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
            }
          }
          val activeFilterLabel = if (allSelected) {
            "All Pools (includes Meteora, Orca, etc.)"
          } else {
            allowedPools.filter { it != TargetPool.ALL }.joinToString(" + ") { it.label } + " only (blocks Meteora & Orca)"
          }
          Text(
            text = "Active: $activeFilterLabel • Only selected DEX/launchpads pass Analyst into Sniper & Risk; RugCheck Warn with Net EV > 0% passes automatically.",
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
          Text("PumpPortal Lightning API • connection managed in Wallet", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
      }

      // 4. Risk
      item {
        AgentConfigSection(title = "4. Risk • Position Guardian", accentColor = RiskTint) {
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("POSITION PROTECTION • RISK", color = TextPrimary, style = MaterialTheme.typography.bodyMedium)
            Text("LOCKED ON", color = ProfitGreen, style = MaterialTheme.typography.labelMedium)
          }
          Text("RISK cannot be disabled. Jupiter monitoring, stop loss, dynamic drawdown, trailing protection and emergency exits continue for all open positions, even when Full Auto or other agents are OFF.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TerminalNumberField(label = "Stop Loss (%)", value = stopLossPct, onValueChange = { stopLossPct = it }, enabled = !fullAutoMode, modifier = Modifier.weight(1f))
            TerminalNumberField(label = "Trailing Stop (%)", value = trailingStopPct, onValueChange = { trailingStopPct = it }, enabled = !fullAutoMode, modifier = Modifier.weight(1f))
          }
          TerminalNumberField(label = "Maximum Drawdown Hard Ceiling (%)", value = maxDrawdownPct, onValueChange = { maxDrawdownPct = it }, enabled = true, modifier = Modifier.fillMaxWidth())
          Text("QUANT dynamically selects a tighter or wider peak drawdown trigger using momentum, volatility, liquidity deterioration and confirmed harvested %. This setting is the absolute ceiling; it is never exceeded. Set 50% to allow a runner more room.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalSwitchRow(label = "Emergency Exit", checked = fullAutoMode || emergencyExit, onCheckedChange = { emergencyExit = it }, enabled = !fullAutoMode)
        }
      }

      // 5. Bank
      item {
        AgentConfigSection(title = "5. Bank • Treasury & Compounding", accentColor = BankTint) {
          TerminalSwitchRow(label = "BANK AUTO • Treasury & compounding", checked = bankAuto, onCheckedChange = { bankAuto = it }, enabled = true)
          Text(if (bankAuto) "ON • Bank may automate harvest and compounding according to the options below." else "OFF • Automatic harvest and compounding are disabled. RISK still executes protective exits and records every completed trade.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          val effectiveAutoHarvest = bankAuto && autoHarvest
          val effectiveAutoCompound = bankAuto && autoCompound
          TerminalSwitchRow(label = "AUTO HARVEST • QUANT Exit Strategy", checked = effectiveAutoHarvest, onCheckedChange = { autoHarvest = it }, enabled = bankAuto)
          Text(if (effectiveAutoHarvest) "ON • QUANT selects cumulative harvest targets. Exit Profile shapes position management; RISK retains final authority." else "OFF • QUANT cumulative harvesting is disabled. Exit Profile still shapes protective exits; manual Take Profit and Sell % / Signal remain in control. RISK protections stay active.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          Text("EXIT PROFILE", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
          HarvestProfile.entries.chunked(2).forEach { profileRow ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
              profileRow.forEach { profile ->
                val selected = harvestProfile == profile
                if (selected) {
                  Button(onClick = { harvestProfile = profile }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
                    Text(profile.label)
                  }
                } else {
                  OutlinedButton(onClick = { harvestProfile = profile }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
                    Text(profile.label)
                  }
                }
              }
            }
          }
          Text(harvestProfile.description + if (harvestProfile == HarvestProfile.ADAPTIVE) " Uses continuous math adjustments to avoid rapid strategy switching." else "", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
          TerminalNumberField(label = "Take Profit (%)", value = takeProfitPct, onValueChange = { takeProfitPct = it }, enabled = !fullAutoMode && !effectiveAutoHarvest, modifier = Modifier.fillMaxWidth())
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TerminalNumberField(
              label = "Sell % / Signal",
              value = sellPct,
              onValueChange = { sellPct = it },
              enabled = !fullAutoMode && !effectiveAutoHarvest,
              modifier = Modifier.weight(1f)
            )
            TerminalNumberField(
              label = "Reinvest Rate (%)",
              value = reinvestRate,
              onValueChange = { reinvestRate = it },
              enabled = !fullAutoMode && !effectiveAutoCompound,
              modifier = Modifier.weight(1f)
            )
          }
          TerminalSwitchRow(
            label = "AUTOMATIC CAPITAL ROTATION",
            checked = automaticCapitalRotation,
            onCheckedChange = { automaticCapitalRotation = it },
            enabled = true
          )
          Text(
            "ON: when Sniper reaches position capacity, QUANT compares a fresh Analyst PASS with the weakest eligible position. Requires two distinct Jupiter RISK ticks and no pending RISK exit. PAPER uses the simulated ledger; LIVE uses PumpPortal Lightning and waits for on-chain confirmation plus wallet settlement. The candidate is checked again after SELL, and normal Sniper BUY is capped by confirmed proceeds including execution fees. If any check fails, no BUY is sent and proceeds stay SOL. OFF by default.",
            color = TextSecondary, style = MaterialTheme.typography.bodySmall
          )
          TerminalSwitchRow(
            label = "Enable Auto-Compound",
            checked = effectiveAutoCompound,
            onCheckedChange = { autoCompound = it },
            enabled = bankAuto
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
                scoutAutoEnabled = scoutAuto,
                analystAutoEnabled = analystAuto,
                riskAutoEnabled = true,
                bankAutoEnabled = bankAuto,
                sniperAutoEnabled = sniperAuto,
                scoutDiscoveryMode = scoutDiscoveryMode,
                maxMarketCapUsd = maxMc.toDoubleOrNull()?.coerceAtLeast(100.0) ?: config.maxMarketCapUsd,
                maxTop10HoldersPct = maxTop10.toDoubleOrNull()?.coerceIn(1.0, 100.0) ?: config.maxTop10HoldersPct,
                maxDevHoldingPct = maxDev.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: config.maxDevHoldingPct,
                maxSnipersCount = maxSnipers.toIntOrNull()?.coerceAtLeast(0) ?: config.maxSnipersCount,
                requireMintDisabled = requireMintDisabled,
                requireFreezeDisabled = requireFreezeDisabled,
                tradeSizeSol = tradeSizeSol.toDoubleOrNull()?.coerceAtLeast(0.001) ?: config.tradeSizeSol,
                autoSizingEnabled = fullAutoMode || autoSizing,
                walletReserveSol = walletReserveSol.toDoubleOrNull()?.coerceIn(0.0, 10.0) ?: config.walletReserveSol,
                maxTradeSizeSol = maxTradeSizeSol.toDoubleOrNull()?.coerceIn(0.001, 100.0) ?: config.maxTradeSizeSol,
                riskPerTradePct = riskPerTradePct.toDoubleOrNull()?.coerceIn(0.1, 10.0) ?: config.riskPerTradePct,
                kellyMode = kellyMode,
                maxConcurrentPositions = maxPositions.toIntOrNull()?.coerceIn(1, 20) ?: config.maxConcurrentPositions,
                autoMaxPositionsEnabled = fullAutoMode || autoMaxPositions,
                maxPriceImpactPct = maxPriceImpact.toDoubleOrNull()?.coerceIn(0.5, 20.0) ?: config.maxPriceImpactPct,
                maxEntriesPerMint = maxEntriesPerMint.toIntOrNull()?.coerceIn(1, 20) ?: config.maxEntriesPerMint,
                maxExposurePerMintSol = maxExposurePerMintSol.toDoubleOrNull()?.coerceIn(0.001, 100.0) ?: config.maxExposurePerMintSol,
                slippagePct = slippagePct.toDoubleOrNull()?.coerceIn(0.5, 99.0) ?: config.slippagePct,
                priorityFeeSol = priorityFeeSol.toDoubleOrNull()?.coerceAtLeast(0.0) ?: config.priorityFeeSol,
                targetPool = targetPool,
                allowedPools = allowedPools,
                takeProfitPct = takeProfitPct.toDoubleOrNull()?.coerceAtLeast(1.0) ?: config.takeProfitPct,
                stopLossPct = stopLossPct.toDoubleOrNull()?.coerceIn(1.0, 99.0) ?: config.stopLossPct,
                trailingStopPct = trailingStopPct.toDoubleOrNull()?.coerceIn(1.0, 95.0) ?: config.trailingStopPct,
                maxDrawdownPct = maxDrawdownPct.toDoubleOrNull()?.coerceIn(1.0, 100.0) ?: config.maxDrawdownPct,
                emergencyExitEnabled = fullAutoMode || emergencyExit,
                autoHarvestEnabled = autoHarvest,
                harvestProfile = harvestProfile,
                sellPercentagePerSignal = sellPct.toDoubleOrNull()?.coerceIn(5.0, 100.0) ?: config.sellPercentagePerSignal,
                autoCompoundEnabled = autoCompound,
                automaticCapitalRotationEnabled = automaticCapitalRotation,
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
        AgentConfigSection(title = "FAST REST ANALYST • PUMPPORTAL GMGN", accentColor = AnalystTint) {
          Text(
            text = "All Scout coins and indexed tokens are audited in <0.5s using DexScreener (price, liquidity, MC, m5 flow & momentum) + RugCheck (mint/freeze, top-10, dev holding, LP lock) without opening WebView.",
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
          Text(
            text = "4 concurrent REST workers • zero GeckoTerminal bottleneck • GMGN WebView focuses exclusively on ultra-fresh unindexed PumpPortal migrations.",
            color = ProfitGreen,
            style = MaterialTheme.typography.bodySmall
          )
        }
      }

      item {
        AgentConfigSection(title = "RUGCHECK API KEY • OPTIONAL 3 RPS", accentColor = AnalystTint) {
          Text(
            text = if (rugCheckApiKeySaved) {
              "RugCheck X-API-KEY saved securely • Fast REST security paced at ~2.99 RPS"
            } else {
              "Using public RugCheck rate (~1.1 req/s) • Save your RugCheck API key to unlock 3 RPS speed"
            },
            color = if (rugCheckApiKeySaved) ProfitGreen else WarningAmber,
            style = MaterialTheme.typography.bodySmall
          )
          OutlinedTextField(
            value = rugCheckApiKeyInput,
            onValueChange = { rugCheckApiKeyInput = it },
            label = { Text("RugCheck API Key") },
            placeholder = { Text(if (rugCheckApiKeySaved) "Enter a new key to replace saved key" else "Paste RugCheck API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
            colors = terminalTextFieldColors(),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
              .fillMaxWidth()
              .testTag("rugcheck_api_key_input")
          )
          Button(
            onClick = {
              val key = rugCheckApiKeyInput.trim()
              if (key.isNotBlank()) {
                onSaveRugCheckApiKey(key)
                rugCheckApiKeyInput = ""
                onShowFeedback("RugCheck API key saved securely")
              }
            },
            enabled = rugCheckApiKeyInput.isNotBlank(),
            modifier = Modifier
              .fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("save_rugcheck_api_key_button"),
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
          ) { Text("Save RugCheck API Key") }
          Text(
            text = "Sent via X-API-KEY header on /v1/tokens/{mint}/report. Encrypted locally with Android Keystore.",
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall
          )
        }
      }

      item {
        AgentConfigSection(title = "JUPITER PRICE API V3 • RISK ONLY", accentColor = AnalystTint) {
          Text(
            text = if (jupiterApiKeySaved) {
              "Price API V3 key saved securely on this device • Active pool: max 50 mints / 1,050ms"
            } else {
              "No Jupiter API key saved • Price API V3 requires an x-api-key (free plan: 1 req / 1,050ms, max 50 mints)"
            },
            color = if (jupiterApiKeySaved) ProfitGreen else WarningAmber,
            style = MaterialTheme.typography.bodySmall
          )
          OutlinedTextField(
            value = jupiterApiKeyInput,
            onValueChange = { jupiterApiKeyInput = it },
            label = { Text("Jupiter Price V3 API Key") },
            placeholder = { Text(if (jupiterApiKeySaved) "Enter a new key to replace saved key" else "Paste Jupiter API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
            colors = terminalTextFieldColors(),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
              .fillMaxWidth()
              .testTag("jupiter_api_key_input")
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
            modifier = Modifier
              .fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("save_jupiter_api_key_button"),
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
          ) { Text("Save Jupiter API Key") }
          Text(
            text = "RISK polls /price/v3 once every 1,050ms for up to 50 open/watched mints. Closed positions leave the pool while retaining their last snapshot. Key is encrypted with Android Keystore.",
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
