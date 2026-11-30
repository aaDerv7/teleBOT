export enum KellyMode {
  QUARTER = 'QUARTER',
  HALF = 'HALF',
  FULL = 'FULL',
}

export const KELLY_MODE_META: Record<KellyMode, { label: string; fraction: number }> = {
  [KellyMode.QUARTER]: { label: 'Quarter · 25%', fraction: 0.25 },
  [KellyMode.HALF]: { label: 'Half · 50%', fraction: 0.5 },
  [KellyMode.FULL]: { label: 'Full · 100%', fraction: 1.0 },
};

export enum TargetPool {
  RAYDIUM = 'RAYDIUM',
  PUMPSWAP = 'PUMPSWAP',
  ALL = 'ALL',
}

export const TARGET_POOL_LABELS: Record<TargetPool, string> = {
  [TargetPool.RAYDIUM]: 'Raydium',
  [TargetPool.PUMPSWAP]: 'PumpSwap',
  [TargetPool.ALL]: 'All Pools',
};

export enum Timeframe {
  LIVE = 'LIVE',
  ONE_HOUR = 'ONE_HOUR',
  FOUR_HOURS = 'FOUR_HOURS',
  ONE_DAY = 'ONE_DAY',
  ONE_WEEK = 'ONE_WEEK',
  ALL = 'ALL',
}

export const TIMEFRAME_META: Record<Timeframe, { label: string; durationMillis: number }> = {
  [Timeframe.LIVE]: { label: '• LIVE', durationMillis: 15 * 60 * 1000 },
  [Timeframe.ONE_HOUR]: { label: '1H', durationMillis: 60 * 60 * 1000 },
  [Timeframe.FOUR_HOURS]: { label: '4H', durationMillis: 4 * 60 * 60 * 1000 },
  [Timeframe.ONE_DAY]: { label: '1D', durationMillis: 24 * 60 * 60 * 1000 },
  [Timeframe.ONE_WEEK]: { label: '1W', durationMillis: 7 * 24 * 60 * 60 * 1000 },
  [Timeframe.ALL]: { label: 'ALL', durationMillis: Number.MAX_SAFE_INTEGER },
};

export enum AgentStatus {
  WATCHING = 'watching',
  READY = 'ready',
  ARMED = 'armed',
  IDLE = 'idle',
}

export enum PositionStatus {
  OPEN = 'OPEN',
  PENDING_SELL = 'PENDING_SELL',
  CLOSED = 'CLOSED',
}

export enum AgentType {
  SCOUT = 'SCOUT',
  ANALYST = 'ANALYST',
  SNIPER = 'SNIPER',
  RISK = 'RISK',
  BANK = 'BANK',
  SYSTEM = 'SYSTEM',
}

export enum LogLevel {
  INFO = 'INFO',
  PASS = 'PASS',
  WARN = 'WARN',
  EXEC = 'EXEC',
  ERROR = 'ERROR',
}

export interface AgentConfig {
  isLiveMode: boolean;
  engineEnabled: boolean;
  fullAutoModeEnabled: boolean;
  solPriceUsd: number;

  scoutAutoEnabled: boolean;
  analystAutoEnabled: boolean;
  riskAutoEnabled: boolean;
  bankAutoEnabled: boolean;
  sniperAutoEnabled: boolean;

  minLiquidityUsd: number;
  maxMarketCapUsd: number;

  maxTop10HoldersPct: number;
  maxDevHoldingPct: number;
  maxInsiderBundlePct: number;
  maxSnipersCount: number;
  requireMintDisabled: boolean;
  requireFreezeDisabled: boolean;

  tradeSizeSol: number;
  autoSizingEnabled: boolean;
  walletReserveSol: number;
  maxTradeSizeSol: number;
  riskPerTradePct: number;
  kellyMode: KellyMode;
  liquidityUsageCapPct: number;
  maxConcurrentPositions: number;
  autoMaxPositionsEnabled: boolean;
  maxPriceImpactPct: number;
  maxEntriesPerMint: number;
  maxExposurePerMintSol: number;
  slippagePct: number;
  priorityFeeSol: number;
  targetPool: TargetPool;

  takeProfitPct: number;
  stopLossPct: number;
  trailingStopPct: number;
  maxDrawdownPct: number;
  emergencyExitEnabled: boolean;

