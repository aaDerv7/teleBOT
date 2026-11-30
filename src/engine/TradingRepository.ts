import {
  AgentConfig,
  AgentLogEntity,
  AgentType,
  DEFAULT_AGENT_CONFIG,
  KellyMode,
  LogLevel,
  MarketTickEntity,
  PortfolioSnapshotEntity,
  PositionEntity,
  PositionStatus,
  TargetPool,
  TradeExecutionEntity,
  TradeLifecycleSnapshotEntity,
  TradePredictionEntity,
  WalletBalanceEntity,
} from '../types/agent';
import { PositionPnlMath } from './PositionPnlMath';
import { ProfitCaptureAnalytics } from './DynamicHarvestPolicy';

const DB_STORAGE_KEY = 'solbot_db_v1';
const SETTINGS_STORAGE_KEY = 'solbot_settings_v1';
const WALLET_STORAGE_KEY = 'solbot_wallet_v1';

const TERMINAL_REASONS = new Set(['SL', 'STOP_LOSS', 'MAX_DRAWDOWN', 'LIQUIDITY_COLLAPSE']);

interface PersistedDb {
  nextPositionId: number;
  nextSnapshotId: number;
  nextLogId: number;
  nextExecutionId: number;
  nextTickId: number;
  nextLifecycleId: number;
  positions: PositionEntity[];
  snapshots: PortfolioSnapshotEntity[];
  logs: AgentLogEntity[];
  wallets: Record<'paper' | 'live', WalletBalanceEntity>;
  executions: TradeExecutionEntity[];
  marketTicks: MarketTickEntity[];
  predictions: TradePredictionEntity[];
  lifecycleSnapshots: TradeLifecycleSnapshotEntity[];
}

interface PersistedWalletCredentials {
  publicAddress: string | null;
  apiKey: string | null;
  recipientAddress: string | null;
  jupiterApiKey: string | null;
  quickNodeEndpoint: string | null;
  quickNodeToken: string | null;
  withdrawalPrivateKey: string | null;
}

function defaultWallet(isPaper: boolean, solPriceUsd = 144.78): WalletBalanceEntity {
  const initialSol = isPaper ? 10.0 / Math.max(0.000001, solPriceUsd) : 0.0;
  return {
    id: isPaper ? 'paper' : 'live',
    solBalance: initialSol,
    initialSolBalance: initialSol,
    realizedPnlSol: 0.0,
    updatedAtMillis: Date.now(),
  };
}

