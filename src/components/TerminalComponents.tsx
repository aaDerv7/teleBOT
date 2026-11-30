import React, { useMemo, useState } from 'react';
import {
  Activity,
  CandlestickChart,
  LayoutDashboard,
  ShieldCheck,
  SlidersHorizontal,
  Wallet,
  X,
} from 'lucide-react';
import { AgentStatus, AppRoute, PortfolioSnapshotEntity } from '../types/agent';

export const TerminalCard: React.FC<{
  children: React.ReactNode;
  onClick?: () => void;
  className?: string;
}> = ({ children, onClick, className = '' }) => {
  const interactive = Boolean(onClick);
  return (
    <div
      onClick={onClick}
      role={interactive ? 'button' : undefined}
      tabIndex={interactive ? 0 : undefined}
      onKeyDown={
        interactive
          ? (e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                onClick?.();
              }
            }
          : undefined
      }
      className={`w-full rounded-[14px] border border-[#22262B] bg-[#14171A] ${
        interactive ? 'cursor-pointer transition-colors hover:border-[#2F363E] hover:bg-[#161A1E]' : ''
      } ${className}`}
    >
      {children}
    </div>
  );
};

export const ModeTogglePill: React.FC<{
  isLiveMode: boolean;
  onToggle: (isLive: boolean) => void;
}> = ({ isLiveMode, onToggle }) => {
  return (
    <div
      data-testid="mode_toggle_pill"
      className="inline-flex items-center rounded-[20px] border border-[#22262B] bg-[#14171A] p-[3px]"
    >
      <button
        type="button"
        data-testid="paper_mode_btn"
        onClick={() => onToggle(false)}
        className={`whitespace-nowrap shrink-0 rounded-[16px] px-3 py-1.5 text-[11px] tracking-wide transition-colors ${
          !isLiveMode
            ? 'bg-[#22C55E]/15 font-bold text-[#22C55E]'
            : 'font-medium text-[#636B75] hover:text-[#949CA6]'
        }`}
      >
        PAPER MODE
      </button>
      <button
        type="button"
        data-testid="live_mode_btn"
        onClick={() => onToggle(true)}
        className={`whitespace-nowrap shrink-0 rounded-[16px] px-3 py-1.5 text-[11px] tracking-wide transition-colors ${
          isLiveMode
            ? 'bg-[#F59E0B]/15 font-bold text-[#F59E0B]'
            : 'font-medium text-[#636B75] hover:text-[#949CA6]'
        }`}
      >
        LIVE MODE
      </button>
    </div>
  );
};

export const AgentStatusBadge: React.FC<{ status: AgentStatus }> = ({ status }) => {
  const styles: Record<AgentStatus, { fg: string; bg: string; border: string; dot: string }> = {
    [AgentStatus.WATCHING]: {
      fg: 'text-[#22C55E]',
      bg: 'bg-[#22C55E]/12',
      border: 'border-[#22C55E]/25',
      dot: 'bg-[#22C55E]',
    },
    [AgentStatus.READY]: {
      fg: 'text-[#7DD3FC]',
      bg: 'bg-[#7DD3FC]/10',
      border: 'border-[#7DD3FC]/25',
      dot: 'bg-[#7DD3FC]',
    },
    [AgentStatus.ARMED]: {
      fg: 'text-[#F59E0B]',
      bg: 'bg-[#F59E0B]/12',
      border: 'border-[#F59E0B]/25',
      dot: 'bg-[#F59E0B]',
    },
    [AgentStatus.IDLE]: {
      fg: 'text-[#636B75]',
      bg: 'bg-[#1A1E22]',
      border: 'border-[#22262B]',
      dot: 'bg-[#636B75]',
    },
  };
  const s = styles[status];

  return (
    <span
      className={`inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-xl border px-2.5 py-1 text-[11px] font-semibold ${s.bg} ${s.border} ${s.fg}`}
    >
      <span className={`h-1.5 w-1.5 rounded-full ${s.dot}`} />
      <span>{status}</span>
    </span>
  );
};

export const TokenAvatar: React.FC<{
  imageUrl?: string | null;
  tokenName: string;
  sizeClass?: string;
}> = ({ imageUrl, tokenName, sizeClass = 'h-7 w-7 text-xs' }) => {
  const [failed, setFailed] = useState(false);
  const initial = (tokenName || 'T').trim().slice(0, 1).toUpperCase();

  return (
    <div
      className={`relative flex shrink-0 items-center justify-center overflow-hidden rounded-full border border-[#22262B] bg-[#1A1E22] font-bold text-[#949CA6] ${sizeClass}`}
    >
      {imageUrl && !failed ? (
        <img
          src={imageUrl}
          alt={`${tokenName} token logo`}
          referrerPolicy="no-referrer"
          onError={() => setFailed(true)}
          className="h-full w-full object-cover"
        />
      ) : (
        <span>{initial}</span>
      )}
    </div>
  );
};