  autoHarvestEnabled: boolean;
  sellPercentagePerSignal: number;
  autoCompoundEnabled: boolean;
  profitReinvestRatePct: number;
}

export const DEFAULT_AGENT_CONFIG: AgentConfig = {
  isLiveMode: false,
  engineEnabled: false,
  fullAutoModeEnabled: false,
  solPriceUsd: 144.78,

  scoutAutoEnabled: true,
  analystAutoEnabled: true,
  riskAutoEnabled: true,
  bankAutoEnabled: true,
  sniperAutoEnabled: true,

  minLiquidityUsd: 10_000,
  maxMarketCapUsd: 100_000,

  maxTop10HoldersPct: 25,
  maxDevHoldingPct: 5,
  maxInsiderBundlePct: 10,
  maxSnipersCount: 5,
  requireMintDisabled: true,
  requireFreezeDisabled: true,

  tradeSizeSol: 0.5,
  autoSizingEnabled: true,
  walletReserveSol: 0.05,
  maxTradeSizeSol: 100,
  riskPerTradePct: 1.0,
  kellyMode: KellyMode.QUARTER,
  liquidityUsageCapPct: 1.0,
  maxConcurrentPositions: 3,
  autoMaxPositionsEnabled: true,
  maxPriceImpactPct: 3.0,
  maxEntriesPerMint: 3,
  maxExposurePerMintSol: 1.5,
  slippagePct: 15.0,
  priorityFeeSol: 0.005,
  targetPool: TargetPool.PUMPSWAP,

  takeProfitPct: 100,
  stopLossPct: 30,
  trailingStopPct: 15,
  maxDrawdownPct: 50,
  emergencyExitEnabled: true,

  autoHarvestEnabled: true,
  sellPercentagePerSignal: 100,
  autoCompoundEnabled: true,
  profitReinvestRatePct: 50,
};

export interface PositionEntity {
  id: number;
  contractAddress: string;
  symbol: string;
  pool: string;
  entryMarketCapUsd: number;
  currentMarketCapUsd: number;
  peakMarketCapUsd: number;
  investedSol: number;
  originalInvestedSol: number;
  principalSol: number;
  realizedPnlSol: number;
  currentValueSol: number;
  pnlPct: number;
  pnlSol: number;
  maxFavorableExcursionPct: number;
  maxAdverseExcursionPct: number;
  initialTokenAmount: number | null;
  confirmedSoldTokenAmount: number;
  remainingTokenAmount: number | null;
  cumulativeSoldPct: number;
  remainingPct: number;
  lastQuantSellTargetPct: number;
  lastSellMarketCapUsd: number | null;
  profitCaptureEfficiencyPct: number | null;
  missedUpsideSol: number | null;
  isPaper: boolean;
  status: PositionStatus;
  openedAtMillis: number;
  closedAtMillis: number | null;
  closeReason: string | null;
  predictionId: string | null;
  tokenName: string | null;
  tokenImageUrl: string | null;
}

export interface PortfolioSnapshotEntity {
  id: number;
  timestampMillis: number;
  totalValueUsd: number;
  totalValueSol: number;
  pnlUsd: number;
  pnlPct: number;
  isPaper: boolean;
}

export interface AgentLogEntity {
  id: number;
  timestampMillis: number;
  agentName: string;
  level: string;
  message: string;
  contractAddress: string | null;
}

export interface WalletBalanceEntity {
  id: 'paper' | 'live';
  solBalance: number;
  initialSolBalance: number;
  realizedPnlSol: number;
  updatedAtMillis: number;
}

export interface TradeExecutionEntity {
  id: number;
  positionId: number | null;
  contractAddress: string;
  symbol: string;
  side: string;
  mode: string;
  pool: string;
  status: string;
  requestedAmountSol: number;
  walletDeltaSol: number | null;
  networkFeeSol: number | null;
  requestedSlippagePct: number;
  requestedPriorityFeeSol: number | null;
  estimatedPriceImpactPct: number | null;
  liquiditySnapshotUsd: number | null;
  transactionSignature: string | null;
  tokenAmountDelta: number | null;
  effectivePriceSolPerToken: number | null;
  parsedSlot: number | null;
  parsedBlockTime: number | null;
  parseStatus: string | null;
  timestampMillis: number;
  notes: string | null;
}

