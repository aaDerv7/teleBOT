import React, { useState } from 'react';
import { Copy, Layers, Terminal, Trash2 } from 'lucide-react';
import {
  AgentLogEntity,
  PositionEntity,
  PositionStatus,
  TradeExecutionEntity,
  TradeSnapshotInfo,
} from '../types/agent';
import { useTrading } from '../context/TradingContext';
import { TerminalCard, TokenAvatar } from '../components/TerminalComponents';

function formatCompactNumber(value: number): string {
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(2)}M`;
  if (value >= 1_000) return `${(value / 1_000).toFixed(1)}K`;
  return value.toFixed(0);
}

function formatHms(ms: number): string {
  const d = new Date(ms);
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(
    d.getSeconds()
  ).padStart(2, '0')}`;
}

const ForensicMetric: React.FC<{ label: string; value: string }> = ({ label, value }) => (
  <div className="flex items-start justify-between gap-3 text-xs">
    <span className="text-[#636B75]">{label}</span>
    <span className="text-right font-mono font-medium text-[#F3F5F7]">{value}</span>
  </div>
);

const ActivePositionCard: React.FC<{
  position: PositionEntity;
  onCopyCa: () => void;
  onPanicSell: () => void;
}> = ({ position, onCopyCa, onPanicSell }) => {
  const isProfit = position.pnlPct >= 0;
  const pnlColor = isProfit ? 'text-[#22C55E]' : 'text-[#EF4444]';
  const isPendingSell = position.status === PositionStatus.PENDING_SELL;

  return (
    <TerminalCard>
      <div className="flex flex-col gap-2.5 p-3.5">
        <div className="flex items-center gap-2.5">
          <TokenAvatar
            imageUrl={position.tokenImageUrl}
            tokenName={position.tokenName || position.symbol}
            sizeClass="h-9.5 w-9.5 text-sm"
          />
          <div className="min-w-0 flex-1">
            <div className="truncate text-sm font-bold text-[#F3F5F7]">
              {(position.tokenName && position.tokenName.trim()) || position.symbol}
            </div>
            <div className="truncate text-xs text-[#949CA6]">{position.symbol}</div>
          </div>
          <span className={`font-mono text-sm font-bold ${pnlColor}`}>
            {position.pnlPct >= 0 ? '+' : ''}
            {position.pnlPct.toFixed(2)}%
          </span>
        </div>

        <div className="flex items-center gap-1.5">
          <span className="rounded-md border border-[#22262B] bg-[#1A1E22] px-2 py-0.5 text-[11px] font-medium text-[#949CA6]">
            {position.pool}
          </span>
          <span
            className={`rounded-md px-2 py-0.5 text-[11px] font-semibold ${
              position.isPaper ? 'bg-[#22C55E]/12 text-[#22C55E]' : 'bg-[#F59E0B]/12 text-[#F59E0B]'
            }`}
          >
            {position.isPaper ? 'PAPER' : 'LIVE'}
          </span>
          <span className={`ml-auto font-mono text-xs font-semibold ${pnlColor}`}>
            {position.pnlSol >= 0 ? '+' : ''}
            {position.pnlSol.toFixed(3)} SOL
          </span>
        </div>

        <div className="flex items-center justify-between text-xs text-[#636B75]">
          <span className="font-mono">
            {position.contractAddress.slice(0, 10)}...{position.contractAddress.slice(-8)}
          </span>
          <button
            type="button"
            onClick={onCopyCa}
            className="rounded-md p-1.5 text-[#949CA6] hover:bg-[#1A1E22] hover:text-[#F3F5F7]"
            aria-label="Copy Contract Address"
          >
            <Copy className="h-3.5 w-3.5" />
          </button>
        </div>

        <div className="grid grid-cols-3 gap-2">
          <div>
            <div className="text-[11px] text-[#636B75]">Entry MC</div>
            <div className="font-mono text-xs font-medium text-[#F3F5F7]">
              ${formatCompactNumber(position.entryMarketCapUsd)}
            </div>
          </div>
          <div>
            <div className="text-[11px] text-[#636B75]">Current MC</div>
            <div className="font-mono text-xs font-medium text-[#F3F5F7]">
              ${formatCompactNumber(position.currentMarketCapUsd)}
            </div>
          </div>
          <div>
            <div className="text-[11px] text-[#636B75]">Size</div>
            <div className="font-mono text-xs font-medium text-[#F3F5F7]">
              {position.investedSol.toFixed(4)} SOL
            </div>
          </div>
        </div>

        <div className="font-mono text-[11px] text-[#949CA6]">
          {position.initialTokenAmount != null && position.initialTokenAmount > 0
            ? `HARVEST • SOLD ${position.cumulativeSoldPct.toFixed(1)}% • REMAINING ${position.remainingPct.toFixed(
                1
              )}% • TARGET ${position.lastQuantSellTargetPct.toFixed(1)}%`
            : 'HARVEST • WAITING FOR CONFIRMED BUY TOKEN AMOUNT'}
        </div>

        <button
          type="button"
          disabled={isPendingSell}
          data-testid={`panic_sell_${position.id}`}
          onClick={onPanicSell}
          className="w-full rounded-[10px] border border-[#EF4444]/55 bg-[#EF4444]/12 py-2.5 text-sm font-semibold text-[#EF4444] transition-colors hover:bg-[#EF4444]/20 disabled:opacity-50"
        >
          {isPendingSell ? 'Closing...' : 'Panic Sell'}
        </button>
      </div>
    </TerminalCard>
  );
};