function createInitialDb(): PersistedDb {
  return {
    nextPositionId: 1,
    nextSnapshotId: 1,
    nextLogId: 1,
    nextExecutionId: 1,
    nextTickId: 1,
    nextLifecycleId: 1,
    positions: [],
    snapshots: [],
    logs: [],
    wallets: {
      paper: defaultWallet(true),
      live: defaultWallet(false),
    },
    executions: [],
    marketTicks: [],
    predictions: [],
    lifecycleSnapshots: [],
  };
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

export class WalletCredentialsStore {
  private creds: PersistedWalletCredentials;
  private listeners = new Set<() => void>();

  constructor() {
    this.creds = this.load();
  }

  subscribe(cb: () => void): () => void {
    this.listeners.add(cb);
    return () => this.listeners.delete(cb);
  }

  private notify(): void {
    this.listeners.forEach((cb) => cb());
  }

  private load(): PersistedWalletCredentials {
    try {
      const raw = localStorage.getItem(WALLET_STORAGE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        return {
          publicAddress: parsed.publicAddress ?? null,
          apiKey: parsed.apiKey ?? null,
          recipientAddress: parsed.recipientAddress ?? null,
          jupiterApiKey: parsed.jupiterApiKey ?? null,
          quickNodeEndpoint: parsed.quickNodeEndpoint ?? null,
          quickNodeToken: parsed.quickNodeToken ?? null,
          withdrawalPrivateKey: parsed.withdrawalPrivateKey ?? null,
        };
      }
    } catch {
      // Fall back to empty credentials
    }
    return {
      publicAddress: null,
      apiKey: null,
      recipientAddress: null,
      jupiterApiKey: null,
      quickNodeEndpoint: null,
      quickNodeToken: null,
      withdrawalPrivateKey: null,
    };
  }

  private saveToStorage(): void {
    try {
      localStorage.setItem(WALLET_STORAGE_KEY, JSON.stringify(this.creds));
    } catch {
      // Ignore storage quota errors
    }
    this.notify();
  }

  save(address: string, apiKey: string): void {
    if (!address.trim() || !apiKey.trim()) throw new Error('Address and API key are required');
    this.creds.publicAddress = address.trim();
    this.creds.apiKey = apiKey.trim();
    this.saveToStorage();
  }

  saveJupiterApiKey(apiKey: string): void {
    if (!apiKey.trim()) throw new Error('Jupiter API key is required');
    this.creds.jupiterApiKey = apiKey.trim();
    this.saveToStorage();
  }

  jupiterApiKey(): string | null {
    return this.creds.jupiterApiKey;
  }

  hasJupiterApiKey(): boolean {
    return Boolean(this.creds.jupiterApiKey && this.creds.jupiterApiKey.trim());
  }

  private hasEndpointPathToken(endpoint: string | null): boolean {
    if (!endpoint) return false;
    try {
      const u = new URL(endpoint);
      return u.pathname.replace(/\/+/g, '').length > 0;
    } catch {
      return false;
    }
  }

  saveQuickNodeCredentials(endpoint: string, token: string): void {
    const cleanEndpoint = endpoint.trim().replace(/\/+$/, '');
    const cleanToken = token.trim();
    if (!cleanEndpoint.startsWith('https://') || (!cleanToken && !this.hasEndpointPathToken(cleanEndpoint))) {
      throw new Error('Valid HTTPS endpoint and token (or endpoint URL with path token) required');
    }
    this.creds.quickNodeEndpoint = cleanEndpoint;
    this.creds.quickNodeToken = cleanToken || null;
    this.saveToStorage();
  }

  quickNodeEndpoint(): string | null {
    return this.creds.quickNodeEndpoint;
  }

  quickNodeToken(): string | null {
    return this.creds.quickNodeToken;
  }

  hasQuickNodeCredentials(): boolean {
    return Boolean(
      this.creds.quickNodeEndpoint &&
        (this.creds.quickNodeToken || this.hasEndpointPathToken(this.creds.quickNodeEndpoint))
    );
  }

  saveWithdrawalPrivateKey(privateKey: string): void {
    if (!privateKey.trim()) throw new Error('Private key is required');
    this.creds.withdrawalPrivateKey = privateKey.trim();
    this.saveToStorage();
  }

  withdrawalPrivateKey(): string | null {
    return this.creds.withdrawalPrivateKey;
  }

  hasWithdrawalPrivateKey(): boolean {
    return Boolean(this.creds.withdrawalPrivateKey);
  }

  publicAddress(): string | null {
    return this.creds.publicAddress;
  }

  apiKey(): string | null {
    return this.creds.apiKey;
  }

  recipientAddress(): string | null {
    return this.creds.recipientAddress;
  }

  saveRecipientAddress(address: string): void {
    if (!address.trim()) throw new Error('Recipient address is required');
    this.creds.recipientAddress = address.trim();
    this.saveToStorage();
  }

  clear(): void {
    this.creds.publicAddress = null;
    this.creds.apiKey = null;
    this.creds.withdrawalPrivateKey = null;
    this.saveToStorage();
  }
}

export class SettingsStore {
  private config: AgentConfig;
  private listeners = new Set<(cfg: AgentConfig) => void>();

  constructor() {
    this.config = this.load();
  }

  private load(): AgentConfig {
    try {
      const raw = localStorage.getItem(SETTINGS_STORAGE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        return {
          ...DEFAULT_AGENT_CONFIG,
          ...parsed,
          kellyMode: parsed.kellyMode in KellyMode ? parsed.kellyMode : DEFAULT_AGENT_CONFIG.kellyMode,
          targetPool: parsed.targetPool in TargetPool ? parsed.targetPool : DEFAULT_AGENT_CONFIG.targetPool,
        };
      }
    } catch {
      // Use defaults
    }
    return { ...DEFAULT_AGENT_CONFIG };
  }

  private persist(): void {
    try {
      localStorage.setItem(SETTINGS_STORAGE_KEY, JSON.stringify(this.config));
    } catch {
      // Ignore storage errors
    }
    this.listeners.forEach((cb) => cb(this.config));
  }

  getConfig(): AgentConfig {
    return this.config;
  }

  subscribe(cb: (cfg: AgentConfig) => void): () => void {
    this.listeners.add(cb);
    cb(this.config);
    return () => this.listeners.delete(cb);
  }

  setLiveMode(isLive: boolean): void {
    this.config = { ...this.config, isLiveMode: isLive };
    this.persist();
  }

  setEngineEnabled(enabled: boolean): void {
    this.config = { ...this.config, engineEnabled: enabled };
    this.persist();
  }

  updateTradeSizeSol(newSizeSol: number): void {
    this.config = { ...this.config, tradeSizeSol: Math.max(0.01, newSizeSol) };
    this.persist();
  }

  updateSolPriceUsd(priceUsd: number): void {
    if (Number.isFinite(priceUsd) && priceUsd > 1.0) {
      this.config = { ...this.config, solPriceUsd: priceUsd };
      this.persist();
    }
  }

  updateAllAgentSettings(next: AgentConfig): void {
    this.config = {
      ...next,
      maxPriceImpactPct: clamp(next.maxPriceImpactPct, 0.5, 20.0),
      maxEntriesPerMint: clamp(Math.trunc(next.maxEntriesPerMint), 1, 20),
      maxExposurePerMintSol: clamp(next.maxExposurePerMintSol, 0.01, 100.0),
    };
    this.persist();
  }
}

export class TradingRepository {
  private db: PersistedDb;
  private listeners = new Set<() => void>();

  constructor() {
    this.db = this.load();
  }

  subscribe(cb: () => void): () => void {
    this.listeners.add(cb);
    return () => this.listeners.delete(cb);
  }

  private commit(): void {
    try {
      localStorage.setItem(DB_STORAGE_KEY, JSON.stringify(this.db));
    } catch {
      // Trim old ticks/snapshots/logs on quota pressure
      this.db.marketTicks = this.db.marketTicks.slice(-2000);
      this.db.snapshots = this.db.snapshots.slice(-1000);
      this.db.logs = this.db.logs.slice(0, 200);
      try {
        localStorage.setItem(DB_STORAGE_KEY, JSON.stringify(this.db));
      } catch {
        // Ignore if still blocked
      }
    }
    this.listeners.forEach((cb) => cb());
  }

  private load(): PersistedDb {
    try {
      const raw = localStorage.getItem(DB_STORAGE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        return {
          ...createInitialDb(),
          ...parsed,
          wallets: {
            paper: parsed?.wallets?.paper ?? defaultWallet(true),
            live: parsed?.wallets?.live ?? defaultWallet(false),
          },
        };
      }
    } catch {
      // Fall back to fresh DB
    }
    return createInitialDb();
  }

  ensureInitialized(solPriceUsd = 144.78): void {
    let changed = false;
    const existingPaper = this.db.wallets.paper;
    if (!existingPaper) {
      this.db.wallets.paper = defaultWallet(true, solPriceUsd);
      changed = true;
    } else if (Math.abs(existingPaper.initialSolBalance - 14.85) < 0.000001) {
      const initialSol = 10.0 / Math.max(0.000001, solPriceUsd);
      this.db.wallets.paper = {
        ...existingPaper,
        solBalance: initialSol,
        initialSolBalance: initialSol,
        realizedPnlSol: 0.0,
        updatedAtMillis: Date.now(),
      };
      this.db.snapshots = this.db.snapshots.filter((s) => !s.isPaper);
      changed = true;
    }
    if (!this.db.snapshots.some((s) => s.isPaper)) {
      this.seedInitialSnapshots(true, this.db.wallets.paper.solBalance, solPriceUsd);
      changed = true;
    }
    if (!this.db.wallets.live) {
      this.db.wallets.live = defaultWallet(false, solPriceUsd);
      changed = true;
    }
    if (!this.db.snapshots.some((s) => !s.isPaper)) {
      this.seedInitialSnapshots(false, this.db.wallets.live.solBalance, solPriceUsd);
      changed = true;
    }
    if (changed) this.commit();
  }

  private seedInitialSnapshots(isPaper: boolean, initialSol: number, solPriceUsd: number): void {
    const now = Date.now();
    const baseUsd = initialSol * solPriceUsd;
    const points = 12;
    const stepMs = 5 * 60 * 1000;
    for (let i = 0; i <= points; i++) {
      this.db.snapshots.push({
        id: this.db.nextSnapshotId++,
        timestampMillis: now - (points - i) * stepMs,
        totalValueUsd: baseUsd,
        totalValueSol: initialSol,
        pnlUsd: 0.0,
        pnlPct: 0.0,
        isPaper,
      });
    }
  }

  getActivePositions(isPaper: boolean): PositionEntity[] {
    return this.db.positions
      .filter((p) => p.isPaper === isPaper && p.status !== PositionStatus.CLOSED)
      .sort((a, b) => b.openedAtMillis - a.openedAtMillis);
  }

  getClosedPositions(isPaper: boolean): PositionEntity[] {
    return this.db.positions
      .filter((p) => p.isPaper === isPaper && p.status === PositionStatus.CLOSED)
      .sort((a, b) => (b.closedAtMillis ?? b.openedAtMillis) - (a.closedAtMillis ?? a.openedAtMillis));
  }

  getPortfolioSnapshots(isPaper: boolean): PortfolioSnapshotEntity[] {
    return this.db.snapshots
      .filter((s) => s.isPaper === isPaper)
      .sort((a, b) => a.timestampMillis - b.timestampMillis);
  }

  getLatestLogs(): AgentLogEntity[] {
    return this.db.logs;
  }

  getExecutions(): TradeExecutionEntity[] {
    return this.db.executions;
  }

  getWallet(isPaper: boolean): WalletBalanceEntity {
    return this.db.wallets[isPaper ? 'paper' : 'live'] ?? defaultWallet(isPaper);
  }

  setLiveWalletBalance(solBalance: number, solPriceUsd: number): void {
    const current = this.getWallet(false);
    const initial = current.initialSolBalance <= 0 && solBalance > 0 ? solBalance : current.initialSolBalance;
    this.db.wallets.live = {
      ...current,
      solBalance: Math.max(0.0, solBalance),
      initialSolBalance: initial,
      updatedAtMillis: Date.now(),
    };
    this.recordPortfolioSnapshot(false, solPriceUsd);
  }

  resetPaperAccount(solPriceUsd: number): void {
    const now = Date.now();
    this.db.positions = this.db.positions.map((pos) =>
      pos.isPaper && pos.status !== PositionStatus.CLOSED
        ? { ...pos, status: PositionStatus.CLOSED, closedAtMillis: now, closeReason: 'PAPER_RESET' }
        : pos
    );
    const resetSol = 10.0 / Math.max(0.000001, solPriceUsd);
    this.db.wallets.paper = {
      id: 'paper',
      solBalance: resetSol,
      initialSolBalance: resetSol,
      realizedPnlSol: 0.0,
      updatedAtMillis: now,
    };
    this.db.snapshots = this.db.snapshots.filter((s) => !s.isPaper);
    this.seedInitialSnapshots(true, resetSol, solPriceUsd);
    this.addLog(AgentType.BANK, LogLevel.INFO, 'Paper account reset to $10.00 USD');
  }

  countAllEntriesForMint(ca: string, isPaper: boolean): number {
    return this.db.positions.filter((p) => p.isPaper === isPaper && p.contractAddress === ca).length;
  }

  getLatestEntryForMint(ca: string, isPaper: boolean): PositionEntity | null {
    const matches = this.db.positions
      .filter((p) => p.isPaper === isPaper && p.contractAddress === ca)
      .sort((a, b) => b.openedAtMillis - a.openedAtMillis);
    return matches[0] ?? null;
  }

  hasTerminalExitForMint(ca: string, isPaper: boolean): boolean {
    return this.db.positions.some(
      (p) =>
        p.isPaper === isPaper &&
        p.contractAddress === ca &&
        p.closeReason != null &&
        TERMINAL_REASONS.has(p.closeReason.toUpperCase())
    );
  }

  openPosition(params: {
    contractAddress: string;
    symbol: string;
    pool: string;
    entryMarketCapUsd: number;
    investedSol: number;
    isPaper: boolean;
    solPriceUsd: number;
    tokenName?: string | null;
    tokenImageUrl?: string | null;
    maxEntriesPerMint?: number;
    maxExposurePerMintSol?: number;
    principalSol?: number;
    predictionId?: string | null;
  }): { ok: true; position: PositionEntity } | { ok: false; error: string } {
    const {
      contractAddress,
      symbol,
      pool,
      entryMarketCapUsd,
      investedSol,
      isPaper,
      solPriceUsd,
      tokenName = null,
      tokenImageUrl = null,
      maxEntriesPerMint = 3,
      maxExposurePerMintSol = 1.5,
      principalSol = investedSol,
      predictionId = null,
    } = params;

    const activeForMint = this.db.positions.filter(
      (p) => p.isPaper === isPaper && p.contractAddress === contractAddress && p.status !== PositionStatus.CLOSED
    );
    if (activeForMint.length > 0) {
      return { ok: false, error: 'Sequential entry blocked: previous entry is still open' };
    }
    const completedEntries = this.countAllEntriesForMint(contractAddress, isPaper);
    const mintLimit = clamp(Math.trunc(maxEntriesPerMint), 1, 20);
    if (completedEntries >= mintLimit) {
      return { ok: false, error: `Max sequential entries reached (${completedEntries}/${mintLimit})` };
    }
    if (this.hasTerminalExitForMint(contractAddress, isPaper)) {
      return {
        ok: false,
        error: 'Mint sequence permanently halted after terminal exit (Stop Loss / Max Drawdown / Liquidity Collapse)',
      };
    }
    if (completedEntries > 0) {
      const previous = this.getLatestEntryForMint(contractAddress, isPaper);
      if (!previous || previous.status !== PositionStatus.CLOSED || previous.pnlSol <= 0.0) {
        return { ok: false, error: 'Previous entry must be fully closed in net profit' };
      }
    }
    const currentExposure = activeForMint.reduce((acc, p) => acc + p.principalSol, 0);
    const exposureLimit = Math.max(0.01, maxExposurePerMintSol);
    if (currentExposure + principalSol > exposureLimit + 0.00000001) {
      return {
        ok: false,
        error: `Max exposure per coin reached (${currentExposure.toFixed(4)}/${exposureLimit.toFixed(4)} SOL)`,
      };
    }

    const wallet = this.getWallet(isPaper);
    if (isPaper && wallet.solBalance < investedSol) {
      return { ok: false, error: `Insufficient paper SOL (${wallet.solBalance.toFixed(2)} < ${investedSol})` };
    }

    if (isPaper || wallet.solBalance >= investedSol) {
      this.db.wallets[isPaper ? 'paper' : 'live'] = {
        ...wallet,
        solBalance: Math.max(0.0, wallet.solBalance - investedSol),
        updatedAtMillis: Date.now(),
      };
    }

    const safeEntryMc = Math.max(1.0, entryMarketCapUsd);
    const safePrincipal = Math.max(0.0, principalSol);
    const position: PositionEntity = {
      id: this.db.nextPositionId++,
      contractAddress,
      symbol,
      pool,
      tokenName,
      tokenImageUrl,
      entryMarketCapUsd: safeEntryMc,
      currentMarketCapUsd: safeEntryMc,
      peakMarketCapUsd: safeEntryMc,
      investedSol,
      originalInvestedSol: investedSol,
      principalSol: safePrincipal,
      realizedPnlSol: 0.0,
      currentValueSol: safePrincipal,
      pnlPct: 0.0,
      pnlSol: 0.0,
      maxFavorableExcursionPct: 0.0,
      maxAdverseExcursionPct: 0.0,
      initialTokenAmount: null,
      confirmedSoldTokenAmount: 0.0,
      remainingTokenAmount: null,
      cumulativeSoldPct: 0.0,
      remainingPct: 100.0,
      lastQuantSellTargetPct: 0.0,
      lastSellMarketCapUsd: null,
      profitCaptureEfficiencyPct: null,
      missedUpsideSol: null,
      isPaper,
      status: PositionStatus.OPEN,
      openedAtMillis: Date.now(),
      closedAtMillis: null,
      closeReason: null,
      predictionId,
    };
    this.db.positions.push(position);
    this.recordPortfolioSnapshot(isPaper, solPriceUsd);
    return { ok: true, position };
  }

  updatePositionMarketCap(
    positionId: number,
    newMarketCapUsd: number,
    solPriceUsd: number
  ): PositionEntity | null {
    const idx = this.db.positions.findIndex((p) => p.id === positionId);
    if (idx < 0) return null;
    const pos = this.db.positions[idx];
    if (pos.status === PositionStatus.CLOSED) return pos;
    if (!Number.isFinite(newMarketCapUsd) || newMarketCapUsd <= 0.0) return pos;

    const safeEntryMc = Number.isFinite(pos.entryMarketCapUsd) && pos.entryMarketCapUsd > 0 ? pos.entryMarketCapUsd : null;
    if (!safeEntryMc) return pos;

    const multiplier = newMarketCapUsd / safeEntryMc;
    const newValueSol = Math.max(0.0, pos.principalSol * multiplier);
    const unrealizedPnlSol = newValueSol - pos.investedSol;
    const newPnlSol = pos.realizedPnlSol + unrealizedPnlSol;

    const pnlDenominator =
      Number.isFinite(pos.originalInvestedSol) && pos.originalInvestedSol > 0
        ? pos.originalInvestedSol
        : Math.max(pos.investedSol, pos.principalSol) > 0
        ? Math.max(pos.investedSol, pos.principalSol)
        : null;
    const newPnlPct =
      pnlDenominator != null ? PositionPnlMath.percent(newPnlSol, pnlDenominator) : (newMarketCapUsd / safeEntryMc - 1.0) * 100.0;
    const newPeak = Math.max(pos.peakMarketCapUsd, newMarketCapUsd);

    const next: PositionEntity = {
      ...pos,
      currentMarketCapUsd: newMarketCapUsd,
      peakMarketCapUsd: newPeak,
      currentValueSol: newValueSol,
      pnlPct: newPnlPct,
      pnlSol: newPnlSol,
      maxFavorableExcursionPct: Math.max(pos.maxFavorableExcursionPct, newPnlPct),
      maxAdverseExcursionPct: Math.min(pos.maxAdverseExcursionPct, newPnlPct),
    };
    this.db.positions[idx] = next;
    this.recordPortfolioSnapshot(next.isPaper, solPriceUsd);
    return next;
  }

  claimPositionForSell(positionId: number): boolean {
    const idx = this.db.positions.findIndex((p) => p.id === positionId);
    if (idx < 0) return false;
    const pos = this.db.positions[idx];
    if (pos.status !== PositionStatus.OPEN) return false;
    this.db.positions[idx] = { ...pos, status: PositionStatus.PENDING_SELL };
    this.commit();
    return true;
  }

  initializePositionHarvest(positionId: number, initialTokenAmount: number | null | undefined): void {
    if (initialTokenAmount == null || !Number.isFinite(initialTokenAmount) || initialTokenAmount <= 0) return;
    const idx = this.db.positions.findIndex((p) => p.id === positionId);
    if (idx < 0) return;
    const pos = this.db.positions[idx];
    if (pos.initialTokenAmount != null && pos.initialTokenAmount > 0) return;
    this.db.positions[idx] = {
      ...pos,
      initialTokenAmount,
      confirmedSoldTokenAmount: 0.0,
      remainingTokenAmount: initialTokenAmount,
      cumulativeSoldPct: 0.0,
      remainingPct: 100.0,
      lastQuantSellTargetPct: 0.0,
    };
    this.commit();
  }

  releasePositionSellClaim(positionId: number): void {
    const idx = this.db.positions.findIndex((p) => p.id === positionId);
    if (idx < 0) return;
    const pos = this.db.positions[idx];
    if (pos.status === PositionStatus.PENDING_SELL) {
      this.db.positions[idx] = { ...pos, status: PositionStatus.OPEN };
      this.commit();
    }
  }

  closePosition(params: {
    positionId: number;
    exitPnlPct?: number | null;
    exitPnlSol?: number | null;
    sellFraction?: number;
    reason: string;
    solPriceUsd: number;
    harvestSoldTokenAmount?: number | null;
    harvestTargetCumulativePct?: number | null;
    harvestMarketCapUsd?: number | null;
  }): PositionEntity | null {
    const {
      positionId,
      exitPnlPct = null,
      exitPnlSol = null,
      sellFraction = 1.0,
      reason,
      solPriceUsd,
      harvestSoldTokenAmount = null,
      harvestTargetCumulativePct = null,
      harvestMarketCapUsd = null,
    } = params;

    const idx = this.db.positions.findIndex((p) => p.id === positionId);
    if (idx < 0) return null;
    const pos = this.db.positions[idx];
    if (pos.status === PositionStatus.CLOSED) return null;

    const clampedFraction = clamp(sellFraction, 0.000001, 1.0);
    const unrealizedPnlBeforeSell = pos.pnlSol - pos.realizedPnlSol;
    const realizedPnlSol = exitPnlSol ?? unrealizedPnlBeforeSell * clampedFraction;
    const returnedSol = Math.max(0.0, pos.investedSol * clampedFraction + realizedPnlSol);
    const cumulativeRealizedPnl = pos.realizedPnlSol + realizedPnlSol;
    const originalBasis =
      Number.isFinite(pos.originalInvestedSol) && pos.originalInvestedSol > 0
        ? pos.originalInvestedSol
        : Math.max(pos.investedSol, pos.principalSol);

    let harvestState: [number, number, number, number, number] | null = null;
    if (harvestSoldTokenAmount != null) {
      const initial = pos.initialTokenAmount && Number.isFinite(pos.initialTokenAmount) && pos.initialTokenAmount > 0 ? pos.initialTokenAmount : null;
      if (!initial) return null;
      const previousSold = Math.max(0.0, pos.confirmedSoldTokenAmount);
      const remaining =
        pos.remainingTokenAmount != null && Number.isFinite(pos.remainingTokenAmount) && pos.remainingTokenAmount >= 0
          ? pos.remainingTokenAmount
          : Math.max(0.0, initial - previousSold);
      if (!Number.isFinite(harvestSoldTokenAmount) || harvestSoldTokenAmount <= 0 || harvestSoldTokenAmount > remaining + Math.max(initial * 1e-8, 1e-12)) {
        return null;
      }
      const totalSold = Math.min(initial, previousSold + harvestSoldTokenAmount);
      const remainingNow = Math.max(0.0, initial - totalSold);
      const soldPct = clamp((totalSold / initial) * 100.0, 0.0, 100.0);
      harvestState = [
        totalSold,
        remainingNow,
        soldPct,
        clamp(100.0 - soldPct, 0.0, 100.0),
        clamp(Math.max(pos.lastQuantSellTargetPct, harvestTargetCumulativePct ?? soldPct), 0.0, 100.0),
      ];
    }

    const harvestFullyClosed = harvestState
      ? harvestState[1] <= Math.max((pos.initialTokenAmount ?? 0) * 1e-8, 1e-12)
      : false;
    const fullyClosed = harvestState ? harvestFullyClosed : clampedFraction >= 0.999999;
    const profitCapture = fullyClosed
      ? ProfitCaptureAnalytics.calculate(originalBasis, cumulativeRealizedPnl, pos.entryMarketCapUsd, pos.peakMarketCapUsd)
      : null;

    const wallet = this.getWallet(pos.isPaper);
    this.db.wallets[pos.isPaper ? 'paper' : 'live'] = {
      ...wallet,
      solBalance: wallet.solBalance + returnedSol,
      realizedPnlSol: wallet.realizedPnlSol + realizedPnlSol,
      updatedAtMillis: Date.now(),
    };

    const resolvedCloseReason =
      pos.closeReason && TERMINAL_REASONS.has(pos.closeReason.toUpperCase())
        ? pos.closeReason
        : reason;

    const next: PositionEntity = fullyClosed
      ? {
          ...pos,
          status: PositionStatus.CLOSED,
          pnlPct: originalBasis > 0 ? PositionPnlMath.percent(cumulativeRealizedPnl, originalBasis) : exitPnlPct ?? pos.pnlPct,
          pnlSol: cumulativeRealizedPnl,
          realizedPnlSol: cumulativeRealizedPnl,
          currentValueSol: returnedSol,
          closedAtMillis: Date.now(),
          closeReason: resolvedCloseReason,
          confirmedSoldTokenAmount: harvestState?.[0] ?? pos.confirmedSoldTokenAmount,
          remainingTokenAmount: harvestState?.[1] ?? pos.remainingTokenAmount,
          cumulativeSoldPct: harvestState?.[2] ?? pos.cumulativeSoldPct,
          remainingPct: harvestState?.[3] ?? pos.remainingPct,
          lastQuantSellTargetPct: harvestState?.[4] ?? pos.lastQuantSellTargetPct,
          lastSellMarketCapUsd: harvestMarketCapUsd ?? pos.lastSellMarketCapUsd,
          profitCaptureEfficiencyPct: profitCapture?.efficiencyPct ?? pos.profitCaptureEfficiencyPct,
          missedUpsideSol: profitCapture?.missedUpsideSol ?? pos.missedUpsideSol,
        }
      : {
          ...pos,
          status: PositionStatus.OPEN,
          investedSol: pos.investedSol * (1.0 - clampedFraction),
          principalSol: pos.principalSol * (1.0 - clampedFraction),
          realizedPnlSol: cumulativeRealizedPnl,
          currentValueSol: pos.currentValueSol * (1.0 - clampedFraction),
          pnlSol: cumulativeRealizedPnl + unrealizedPnlBeforeSell * (1.0 - clampedFraction),
          pnlPct:
            originalBasis > 0
              ? PositionPnlMath.percent(
                  cumulativeRealizedPnl + unrealizedPnlBeforeSell * (1.0 - clampedFraction),
                  originalBasis
                )
              : 0.0,
          closeReason:
            pos.closeReason && TERMINAL_REASONS.has(pos.closeReason.toUpperCase())
              ? pos.closeReason
              : TERMINAL_REASONS.has(reason.toUpperCase())
              ? reason
              : pos.closeReason ?? reason,
          confirmedSoldTokenAmount: harvestState?.[0] ?? pos.confirmedSoldTokenAmount,
          remainingTokenAmount: harvestState?.[1] ?? pos.remainingTokenAmount,
          cumulativeSoldPct: harvestState?.[2] ?? pos.cumulativeSoldPct,
          remainingPct: harvestState?.[3] ?? pos.remainingPct,
          lastQuantSellTargetPct: harvestState?.[4] ?? pos.lastQuantSellTargetPct,
          lastSellMarketCapUsd: harvestMarketCapUsd ?? pos.lastSellMarketCapUsd,
        };

    this.db.positions[idx] = next;
    this.recordPortfolioSnapshot(next.isPaper, solPriceUsd);
    return next;
  }

  recordPortfolioSnapshot(isPaper: boolean, solPriceUsd: number): void {
    const wallet = this.getWallet(isPaper);
    const openPositions = this.getActivePositions(isPaper);
    const positionsValueSol = openPositions.reduce((acc, p) => acc + p.currentValueSol, 0);
    const totalSol = wallet.solBalance + positionsValueSol;
    const totalUsd = totalSol * solPriceUsd;
    const initialSol = wallet.initialSolBalance > 0 ? wallet.initialSolBalance : totalSol;
    const pnlSol = totalSol - initialSol;
    const pnlUsd = pnlSol * solPriceUsd;
    const pnlPct = initialSol > 0 ? (pnlSol / initialSol) * 100.0 : 0.0;

    this.db.snapshots.push({
      id: this.db.nextSnapshotId++,
      timestampMillis: Date.now(),
      totalValueUsd: totalUsd,
      totalValueSol: totalSol,
      pnlUsd,
      pnlPct,
      isPaper,
    });
    if (this.db.snapshots.length > 2500) {
      this.db.snapshots = this.db.snapshots.slice(-2000);
    }
    this.commit();
  }

  recordExecution(execution: Omit<TradeExecutionEntity, 'id'>): number {
    const id = this.db.nextExecutionId++;
    this.db.executions.unshift({ ...execution, id });
    if (this.db.executions.length > 500) {
      this.db.executions = this.db.executions.slice(0, 500);
    }
    this.commit();
    return id;
  }

  recordMarketTick(tick: Omit<MarketTickEntity, 'id'>): void {
    if (tick.marketCapUsd <= 0.0 || tick.liquidityUsd < 0.0) return;
    this.db.marketTicks.push({ ...tick, id: this.db.nextTickId++ });
    const cutoff = Date.now() - 7 * 24 * 60 * 60 * 1000;
    if (this.db.marketTicks.length > 5000) {
      this.db.marketTicks = this.db.marketTicks.filter((t) => t.timestampMillis >= cutoff).slice(-4000);
    }
    this.commit();
  }

  getMarketTicks(mint: string, limit = 120): MarketTickEntity[] {
    const lim = clamp(limit, 2, 500);
    return this.db.marketTicks
      .filter((t) => t.mint === mint)
      .slice(-lim);
  }

  getRecentMarketHistory(limit = 2000): MarketTickEntity[] {
    return this.db.marketTicks.slice(-clamp(limit, 100, 10000));
  }

  recordPrediction(prediction: TradePredictionEntity): void {
    this.db.predictions.unshift(prediction);
    if (this.db.predictions.length > 1000) {
      this.db.predictions = this.db.predictions.slice(0, 1000);
    }
    this.commit();
  }

  attachPredictionToPosition(predictionId: string | null, positionId: number): void {
    if (!predictionId) return;
    const item = this.db.predictions.find((p) => p.predictionId === predictionId);
    if (item) {
      item.positionId = positionId;
      this.commit();
    }
  }

  resolvePrediction(predictionId: string | null, outcomePct: number): void {
    if (!predictionId || !Number.isFinite(outcomePct)) return;
    const item = this.db.predictions.find((p) => p.predictionId === predictionId);
    if (item) {
      item.outcomeNetReturnPct = outcomePct;
      item.resolvedAtMillis = Date.now();
      this.commit();
    }
  }

  getRecentPredictions(limit = 200): TradePredictionEntity[] {
    return this.db.predictions.slice(0, clamp(limit, 1, 1000));
  }

  recordLifecycleSnapshot(snapshot: Omit<TradeLifecycleSnapshotEntity, 'id'>): number {
    const id = this.db.nextLifecycleId++;
    this.db.lifecycleSnapshots.push({ ...snapshot, id });
    if (this.db.lifecycleSnapshots.length > 1000) {
      this.db.lifecycleSnapshots = this.db.lifecycleSnapshots.slice(-800);
    }
    this.commit();
    return id;
  }

  getLatestLifecycleSnapshot(mint: string, mode: string, eventType: string): TradeLifecycleSnapshotEntity | null {
    for (let i = this.db.lifecycleSnapshots.length - 1; i >= 0; i--) {
      const s = this.db.lifecycleSnapshots[i];
      if (s.mint === mint && s.mode === mode && s.eventType === eventType) return s;
    }
    return null;
  }

  getLatestLifecycleSnapshotForPosition(positionId: number): TradeLifecycleSnapshotEntity | null {
    for (let i = this.db.lifecycleSnapshots.length - 1; i >= 0; i--) {
      const s = this.db.lifecycleSnapshots[i];
      if (s.positionId === positionId) return s;
    }
    return null;
  }

  getLifecycleHistory(mint: string, mode: string, limit = 100): TradeLifecycleSnapshotEntity[] {
    return this.db.lifecycleSnapshots
      .filter((s) => s.mint === mint && s.mode === mode)
      .slice(-clamp(limit, 1, 1000));
  }

  addLog(agent: AgentType, level: LogLevel, message: string, contractAddress: string | null = null): void {
    this.db.logs.unshift({
      id: this.db.nextLogId++,
      timestampMillis: Date.now(),
      agentName: agent,
      level,
      message,
      contractAddress,
    });
    if (this.db.logs.length > 400) {
      this.db.logs = this.db.logs.slice(0, 400);
    }
    this.commit();
  }

  clearLogs(): void {
    this.db.logs = [];
    this.commit();
  }
}
