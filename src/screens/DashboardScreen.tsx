import React, { useEffect, useState } from 'react';
import { Bolt, Landmark, Radar, Shield, ShieldCheck } from 'lucide-react';
import { AgentStatus, TIMEFRAME_META, Timeframe } from '../types/agent';
import { useTrading } from '../context/TradingContext';
import { AgentRowCard, ModeTogglePill, PortfolioPerformanceChart } from '../components/TerminalComponents';

function formatTrimmed(value: number): string {
  if (value % 1 === 0) return String(Math.trunc(value));
  return value.toFixed(2).replace(/\.?0+$/, '');
}

function buildAnalystSummary(top10: number, mintOff: boolean, freezeOff: boolean): string {
  const authLabel =
    mintOff && freezeOff ? 'mint/freeze off' : mintOff ? 'mint off' : freezeOff ? 'freeze off' : 'auth open';
  return `top 10 < ${formatTrimmed(top10)}% • ${authLabel}`;
}

function formatUsd(val: number): string {
  return new Intl.NumberFormat('en-US', {
    style: 'currency',
    currency: 'USD',
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }).format(val);
}

function formatClock(ms: number): string {
  const d = new Date(ms);
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  const ss = String(d.getSeconds()).padStart(2, '0');
  return `${hh}:${mm}:${ss}`;
}