const ExecutionLedgerRow: React.FC<{ execution: TradeExecutionEntity }> = ({ execution }) => {
  const isBuy = execution.side.toUpperCase() === 'BUY';
  return (
    <div className="flex flex-col gap-1 border-b border-[#22262B]/60 py-2 last:border-b-0">
      <div className="flex items-center justify-between text-[11px]">
        <span className={`font-bold ${isBuy ? 'text-[#22C55E]' : 'text-[#EF4444]'}`}>
          {execution.side} • {execution.mode} • {execution.status}
        </span>
        <span className="font-mono text-[#636B75]">{formatHms(execution.timestampMillis)}</span>
      </div>
      <ForensicMetric label="Requested" value={`${execution.requestedAmountSol.toFixed(6)} SOL`} />
      {execution.walletDeltaSol != null && (
        <ForensicMetric
          label="Wallet delta"
          value={`${execution.walletDeltaSol >= 0 ? '+' : ''}${execution.walletDeltaSol.toFixed(8)} SOL`}
        />
      )}
      {execution.networkFeeSol != null && (
        <ForensicMetric label="Fee" value={`${execution.networkFeeSol.toFixed(8)} SOL`} />
      )}
      {execution.tokenAmountDelta != null && (
        <ForensicMetric
          label="Token delta"
          value={`${execution.tokenAmountDelta >= 0 ? '+' : ''}${execution.tokenAmountDelta.toFixed(9)}`}
        />
      )}
      {execution.transactionSignature && (
        <ForensicMetric
          label="Signature"
          value={`${execution.transactionSignature.slice(0, 8)}…${execution.transactionSignature.slice(-8)}`}
        />
      )}
      {execution.notes && <div className="text-xs text-[#636B75]">{execution.notes}</div>}
    </div>
  );
};