export interface MarketTickEntity {
  id: number;
  mint: string;
  timestampMillis: number;
  priceUsd: number | null;
  marketCapUsd: number;
  liquidityUsd: number;
  buyVolumeUsd: number;
  sellVolumeUsd: number;
  buyCount: number;
  sellCount: number;
}

export interface TradePredictionEntity {
  predictionId: string;
  mint: string;
  mode: string;
  createdAtMillis: number;
  marketRegime: string;
  momentumPct: number;
  volatilityPct: number;
  liquidityChangePct: number;
  probabilityProfit: number;
  probabilityLoss: number;
  probabilityOther: number;
  confidence: number;
  expectedNetReturnPct: number;
  positionId: number | null;
  outcomeNetReturnPct: number | null;
  resolvedAtMillis: number | null;
}

export interface TradeLifecycleSnapshotEntity {
  id: number;
  positionId: number | null;
  mint: string;
  symbol: string;
  mode: string;
  eventType: string;
  timestampMillis: number;
  executionPriceSolPerToken: number | null;
  tokenAmountDelta: number | null;
  walletDeltaSol: number | null;
  networkFeeSol: number | null;
  netPnlSol: number | null;
  marketPriceUsd: number | null;
  marketCapUsd: number | null;
  liquidityUsd: number | null;
  momentumPct: number | null;
  volatilityPct: number | null;
  liquidityChangePct: number | null;
  probabilityProfit: number | null;
  expectedNetReturnPct: number | null;
  predictionId: string | null;
  transactionSignature: string | null;
  snapshotJson: string;
}

export interface TradeSnapshotInfo {
  eventType: string;
  capturedAtMillis: number;
  marketTimestampMillis: number | null;
  marketPriceUsd: number | null;
  marketCapUsd: number | null;
  liquidityUsd: number | null;
  dataStatus: string;
}

export enum AnalystDecision {
  PASS = 'PASS',
  REJECTED = 'REJECTED',
  PENDING = 'PENDING',
  SKIPPED = 'SKIPPED',
}

export interface AnalystAuditRecord {
  mint: string;
  symbol: string;
  pool: string;
  decision: AnalystDecision;
  riskLevel: string;
  riskScore: number | null;
  top10HoldersPct: number | null;
  devHoldingPct: number | null;
  insiderPct: number | null;
  liquidityUsd: number | null;
  marketCapUsd: number | null;
  reasons: string[];
  tokenName: string | null;
  imageUrl: string | null;
  predictionId: string | null;
  isReentryQuant: boolean;
  momentumPct: number | null;
  volatilityPct: number | null;
  liquidityChangePct: number | null;
  marketRegime: string | null;
  probabilityProfit: number | null;
  probabilityLoss: number | null;
  expectedNetReturnPct: number | null;
  quantConfidence: number | null;
  orderFlowAvailable: boolean;
  checkedAtMillis: number;
}

export interface AnalystSecurityData {
  name: string;
  symbol: string;
  riskLevel: string;
  riskScore: number | null;
  mintDisabled: boolean | null;
  freezeDisabled: boolean | null;
  top10HoldersPct: number | null;
  devHoldingPct: number | null;
  insiderPct: number | null;
  risks: string[];
  source: string;
}

export interface NewPairSignal {
  contractAddress: string;
  symbol: string;
  liquidityUsd: number;
  marketCapUsd: number;
  pool: string;
  migrationSignature: string | null;
  firstSeenAtMs: number;
  poolAddressHint: string | null;
}

export interface OrchestratorStatus {
  isRunning: boolean;
  scoutStatus: AgentStatus;
  analystStatus: AgentStatus;
  sniperStatus: AgentStatus;
  riskStatus: AgentStatus;
  bankStatus: AgentStatus;
  pendingAudits: number;
}

export interface WalletUiState {
  publicAddress: string;
  apiKeySaved: boolean;
  balanceSol: number | null;
  isRefreshing: boolean;
  recipientAddress: string;
  withdrawalKeySaved: boolean;
  withdrawalBusy: boolean;
  withdrawalSignature: string;
  withdrawalError: string;
  withdrawalFeeSol: number | null;
  withdrawalMaxSendableSol: number | null;
}

export type AppRoute = 'dashboard' | 'analyst' | 'settings' | 'positions' | 'wallet';
