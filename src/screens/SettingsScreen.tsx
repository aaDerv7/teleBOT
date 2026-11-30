import React, { useEffect, useState } from 'react';
import { ChevronDown, ChevronUp } from 'lucide-react';
import {
  AgentConfig,
  KELLY_MODE_META,
  KellyMode,
  TARGET_POOL_LABELS,
  TargetPool,
} from '../types/agent';
import { useTrading } from '../context/TradingContext';
import { TerminalCard } from '../components/TerminalComponents';

function formatNumberInput(val: number): string {
  if (!Number.isFinite(val)) return '0';
  return Number(val.toPrecision(12)).toString();
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

function parseFinite(val: string, fallback: number): number {
  const n = Number(val);
  return Number.isFinite(n) ? n : fallback;
}

const AgentConfigSection: React.FC<{
  title: string;
  accentClass: string;
  initiallyExpanded?: boolean;
  children: React.ReactNode;
}> = ({ title, accentClass, initiallyExpanded = false, children }) => {
  const [expanded, setExpanded] = useState(initiallyExpanded);
  return (
    <TerminalCard>
      <div className="flex flex-col gap-2.5 p-3.5">
        <button
          type="button"
          onClick={() => setExpanded((e) => !e)}
          className="flex w-full items-center justify-between gap-2 text-left"
        >
          <span className={`text-sm font-semibold ${accentClass}`}>{title}</span>
          {expanded ? (
            <ChevronUp className="h-4 w-4 shrink-0 text-[#949CA6]" />
          ) : (
            <ChevronDown className="h-4 w-4 shrink-0 text-[#949CA6]" />
          )}
        </button>
        {expanded && <div className="flex flex-col gap-2.5 pt-1">{children}</div>}
      </div>
    </TerminalCard>
  );
};

const TerminalSwitchRow: React.FC<{
  label: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
  enabled?: boolean;
}> = ({ label, checked, onChange, enabled = true }) => (
  <button
    type="button"
    disabled={!enabled}
    onClick={() => enabled && onChange(!checked)}
    className={`flex w-full items-center justify-between gap-3 py-1 text-left ${
      enabled ? 'cursor-pointer' : 'cursor-not-allowed opacity-60'
    }`}
  >
    <span className={`text-sm ${enabled ? 'text-[#F3F5F7]' : 'text-[#636B75]'}`}>{label}</span>
    <span
      className={`relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors ${
        checked ? 'border-[#22C55E] bg-[#22C55E]' : 'border-[#22262B] bg-[#1A1E22]'
      }`}
    >
      <span
        className={`inline-block h-4 w-4 transform rounded-full transition-transform ${
          checked ? 'translate-x-5.5 bg-[#0B0D0E]' : 'translate-x-1 bg-[#949CA6]'
        }`}
      />
    </span>
  </button>
);

const TerminalNumberField: React.FC<{
  label: string;
  value: string;
  onChange: (next: string) => void;
  enabled?: boolean;
}> = ({ label, value, onChange, enabled = true }) => (
  <label className="flex flex-col gap-1">
    <span className="text-xs font-medium text-[#949CA6]">{label}</span>
    <input
      type="text"
      inputMode="decimal"
      value={value}
      disabled={!enabled}
      onChange={(e) => {
        const next = e.target.value;
        if (next === '' || /^\d*\.?\d*$/.test(next)) {
          onChange(next);
        }
      }}
      className="w-full rounded-[10px] border border-[#22262B] bg-[#0B0D0E] px-3 py-2 font-mono text-xs text-[#F3F5F7] outline-none transition-colors focus:border-[#22C55E] disabled:opacity-50"
    />
  </label>
);

export const SettingsScreen: React.FC = () => {
  const {
    configState,
    saveAgentSettings,
    resetPaperAccount,
    showFeedback,
    jupiterApiKeySaved,
    saveJupiterApiKey,
    quickNodeEndpoint,
    quickNodeCredentialsSaved,
    saveQuickNodeCredentials,
    testQuickNodeConnection,
  } = useTrading();

  const [fullAutoMode, setFullAutoMode] = useState(configState.fullAutoModeEnabled);
  const [scoutAuto, setScoutAuto] = useState(configState.scoutAutoEnabled);
  const [analystAuto, setAnalystAuto] = useState(configState.analystAutoEnabled);
  const [riskAuto, setRiskAuto] = useState(configState.riskAutoEnabled);
  const [bankAuto, setBankAuto] = useState(configState.bankAutoEnabled);
  const [sniperAuto, setSniperAuto] = useState(configState.sniperAutoEnabled);

  const [maxMc, setMaxMc] = useState(String(Math.trunc(configState.maxMarketCapUsd)));
  const [maxTop10, setMaxTop10] = useState(formatNumberInput(configState.maxTop10HoldersPct));
  const [maxDev, setMaxDev] = useState(formatNumberInput(configState.maxDevHoldingPct));
  const [maxSnipers, setMaxSnipers] = useState(String(configState.maxSnipersCount));
  const [requireMintDisabled, setRequireMintDisabled] = useState(configState.requireMintDisabled);
  const [requireFreezeDisabled, setRequireFreezeDisabled] = useState(configState.requireFreezeDisabled);

  const [tradeSizeSol, setTradeSizeSol] = useState(formatNumberInput(configState.tradeSizeSol));
  const [autoSizing, setAutoSizing] = useState(configState.autoSizingEnabled);
  const [walletReserveSol, setWalletReserveSol] = useState(formatNumberInput(configState.walletReserveSol));
  const [maxTradeSizeSol, setMaxTradeSizeSol] = useState(formatNumberInput(configState.maxTradeSizeSol));
  const [riskPerTradePct, setRiskPerTradePct] = useState(formatNumberInput(configState.riskPerTradePct));
  const [kellyMode, setKellyMode] = useState<KellyMode>(configState.kellyMode);
  const [maxPositions, setMaxPositions] = useState(String(configState.maxConcurrentPositions));
  const [autoMaxPositions, setAutoMaxPositions] = useState(configState.autoMaxPositionsEnabled);
  const [maxPriceImpact, setMaxPriceImpact] = useState(formatNumberInput(configState.maxPriceImpactPct));
  const [maxEntriesPerMint, setMaxEntriesPerMint] = useState(String(configState.maxEntriesPerMint));
  const [maxExposurePerMintSol, setMaxExposurePerMintSol] = useState(
    formatNumberInput(configState.maxExposurePerMintSol)
  );
  const [slippagePct, setSlippagePct] = useState(formatNumberInput(configState.slippagePct));
  const [priorityFeeSol, setPriorityFeeSol] = useState(formatNumberInput(configState.priorityFeeSol));
  const [targetPool, setTargetPool] = useState<TargetPool>(configState.targetPool);

  const [takeProfitPct, setTakeProfitPct] = useState(formatNumberInput(configState.takeProfitPct));
  const [maxDrawdownPct, setMaxDrawdownPct] = useState(formatNumberInput(configState.maxDrawdownPct));
  const [emergencyExit, setEmergencyExit] = useState(configState.emergencyExitEnabled);
  const [stopLossPct, setStopLossPct] = useState(formatNumberInput(configState.stopLossPct));
  const [trailingStopPct, setTrailingStopPct] = useState(formatNumberInput(configState.trailingStopPct));

  const [autoHarvest, setAutoHarvest] = useState(configState.autoHarvestEnabled);
  const [sellPct, setSellPct] = useState(formatNumberInput(configState.sellPercentagePerSignal));
  const [autoCompound, setAutoCompound] = useState(configState.autoCompoundEnabled);
  const [reinvestRate, setReinvestRate] = useState(formatNumberInput(configState.profitReinvestRatePct));

  const [jupiterApiKeyInput, setJupiterApiKeyInput] = useState('');
  const [quickNodeEndpointInput, setQuickNodeEndpointInput] = useState(quickNodeEndpoint);
  const [quickNodeTokenInput, setQuickNodeTokenInput] = useState('');
  const [quickNodeTesting, setQuickNodeTesting] = useState(false);
  const [quickNodeTestResult, setQuickNodeTestResult] = useState<string | null>(null);

  useEffect(() => {
    setFullAutoMode(configState.fullAutoModeEnabled);
    setScoutAuto(configState.scoutAutoEnabled);
    setAnalystAuto(configState.analystAutoEnabled);
    setRiskAuto(configState.riskAutoEnabled);
    setBankAuto(configState.bankAutoEnabled);
    setSniperAuto(configState.sniperAutoEnabled);
    setMaxMc(String(Math.trunc(configState.maxMarketCapUsd)));
    setMaxTop10(formatNumberInput(configState.maxTop10HoldersPct));
    setMaxDev(formatNumberInput(configState.maxDevHoldingPct));
    setMaxSnipers(String(configState.maxSnipersCount));
    setRequireMintDisabled(configState.requireMintDisabled);
    setRequireFreezeDisabled(configState.requireFreezeDisabled);
    setTradeSizeSol(formatNumberInput(configState.tradeSizeSol));
    setAutoSizing(configState.autoSizingEnabled);
    setWalletReserveSol(formatNumberInput(configState.walletReserveSol));
    setMaxTradeSizeSol(formatNumberInput(configState.maxTradeSizeSol));
    setRiskPerTradePct(formatNumberInput(configState.riskPerTradePct));
    setKellyMode(configState.kellyMode);
    setMaxPositions(String(configState.maxConcurrentPositions));
    setAutoMaxPositions(configState.autoMaxPositionsEnabled);
    setMaxPriceImpact(formatNumberInput(configState.maxPriceImpactPct));
    setMaxEntriesPerMint(String(configState.maxEntriesPerMint));
    setMaxExposurePerMintSol(formatNumberInput(configState.maxExposurePerMintSol));
    setSlippagePct(formatNumberInput(configState.slippagePct));
    setPriorityFeeSol(formatNumberInput(configState.priorityFeeSol));
    setTargetPool(configState.targetPool);
    setTakeProfitPct(formatNumberInput(configState.takeProfitPct));
    setMaxDrawdownPct(formatNumberInput(configState.maxDrawdownPct));
    setEmergencyExit(configState.emergencyExitEnabled);
    setStopLossPct(formatNumberInput(configState.stopLossPct));
    setTrailingStopPct(formatNumberInput(configState.trailingStopPct));
    setAutoHarvest(configState.autoHarvestEnabled);
    setSellPct(formatNumberInput(configState.sellPercentagePerSignal));
    setAutoCompound(configState.autoCompoundEnabled);
    setReinvestRate(formatNumberInput(configState.profitReinvestRatePct));
  }, [configState]);

  useEffect(() => {
    if (quickNodeEndpoint) setQuickNodeEndpointInput(quickNodeEndpoint);
  }, [quickNodeEndpoint]);

  const handleSaveSettings = () => {
    const next: AgentConfig = {
      ...configState,
      fullAutoModeEnabled: fullAutoMode,
      scoutAutoEnabled: fullAutoMode || scoutAuto,
      analystAutoEnabled: fullAutoMode || analystAuto,
      riskAutoEnabled: fullAutoMode || riskAuto,
      bankAutoEnabled: fullAutoMode || bankAuto,
      sniperAutoEnabled: fullAutoMode || sniperAuto,
      maxMarketCapUsd: Math.max(100, parseFinite(maxMc, configState.maxMarketCapUsd)),
      maxTop10HoldersPct: clamp(parseFinite(maxTop10, configState.maxTop10HoldersPct), 1, 100),
      maxDevHoldingPct: clamp(parseFinite(maxDev, configState.maxDevHoldingPct), 0, 100),
      maxSnipersCount: Math.max(0, Math.trunc(parseFinite(maxSnipers, configState.maxSnipersCount))),
      requireMintDisabled,
      requireFreezeDisabled,
      tradeSizeSol: Math.max(0.01, parseFinite(tradeSizeSol, configState.tradeSizeSol)),
      autoSizingEnabled: fullAutoMode || autoSizing,
      walletReserveSol: clamp(parseFinite(walletReserveSol, configState.walletReserveSol), 0, 10),
      maxTradeSizeSol: clamp(parseFinite(maxTradeSizeSol, configState.maxTradeSizeSol), 0.01, 100),
      riskPerTradePct: clamp(parseFinite(riskPerTradePct, configState.riskPerTradePct), 0.1, 10),
      kellyMode,
      maxConcurrentPositions: clamp(
        Math.trunc(parseFinite(maxPositions, configState.maxConcurrentPositions)),
        1,
        20
      ),
      autoMaxPositionsEnabled: fullAutoMode || autoMaxPositions,
      maxPriceImpactPct: clamp(parseFinite(maxPriceImpact, configState.maxPriceImpactPct), 0.5, 20),
      maxEntriesPerMint: clamp(Math.trunc(parseFinite(maxEntriesPerMint, configState.maxEntriesPerMint)), 1, 20),
      maxExposurePerMintSol: clamp(
        parseFinite(maxExposurePerMintSol, configState.maxExposurePerMintSol),
        0.01,
        100
      ),
      slippagePct: clamp(parseFinite(slippagePct, configState.slippagePct), 0.5, 99),
      priorityFeeSol: Math.max(0, parseFinite(priorityFeeSol, configState.priorityFeeSol)),
      targetPool,
      takeProfitPct: Math.max(1, parseFinite(takeProfitPct, configState.takeProfitPct)),
      stopLossPct: clamp(parseFinite(stopLossPct, configState.stopLossPct), 1, 99),
      trailingStopPct: clamp(parseFinite(trailingStopPct, configState.trailingStopPct), 1, 95),
      maxDrawdownPct: clamp(parseFinite(maxDrawdownPct, configState.maxDrawdownPct), 1, 100),
      emergencyExitEnabled: emergencyExit,
      autoHarvestEnabled: autoHarvest,
      sellPercentagePerSignal: clamp(parseFinite(sellPct, configState.sellPercentagePerSignal), 5, 100),
      autoCompoundEnabled: fullAutoMode || autoCompound,
      profitReinvestRatePct: clamp(parseFinite(reinvestRate, configState.profitReinvestRatePct), 0, 100),
    };
    saveAgentSettings(next);
    showFeedback('Configuration saved');
  };

  return (
    <div className="flex flex-col gap-3">
      <h1 className="text-lg font-semibold text-[#F3F5F7]">5-Agent Configuration</h1>

      <AgentConfigSection title="TRADING MODE" accentClass="text-[#FCA5A5]">
        <TerminalSwitchRow
          label={fullAutoMode ? 'FULL AUTO • All agents managed' : 'MANUAL • Individual controls'}
          checked={fullAutoMode}
          onChange={setFullAutoMode}
        />
        <p className="text-xs text-[#949CA6]">
          {fullAutoMode
            ? 'All five agents, auto sizing, balance-aware positions and auto-compound are enabled. Automation-managed parameters are locked; safety limits and wallet reserve remain editable.'
            : 'Manual mode restores individual agent switches and editable sizing/execution parameters. Risk protections and hard limits remain active.'}
        </p>
      </AgentConfigSection>

      {/* 1. Scout */}
      <AgentConfigSection title="1. Scout • Discovery" accentClass="text-[#7DD3FC]">
        <TerminalSwitchRow
          label="Auto Mode • Continuous Discovery"
          checked={fullAutoMode || scoutAuto}
          onChange={setScoutAuto}
        />
        <p className="text-xs text-[#949CA6]">
          Scout Auto controls discovery behavior; already emitted signals are never blocked from downstream agents.
        </p>
        <div className="text-sm text-[#F3F5F7]">Source: PumpPortal WebSocket</div>
        <div className="text-xs text-[#949CA6]">Migration-only discovery • PumpSwap candidates</div>
        <div className="text-xs text-[#22C55E]">Connection status: managed by Scout runtime</div>
      </AgentConfigSection>

      {/* 2. Analyst */}
      <AgentConfigSection title="2. Analyst • Contract Audit" accentClass="text-[#C4B5FD]">
        <TerminalSwitchRow
          label="Auto Mode • Security & Market Audit"
          checked={fullAutoMode || analystAuto}
          onChange={setAnalystAuto}
        />
        <p className="text-xs text-[#949CA6]">
          Analyst Auto controls its own audit automation; completed PASS results are forwarded to Sniper regardless of
          this switch.
        </p>
        <TerminalNumberField
          label="Maximum Market Cap ($)"
          value={maxMc}
          onChange={setMaxMc}
          enabled={!fullAutoMode && !analystAuto}
        />
        <p className="text-xs text-[#949CA6]">
          Liquidity is no longer filtered by a fixed dollar threshold. Sniper calculates the order size first, then
          checks estimated entry and exit impact against the reported pool liquidity.
        </p>
        <div className="grid grid-cols-2 gap-2.5">
          <TerminalNumberField
            label="Max Top 10 (%)"
            value={maxTop10}
            onChange={setMaxTop10}
            enabled={!fullAutoMode && !analystAuto}
          />
          <TerminalNumberField
            label="Max Dev (%)"
            value={maxDev}
            onChange={setMaxDev}
            enabled={!fullAutoMode && !analystAuto}
          />
        </div>
        <div className="grid grid-cols-2 gap-2.5">
          <TerminalNumberField
            label="Max Snipers"
            value={maxSnipers}
            onChange={setMaxSnipers}
            enabled={!fullAutoMode && !analystAuto}
          />
        </div>
        <TerminalSwitchRow
          label="Require Mint Authority Disabled"
          checked={requireMintDisabled}
          onChange={setRequireMintDisabled}
        />
        <TerminalSwitchRow
          label="Require Freeze Authority Disabled"
          checked={requireFreezeDisabled}
          onChange={setRequireFreezeDisabled}
        />
      </AgentConfigSection>

      {/* 3. Sniper */}
      <AgentConfigSection title="3. Sniper • Execution" accentClass="text-[#FCA5A5]">
        <TerminalSwitchRow
          label="AUTO BUY • Execute Analyst PASS"
          checked={fullAutoMode || sniperAuto}
          onChange={setSniperAuto}
        />
        <p className="text-xs text-[#949CA6]">
          Sniper Auto is an execution preference; Analyst PASS routing remains active in both PAPER and LIVE modes.
        </p>
        <TerminalSwitchRow
          label="AUTO SIZING • Risk-based"
          checked={fullAutoMode || autoSizing}
          onChange={setAutoSizing}
        />
        <p className="text-xs text-[#949CA6]">
          {autoSizing
            ? 'Entry = risk budget ÷ stop-loss distance, capped by liquidity, price impact and spendable wallet balance. Auto Buy selects MICRO (<$20), SMALL ($20–100) or GROWTH ($100+) from wallet balance and adapts the priority-fee ceiling.'
            : 'Fixed manual size; still blocked if it exceeds spendable wallet balance.'}
        </p>
        <div className="text-xs font-medium text-[#949CA6]">KELLY MODE • Fraction of calculated Full Kelly</div>
        <div className="grid grid-cols-3 gap-2">
          {([KellyMode.QUARTER, KellyMode.HALF, KellyMode.FULL] as KellyMode[]).map((mode) => {
            const active = kellyMode === mode;
            return (
              <button
                key={mode}
                type="button"
                disabled={fullAutoMode}
                onClick={() => setKellyMode(mode)}
                className={`whitespace-nowrap shrink-0 rounded-[10px] border px-2 py-2 text-xs font-semibold transition-colors disabled:opacity-50 ${
                  active
                    ? 'border-[#22C55E] bg-[#22C55E] text-[#0B0D0E]'
                    : 'border-[#22262B] bg-[#0B0D0E] text-[#949CA6] hover:text-[#F3F5F7]'
                }`}
              >
                {KELLY_MODE_META[mode].label}
              </button>
            );
          })}
        </div>
        <p className="text-xs text-[#949CA6]">
          Quarter = 25%, Half = 50%, Full = 100%. Risk / Trade, wallet balance, max trade size and exposure limits still
          cap every entry. Kelly only applies when AUTO SIZING is enabled.
        </p>
        <p className="text-xs text-[#949CA6]">
          Auto-sized entries can start at 0.001 SOL. MICRO fee ceiling: 0.00005 SOL/side; SMALL: 0.0001 SOL/side;
          GROWTH: 0.0005 SOL/side. Estimates include PumpPortal Lightning&apos;s 1% service fee plus network/priority
          fees. Fee and reserve checks remain active.
        </p>
        <div className="grid grid-cols-2 gap-2.5">
          <TerminalNumberField
            label="Trade Size (SOL)"
            value={tradeSizeSol}
            onChange={setTradeSizeSol}
            enabled={!fullAutoMode && !autoSizing}
          />
          <TerminalNumberField
            label="Max Auto Trade (SOL)"
            value={maxTradeSizeSol}
            onChange={setMaxTradeSizeSol}
            enabled={!fullAutoMode && !autoSizing}
          />
        </div>
        <TerminalNumberField label="Wallet Reserve (SOL)" value={walletReserveSol} onChange={setWalletReserveSol} />
        <p className="text-xs text-[#949CA6]">
          Reserve is a fixed SOL amount, not a percentage. For a 20% reserve target, enter 20% of the wallet balance
          converted to SOL; the engine will keep this amount unavailable for entries.
        </p>
        <TerminalNumberField label="Risk / Trade (%)" value={riskPerTradePct} onChange={setRiskPerTradePct} />
        <TerminalSwitchRow
          label="AUTO MAX POSITIONS • Balance-aware"
          checked={fullAutoMode || autoMaxPositions}
          onChange={setAutoMaxPositions}
        />
        <p className="text-xs text-[#949CA6]">
          {autoMaxPositions
            ? 'Active position capacity is recalculated from available balance, wallet reserve and estimated round-trip fees. Max Positions below is the hard ceiling.'
            : 'Uses the fixed global position limit below.'}
        </p>
        <div className="grid grid-cols-2 gap-2.5">
          <TerminalNumberField label="Max Positions Ceiling" value={maxPositions} onChange={setMaxPositions} />
          <TerminalNumberField label="Max Entries / Coin" value={maxEntriesPerMint} onChange={setMaxEntriesPerMint} />
        </div>
        <p className="text-xs text-[#949CA6]">
          Max Entries / Coin limits the full sequential profit-entry chain. A Stop Loss permanently halts further entries
          for that mint.
        </p>
        <TerminalNumberField
          label="Max Estimated Price Impact (%)"
          value={maxPriceImpact}
          onChange={setMaxPriceImpact}
        />
        <p className="text-xs text-[#949CA6]">
          Dynamic sizing derives the maximum usable pool liquidity from this Max Price Impact setting. Sniper searches
          for the largest entry whose estimated buy and exit impact stay within the limit. This uses a pool-depth
          estimate, not a live execution quote.
        </p>
        <TerminalNumberField
          label="Maximum Exposure Ceiling / Coin (SOL)"
          value={maxExposurePerMintSol}
          onChange={setMaxExposurePerMintSol}
        />
        <p className="text-xs text-[#949CA6]">
          This is the hard ceiling, not a fixed target. Effective exposure is dynamically capped by pool depth and Max
          Price Impact; Sniper subtracts existing exposure and blocks entries below 0.001 SOL. RISK continues tracking
          combined exposure and PnL.
        </p>
        <div className="grid grid-cols-2 gap-2.5">
          <TerminalNumberField
            label="Slippage (%)"
            value={slippagePct}
            onChange={setSlippagePct}
            enabled={!fullAutoMode && !sniperAuto}
          />
          <TerminalNumberField
            label="Priority Fee (SOL)"
            value={priorityFeeSol}
            onChange={setPriorityFeeSol}
            enabled={!fullAutoMode && !sniperAuto}
          />
        </div>
        <div className="text-xs font-medium text-[#949CA6]">Target Pool</div>
        <div className="grid grid-cols-3 gap-2">
          {([TargetPool.RAYDIUM, TargetPool.PUMPSWAP, TargetPool.ALL] as TargetPool[]).map((pool) => {
            const selected = pool === targetPool;
            return (
              <button
                key={pool}
                type="button"
                onClick={() => setTargetPool(pool)}
                className={`whitespace-nowrap shrink-0 rounded-[10px] border py-2.5 text-xs font-medium transition-colors ${
                  selected
                    ? 'border-[#FCA5A5]/60 bg-[#1A1E22] text-[#F3F5F7]'
                    : 'border-[#22262B] bg-[#0B0D0E] text-[#636B75] hover:text-[#949CA6]'
                }`}
              >
                {TARGET_POOL_LABELS[pool]}
              </button>
            );
          })}
        </div>
        <div className="text-xs text-[#949CA6]">PumpPortal Lightning API • connection managed in Wallet</div>
      </AgentConfigSection>

      {/* 4. Risk */}
      <AgentConfigSection title="4. Risk • Position Guardian" accentClass="text-[#FCD34D]">
        <TerminalSwitchRow
          label="Auto Mode • Position Protection"
          checked={fullAutoMode || riskAuto}
          onChange={setRiskAuto}
        />
        <p className="text-xs text-[#949CA6]">
          Risk Auto controls its own protection mode; position and exit events continue through the pipeline regardless
          of this switch.
        </p>
        <div className="grid grid-cols-2 gap-2">
          <TerminalNumberField
            label="Stop Loss (%)"
            value={stopLossPct}
            onChange={setStopLossPct}
            enabled={!fullAutoMode && !riskAuto}
          />
          <TerminalNumberField
            label="Trailing Stop (%)"
            value={trailingStopPct}
            onChange={setTrailingStopPct}
            enabled={!fullAutoMode && !riskAuto}
          />
        </div>
        <TerminalNumberField
          label="Maximum Drawdown Hard Ceiling (%)"
          value={maxDrawdownPct}
          onChange={setMaxDrawdownPct}
        />
        <p className="text-xs text-[#949CA6]">
          QUANT dynamically selects a tighter or wider peak drawdown trigger using momentum, volatility, liquidity
          deterioration and confirmed harvested %. This setting is the absolute ceiling; it is never exceeded. Set 50%
          to allow a runner more room.
        </p>
        <TerminalSwitchRow
          label="Emergency Exit"
          checked={emergencyExit}
          onChange={setEmergencyExit}
          enabled={!fullAutoMode && !riskAuto}
        />
      </AgentConfigSection>

      {/* 5. Bank */}
      <AgentConfigSection title="5. Bank • Treasury & Compounding" accentClass="text-[#86EFAC]">
        <TerminalSwitchRow
          label="Auto Mode • Exit & Treasury"
          checked={fullAutoMode || bankAuto}
          onChange={setBankAuto}
        />
        <p className="text-xs text-[#949CA6]">
          Bank Auto controls treasury automation; every completed exit is still recorded and handed to Bank regardless
          of this switch.
        </p>
        <TerminalSwitchRow
          label="Auto Harvest • QUANT Dynamic Cumulative Sell"
          checked={autoHarvest}
          onChange={setAutoHarvest}
        />
        <p className="text-xs text-[#949CA6]">
          {autoHarvest
            ? 'QUANT controls cumulative sell targets against the original token amount. Manual Take Profit and Sell % / Signal are locked; RISK protections remain active.'
            : 'Manual harvest mode: configured Take Profit and Sell % / Signal control the one-shot take-profit exit. Stop Loss, trailing stop and emergency protections remain active.'}
        </p>
        <TerminalNumberField
          label="Take Profit (%)"
          value={takeProfitPct}
          onChange={setTakeProfitPct}
          enabled={!fullAutoMode && !autoHarvest}
        />
        <div className="grid grid-cols-2 gap-2.5">
          <TerminalNumberField
            label="Sell % / Signal"
            value={sellPct}
            onChange={setSellPct}
            enabled={!fullAutoMode && !autoHarvest}
          />
          <TerminalNumberField
            label="Reinvest Rate (%)"
            value={reinvestRate}
            onChange={setReinvestRate}
            enabled={!fullAutoMode && !autoCompound}
          />
        </div>
        <TerminalSwitchRow label="Enable Auto-Compound" checked={autoCompound} onChange={setAutoCompound} />
      </AgentConfigSection>

      {/* Actions */}
      <div className="flex flex-col gap-2.5">
        <button
          type="button"
          data-testid="save_settings_button"
          onClick={handleSaveSettings}
          className="w-full rounded-xl bg-[#22C55E] px-4 py-3 text-sm font-bold text-[#0B0D0E] transition-opacity hover:opacity-90"
        >
          Apply Agent Parameters
        </button>

        <button
          type="button"
          data-testid="reset_paper_button"
          onClick={() => {
            resetPaperAccount();
            showFeedback('Paper account reset to $10.00 USD');
          }}
          className="w-full rounded-xl border border-[#EF4444]/45 bg-transparent px-4 py-3 text-sm font-semibold text-[#EF4444] transition-colors hover:bg-[#EF4444]/10"
        >
          Reset Paper Account ($10.00 USD)
        </button>
      </div>

      {/* QuickNode RPC */}
      <AgentConfigSection title="QUICKNODE RPC • ANALYST" accentClass="text-[#C4B5FD]">
        <div className={`text-xs ${quickNodeCredentialsSaved ? 'text-[#22C55E]' : 'text-[#949CA6]'}`}>
          {quickNodeCredentialsSaved
            ? 'QuickNode endpoint saved in browser storage for Analyst RPC calls'
            : 'QuickNode credentials required • Analyst entries remain blocked until configured'}
        </div>
        <label className="flex flex-col gap-1">
          <span className="text-xs font-medium text-[#949CA6]">QuickNode Solana Mainnet HTTPS Endpoint</span>
          <input
            type="url"
            value={quickNodeEndpointInput}
            onChange={(e) => setQuickNodeEndpointInput(e.target.value)}
            placeholder="https://your-endpoint.solana-mainnet.quiknode.pro/<token>/"
            className="w-full rounded-[10px] border border-[#22262B] bg-[#0B0D0E] px-3 py-2 text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
          />
        </label>
        <label className="flex flex-col gap-1">
          <span className="text-xs font-medium text-[#949CA6]">QuickNode x-token (optional if token is in URL path)</span>
          <input
            type="password"
            value={quickNodeTokenInput}
            onChange={(e) => setQuickNodeTokenInput(e.target.value)}
            placeholder="Paste QuickNode x-token or leave blank if included in URL"
            className="w-full rounded-[10px] border border-[#22262B] bg-[#0B0D0E] px-3 py-2 text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
          />
        </label>
        {(() => {
          const ep = quickNodeEndpointInput.trim();
          const tok = quickNodeTokenInput.trim();
          let hasPathToken = false;
          try {
            hasPathToken = ep.startsWith('https://') && new URL(ep).pathname.replace(/\/+/g, '').length > 0;
          } catch {
            hasPathToken = false;
          }
          const canSave = ep.startsWith('https://') && (tok.length > 0 || hasPathToken);
          return (
            <div className="flex gap-2">
              <button
                type="button"
                disabled={!canSave}
                onClick={() => {
                  if (canSave) {
                    saveQuickNodeCredentials(ep, tok);
                    setQuickNodeTokenInput('');
                    setQuickNodeTestResult(null);
                    showFeedback('QuickNode credentials saved');
                  } else {
                    showFeedback('Enter a valid HTTPS endpoint (with path token or x-token)');
                  }
                }}
                className="flex-1 rounded-xl bg-[#22C55E] px-4 py-2.5 text-xs font-bold text-[#0B0D0E] transition-opacity hover:opacity-90 disabled:cursor-not-allowed disabled:opacity-40"
              >
                Save QuickNode Credentials
              </button>
              <button
                type="button"
                disabled={!quickNodeCredentialsSaved || quickNodeTesting}
                onClick={async () => {
                  setQuickNodeTesting(true);
                  const res = await testQuickNodeConnection();
                  setQuickNodeTesting(false);
                  if (res.ok) {
                    const msg = `Connected • Slot ${res.slot}`;
                    setQuickNodeTestResult(msg);
                    showFeedback(msg);
                  } else {
                    const msg = `Failed • ${res.error ?? 'Unknown RPC error'}`;
                    setQuickNodeTestResult(msg);
                    showFeedback(msg);
                  }
                }}
                className="whitespace-nowrap shrink-0 rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3.5 py-2.5 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E] disabled:cursor-not-allowed disabled:opacity-40"
              >
                {quickNodeTesting ? 'Testing...' : 'Test RPC'}
              </button>
            </div>
          );
        })()}
        {quickNodeTestResult && (
          <div
            className={`font-mono text-xs ${
              quickNodeTestResult.startsWith('Connected') ? 'text-[#22C55E]' : 'text-[#EF4444]'
            }`}
          >
            {quickNodeTestResult}
          </div>
        )}
        <p className="text-xs text-[#949CA6]">
          Used only by ANALYST over HTTPS JSON-RPC via the local server proxy. Supports both full QuickNode URL path
          tokens and x-token header authentication. Jupiter remains reserved for RISK.
        </p>
      </AgentConfigSection>

      {/* Jupiter API */}
      <AgentConfigSection title="JUPITER API • RISK ONLY" accentClass="text-[#C4B5FD]">
        <div className={`text-xs ${jupiterApiKeySaved ? 'text-[#22C55E]' : 'text-[#949CA6]'}`}>
          {jupiterApiKeySaved
            ? 'API key saved in browser storage • Free tier target: 1 request/second'
            : 'No Jupiter API key saved • RISK requires a key to poll Jupiter markets'}
        </div>
        <label className="flex flex-col gap-1">
          <span className="text-xs font-medium text-[#949CA6]">Jupiter Server API Key</span>
          <input
            type="password"
            value={jupiterApiKeyInput}
            onChange={(e) => setJupiterApiKeyInput(e.target.value)}
            placeholder={jupiterApiKeySaved ? 'Enter a new key to replace saved key' : 'Paste Jupiter API key'}
            className="w-full rounded-[10px] border border-[#22262B] bg-[#0B0D0E] px-3 py-2 text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
          />
        </label>
        <button
          type="button"
          disabled={!jupiterApiKeyInput.trim()}
          onClick={() => {
            const key = jupiterApiKeyInput.trim();
            if (key) {
              saveJupiterApiKey(key);
              setJupiterApiKeyInput('');
              showFeedback('Jupiter API key saved');
            }
          }}
          className="w-full rounded-xl bg-[#22C55E] px-4 py-2.5 text-sm font-bold text-[#0B0D0E] transition-opacity hover:opacity-90 disabled:cursor-not-allowed disabled:opacity-40"
        >
          Save Jupiter API Key
        </button>
        <p className="text-xs text-[#949CA6]">
          Stored locally in your browser and sent in the x-api-key header exclusively by RISK through the local proxy.
          Do not share it or commit it to GitHub.
        </p>
      </AgentConfigSection>
    </div>
  );
};