const ClosedPositionRow: React.FC<{
  position: PositionEntity;
  executions: TradeExecutionEntity[];
  snapshot?: TradeSnapshotInfo;
}> = ({ position, executions, snapshot }) => {
  const [expanded, setExpanded] = useState(false);
  const lastSell =
    executions
      .filter((e) => e.side.toUpperCase() === 'SELL')
      .sort((a, b) => b.timestampMillis - a.timestampMillis)[0] ?? null;

  const orderedExecutions = [...executions].sort((a, b) =>
    a.timestampMillis !== b.timestampMillis ? a.timestampMillis - b.timestampMillis : a.id - b.id
  );
  const isProfit = position.pnlSol >= 0;
  const pnlColor = isProfit ? 'text-[#22C55E]' : 'text-[#EF4444]';
  const ts = position.closedAtMillis ?? position.openedAtMillis;

  return (
    <TerminalCard>
      <div className="flex flex-col gap-2 px-3.5 py-2.5">
        <button
          type="button"
          onClick={() => setExpanded((e) => !e)}
          className="flex w-full items-center justify-between gap-2 text-left"
        >
          <div className="flex min-w-0 flex-1 items-center gap-2">
            <TokenAvatar
              imageUrl={position.tokenImageUrl}
              tokenName={position.tokenName || position.symbol}
              sizeClass="h-7.5 w-7.5 text-xs"
            />
            <div className="min-w-0 flex-1">
              <div className="truncate text-sm font-semibold text-[#F3F5F7]">
                {(position.tokenName && position.tokenName.trim()) || position.symbol} • {position.symbol} •{' '}
                {position.closeReason ?? 'CLOSED'}
              </div>
              <div className="font-mono text-xs text-[#636B75]">
                {formatHms(ts)} • Entry ${formatCompactNumber(position.entryMarketCapUsd)}
              </div>
            </div>
          </div>
          <div className="shrink-0 text-right font-mono">
            <div className={`text-xs font-semibold ${pnlColor}`}>
              {position.pnlPct >= 0 ? '+' : ''}
              {position.pnlPct.toFixed(1)}%
            </div>
            <div className={`text-[11px] ${pnlColor}`}>
              {position.pnlSol >= 0 ? '+' : ''}
              {position.pnlSol.toFixed(6)} SOL
            </div>
          </div>
        </button>

        <button
          type="button"
          onClick={() => setExpanded((e) => !e)}
          className="text-left text-[11px] font-bold text-[#949CA6] hover:text-[#F3F5F7]"
        >
          {expanded ? 'HIDE TRADE DETAILS ▲' : 'TRADE DETAILS ▼'}
        </button>

        {expanded && (
          <div className="flex flex-col gap-2.5 border-t border-[#22262B] pt-2.5">
            <div className="text-[11px] font-bold text-[#F59E0B]">LAST SELL</div>
            {!lastSell ? (
              <div className="text-xs text-[#636B75]">No SELL execution recorded.</div>
            ) : (
              <div className="flex flex-col gap-1">
                <ForensicMetric label="Time" value={formatHms(lastSell.timestampMillis)} />
                <ForensicMetric label="Mode / Status" value={`${lastSell.mode} • ${lastSell.status}`} />
                {lastSell.walletDeltaSol != null && (
                  <ForensicMetric
                    label="Wallet received"
                    value={`${lastSell.walletDeltaSol >= 0 ? '+' : ''}${lastSell.walletDeltaSol.toFixed(8)} SOL`}
                  />
                )}
                {lastSell.networkFeeSol != null && (
                  <ForensicMetric
                    label={lastSell.mode === 'PAPER' ? 'Estimated fee' : 'Network fee'}
                    value={`${lastSell.networkFeeSol.toFixed(8)} SOL`}
                  />
                )}
                {lastSell.tokenAmountDelta != null && (
                  <ForensicMetric label="Token sold" value={Math.abs(lastSell.tokenAmountDelta).toFixed(9)} />
                )}
                {lastSell.transactionSignature && (
                  <ForensicMetric
                    label="Transaction"
                    value={`${lastSell.transactionSignature.slice(0, 8)}…${lastSell.transactionSignature.slice(-8)}`}
                  />
                )}
                {lastSell.notes && <div className="text-xs text-[#636B75]">{lastSell.notes}</div>}
              </div>
            )}

            <div className="border-t border-[#22262B] pt-2 text-[11px] font-bold text-[#F59E0B]">
              LAST SNAPSHOT INFO
            </div>
            {!snapshot ? (
              <div className="text-xs text-[#636B75]">No lifecycle market snapshot was stored for this trade.</div>
            ) : (
              <div className="flex flex-col gap-1">
                <ForensicMetric label="Snapshot event" value={snapshot.eventType} />
                <ForensicMetric label="Data status" value={snapshot.dataStatus} />
                <ForensicMetric
                  label="Market time"
                  value={snapshot.marketTimestampMillis ? formatHms(snapshot.marketTimestampMillis) : 'N/A'}
                />
                <ForensicMetric label="Captured" value={formatHms(snapshot.capturedAtMillis)} />
                <ForensicMetric
                  label="Market cap"
                  value={
                    snapshot.marketCapUsd != null && snapshot.marketCapUsd > 0
                      ? `$${formatCompactNumber(snapshot.marketCapUsd)}`
                      : 'N/A'
                  }
                />
                <ForensicMetric
                  label="Token price"
                  value={
                    snapshot.marketPriceUsd != null && snapshot.marketPriceUsd > 0
                      ? `$${snapshot.marketPriceUsd.toPrecision(6)}`
                      : 'N/A'
                  }
                />
                <ForensicMetric
                  label="Liquidity"
                  value={
                    snapshot.liquidityUsd != null && snapshot.liquidityUsd > 0
                      ? `$${formatCompactNumber(snapshot.liquidityUsd)}`
                      : 'N/A'
                  }
                />
              </div>
            )}

            <div className="border-t border-[#22262B] pt-2 text-[11px] font-bold text-[#F59E0B]">
              HARVEST &amp; EXIT QUALITY
            </div>
            <div className="flex flex-col gap-1">
              <ForensicMetric
                label="Peak MC"
                value={position.peakMarketCapUsd > 0 ? `$${formatCompactNumber(position.peakMarketCapUsd)}` : 'N/A'}
              />
              <ForensicMetric
                label="Last SELL MC"
                value={
                  position.lastSellMarketCapUsd != null && position.lastSellMarketCapUsd > 0
                    ? `$${formatCompactNumber(position.lastSellMarketCapUsd)}`
                    : 'N/A'
                }
              />
              {position.initialTokenAmount != null && position.initialTokenAmount > 0 ? (
                <>
                  <ForensicMetric label="Cumulative sold" value={`${position.cumulativeSoldPct.toFixed(2)}%`} />
                  <ForensicMetric label="Remaining token" value={`${position.remainingPct.toFixed(2)}%`} />
                </>
              ) : (
                <ForensicMetric label="Harvest tracking" value="Unavailable • no confirmed initial token amount" />
              )}
              {position.profitCaptureEfficiencyPct != null && (
                <ForensicMetric
                  label="Profit capture efficiency"
                  value={`${position.profitCaptureEfficiencyPct.toFixed(1)}%`}
                />
              )}
              {position.missedUpsideSol != null && (
                <ForensicMetric
                  label="Estimated missed upside at peak"
                  value={`${position.missedUpsideSol.toFixed(6)} SOL`}
                />
              )}
            </div>

            <div className="border-t border-[#22262B] pt-2 text-[11px] font-bold text-[#F59E0B]">
              EXECUTION LEDGER
            </div>
            {orderedExecutions.length === 0 ? (
              <div className="text-xs text-[#636B75]">No execution records stored for this trade.</div>
            ) : (
              <div>
                {orderedExecutions.map((exec) => (
                  <ExecutionLedgerRow key={exec.id} execution={exec} />
                ))}
              </div>
            )}
          </div>
        )}
      </div>
    </TerminalCard>
  );
};