export const AgentRowCard: React.FC<{
  title: string;
  summary: string;
  status: AgentStatus;
  icon: React.ReactNode;
  iconTintClass: string;
  iconContainerClass: string;
  tokenName?: string | null;
  tokenImageUrl?: string | null;
  onClick: () => void;
  testId?: string;
}> = ({
  title,
  summary,
  status,
  icon,
  iconTintClass,
  iconContainerClass,
  tokenName,
  tokenImageUrl,
  onClick,
  testId,
}) => {
  return (
    <TerminalCard onClick={onClick}>
      <div data-testid={testId} className="flex items-center gap-3 px-3.5 py-3">
        <div
          className={`flex h-9.5 w-9.5 shrink-0 items-center justify-center rounded-full ${iconContainerClass} ${iconTintClass}`}
        >
          {icon}
        </div>
        <div className="min-w-0 flex-1">
          <div className="truncate text-sm font-semibold text-[#F3F5F7]">{title}</div>
          <div className="mt-0.5 truncate text-xs text-[#949CA6]">{summary}</div>
        </div>
        {(tokenImageUrl || tokenName) && (
          <TokenAvatar imageUrl={tokenImageUrl} tokenName={tokenName || 'Token'} sizeClass="h-7 w-7 text-xs" />
        )}
        <AgentStatusBadge status={status} />
      </div>
    </TerminalCard>
  );
};

export const PortfolioPerformanceChart: React.FC<{
  points: PortfolioSnapshotEntity[];
  isPositive: boolean;
}> = ({ points, isPositive }) => {
  const lineColor = isPositive ? '#22C55E' : '#EF4444';
  const width = 600;
  const height = 148;

  const { linePath, fillPath, lastPoint } = useMemo(() => {
    const values =
      points.length >= 2
        ? points.map((p) => p.totalValueUsd)
        : [points[0]?.totalValueUsd ?? 10.0, points[0]?.totalValueUsd ?? 10.0];

    const minVal = Math.min(...values);
    const maxVal = Math.max(...values);
    const rawSpan = maxVal - minVal;
    const span = rawSpan > 0.01 ? rawSpan : Math.max(1.0, maxVal * 0.04);
    const paddedMin = minVal - span * 0.15;
    const paddedSpan = maxVal + span * 0.15 - paddedMin;

    const coords = values.map((v, idx) => {
      const x = values.length === 1 ? width : (idx / (values.length - 1)) * width;
      const normY = Math.min(0.95, Math.max(0.05, (v - paddedMin) / paddedSpan));
      const y = height - normY * height;
      return { x, y };
    });

    let d = `M ${coords[0].x.toFixed(2)} ${coords[0].y.toFixed(2)}`;
    for (let i = 0; i < coords.length - 1; i++) {
      const p0 = coords[i];
      const p1 = coords[i + 1];
      const ctrlX = (p0.x + p1.x) / 2;
      d += ` C ${ctrlX.toFixed(2)} ${p0.y.toFixed(2)}, ${ctrlX.toFixed(2)} ${p1.y.toFixed(2)}, ${p1.x.toFixed(2)} ${p1.y.toFixed(2)}`;
    }
    const last = coords[coords.length - 1];
    const fill = `${d} L ${last.x.toFixed(2)} ${height} L ${coords[0].x.toFixed(2)} ${height} Z`;
    return { linePath: d, fillPath: fill, lastPoint: last };
  }, [points]);

  const gradientId = isPositive ? 'portfolioGradGreen' : 'portfolioGradRed';

  return (
    <div className="relative h-[148px] w-full overflow-hidden rounded-xl border border-[#22262B] bg-[#14171A] py-2">
      <svg viewBox={`0 0 ${width} ${height}`} preserveAspectRatio="none" className="h-full w-full">
        <defs>
          <linearGradient id={gradientId} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor={lineColor} stopOpacity="0.24" />
            <stop offset="100%" stopColor={lineColor} stopOpacity="0" />
          </linearGradient>
        </defs>
        {[1, 2, 3].map((i) => {
          const y = (height * i) / 4;
          return <line key={i} x1={0} y1={y} x2={width} y2={y} stroke="#1C2025" strokeWidth={1} />;
        })}
        <path d={fillPath} fill={`url(#${gradientId})`} />
        <path
          d={linePath}
          fill="none"
          stroke={lineColor}
          strokeWidth={2.5}
          strokeLinecap="round"
          strokeLinejoin="round"
        />
        <circle cx={lastPoint.x} cy={lastPoint.y} r={6} fill={lineColor} fillOpacity={0.28} />
        <circle cx={lastPoint.x} cy={lastPoint.y} r={3} fill={lineColor} />
      </svg>
    </div>
  );
};

interface NavTab {
  route: AppRoute;
  label: string;
  icon: React.ReactNode;
  testId: string;
}

const NAV_TABS: NavTab[] = [
  {
    route: 'dashboard',
    label: 'Dashboard',
    icon: <LayoutDashboard className="h-[18px] w-[18px]" />,
    testId: 'nav_dashboard',
  },
  {
    route: 'analyst',
    label: 'Analyst',
    icon: <ShieldCheck className="h-[18px] w-[18px]" />,
    testId: 'nav_analyst',
  },
  {
    route: 'settings',
    label: 'Settings',
    icon: <SlidersHorizontal className="h-[18px] w-[18px]" />,
    testId: 'nav_settings',
  },
  {
    route: 'positions',
    label: 'Positions',
    icon: <CandlestickChart className="h-[18px] w-[18px]" />,
    testId: 'nav_positions',
  },
  {
    route: 'wallet',
    label: 'Wallet',
    icon: <Wallet className="h-[18px] w-[18px]" />,
    testId: 'nav_wallet',
  },
];