export const DashboardScreen: React.FC<{ onNavigateToSettings: () => void }> = ({ onNavigateToSettings }) => {
  const { dashboardState, selectTimeframe, toggleTradingMode, toggleEngineService } = useTrading();
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    const id = setInterval(() => setNowMs(Date.now()), 1000);
    return () => clearInterval(id);
  }, []);

  const state = dashboardState;
  const journeyPosition = state.activePositions[0] ?? state.closedPositions[0] ?? null;
  const latestClosed = state.closedPositions[0] ?? null;
  const isPositive = state.totalPnlUsd >= 0;
  const pnlArrow = isPositive ? '▲' : '▼';
  const absPnlUsd = Math.abs(state.totalPnlUsd);
  const absPnlPct = Math.abs(state.totalPnlPct);

  const orch = state.orchestratorStatus;
  const runningCount = [
    orch.scoutStatus,
    orch.analystStatus,
    orch.sniperStatus,
    orch.riskStatus,
    orch.bankStatus,
  ].filter((s) => s !== AgentStatus.IDLE).length;

  const cfg = state.config;
  const timeframes: Timeframe[] = [
    Timeframe.LIVE,
    Timeframe.ONE_HOUR,
    Timeframe.FOUR_HOURS,
    Timeframe.ONE_DAY,
    Timeframe.ONE_WEEK,
    Timeframe.ALL,
  ];

  return (
    <div className="flex flex-col gap-3">
      {/* Top Row: Network & free cash + Live Clock + Mode Toggle */}
      <div className="flex flex-col gap-2.5">
        <div className="flex items-center justify-between text-xs">
          <span className="font-mono text-[#949CA6]">
            solana • {state.wallet.solBalance.toFixed(2)} SOL free cash
          </span>
          <span data-testid="live_clock" className="font-mono text-[#636B75]">
            {formatClock(nowMs)}
          </span>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-2">
          <ModeTogglePill isLiveMode={cfg.isLiveMode} onToggle={toggleTradingMode} />

          <button
            type="button"
            data-testid="engine_arm_toggle"
            onClick={toggleEngineService}
            className={`inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-2xl border px-2.5 py-1.5 text-[11px] font-semibold transition-colors ${
              orch.isRunning
                ? 'border-[#22C55E]/35 bg-[#22C55E]/12 text-[#22C55E]'
                : 'border-[#22262B] bg-[#14171A] text-[#949CA6] hover:border-[#2F363E]'
            }`}
          >
            <span
              className={`h-1.5 w-1.5 rounded-full ${orch.isRunning ? 'bg-[#22C55E]' : 'bg-[#636B75]'}`}
            />
            <span>{orch.isRunning ? 'ARMED' : 'STANDBY'}</span>
          </button>
        </div>
      </div>

      {/* Balance Display */}
      <div className="pt-0.5">
        <div
          data-testid="portfolio_balance_text"
          className="font-mono text-4xl font-bold tracking-tight text-[#F3F5F7]"
        >
          {formatUsd(state.totalBalanceUsd)}
        </div>
        <div className="mt-1.5 flex items-center gap-2">
          <span
            className={`font-mono text-xs font-semibold ${isPositive ? 'text-[#22C55E]' : 'text-[#EF4444]'}`}
          >
            {pnlArrow} {formatUsd(absPnlUsd)} ({absPnlPct.toFixed(2)}%)
          </span>
          <span className="rounded-lg border border-[#22262B] bg-[#1A1E22] px-2 py-0.5 font-mono text-[11px] font-medium text-[#F3F5F7]">
            {state.multiplier.toFixed(2)}x
          </span>
        </div>
      </div>

      {/* Portfolio Chart + Timeframe Pills */}
      <div className="flex flex-col gap-2.5">
        <PortfolioPerformanceChart points={state.chartPoints} isPositive={isPositive} />

        <div className="flex items-center gap-1.5 overflow-x-auto pb-0.5">
          {timeframes.map((tf) => {
            const selected = tf === state.selectedTimeframe;
            return (
              <button
                key={tf}
                type="button"
                data-testid={`timeframe_${tf}`}
                onClick={() => selectTimeframe(tf)}
                className={`whitespace-nowrap shrink-0 rounded-[10px] border px-3 py-1.5 font-mono text-xs font-medium transition-colors ${
                  selected
                    ? tf === Timeframe.LIVE
                      ? 'border-[#22C55E]/45 bg-[#1A1E22] text-[#22C55E]'
                      : 'border-[#22C55E]/45 bg-[#1A1E22] text-[#F3F5F7]'
                    : 'border-[#22262B] bg-[#14171A] text-[#636B75] hover:text-[#949CA6]'
                }`}
              >
                {TIMEFRAME_META[tf].label}
              </button>
            );
          })}
        </div>
      </div>

      {/* Agents Header */}
      <div className="flex items-center justify-between pt-1.5">
        <h2 className="text-lg font-semibold text-[#F3F5F7]">Agents</h2>
        <button
          type="button"
          onClick={toggleEngineService}
          className="whitespace-nowrap shrink-0 rounded-xl border border-[#22262B] bg-[#14171A] px-2.5 py-1 text-xs font-medium transition-colors hover:border-[#2F363E]"
        >
          <span className={orch.isRunning ? 'text-[#22C55E]' : 'text-[#949CA6]'}>
            {orch.isRunning ? `${runningCount} running` : '0 running • tap to start'}
          </span>
        </button>
      </div>

      {/* 5 Stacked Agent Cards */}
      <div className="flex flex-col gap-2">
        <AgentRowCard
          testId="agent_card_scout"
          title="Scout"
          summary={cfg.scoutAutoEnabled ? 'AUTO • PumpPortal migration feed' : 'MANUAL • monitoring paused'}
          status={orch.scoutStatus}
          icon={<Radar className="h-[19px] w-[19px]" />}
          iconTintClass="text-[#7DD3FC]"
          iconContainerClass="bg-[#7DD3FC]/12"
          onClick={onNavigateToSettings}
        />
        <AgentRowCard
          testId="agent_card_analyst"
          title="Analyst"
          summary={
            cfg.analystAutoEnabled
              ? 'AUTO • QuickNode Security + PumpSwap market'
              : `MANUAL • ${buildAnalystSummary(cfg.maxTop10HoldersPct, cfg.requireMintDisabled, cfg.requireFreezeDisabled)}`
          }
          status={orch.analystStatus}
          icon={<ShieldCheck className="h-[19px] w-[19px]" />}
          iconTintClass="text-[#C4B5FD]"
          iconContainerClass="bg-[#C4B5FD]/12"
          tokenName={journeyPosition?.tokenName ?? journeyPosition?.symbol}
          tokenImageUrl={journeyPosition?.tokenImageUrl}
          onClick={onNavigateToSettings}
        />
        <AgentRowCard
          testId="agent_card_sniper"
          title="Sniper"
          summary={
            cfg.autoSizingEnabled
              ? 'AUTO • adaptive entry sizing'
              : `MANUAL • ${formatTrimmed(cfg.tradeSizeSol)} SOL / trade • max ${cfg.maxConcurrentPositions} pos`
          }
          status={orch.sniperStatus}
          icon={<Bolt className="h-[19px] w-[19px]" />}
          iconTintClass="text-[#FCA5A5]"
          iconContainerClass="bg-[#FCA5A5]/12"
          tokenName={journeyPosition?.tokenName ?? journeyPosition?.symbol}
          tokenImageUrl={journeyPosition?.tokenImageUrl}
          onClick={onNavigateToSettings}
        />
        <AgentRowCard
          testId="agent_card_risk"
          title="Risk"
          summary={
            cfg.riskAutoEnabled
              ? 'AUTO • automatic position protection'
              : state.activePositions[0]
              ? `MANUAL • tracking ${state.activePositions[0].symbol} • ${
                  state.activePositions[0].pnlPct >= 0 ? '+' : ''
                }${state.activePositions[0].pnlPct.toFixed(2)}% unrealized`
              : `MANUAL • TP +${Math.trunc(cfg.takeProfitPct)}% • SL -${Math.trunc(
                  cfg.stopLossPct
                )}% • trail ${Math.trunc(cfg.trailingStopPct)}%`
          }
          status={orch.riskStatus}
          icon={<Shield className="h-[19px] w-[19px]" />}
          iconTintClass="text-[#FCD34D]"
          iconContainerClass="bg-[#FCD34D]/12"
          tokenName={journeyPosition?.tokenName ?? journeyPosition?.symbol}
          tokenImageUrl={journeyPosition?.tokenImageUrl}
          onClick={onNavigateToSettings}
        />
        <AgentRowCard
          testId="agent_card_bank"
          title="Bank"
          summary={
            cfg.bankAutoEnabled
              ? 'AUTO • treasury automation'
              : latestClosed
              ? `MANUAL • last realized ${latestClosed.pnlSol >= 0 ? '+' : ''}${latestClosed.pnlSol.toFixed(
                  3
                )} SOL • ${latestClosed.pnlPct >= 0 ? '+' : ''}${latestClosed.pnlPct.toFixed(1)}%`
              : `MANUAL • sell ${Math.trunc(cfg.sellPercentagePerSignal)}% • compound ${
                  cfg.autoCompoundEnabled ? 'on' : 'off'
                }`
          }
          status={orch.bankStatus}
          icon={<Landmark className="h-[19px] w-[19px]" />}
          iconTintClass="text-[#86EFAC]"
          iconContainerClass="bg-[#86EFAC]/12"
          tokenName={journeyPosition?.tokenName ?? journeyPosition?.symbol}
          tokenImageUrl={journeyPosition?.tokenImageUrl}
          onClick={onNavigateToSettings}
        />
      </div>
    </div>
  );
};