const AgentLogRow: React.FC<{ log: AgentLogEntity }> = ({ log }) => {
  const agentColorMap: Record<string, string> = {
    SCOUT: 'text-[#7DD3FC]',
    ANALYST: 'text-[#C4B5FD]',
    SNIPER: 'text-[#FCA5A5]',
    RISK: 'text-[#FCD34D]',
    BANK: 'text-[#86EFAC]',
  };
  const levelColorMap: Record<string, string> = {
    PASS: 'text-[#22C55E]',
    EXEC: 'text-[#22C55E]',
    WARN: 'text-[#F59E0B]',
    ERROR: 'text-[#EF4444]',
  };

  return (
    <TerminalCard>
      <div className="flex flex-col gap-1 px-3 py-2.5">
        <div className="flex items-center justify-between text-[11px]">
          <div className="flex items-center gap-1.5 font-mono">
            <span className={`font-bold ${agentColorMap[log.agentName] ?? 'text-[#949CA6]'}`}>
              [{log.agentName}]
            </span>
            <span className={levelColorMap[log.level] ?? 'text-[#949CA6]'}>{log.level}</span>
          </div>
          <span className="font-mono text-[#636B75]">{formatHms(log.timestampMillis)}</span>
        </div>
        <div className="text-xs text-[#F3F5F7]">{log.message}</div>
      </div>
    </TerminalCard>
  );
};