export const AppShell: React.FC<{
  activeRoute: AppRoute;
  onNavigate: (route: AppRoute) => void;
  isEngineRunning: boolean;
  isLiveMode: boolean;
  activePositionCount: number;
  feedbackMessage: string | null;
  onDismissFeedback: () => void;
  children: React.ReactNode;
}> = ({
  activeRoute,
  onNavigate,
  isEngineRunning,
  isLiveMode,
  activePositionCount,
  feedbackMessage,
  onDismissFeedback,
  children,
}) => {
  return (
    <div className="min-h-screen bg-[#0B0D0E] text-[#F3F5F7] md:flex">
      {/* Desktop Sidebar */}
      <aside className="hidden w-60 shrink-0 flex-col border-r border-[#22262B] bg-[#14171A] md:flex">
        <div className="flex items-center justify-between border-b border-[#22262B] px-5 py-4">
          <div className="flex items-center gap-2.5">
            <div className="flex h-8 w-8 items-center justify-center rounded-lg border border-[#22C55E]/35 bg-[#22C55E]/12 text-[#22C55E]">
              <Activity className="h-4 w-4" />
            </div>
            <div>
              <div className="text-sm font-bold tracking-tight text-[#F3F5F7]">SolBot</div>
              <div className="font-mono text-[10px] uppercase tracking-wider text-[#636B75]">
                {isLiveMode ? 'LIVE' : 'PAPER'} • {isEngineRunning ? 'ARMED' : 'STANDBY'}
              </div>
            </div>
          </div>
        </div>

        <nav className="flex flex-1 flex-col gap-1 p-3">
          {NAV_TABS.map((tab) => {
            const selected = activeRoute === tab.route;
            return (
              <button
                key={tab.route}
                type="button"
                data-testid={tab.testId}
                onClick={() => onNavigate(tab.route)}
                className={`flex items-center justify-between rounded-xl px-3.5 py-2.5 text-sm font-medium transition-colors ${
                  selected
                    ? 'bg-[#22C55E]/12 font-semibold text-[#22C55E]'
                    : 'text-[#949CA6] hover:bg-[#1A1E22] hover:text-[#F3F5F7]'
                }`}
              >
                <span className="flex items-center gap-3">
                  {tab.icon}
                  <span>{tab.label}</span>
                </span>
                {tab.route === 'positions' && activePositionCount > 0 && (
                  <span className="rounded-md bg-[#1A1E22] px-1.5 py-0.5 font-mono text-[11px] text-[#F3F5F7]">
                    {activePositionCount}
                  </span>
                )}
              </button>
            );
          })}
        </nav>

        <div className="border-t border-[#22262B] px-4 py-3 text-[11px] text-[#636B75]">
          5-Agent PumpSwap Terminal
        </div>
      </aside>

      {/* Main Viewport */}
      <main className="relative flex-1 pb-20 md:pb-6">
        <div className="mx-auto w-full max-w-[660px] px-4 py-4 md:py-6">{children}</div>

        {/* Toast Banner */}
        {feedbackMessage && (
          <div className="fixed bottom-20 left-1/2 z-50 flex w-[calc(100%-2rem)] max-w-md -translate-x-1/2 items-center justify-between gap-3 rounded-xl border border-[#22262B] bg-[#1A1E22] px-4 py-3 text-sm text-[#F3F5F7] shadow-xl md:bottom-6">
            <span>{feedbackMessage}</span>
            <button
              type="button"
              onClick={onDismissFeedback}
              className="rounded-md p-1 text-[#949CA6] hover:bg-[#22262B] hover:text-[#F3F5F7]"
              aria-label="Dismiss notification"
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        )}
      </main>

      {/* Mobile Bottom Nav */}
      <nav className="fixed inset-x-0 bottom-0 z-40 border-t border-[#22262B] bg-[#14171A] md:hidden">
        <div className="mx-auto grid max-w-[660px] grid-cols-5">
          {NAV_TABS.map((tab) => {
            const selected = activeRoute === tab.route;
            return (
              <button
                key={tab.route}
                type="button"
                data-testid={`${tab.testId}_mobile`}
                onClick={() => onNavigate(tab.route)}
                className={`flex flex-col items-center justify-center gap-1 py-2.5 text-[11px] transition-colors ${
                  selected ? 'font-semibold text-[#22C55E]' : 'text-[#636B75]'
                }`}
              >
                <span
                  className={`rounded-full px-3 py-0.5 ${selected ? 'bg-[#22C55E]/15 text-[#22C55E]' : ''}`}
                >
                  {tab.icon}
                </span>
                <span>{tab.label}</span>
              </button>
            );
          })}
        </div>
      </nav>
    </div>
  );
};
