import React, { useState } from 'react';
import { AgentLogEntity, AnalystAuditRecord, AnalystDecision } from '../types/agent';
import { useTrading } from '../context/TradingContext';
import { TerminalCard, TokenAvatar } from '../components/TerminalComponents';

function compact(value: number): string {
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

const Metric: React.FC<{ label: string; value: string }> = ({ label, value }) => (
  <div className="flex flex-col gap-0.5">
    <span className="text-[11px] text-[#636B75]">{label}</span>
    <span className="font-mono text-xs font-semibold text-[#F3F5F7]">{value}</span>
  </div>
);

const AnalystAuditCard: React.FC<{
  audit: AnalystAuditRecord;
  timeLabel: string;
  onCopyMint: (mint: string) => void;
}> = ({ audit, timeLabel, onCopyMint }) => {
  const badgeMap: Record<AnalystDecision, { text: string; fg: string; bg: string }> = {
    [AnalystDecision.PASS]: { text: 'LOLOS', fg: 'text-[#22C55E]', bg: 'bg-[#22C55E]/15' },
    [AnalystDecision.REJECTED]: { text: 'DITOLAK', fg: 'text-[#EF4444]', bg: 'bg-[#EF4444]/15' },
    [AnalystDecision.PENDING]: { text: 'PENDING', fg: 'text-[#F59E0B]', bg: 'bg-[#F59E0B]/15' },
    [AnalystDecision.SKIPPED]: { text: 'SKIP', fg: 'text-[#636B75]', bg: 'bg-[#1A1E22]' },
  };
  const badge = badgeMap[audit.decision];

  return (
    <TerminalCard>
      <div className="flex flex-col gap-2.5 p-3.5">
        <div className="flex items-center justify-between gap-2">
          <div className="flex min-w-0 flex-1 items-center gap-2.5">
            <TokenAvatar
              imageUrl={audit.imageUrl}
              tokenName={audit.tokenName || audit.symbol}
              sizeClass="h-9.5 w-9.5 text-sm"
            />
            <div className="min-w-0 flex-1">
              <div className="truncate text-sm font-bold text-[#F3F5F7]">
                {(audit.tokenName && audit.tokenName.trim()) || audit.symbol} • {audit.symbol} • {audit.pool}
              </div>
              <div className="flex items-center gap-1.5 text-[11px]">
                <button
                  type="button"
                  onClick={() => onCopyMint(audit.mint)}
                  className="font-mono text-[#C4B5FD] hover:underline"
                >
                  {audit.mint.slice(0, 8)}…{audit.mint.slice(-6)}
                </button>
                <span className="text-[#636B75]">• {timeLabel}</span>
              </div>
            </div>
          </div>
          <span
            className={`whitespace-nowrap shrink-0 rounded-[7px] px-2.5 py-1 text-xs font-bold ${badge.bg} ${badge.fg}`}
          >
            {badge.text}
          </span>
        </div>

        <div className="grid grid-cols-3 gap-2">
          <Metric label="Security" value={audit.riskLevel} />
          <Metric label="Score" value={audit.riskScore != null ? audit.riskScore.toFixed(0) : '—'} />
          <Metric
            label="Top 10"
            value={audit.top10HoldersPct != null ? `${audit.top10HoldersPct.toFixed(1)}%` : '—'}
          />
          <Metric label="Dev" value={audit.devHoldingPct != null ? `${audit.devHoldingPct.toFixed(1)}%` : '—'} />
          <Metric label="Insider" value={audit.insiderPct != null ? `${audit.insiderPct.toFixed(1)}%` : '—'} />
          <Metric label="Liquidity" value={audit.liquidityUsd != null ? `$${compact(audit.liquidityUsd)}` : '—'} />
          <Metric
            label="Market Cap / FDV"
            value={audit.marketCapUsd != null ? `USD ${compact(audit.marketCapUsd)}` : '—'}
          />
          <Metric label="Regime" value={audit.marketRegime ?? 'Collecting'} />
          <Metric
            label="P(profit)"
            value={audit.probabilityProfit != null ? `${(audit.probabilityProfit * 100).toFixed(1)}%` : '—'}
          />
          <Metric
            label="P(loss)"
            value={audit.probabilityLoss != null ? `${(audit.probabilityLoss * 100).toFixed(1)}%` : '—'}
          />
          <Metric label="Order flow" value={audit.orderFlowAvailable ? 'Available' : 'Not connected'} />
          <Metric
            label="Net EV"
            value={
              audit.expectedNetReturnPct != null
                ? `${audit.expectedNetReturnPct >= 0 ? '+' : ''}${audit.expectedNetReturnPct.toFixed(2)}%`
                : '—'
            }
          />
          <Metric
            label="Confidence"
            value={audit.quantConfidence != null ? `${(audit.quantConfidence * 100).toFixed(0)}%` : '—'}
          />
        </div>

        <div className="flex flex-col gap-1">
          {audit.reasons.map((reason, idx) => (
            <div
              key={idx}
              className={`text-xs ${audit.decision === AnalystDecision.REJECTED ? 'text-[#EF4444]' : 'text-[#949CA6]'}`}
            >
              • {reason}
            </div>
          ))}
        </div>
      </div>
    </TerminalCard>
  );
};

const IntelligenceMetric: React.FC<{ label: string; value: string; className?: string }> = ({
  label,
  value,
  className = '',
}) => (
  <div className={`rounded-[10px] border border-[#22262B] bg-[#14171A] p-3 ${className}`}>
    <div className="text-[11px] text-[#636B75]">{label}</div>
    <div className="mt-1 font-mono text-sm font-bold text-[#F3F5F7]">{value}</div>
  </div>
);

const IntelligenceSectionTitle: React.FC<{ title: string; subtitle: string }> = ({ title, subtitle }) => (
  <div className="mb-2 flex flex-col gap-0.5">
    <div className="text-xs font-bold tracking-wide text-[#C4B5FD]">{title}</div>
    <div className="text-xs text-[#949CA6]">{subtitle}</div>
  </div>
);

const MarketIntelligenceDashboard: React.FC<{
  audits: AnalystAuditRecord[];
  logs: AgentLogEntity[];
}> = ({ audits, logs }) => {
  const latest = audits[0] ?? null;
  const quantLogs = logs.filter((l) => l.message.toLowerCase().includes('quant'));
  const regimeLogs = logs.filter((l) => l.message.toLowerCase().includes('market regime'));
  const backtestLogs = quantLogs.filter(
    (l) => l.message.toLowerCase().includes('backtest') || l.message.toLowerCase().includes('champion')
  );
  const latestQuant = quantLogs[0]?.message ?? null;
  const latestBacktest = backtestLogs[0]?.message ?? null;

  const brier = latestQuant?.match(/Brier=([0-9.]+)/i)?.[1] ?? null;
  const sampleCount = latestQuant?.match(/calibration n=(\d+)/i)?.[1] ?? null;
  const backtestCount = latestQuant?.match(/backtest n=(\d+)/i)?.[1] ?? null;
  const profitFactor = latestQuant?.match(/PF=([0-9.]+)/i)?.[1] ?? null;
  const champion = latestBacktest?.match(/champion ([^•]+)/i)?.[1]?.trim() ?? null;

  const visible = [...quantLogs.slice(0, 3), ...regimeLogs.slice(0, 3)]
    .sort((a, b) => b.timestampMillis - a.timestampMillis)
    .slice(0, 6);

  return (
    <div className="flex flex-col gap-4">
      <div>
        <IntelligenceSectionTitle title="LIVE MARKET SNAPSHOT" subtitle="Data terbaru dari proses ANALYST" />
        <div className="grid grid-cols-3 gap-2">
          <IntelligenceMetric label="REGIME" value={latest?.marketRegime ?? 'Menunggu data'} />
          <IntelligenceMetric
            label="P(PROFIT)"
            value={latest?.probabilityProfit != null ? `${(latest.probabilityProfit * 100).toFixed(1)}%` : '—'}
          />
          <IntelligenceMetric
            label="P(LOSS)"
            value={latest?.probabilityLoss != null ? `${(latest.probabilityLoss * 100).toFixed(1)}%` : '—'}
          />
        </div>
        <div className="mt-2 grid grid-cols-2 gap-2">
          <IntelligenceMetric
            label="NET EV"
            value={
              latest?.expectedNetReturnPct != null
                ? `${latest.expectedNetReturnPct >= 0 ? '+' : ''}${latest.expectedNetReturnPct.toFixed(2)}%`
                : '—'
            }
          />
          <IntelligenceMetric
            label="CONFIDENCE"
            value={latest?.quantConfidence != null ? `${(latest.quantConfidence * 100).toFixed(0)}%` : '—'}
          />
        </div>
      </div>

      <div>
        <IntelligenceSectionTitle
          title="MODEL CALIBRATION"
          subtitle="Confidence support dan akurasi probabilitas"
        />
        <div className="grid grid-cols-2 gap-2">
          <IntelligenceMetric label="SAMPLES" value={sampleCount ?? 'Belum ada'} />
          <IntelligenceMetric label="BRIER SCORE" value={brier ?? 'Belum ada'} />
        </div>
        <p className="mt-2 text-xs text-[#949CA6]">
          Brier Score makin rendah makin baik. Nilai belum tersedia sampai prediksi memiliki hasil yang bisa
          dievaluasi.
        </p>
      </div>

      <div>
        <IntelligenceSectionTitle
          title="BACKTEST & TOURNAMENT"
          subtitle="Hasil replay historis lokal; bukan jaminan performa live"
        />
        <div className="grid grid-cols-2 gap-2">
          <IntelligenceMetric label="BACKTEST N" value={backtestCount ?? 'Belum ada'} />
          <IntelligenceMetric label="PROFIT FACTOR" value={profitFactor ?? 'Belum ada'} />
        </div>
        <IntelligenceMetric label="CHAMPION" value={champion ?? 'Belum terpilih'} className="mt-2" />
        <p className="mt-2 text-xs text-[#949CA6]">
          Champion/challenger saat ini merupakan hasil evaluasi internal yang dicatat engine; promosi strategi
          otomatis ke trading live belum diaktifkan.
        </p>
      </div>

      <div>
        <IntelligenceSectionTitle title="LATEST ENGINE SIGNALS" subtitle="QUANT dan MARKET REGIME" />
        {visible.length === 0 ? (
          <div className="rounded-xl border border-[#22262B] bg-[#14171A] p-3.5 text-xs text-[#949CA6]">
            Menunggu aktivitas agent. Dashboard tetap bisa dibuka tanpa coin atau log.
          </div>
        ) : (
          <div className="flex flex-col gap-2">
            {visible.map((log) => (
              <div
                key={log.id}
                className="flex flex-col gap-1 rounded-[10px] border border-[#22262B] bg-[#14171A] p-3"
              >
                <span className="text-[11px] font-bold text-[#C4B5FD]">
                  {log.agentName} • {log.level}
                </span>
                <span className="text-xs text-[#F3F5F7]">{log.message}</span>
                <span className="font-mono text-[11px] text-[#636B75]">{formatHms(log.timestampMillis)}</span>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
};

export const AnalystScreen: React.FC = () => {
  const { analystAudits, logsState, showFeedback } = useTrading();
  const [selectedSection, setSelectedSection] = useState<0 | 1>(0);

  const handleCopyMint = async (mint: string) => {
    try {
      await navigator.clipboard.writeText(mint);
      showFeedback('Address copied');
    } catch {
      showFeedback(mint);
    }
  };

  return (
    <div className="flex flex-col gap-3">
      <div className="flex items-center justify-between gap-2">
        <div>
          <h1 className="text-lg font-bold text-[#F3F5F7]">NATIVE ANALYST</h1>
          <p className="text-xs text-[#949CA6]">QuickNode Security + PumpSwap market • batched RPC</p>
        </div>
        <span className="whitespace-nowrap shrink-0 rounded-lg border border-[#22262B] bg-[#14171A] px-2.5 py-1.5 font-mono text-xs font-bold text-[#C4B5FD]">
          {analystAudits.length} / 50
        </span>
      </div>

      <div className="grid grid-cols-2 gap-2">
        {(['COIN AUDITS', 'MARKET INTELLIGENCE'] as const).map((label, idx) => {
          const active = selectedSection === idx;
          return (
            <button
              key={label}
              type="button"
              onClick={() => setSelectedSection(idx as 0 | 1)}
              className={`whitespace-nowrap shrink-0 rounded-[9px] border px-2 py-2.5 text-xs font-bold transition-colors ${
                active
                  ? 'border-[#C4B5FD] bg-[#C4B5FD]/15 text-[#C4B5FD]'
                  : 'border-[#22262B] bg-[#14171A] text-[#949CA6] hover:text-[#F3F5F7]'
              }`}
            >
              {label}
            </button>
          );
        })}
      </div>

      {selectedSection === 1 ? (
        <MarketIntelligenceDashboard audits={analystAudits} logs={logsState} />
      ) : analystAudits.length === 0 ? (
        <div className="rounded-[14px] border border-[#22262B] bg-[#14171A] p-4.5">
          <div className="text-sm font-semibold text-[#F3F5F7]">Belum ada hasil audit</div>
          <p className="mt-1.5 text-xs text-[#949CA6]">
            Saat PumpPortal mendeteksi migrasi ke PumpSwap, hasil Security Engine dan data market akan muncul di sini.
          </p>
        </div>
      ) : (
        <div className="flex flex-col gap-2.5">
          {analystAudits.map((audit) => (
            <AnalystAuditCard
              key={audit.mint}
              audit={audit}
              timeLabel={formatHms(audit.checkedAtMillis)}
              onCopyMint={handleCopyMint}
            />
          ))}
        </div>
      )}
    </div>
  );
};