export const PositionsAndLogsScreen: React.FC = () => {
  const {
    dashboardState,
    logsState,
    executionsState,
    closedSnapshotInfo,
    panicSell,
    clearLogs,
    showFeedback,
  } = useTrading();
  const [selectedTab, setSelectedTab] = useState<0 | 1>(0);

  const activePositions = dashboardState.activePositions;
  const closedPositions = dashboardState.closedPositions;

  const handleCopyCa = async (ca: string) => {
    try {
      await navigator.clipboard.writeText(ca);
    } catch {
      // Ignore clipboard failure
    }
    showFeedback(`Copied CA ${ca.slice(0, 6)}...`);
  };

  return (
    <div className="flex flex-col gap-3">
      {/* Segmented Control */}
      <div className="grid grid-cols-2 rounded-xl border border-[#22262B] bg-[#14171A] p-1">
        <button
          type="button"
          data-testid="tab_positions"
          onClick={() => setSelectedTab(0)}
          className={`whitespace-nowrap shrink-0 rounded-[9px] px-2 py-2.5 text-xs font-semibold transition-colors ${
            selectedTab === 0 ? 'bg-[#1A1E22] text-[#F3F5F7]' : 'text-[#636B75] hover:text-[#949CA6]'
          }`}
        >
          Active Positions ({activePositions.length})
        </button>
        <button
          type="button"
          data-testid="tab_logs"
          onClick={() => setSelectedTab(1)}
          className={`whitespace-nowrap shrink-0 rounded-[9px] px-2 py-2.5 text-xs font-semibold transition-colors ${
            selectedTab === 1 ? 'bg-[#1A1E22] text-[#F3F5F7]' : 'text-[#636B75] hover:text-[#949CA6]'
          }`}
        >
          Live Agent Logs ({logsState.length})
        </button>
      </div>

      {selectedTab === 0 ? (
        activePositions.length === 0 && closedPositions.length === 0 ? (
          <div className="flex flex-col items-center justify-center gap-2 py-16 text-center">
            <Layers className="h-9 w-9 text-[#636B75]" />
            <div className="text-sm font-semibold text-[#F3F5F7]">No Active Positions</div>
            <div className="text-xs text-[#949CA6]">
              Scout and Analyst are monitoring incoming Solana pairs.
            </div>
          </div>
        ) : (
          <div className="flex flex-col gap-2.5">
            {activePositions.map((pos) => (
              <ActivePositionCard
                key={pos.id}
                position={pos}
                onCopyCa={() => void handleCopyCa(pos.contractAddress)}
                onPanicSell={() => panicSell(pos)}
              />
            ))}

            {closedPositions.length > 0 && (
              <>
                <h2 className="pt-2 text-sm font-semibold text-[#949CA6]">Recent Closed Trades</h2>
                {closedPositions.map((closed) => (
                  <ClosedPositionRow
                    key={`closed_${closed.id}`}
                    position={closed}
                    executions={executionsState.filter((e) => e.positionId === closed.id)}
                    snapshot={closedSnapshotInfo[closed.id]}
                  />
                ))}
              </>
            )}
          </div>
        )
      ) : (
        <div className="flex flex-col gap-2">
          {logsState.length > 0 && (
            <div className="flex items-center justify-between pb-1">
              <span className="text-xs text-[#636B75]">Last {logsState.length} pipeline events</span>
              <button
                type="button"
                onClick={clearLogs}
                className="inline-flex items-center gap-1 rounded-lg border border-[#22262B] bg-[#14171A] px-2.5 py-1 text-[11px] font-medium text-[#949CA6] hover:border-[#2F363E] hover:text-[#F3F5F7]"
              >
                <Trash2 className="h-3.5 w-3.5" />
                <span>Clear</span>
              </button>
            </div>
          )}

          {logsState.length === 0 ? (
            <div className="flex flex-col items-center justify-center gap-2 py-16 text-center">
              <Terminal className="h-9 w-9 text-[#636B75]" />
              <div className="text-sm font-semibold text-[#F3F5F7]">No Pipeline Events Yet</div>
              <div className="text-xs text-[#949CA6]">
                Enable the engine to stream live PumpPortal migration events.
              </div>
            </div>
          ) : (
            <div className="flex flex-col gap-1.5">
              {logsState.map((log) => (
                <AgentLogRow key={log.id} log={log} />
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
};
