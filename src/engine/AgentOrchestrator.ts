import {
  AgentConfig,
  AgentStatus,
  AgentType,
  AnalystAuditRecord,
  AnalystDecision,
  AnalystSecurityData,
  LogLevel,
  NewPairSignal,
  OrchestratorStatus,
  PositionEntity,
  PositionStatus,
  TargetPool,
} from '../types/agent';
import { AdaptiveExecutionPolicy } from './AdaptiveExecutionPolicy';
import { DynamicExitPolicy, DynamicExitTrigger } from './DynamicExitPolicy';
import { DynamicHarvestPolicy, ProfitCaptureAnalytics } from './DynamicHarvestPolicy';
import {
  JupiterRiskClient,
  PumpPortalConnectionStatus,
  PumpPortalLightningClient,
  PumpPortalNewPair,
  PumpPortalWebSocketClient,
} from './ExternalClients';
import { PaperExecutionMath } from './PaperExecutionMath';
import { PeakCaptureLearning } from './PeakCaptureLearning';
import {
  ExitQualityEngine,
  FractionalKellyEngine,
  MarketFeatures,
  MarketIntelligenceEngine,
  MarketRegime,
  MarketTick,
  ProbabilityEngine,
} from './QuantCore';
import { QuickNodeMarketData, QuickNodeMarketEngine, QuickNodeRpcClient, QuickNodeSecurityEngine } from './QuickNodeEngine';
import { SettingsStore, TradingRepository, WalletCredentialsStore } from './TradingRepository';
import { LiquidityAwareExitEngine, UnifiedRiskExecutionEngine } from './UnifiedRiskExecutionEngine';

interface PendingQuickNodeCandidate {
  candidate: NewPairSignal;
  securityPromise: Promise<AnalystSecurityData | null>;
  securityAbort: AbortController;
  firstSeenAtMs: number;
  retryCount: number;
  nextRetryAtMs: number;
  lastDiagnostic: string | null;
}

interface JupiterRiskMarketData {
  symbol: string;
  liquidityUsd: number;
  marketCapUsd: number;
  priceUsd: number | null;
  pool: string;
}

interface ReentryRiskWatch {
  symbol: string;
  pool: string;
  queuedAtMillis: number;
  resolve: (data: JupiterRiskMarketData | null) => void;
  promise: Promise<JupiterRiskMarketData | null>;
  settled: boolean;
}

interface VerificationSnapshot {
  securityAudit: AnalystSecurityData;
  pool: string;
  checkedAtMs: number;
}

function clamp(val: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, val));
}

function formatCompact(value: number): string {
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1)}M`;
  if (value >= 1_000) return `${(value / 1_000).toFixed(1)}K`;
  return value.toFixed(0);
}

function formatSignedPct(value: number): string {
  return `${value >= 0 ? '+' : ''}${value.toFixed(1)}%`;
}

function formatSignedSol(value: number): string {
  return `${value >= 0 ? '+' : ''}${value.toFixed(3)} SOL`;
}

function makeUuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `pred_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`;
}

const delay = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

export class AgentOrchestrator {
  private static readonly RISK_POLL_INTERVAL_MS = 1_050;
  private static readonly PENDING_MARKET_TTL_MS = 20_000;
  private static readonly MAX_PENDING_MARKET_CANDIDATES = 300;
  private static readonly QUICKNODE_RETRY_INTERVAL_MS = 2_000;
  private static readonly VERIFICATION_SNAPSHOT_TTL_MS = 5 * 60_000;
  private static readonly REENTRY_MARKET_SNAPSHOT_TTL_MS = 15_000;
  private static readonly MAX_ANALYST_WORKERS = 4;
  private static readonly MIN_POOL_LIQUIDITY_USD = 2_000;
  private static readonly MIN_WSOL_POOL_RESERVE = 5.0;

  private status: OrchestratorStatus = {
    isRunning: false,
    scoutStatus: AgentStatus.IDLE,
    analystStatus: AgentStatus.IDLE,
    sniperStatus: AgentStatus.IDLE,
    riskStatus: AgentStatus.IDLE,
    bankStatus: AgentStatus.IDLE,
    pendingAudits: 0,
  };
  private analystAudits: AnalystAuditRecord[] = [];
  private statusListeners = new Set<(s: OrchestratorStatus) => void>();
  private auditListeners = new Set<(a: AnalystAuditRecord[]) => void>();

  private currentConfig: AgentConfig;
  private analystIntakeQueue: NewPairSignal[] = [];
  private pendingQuickNodeCandidates = new Map<string, PendingQuickNodeCandidate>();
  private activeAnalystWorkers = 0;

  private readonly quickNodeRpc: QuickNodeRpcClient;
  private readonly quickNodeMarket: QuickNodeMarketEngine;
  private readonly quickNodeSecurity: QuickNodeSecurityEngine;
  private readonly jupiterRisk: JupiterRiskClient;

  private readonly lastRiskDataWarningAt = new Map<string, number>();
  private readonly verificationSnapshots = new Map<string, VerificationSnapshot>();
  private readonly reentryCandidateMints = new Set<string>();
  private readonly reentryRiskWatchlist = new Map<string, ReentryRiskWatch>();
  private readonly pendingLiveSells = new Set<number>();
  private readonly mintLockChains = new Map<string, Promise<void>>();
  private liveReservationChain: Promise<void> = Promise.resolve();
  private reservedLiveEntrySol = 0.0;
  private recentConfirmationLatencyMs = 0;
  private lastSolPriceSyncAtMs = 0;

  private runGeneration = 0;
  private unsubPair: (() => void) | null = null;
  private unsubStatus: (() => void) | null = null;
  private lastLoggedWsState = '';

  constructor(
    private readonly lightningClient: PumpPortalLightningClient,
    private readonly walletStore: WalletCredentialsStore,
    private readonly repository: TradingRepository,
    private readonly settingsStore: SettingsStore,
    private readonly pumpPortal: PumpPortalWebSocketClient
  ) {
    this.quickNodeRpc = new QuickNodeRpcClient(
      () => this.walletStore.quickNodeEndpoint(),
      () => this.walletStore.quickNodeToken()
    );
    this.quickNodeMarket = new QuickNodeMarketEngine(this.quickNodeRpc);
    this.quickNodeSecurity = new QuickNodeSecurityEngine(this.quickNodeRpc);
    this.jupiterRisk = new JupiterRiskClient(() => this.walletStore.jupiterApiKey());

    this.currentConfig = this.settingsStore.getConfig();
    this.repository.ensureInitialized(this.currentConfig.solPriceUsd);

    this.settingsStore.subscribe((updated) => {
      this.currentConfig = updated;
      if (updated.engineEnabled && !this.status.isRunning) {
        this.start();
      } else if (!updated.engineEnabled && this.status.isRunning) {
        this.stop();
      }
    });
  }

  getStatus(): OrchestratorStatus {
    return this.status;
  }

  getAnalystAudits(): AnalystAuditRecord[] {
    return this.analystAudits;
  }

  async testQuickNodeConnection(): Promise<{ ok: boolean; slot?: number; error?: string }> {
    return this.quickNodeRpc.testConnection();
  }

  onStatusChange(cb: (s: OrchestratorStatus) => void): () => void {
    this.statusListeners.add(cb);
    cb(this.status);
    return () => this.statusListeners.delete(cb);
  }

  onAuditsChange(cb: (a: AnalystAuditRecord[]) => void): () => void {
    this.auditListeners.add(cb);
    cb(this.analystAudits);
    return () => this.auditListeners.delete(cb);
  }

  private setStatus(next: OrchestratorStatus): void {
    this.status = next;
    this.statusListeners.forEach((cb) => cb(this.status));
  }

  private upsertAudit(record: AnalystAuditRecord): void {
    this.analystAudits = [
      record,
      ...this.analystAudits.filter((r) => r.mint !== record.mint),
    ].slice(0, 50);
    this.auditListeners.forEach((cb) => cb(this.analystAudits));
  }

  start(): void {
    if (this.status.isRunning) return;
    const cfg = this.currentConfig;
    const gen = ++this.runGeneration;
    this.lastLoggedWsState = '';

    this.setStatus({
      isRunning: true,
      scoutStatus: AgentStatus.WATCHING,
      analystStatus: AgentStatus.READY,
      sniperStatus: AgentStatus.ARMED,
      riskStatus: AgentStatus.WATCHING,
      bankStatus: AgentStatus.READY,
      pendingAudits: 0,
    });

    this.repository.addLog(
      AgentType.SCOUT,
      LogLevel.INFO,
      `Orchestrator armed in ${cfg.isLiveMode ? 'LIVE' : 'PAPER'} mode • Scout: PumpPortal New Migrated Coin`
    );

    this.unsubPair = this.pumpPortal.onNewPair((migration) => {
      if (this.runGeneration !== gen) return;
      void this.handlePumpPortalMigration(migration, this.currentConfig);
    });
    this.unsubStatus = this.pumpPortal.onStatusChange((diag: PumpPortalConnectionStatus) => {
      if (this.runGeneration !== gen) return;
      if (diag.state !== this.lastLoggedWsState) {
        this.lastLoggedWsState = diag.state;
        const detail = diag.lastError ? ` • ${diag.lastError}` : '';
        this.repository.addLog(
          AgentType.SCOUT,
          diag.state.includes('ERROR') || diag.state.includes('FAILED') ? LogLevel.WARN : LogLevel.INFO,
          `PumpPortal WS: ${diag.state} • migrations ${diag.migrationEvents} • messages ${diag.receivedMessages}${detail}`
        );
      }
    });

    this.pumpPortal.start();
    void this.runAnalystDispatcherLoop(gen);
    void this.runRiskPollLoop(gen);
  }

  stop(): void {
    this.runGeneration++;
    this.unsubPair?.();
    this.unsubPair = null;
    this.unsubStatus?.();
    this.unsubStatus = null;
    this.pumpPortal.stop();

    for (const pending of this.pendingQuickNodeCandidates.values()) {
      pending.securityAbort.abort();
    }
    this.pendingQuickNodeCandidates.clear();
    this.analystIntakeQueue = [];

    this.setStatus({
      isRunning: false,
      scoutStatus: AgentStatus.IDLE,
      analystStatus: AgentStatus.IDLE,
      sniperStatus: AgentStatus.IDLE,
      riskStatus: AgentStatus.IDLE,
      bankStatus: AgentStatus.IDLE,
      pendingAudits: 0,
    });
    this.repository.addLog(AgentType.SCOUT, LogLevel.INFO, 'Orchestrator paused');
  }

  async panicSell(position: PositionEntity): Promise<void> {
    const baseConfig = this.currentConfig;
    const walletBalance = Math.max(0.0, this.repository.getWallet(position.isPaper).solBalance);
    const config = this.applyCapitalProfile(walletBalance, baseConfig);
    this.repository.addLog(
      AgentType.RISK,
      LogLevel.WARN,
      `PANIC SELL triggered for ${position.symbol}`,
      position.contractAddress
    );
    if (!position.isPaper) {
      await this.executeLiveSell(position, 100, 'PANIC_SELL', config);
    } else {
      await this.processClosedPosition({
        position,
        exitPnlPct: position.pnlPct,
        exitPnlSol: position.pnlSol,
        sellFraction: 1.0,
        reason: 'PANIC_SELL',
        config,
      });
    }
  }

  private async runAnalystDispatcherLoop(gen: number): Promise<void> {
    while (this.runGeneration === gen) {
      if (this.activeAnalystWorkers >= AgentOrchestrator.MAX_ANALYST_WORKERS) {
        await delay(50);
        continue;
      }

      const newCandidate = this.analystIntakeQueue.shift();
      if (newCandidate) {
        this.activeAnalystWorkers++;
        void this.beginQuickNodeCandidate(newCandidate, this.currentConfig, gen).finally(() => {
          this.activeAnalystWorkers = Math.max(0, this.activeAnalystWorkers - 1);
        });
        continue;
      }

      let nextPending: PendingQuickNodeCandidate | null = null;
      for (const item of this.pendingQuickNodeCandidates.values()) {
        if (!nextPending || item.nextRetryAtMs < nextPending.nextRetryAtMs) {
          nextPending = item;
        }
      }

      const now = Date.now();
      if (nextPending && nextPending.nextRetryAtMs <= now) {
        this.pendingQuickNodeCandidates.delete(nextPending.candidate.contractAddress);
        this.activeAnalystWorkers++;
        void this.retryPendingQuickNodeCandidate(nextPending, this.currentConfig, gen).finally(() => {
          this.activeAnalystWorkers = Math.max(0, this.activeAnalystWorkers - 1);
        });
        continue;
      }

      const waitMs = nextPending ? Math.max(25, Math.min(100, nextPending.nextRetryAtMs - now)) : 100;
      await delay(waitMs);
    }
  }

  private async runRiskPollLoop(gen: number): Promise<void> {
    let nextPollAtMs = performance.now();
    let lastFailureLogAtMs = 0;

    while (this.runGeneration === gen) {
      const waitMs = Math.max(0, nextPollAtMs - performance.now());
      if (waitMs > 0) await delay(waitMs);
      if (this.runGeneration !== gen) break;

      try {
        await this.pollOpenPositions();
      } catch (err: any) {
        const nowMs = performance.now();
        if (nowMs - lastFailureLogAtMs >= 15_000) {
          lastFailureLogAtMs = nowMs;
          this.repository.addLog(
            AgentType.RISK,
            LogLevel.WARN,
            `RISK POLL CYCLE FAILED • ${err?.name ?? 'Error'}: ${err?.message ?? 'unknown error'}`
          );
        }
      }

      const finishedAtMs = performance.now();
      nextPollAtMs += AgentOrchestrator.RISK_POLL_INTERVAL_MS;
      if (nextPollAtMs <= finishedAtMs) {
        const missedSlots = Math.floor((finishedAtMs - nextPollAtMs) / AgentOrchestrator.RISK_POLL_INTERVAL_MS) + 1;
        nextPollAtMs += missedSlots * AgentOrchestrator.RISK_POLL_INTERVAL_MS;
      }
    }
  }

  private async handlePumpPortalMigration(migration: PumpPortalNewPair, _config: AgentConfig): Promise<void> {
    const pool = migration.pool.toLowerCase().includes('raydium') ? 'Raydium' : 'PumpSwap';
    const symbol = (migration.cachedSymbol || migration.cachedName || migration.mint.slice(0, 4)).toUpperCase();
    const lowerPool = (migration.pool || '').toLowerCase();
    const hintOk =
      Boolean(migration.pool) &&
      lowerPool !== 'pumpswap' &&
      lowerPool !== 'pump-amm' &&
      lowerPool !== 'raydium' &&
      /^[1-9A-HJ-NP-Za-km-z]{32,44}$/.test(migration.pool);

    const signal: NewPairSignal = {
      contractAddress: migration.mint,
      symbol,
      liquidityUsd: 0.0,
      marketCapUsd: 0.0,
      pool,
      migrationSignature: migration.signature || null,
      firstSeenAtMs: Date.now(),
      poolAddressHint: hintOk ? migration.pool : null,
    };

    this.processScoutSignal(signal);
    this.repository.addLog(
      AgentType.SCOUT,
      LogLevel.INFO,
      `SCOUT NEW MIGRATED COIN • ${signal.symbol} • ${signal.pool}${
        migration.signature ? ` • tx ${migration.signature.slice(0, 8)}...` : ''
      }`,
      signal.contractAddress
    );
  }

  private processScoutSignal(signal: NewPairSignal): void {
    const placeholder: AnalystAuditRecord = {
      mint: signal.contractAddress,
      symbol: signal.symbol,
      pool: signal.pool,
      decision: AnalystDecision.PENDING,
      riskLevel: 'Checking',
      riskScore: null,
      top10HoldersPct: null,
      devHoldingPct: null,
      insiderPct: null,
      liquidityUsd: null,
      marketCapUsd: null,
      reasons: ['Waiting for Analyst audit'],
      tokenName: null,
      imageUrl: null,
      predictionId: null,
      isReentryQuant: false,
      momentumPct: null,
      volatilityPct: null,
      liquidityChangePct: null,
      marketRegime: null,
      probabilityProfit: null,
      probabilityLoss: null,
      expectedNetReturnPct: null,
      quantConfidence: null,
      orderFlowAvailable: false,
      checkedAtMillis: Date.now(),
    };
    this.upsertAudit(placeholder);

    if (this.analystIntakeQueue.length < 256) {
      this.analystIntakeQueue.push(signal);
      this.repository.addLog(
        AgentType.SCOUT,
        LogLevel.PASS,
        `MIGRATION DETECTED • ${signal.symbol} • sent to Analyst`,
        signal.contractAddress
      );
    } else {
      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.WARN,
        'Analyst queue full; migrated token not submitted',
        signal.contractAddress
      );
    }
  }

  private async beginQuickNodeCandidate(
    candidate: NewPairSignal,
    config: AgentConfig,
    gen: number
  ): Promise<void> {
    if (this.runGeneration !== gen) return;
    const isReentry = this.reentryCandidateMints.delete(candidate.contractAddress);
    if (this.pendingQuickNodeCandidates.has(candidate.contractAddress)) return;

    const cachedVerification = isReentry
      ? this.verificationSnapshots.get(candidate.contractAddress)
      : undefined;
    const validCachedVerification =
      cachedVerification &&
      Date.now() - cachedVerification.checkedAtMs <= AgentOrchestrator.VERIFICATION_SNAPSHOT_TTL_MS &&
      cachedVerification.pool.toLowerCase() === candidate.pool.toLowerCase()
        ? cachedVerification
        : null;

    let market: QuickNodeMarketData | null = null;
    let lastDiagnostic: string | null = null;
    try {
      market = await this.quickNodeMarket.resolve(
        candidate.contractAddress,
        candidate.migrationSignature,
        candidate.poolAddressHint,
        (reason) => {
          lastDiagnostic = reason;
          this.repository.addLog(
            AgentType.ANALYST,
            LogLevel.WARN,
            `QUICKNODE MARKET RESOLVE • ${reason}`,
            candidate.contractAddress
          );
        }
      );
    } catch (err: any) {
      lastDiagnostic = err?.message ?? 'QuickNode resolve exception';
      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.WARN,
        `QUICKNODE MARKET RESOLVE FAILED • ${err?.name ?? 'Error'}: ${err?.message ?? 'unknown error'}`,
        candidate.contractAddress
      );
    }

    if (this.runGeneration !== gen) return;

    if (!market) {
      const abort = new AbortController();
      const noAudit = Promise.resolve(null);
      const isNonRetryable =
        lastDiagnostic === 'QUICKNODE_CREDENTIALS_MISSING' ||
        Boolean(lastDiagnostic?.startsWith('QUICKNODE_')) ||
        Boolean(lastDiagnostic?.startsWith('RPC_HTTP_401')) ||
        Boolean(lastDiagnostic?.startsWith('RPC_HTTP_403')) ||
        Boolean(lastDiagnostic?.startsWith('QUOTE_MINT_UNSUPPORTED'));
      if (isNonRetryable || Date.now() - candidate.firstSeenAtMs >= AgentOrchestrator.PENDING_MARKET_TTL_MS) {
        await this.skipUnresolvedQuickNodeCandidate(candidate, noAudit, abort, lastDiagnostic);
      } else {
        this.enqueuePendingQuickNode({
          candidate,
          securityPromise: noAudit,
          securityAbort: abort,
          firstSeenAtMs: candidate.firstSeenAtMs,
          retryCount: 0,
          nextRetryAtMs: Date.now() + AgentOrchestrator.QUICKNODE_RETRY_INTERVAL_MS,
          lastDiagnostic,
        });
      }
      return;
    }

    this.syncSolPriceFromMarket(market);

    const reuseVerification = validCachedVerification != null;
    const abort = new AbortController();
    const securityPromise = validCachedVerification
      ? Promise.resolve(validCachedVerification.securityAudit)
      : this.quickNodeSecurity.auditWithRetry(candidate.contractAddress, market, 15_000, abort.signal);

    this.repository.addLog(
      AgentType.ANALYST,
      LogLevel.INFO,
      'QuickNode market verified • PumpSwap pool validated • security audit running',
      candidate.contractAddress
    );

    await this.evaluateAnalystCandidate({
      candidate,
      config,
      rug: null,
      market,
      refreshVerificationSnapshot: false,
      recordMarketTick: false,
    });

    this.launchSecurityAuditCompletion({
      candidate,
      config,
      rugPromise: securityPromise,
      market,
      refreshVerificationSnapshot: !reuseVerification,
      recordMarketTick: false,
      gen,
    });
  }

  private async retryPendingQuickNodeCandidate(
    pending: PendingQuickNodeCandidate,
    config: AgentConfig,
    gen: number
  ): Promise<void> {
    if (this.runGeneration !== gen) return;
    const candidate = pending.candidate;
    if (Date.now() - pending.firstSeenAtMs >= AgentOrchestrator.PENDING_MARKET_TTL_MS) {
      await this.skipUnresolvedQuickNodeCandidate(
        candidate,
        pending.securityPromise,
        pending.securityAbort,
        pending.lastDiagnostic
      );
      return;
    }

    let market: QuickNodeMarketData | null = null;
    try {
      market = await this.quickNodeMarket.resolve(
        candidate.contractAddress,
        candidate.migrationSignature,
        candidate.poolAddressHint,
        (reason) => {
          pending.lastDiagnostic = reason;
          this.repository.addLog(
            AgentType.ANALYST,
            LogLevel.WARN,
            `QUICKNODE MARKET RESOLVE • ${reason}`,
            candidate.contractAddress
          );
        }
      );
    } catch (err: any) {
      pending.lastDiagnostic = err?.message ?? 'QuickNode resolve exception';
      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.WARN,
        `QUICKNODE MARKET RESOLVE FAILED • ${err?.name ?? 'Error'}: ${err?.message ?? 'unknown error'}`,
        candidate.contractAddress
      );
    }

    if (this.runGeneration !== gen) return;

    if (!market) {
      pending.retryCount += 1;
      pending.nextRetryAtMs = Date.now() + AgentOrchestrator.QUICKNODE_RETRY_INTERVAL_MS;
      this.enqueuePendingQuickNode(pending);
      return;
    }

    this.syncSolPriceFromMarket(market);

    pending.securityAbort.abort();
    const abort = new AbortController();
    pending.securityAbort = abort;
    pending.securityPromise = this.quickNodeSecurity.auditWithRetry(candidate.contractAddress, market, 15_000, abort.signal);

    await this.evaluateAnalystCandidate({
      candidate,
      config,
      rug: null,
      market,
      refreshVerificationSnapshot: false,
      recordMarketTick: false,
    });
    this.launchSecurityAuditCompletion({
      candidate,
      config,
      rugPromise: pending.securityPromise,
      market,
      refreshVerificationSnapshot: true,
      recordMarketTick: false,
      gen,
    });
    this.repository.addLog(
      AgentType.ANALYST,
      LogLevel.PASS,
      `QUICKNODE POOL RESOLVED • PumpSwap pool validated • retry ${pending.retryCount + 1}`,
      candidate.contractAddress
    );
  }

  private async skipUnresolvedQuickNodeCandidate(
    candidate: NewPairSignal,
    securityPromise: Promise<AnalystSecurityData | null>,
    abort: AbortController,
    diagnostic: string | null = null
  ): Promise<void> {
    const rug = await Promise.race([securityPromise, delay(150).then(() => null)]).catch(() => null);
    if (!rug) abort.abort();

    const reasonText =
      diagnostic === 'QUICKNODE_CREDENTIALS_MISSING' ||
      diagnostic?.startsWith('QUICKNODE_') ||
      diagnostic?.startsWith('RPC_HTTP_401') ||
      diagnostic?.startsWith('RPC_HTTP_403')
        ? 'QuickNode RPC credentials are missing or invalid — configure Endpoint & Token in Settings'
        : 'QuickNode PumpSwap pool could not be validated within 20 seconds';

    const skipped: AnalystAuditRecord = {
      mint: candidate.contractAddress,
      symbol: rug?.symbol || candidate.symbol,
      pool: candidate.pool,
      decision: AnalystDecision.SKIPPED,
      riskLevel: rug?.riskLevel ?? 'Unavailable',
      riskScore: rug?.riskScore ?? null,
      top10HoldersPct: rug?.top10HoldersPct ?? null,
      devHoldingPct: rug?.devHoldingPct ?? null,
      insiderPct: rug?.insiderPct ?? null,
      liquidityUsd: null,
      marketCapUsd: null,
      reasons: [reasonText],
      tokenName: rug?.name || null,
      imageUrl: null,
      predictionId: null,
      isReentryQuant: false,
      momentumPct: null,
      volatilityPct: null,
      liquidityChangePct: null,
      marketRegime: null,
      probabilityProfit: null,
      probabilityLoss: null,
      expectedNetReturnPct: null,
      quantConfidence: null,
      orderFlowAvailable: false,
      checkedAtMillis: Date.now(),
    };
    this.upsertAudit(skipped);
    this.repository.addLog(
      AgentType.ANALYST,
      LogLevel.WARN,
      `SKIP ${candidate.symbol} • ${reasonText}`,
      candidate.contractAddress
    );
  }

  private enqueuePendingQuickNode(pending: PendingQuickNodeCandidate): void {
    const mint = pending.candidate.contractAddress;
    if (this.pendingQuickNodeCandidates.has(mint)) return;
    if (this.pendingQuickNodeCandidates.size >= AgentOrchestrator.MAX_PENDING_MARKET_CANDIDATES) {
      let oldest: PendingQuickNodeCandidate | null = null;
      for (const item of this.pendingQuickNodeCandidates.values()) {
        if (!oldest || item.firstSeenAtMs < oldest.firstSeenAtMs) oldest = item;
      }
      if (oldest) {
        this.pendingQuickNodeCandidates.delete(oldest.candidate.contractAddress);
        oldest.securityAbort.abort();
        this.repository.addLog(
          AgentType.ANALYST,
          LogLevel.WARN,
          'PENDING QUEUE FULL • dropped oldest QuickNode pool wait candidate',
          oldest.candidate.contractAddress
        );
      }
    }
    this.pendingQuickNodeCandidates.set(mint, pending);

    const existing = this.analystAudits.find((a) => a.mint === mint);
    this.upsertAudit({
      mint,
      symbol: existing?.symbol ?? pending.candidate.symbol,
      pool: pending.candidate.pool,
      decision: AnalystDecision.PENDING,
      riskLevel: 'Waiting for QuickNode',
      riskScore: existing?.riskScore ?? null,
      top10HoldersPct: existing?.top10HoldersPct ?? null,
      devHoldingPct: existing?.devHoldingPct ?? null,
      insiderPct: existing?.insiderPct ?? null,
      liquidityUsd: null,
      marketCapUsd: null,
      reasons: ['Waiting for validated PumpSwap pool • background retry'],
      tokenName: existing?.tokenName ?? null,
      imageUrl: existing?.imageUrl ?? null,
      predictionId: null,
      isReentryQuant: false,
      momentumPct: null,
      volatilityPct: null,
      liquidityChangePct: null,
      marketRegime: null,
      probabilityProfit: null,
      probabilityLoss: null,
      expectedNetReturnPct: null,
      quantConfidence: null,
      orderFlowAvailable: false,
      checkedAtMillis: Date.now(),
    });
  }

  private launchSecurityAuditCompletion(params: {
    candidate: NewPairSignal;
    config: AgentConfig;
    rugPromise: Promise<AnalystSecurityData | null>;
    market: QuickNodeMarketData;
    refreshVerificationSnapshot: boolean;
    recordMarketTick: boolean;
    gen: number;
  }): void {
    void (async () => {
      let rug: AnalystSecurityData | null = null;
      try {
        rug = await params.rugPromise;
      } catch {
        rug = null;
      }
      if (this.runGeneration !== params.gen) return;
      await this.evaluateAnalystCandidate({
        candidate: params.candidate,
        config: params.config,
        rug,
        market: params.market,
        refreshVerificationSnapshot: params.refreshVerificationSnapshot && rug != null,
        recordMarketTick: params.recordMarketTick,
        securityAuditTimedOut: rug == null,
      });
      if (rug == null) {
        this.repository.addLog(
          AgentType.ANALYST,
          LogLevel.WARN,
          `QUICKNODE SECURITY TIMEOUT • ${params.candidate.symbol} • 15s per-coin limit; entry remains blocked`,
          params.candidate.contractAddress
        );
      }
    })();
  }

  private async evaluateAnalystCandidate(params: {
    candidate: NewPairSignal;
    config: AgentConfig;
    rug: AnalystSecurityData | null;
    market: QuickNodeMarketData;
    refreshVerificationSnapshot?: boolean;
    recordMarketTick?: boolean;
    securityAuditTimedOut?: boolean;
  }): Promise<void> {
    const {
      candidate,
      config,
      rug,
      market,
      refreshVerificationSnapshot = true,
      recordMarketTick = true,
      securityAuditTimedOut = false,
    } = params;

    if (recordMarketTick) {
      this.repository.recordMarketTick({
        mint: candidate.contractAddress,
        timestampMillis: Date.now(),
        priceUsd: market.priceUsd,
        marketCapUsd: market.marketCapUsd,
        liquidityUsd: market.liquidityUsd,
        buyVolumeUsd: 0.0,
        sellVolumeUsd: 0.0,
        buyCount: 0,
        sellCount: 0,
      });
    }

    const history = this.repository.getMarketTicks(candidate.contractAddress);
    const features = MarketIntelligenceEngine.analyze(
      history.map((it) => ({
        timestampMillis: it.timestampMillis,
        price: it.priceUsd != null && Number.isFinite(it.priceUsd) && it.priceUsd > 0 ? it.priceUsd : Number.NaN,
        liquidityUsd: it.liquidityUsd,
        buyVolumeUsd: it.buyVolumeUsd,
        sellVolumeUsd: it.sellVolumeUsd,
        buyCount: it.buyCount,
        sellCount: it.sellCount,
      }))
    );

    const reasons: string[] = [];
    const riskLevel = rug?.riskLevel ?? (securityAuditTimedOut ? 'Unavailable' : 'Checking');
    const symbol = market.symbol || rug?.symbol || candidate.symbol;
    const liquidity = market.liquidityUsd;
    const marketCap = market.marketCapUsd;

    if (rug == null) {
      reasons.push(
        securityAuditTimedOut
          ? 'QuickNode security audit timed out after 15 seconds • entry blocked'
          : 'QuickNode security audit pending • entry blocked'
      );
    }

    let decision = AnalystDecision.PENDING;
    if (rug != null) {
      if (config.requireMintDisabled) {
        if (rug.mintDisabled === false) reasons.push('Mint authority active');
        else if (rug.mintDisabled === null) reasons.push('Mint authority data unavailable');
      }
      if (config.requireFreezeDisabled) {
        if (rug.freezeDisabled === false) reasons.push('Freeze authority active');
        else if (rug.freezeDisabled === null) reasons.push('Freeze authority data unavailable');
      }
      if (rug.top10HoldersPct == null) reasons.push('Top 10 holder data unavailable');
      else if (rug.top10HoldersPct > config.maxTop10HoldersPct) {
        reasons.push(`Top 10 holders ${rug.top10HoldersPct.toFixed(1)}% > ${config.maxTop10HoldersPct.toFixed(1)}%`);
      }
      if (rug.devHoldingPct == null) reasons.push('Creator holding data unavailable');
      else if (rug.devHoldingPct > config.maxDevHoldingPct) {
        reasons.push(`Dev holding ${rug.devHoldingPct.toFixed(1)}% > ${config.maxDevHoldingPct.toFixed(1)}%`);
      }
      if (rug.riskLevel.toLowerCase() === 'danger') {
        const dangerDetails = rug.risks.filter((r) => r.startsWith('DANGER:'));
        if (dangerDetails.length > 0) {
          reasons.push(...dangerDetails);
        } else {
          reasons.push('QuickNode security level: Danger');
        }
      }
      if (rug.riskLevel.toLowerCase() === 'warn') reasons.push('QuickNode security warning — manual review required');
      if (rug.riskLevel.toLowerCase() === 'unknown' || rug.riskLevel.toLowerCase() === 'partial') {
        reasons.push(`${rug.source} security audit is partial • missing fields remain UNKNOWN`);
      }

      if (config.targetPool !== TargetPool.ALL) {
        const resolvedPool = market.pool;
        const poolKnown = Boolean(resolvedPool && resolvedPool.toLowerCase() !== 'unknown');
        if (!poolKnown) {
          reasons.push('Target pool unresolved; waiting for DEX metadata');
        } else {
          const matchesTarget =
            config.targetPool === TargetPool.RAYDIUM
              ? resolvedPool.toLowerCase() === 'raydium'
              : resolvedPool.toLowerCase() === 'pumpswap';
          if (!matchesTarget) {
            reasons.push(`Target pool mismatch: ${resolvedPool} != ${config.targetPool}`);
          }
        }
      }

      if (liquidity <= 0.0) {
        reasons.push('Liquidity data unavailable');
      } else if (liquidity < AgentOrchestrator.MIN_POOL_LIQUIDITY_USD) {
        reasons.push(`Pool liquidity $${formatCompact(liquidity)} < min $${formatCompact(AgentOrchestrator.MIN_POOL_LIQUIDITY_USD)}`);
      }
      if (
        market.quoteMint === QuickNodeMarketEngine.WSOL_MINT &&
        market.quoteReserve < AgentOrchestrator.MIN_WSOL_POOL_RESERVE
      ) {
        reasons.push(`Pool SOL reserve ${market.quoteReserve.toFixed(2)} < min ${AgentOrchestrator.MIN_WSOL_POOL_RESERVE.toFixed(1)} SOL`);
      }
      if (marketCap <= 0.0) reasons.push('Market cap / FDV unavailable');
      else if (marketCap > config.maxMarketCapUsd) {
        reasons.push(`Market cap $${formatCompact(marketCap)} > max $${formatCompact(config.maxMarketCapUsd)}`);
      }

      const hardFailure = reasons.some(
        (r) =>
          r.toLowerCase().includes('active') ||
          r.includes(' > ') ||
          r.includes(' < min ') ||
          r.toLowerCase().includes('danger') ||
          r.startsWith('Target pool mismatch')
      );
      decision = hardFailure ? AnalystDecision.REJECTED : reasons.length === 0 ? AnalystDecision.PASS : AnalystDecision.PENDING;
    }

    if (refreshVerificationSnapshot && rug != null && decision !== AnalystDecision.REJECTED) {
      this.verificationSnapshots.set(candidate.contractAddress, {
        securityAudit: rug,
        pool: market.pool,
        checkedAtMs: Date.now(),
      });
    }

    const audit: AnalystAuditRecord = {
      mint: candidate.contractAddress,
      symbol,
      pool: market.pool,
      decision,
      riskLevel,
      riskScore: rug?.riskScore ?? null,
      top10HoldersPct: rug?.top10HoldersPct ?? null,
      devHoldingPct: rug?.devHoldingPct ?? null,
      insiderPct: rug?.insiderPct ?? null,
      liquidityUsd: liquidity,
      marketCapUsd: marketCap,
      reasons: reasons.length > 0 ? reasons : [`${rug?.source ?? 'Security'} audit • configured security and market checks passed`],
      tokenName: market.tokenName ?? (rug?.name || null),
      imageUrl: market.imageUrl,
      predictionId: null,
      isReentryQuant: false,
      momentumPct: features.momentumPct,
      volatilityPct: features.volatilityPct,
      liquidityChangePct: features.liquidityChangePct,
      marketRegime: features.regime,
      probabilityProfit: null,
      probabilityLoss: null,
      expectedNetReturnPct: null,
      quantConfidence: null,
      orderFlowAvailable: features.buyPressurePct != null,
      checkedAtMillis: Date.now(),
    };
    this.upsertAudit(audit);

    if (decision === AnalystDecision.PASS) {
      const quantAudit = this.recordInitialEntryQuant(audit, config.isLiveMode ? 'LIVE' : 'PAPER');
      this.upsertAudit(quantAudit);
      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.PASS,
        `LOLOS ${quantAudit.symbol} • ${rug?.source ?? 'Security'} ${quantAudit.riskLevel} • Top10 ${(quantAudit.top10HoldersPct ?? 0).toFixed(1)}% • Liq ${formatCompact(liquidity)} • MC ${formatCompact(marketCap)} • QUANT P(win) ${((quantAudit.probabilityProfit ?? 0) * 100).toFixed(1)}% • confidence ${((quantAudit.quantConfidence ?? 0) * 100).toFixed(1)}%`,
        quantAudit.mint
      );
      await this.triggerSniper(quantAudit, quantAudit.pool, config);
    } else if (decision === AnalystDecision.REJECTED) {
      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.WARN,
        `DITOLAK ${audit.symbol}: ${reasons.join(' • ')}`,
        audit.mint
      );
    } else if (decision === AnalystDecision.PENDING) {
      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.INFO,
        `PENDING ${audit.symbol}: ${reasons.join(' • ')}`,
        audit.mint
      );
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `MANUAL REVIEW REQUIRED • ${audit.symbol} • QuickNode security warning; automatic entry blocked`,
        audit.mint
      );
    }
  }

  private recordInitialEntryQuant(audit: AnalystAuditRecord, mode: string): AnalystAuditRecord {
    const prior = this.repository.getRecentPredictions(500).filter(
      (it) => it.outcomeNetReturnPct != null && it.mode === mode
    );
    const returns = prior
      .map((it) => it.outcomeNetReturnPct)
      .filter((v): v is number => v != null && Number.isFinite(v));
    const wins = returns.filter((v) => v > 0.05);
    const losses = returns.filter((v) => v < -0.05);
    const other = returns.length - wins.length - losses.length;
    const avgWin = wins.length > 0 ? wins.reduce((a, b) => a + b, 0) / wins.length : 0.0;
    const avgLoss = losses.length > 0 ? losses.reduce((a, b) => a + Math.abs(b), 0) / losses.length : 0.0;

    const base = ProbabilityEngine.estimate({
      wins: wins.length,
      losses: losses.length,
      other,
      averageWinPct: avgWin,
      averageLossPct: avgLoss,
      roundTripCostPct: 0.0,
    });
    const regime =
      audit.marketRegime && audit.marketRegime in MarketRegime
        ? (audit.marketRegime as MarketRegime)
        : MarketRegime.INSUFFICIENT_DATA;
    const probability = ProbabilityEngine.estimateConditioned({
      base,
      resolved: prior,
      mint: audit.mint,
      regime,
      momentumPct: audit.momentumPct ?? 0.0,
      volatilityPct: audit.volatilityPct ?? 0.0,
      liquidityChangePct: audit.liquidityChangePct ?? 0.0,
    });
    const predictionId = makeUuid();
    this.repository.recordPrediction({
      predictionId,
      mint: audit.mint,
      mode,
      createdAtMillis: Date.now(),
      marketRegime: regime,
      momentumPct: audit.momentumPct ?? 0.0,
      volatilityPct: audit.volatilityPct ?? 0.0,
      liquidityChangePct: audit.liquidityChangePct ?? 0.0,
      probabilityProfit: probability.probabilityProfit,
      probabilityLoss: probability.probabilityLoss,
      probabilityOther: probability.probabilityOther,
      confidence: probability.confidence,
      expectedNetReturnPct: 0.0,
      positionId: null,
      outcomeNetReturnPct: null,
      resolvedAtMillis: null,
    });

    this.repository.addLog(
      AgentType.ANALYST,
      LogLevel.INFO,
      `INITIAL QUANT • ${audit.symbol} • P(win) ${(probability.probabilityProfit * 100).toFixed(1)}% • ${
        probability.modelApplied ? '3-CLASS MODEL' : 'BAYESIAN BASELINE'
      } • evidence ${probability.evidenceSufficient ? 'VALIDATED' : 'INSUFFICIENT'} • holdout Brier ${
        probability.calibrationBrierScore != null ? probability.calibrationBrierScore.toFixed(3) : 'N/A'
      } • sample support ${(probability.confidence * 100).toFixed(1)}% • resolved samples ${returns.length} • EV gate OFF`,
      audit.mint
    );

    return {
      ...audit,
      predictionId,
      isReentryQuant: false,
      probabilityProfit: probability.probabilityProfit,
      probabilityLoss: probability.probabilityLoss,
      expectedNetReturnPct: null,
      quantConfidence: probability.confidence,
    };
  }

  private withMintLock<T>(mint: string, fn: () => Promise<T>): Promise<T> {
    const prev = this.mintLockChains.get(mint) ?? Promise.resolve();
    const next = prev.then(fn, fn);
    const tail = next.then(() => undefined, () => undefined);
    this.mintLockChains.set(mint, tail);
    return next;
  }

  private withLiveReservationLock<T>(fn: () => Promise<T>): Promise<T> {
    const next = this.liveReservationChain.then(fn, fn);
    this.liveReservationChain = next.then(() => undefined, () => undefined);
    return next;
  }

  private async triggerSniper(
    report: AnalystAuditRecord,
    pool: string,
    config: AgentConfig,
    marketRefresh?: ReentryRiskWatch | null
  ): Promise<void> {
    await this.withMintLock(report.mint, () =>
      this.triggerSniperLocked(report, pool, config, marketRefresh)
    );
  }

  private async triggerSniperLocked(
    initialReport: AnalystAuditRecord,
    pool: string,
    inputConfig: AgentConfig,
    marketRefresh?: ReentryRiskWatch | null
  ): Promise<void> {
    const mode = inputConfig.isLiveMode ? 'LIVE' : 'PAPER';
    const isPaper = !inputConfig.isLiveMode;
    if (this.repository.hasTerminalExitForMint(initialReport.mint, isPaper)) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `BUY BLOCKED • ${initialReport.symbol} • mint permanently locked after STOP_LOSS / MAX_DRAWDOWN / LIQUIDITY_COLLAPSE`,
        initialReport.mint
      );
      return;
    }

    let report = await this.refreshReentryMarketIfReady(initialReport, marketRefresh ?? null, mode);
    if (initialReport.isReentryQuant && (report.expectedNetReturnPct ?? 0.0) < 0.0) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `RE-ENTRY SKIPPED • Net EV is negative ${(report.expectedNetReturnPct ?? 0.0).toFixed(2)}%`,
        report.mint
      );
      return;
    }

    const active = this.repository.getActivePositions(isPaper);
    const balanceForCapacity = Math.max(0.0, this.repository.getWallet(isPaper).solBalance);
    const config = this.applyCapitalProfile(balanceForCapacity, inputConfig);
    const capitalProfile = this.capitalProfileName(balanceForCapacity, inputConfig);
    if (inputConfig.sniperAutoEnabled && inputConfig.autoSizingEnabled) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `CAPITAL PROFILE ${capitalProfile} • wallet ${(balanceForCapacity * inputConfig.solPriceUsd).toFixed(2)} • priority fee ${config.priorityFeeSol.toFixed(6)} SOL • min auto entry 0.001 SOL`
      );
    }

    const effectiveMaxPositions = this.calculateMaxConcurrentPositions(balanceForCapacity, config);
    if (effectiveMaxPositions <= 0 || active.length >= effectiveMaxPositions) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `Skipped ${report.symbol}: active positions ${active.length}/${effectiveMaxPositions} (balance-aware capacity; ceiling ${config.maxConcurrentPositions})`,
        report.mint
      );
      return;
    }

    const sameMintActive = active.filter((p) => p.contractAddress.toLowerCase() === report.mint.toLowerCase());
    if (sameMintActive.length > 0) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `SEQUENTIAL ENTRY WAIT • ${report.symbol} • previous entry is still open`,
        report.mint
      );
      return;
    }

    const mintLimit = clamp(Math.trunc(config.maxEntriesPerMint), 1, 20);
    const completedEntries = this.repository.countAllEntriesForMint(report.mint, isPaper);
    if (completedEntries >= mintLimit) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `SEQUENCE COMPLETE • ${report.symbol} • max entries reached (${completedEntries}/${mintLimit})`,
        report.mint
      );
      return;
    }
    if (this.repository.hasTerminalExitForMint(report.mint, isPaper)) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `SEQUENCE HALTED • ${report.symbol} • previous terminal exit (STOP_LOSS / MAX_DRAWDOWN / LIQUIDITY_COLLAPSE)`,
        report.mint
      );
      return;
    }
    if (completedEntries > 0) {
      const previous = this.repository.getLatestEntryForMint(report.mint, isPaper);
      if (!previous || previous.status !== PositionStatus.CLOSED || previous.pnlSol <= 0.0) {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.INFO,
          `SEQUENTIAL ENTRY WAIT • ${report.symbol} • previous entry must close in net profit`,
          report.mint
        );
        return;
      }
    }

    const currentMintExposure = sameMintActive.reduce((acc, p) => acc + p.principalSol, 0);
    const exposureCeiling = clamp(config.maxExposurePerMintSol, 0.01, 100.0);
    const exposureLimit = Math.min(exposureCeiling, this.capEntryByMaxPriceImpact(report, exposureCeiling, config));
    const remainingMintExposure = Math.max(0.0, exposureLimit - currentMintExposure);
    this.repository.addLog(
      AgentType.SNIPER,
      LogLevel.INFO,
      `DYNAMIC EXPOSURE • ceiling ${exposureCeiling.toFixed(3)} SOL • pool capacity ${exposureLimit.toFixed(3)} SOL • used ${currentMintExposure.toFixed(3)} SOL • available ${remainingMintExposure.toFixed(3)} SOL`,
      report.mint
    );
    if (remainingMintExposure < 0.001) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `BUY BLOCKED • ${report.symbol} max exposure reached (${currentMintExposure.toFixed(3)}/${exposureLimit.toFixed(3)} SOL)`,
        report.mint
      );
      return;
    }

    if (!config.isLiveMode) {
      const walletBalanceSol = Math.max(0.0, this.repository.getWallet(true).solBalance);
      const spendableAfterReserve = Math.max(0.0, walletBalanceSol - Math.max(0.0, config.walletReserveSol));
      if (marketRefresh?.settled && report.predictionId === initialReport.predictionId) {
        report = await this.refreshReentryMarketIfReady(report, marketRefresh, mode);
      }
      if (initialReport.isReentryQuant && (report.expectedNetReturnPct ?? 0.0) < 0.0) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'RE-ENTRY SKIPPED • refreshed Net EV is negative', report.mint);
        return;
      }
      const calculatedSize = this.calculateEntrySize(report, config, walletBalanceSol, spendableAfterReserve, false);
      if (calculatedSize == null) return;

      if (this.repository.hasTerminalExitForMint(report.mint, isPaper)) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'PAPER BUY CANCELLED • mint terminal lock became active before execution', report.mint);
        return;
      }
      const entrySizeSol = Math.min(calculatedSize, remainingMintExposure);
      if (entrySizeSol < 0.001) return;

      const executionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct,
        config.priorityFeeSol,
        entrySizeSol,
        report.liquidityUsd,
        report.volatilityPct ?? 0.0,
        0.35,
        this.networkCongestionEstimate()
      );
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `EXECUTION INTELLIGENCE • execution risk score ${executionQuote.executionRiskScorePct.toFixed(1)}% • slippage ${executionQuote.slippagePct.toFixed(1)}% • priority fee ${executionQuote.priorityFeeSol.toFixed(6)} SOL`,
        report.mint
      );
      const executionConfig = { ...config, priorityFeeSol: executionQuote.priorityFeeSol };
      if (!this.passesFeeBurdenCheck(report, entrySizeSol, executionConfig)) return;

      const buyFeeEstimateSol = this.estimatedSideFeeSol(executionConfig, entrySizeSol);
      if (entrySizeSol + buyFeeEstimateSol > spendableAfterReserve) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'BUY BLOCKED • wallet cannot cover entry + estimated BUY fee', report.mint);
        return;
      }
      const entryCostSol = entrySizeSol + buyFeeEstimateSol;
      const entryMc = report.marketCapUsd;
      if (entryMc == null) return;

      const openResult = this.repository.openPosition({
        contractAddress: report.mint,
        symbol: report.symbol,
        pool,
        entryMarketCapUsd: entryMc,
        investedSol: entryCostSol,
        isPaper: true,
        solPriceUsd: config.solPriceUsd,
        tokenName: report.tokenName,
        tokenImageUrl: report.imageUrl,
        maxEntriesPerMint: config.maxEntriesPerMint,
        maxExposurePerMintSol: exposureLimit,
        principalSol: entrySizeSol,
        predictionId: report.predictionId,
      });

      if (openResult.ok) {
        const opened = openResult.position;
        this.repository.initializePositionHarvest(opened.id, 1.0);
        this.repository.attachPredictionToPosition(report.predictionId, opened.id);
        this.repository.recordExecution({
          positionId: opened.id,
          contractAddress: report.mint,
          symbol: report.symbol,
          side: 'BUY',
          mode: 'PAPER',
          pool,
          status: 'SIMULATED',
          requestedAmountSol: entrySizeSol,
          walletDeltaSol: -entryCostSol,
          networkFeeSol: buyFeeEstimateSol,
          requestedSlippagePct: executionQuote.slippagePct,
          requestedPriorityFeeSol: executionQuote.priorityFeeSol,
          estimatedPriceImpactPct: this.estimatePriceImpactPct(report.liquidityUsd, entrySizeSol, config),
          liquiditySnapshotUsd: report.liquidityUsd,
          transactionSignature: null,
          tokenAmountDelta: null,
          effectivePriceSolPerToken: null,
          parsedSlot: null,
          parsedBlockTime: null,
          parseStatus: null,
          timestampMillis: Date.now(),
          notes: 'Paper execution; token quantity and realized market slippage are not simulated.',
        });
        const buyMarket = this.repository.getMarketTicks(report.mint, 1).slice(-1)[0];
        this.recordLifecycleSnapshot({
          positionId: opened.id,
          mint: report.mint,
          symbol: report.symbol,
          pool,
          mode: 'PAPER',
          eventType: 'BUY',
          executionPriceSolPerToken: null,
          tokenAmountDelta: null,
          walletDeltaSol: -entryCostSol,
          networkFeeSol: buyFeeEstimateSol,
          netPnlSol: null,
          marketPriceUsd: buyMarket?.priceUsd ?? null,
          marketCapUsd: entryMc,
          liquidityUsd: report.liquidityUsd,
          momentumPct: report.momentumPct,
          volatilityPct: report.volatilityPct,
          liquidityChangePct: report.liquidityChangePct,
          probabilityProfit: report.probabilityProfit,
          expectedNetReturnPct: report.expectedNetReturnPct,
          predictionId: report.predictionId,
          transactionSignature: null,
          marketTimestampMillis: buyMarket?.timestampMillis ?? report.checkedAtMillis,
        });
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.EXEC,
          `PAPER BUY ${report.symbol} • ${entrySizeSol.toFixed(3)} SOL + est. fee ${buyFeeEstimateSol.toFixed(4)} SOL @ MC ${formatCompact(entryMc)}`,
          report.mint
        );
      } else {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          `PAPER BUY blocked for ${report.symbol}: ${openResult.error}`,
          report.mint
        );
      }
      return;
    }

    // LIVE MODE
    const allocation = await this.withLiveReservationLock(async () => {
      const apiKey = this.walletStore.apiKey();
      const walletAddress = this.walletStore.publicAddress();
      if (!apiKey || !walletAddress) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.ERROR, 'LIVE BUY BLOCKED • Lightning wallet is not connected', report.mint);
        return null;
      }
      const walletBalanceSol = Math.max(0.0, this.repository.getWallet(false).solBalance);
      if (walletBalanceSol <= 0.0) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'LIVE BUY BLOCKED • Wallet balance is empty or not refreshed yet', report.mint);
        return null;
      }
      const reserveSol = Math.max(0.0, config.walletReserveSol);
      const spendableBeforeFees = Math.max(0.0, walletBalanceSol - reserveSol - this.reservedLiveEntrySol);
      if (spendableBeforeFees < 0.001) {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          `BUY BLOCKED • wallet ${walletBalanceSol.toFixed(4)} SOL; reserve + pending entries leave < 0.001 SOL available`,
          report.mint
        );
        return null;
      }
      if (marketRefresh?.settled && report.predictionId === initialReport.predictionId) {
        report = await this.refreshReentryMarketIfReady(report, marketRefresh, mode);
      }
      if (initialReport.isReentryQuant && (report.expectedNetReturnPct ?? 0.0) < 0.0) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'RE-ENTRY BUY CANCELLED • fresh Jupiter Net EV is negative', report.mint);
        return null;
      }
      const calculatedSize = this.calculateEntrySize(report, config, walletBalanceSol, spendableBeforeFees, true);
      if (calculatedSize == null) return null;

      const entrySizeSol = Math.min(calculatedSize, remainingMintExposure);
      if (entrySizeSol < 0.001) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'BUY BLOCKED • remaining coin exposure is below 0.001 SOL', report.mint);
        return null;
      }
      const executionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct,
        config.priorityFeeSol,
        entrySizeSol,
        report.liquidityUsd,
        0.0,
        0.0,
        this.networkCongestionEstimate()
      );
      const executionConfig = { ...config, priorityFeeSol: executionQuote.priorityFeeSol };
      if (!this.passesFeeBurdenCheck(report, entrySizeSol, executionConfig)) return null;
      const feeBufferSol = executionQuote.priorityFeeSol + 0.002 + entrySizeSol * 0.01;
      if (entrySizeSol + feeBufferSol > spendableBeforeFees) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'BUY BLOCKED • wallet cannot cover entry + execution fee buffer after reserve', report.mint);
        return null;
      }
      const reservedSol = entrySizeSol + feeBufferSol;
      this.reservedLiveEntrySol += reservedSol;
      return {
        apiKey,
        walletAddress,
        entrySizeSol,
        reservedSol,
        slippagePct: executionQuote.slippagePct,
        priorityFeeSol: executionQuote.priorityFeeSol,
      };
    });

    if (!allocation) return;

    let releaseReservation = true;
    try {
      const submissionStartedAt = Date.now();
      if (this.repository.hasTerminalExitForMint(report.mint, false)) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'LIVE BUY CANCELLED • mint terminal lock became active before execution', report.mint);
        return;
      }
      const result = await this.lightningClient.trade({
        apiKey: allocation.apiKey,
        action: 'buy',
        mint: report.mint,
        amount: allocation.entrySizeSol,
        denominatedInSol: true,
        slippage: allocation.slippagePct,
        priorityFee: allocation.priorityFeeSol,
        pool: this.pumpPortalPool(pool),
      });
      if (!result.isSuccess || !result.signature) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.ERROR, `LIGHTNING BUY failed: ${result.error}`, report.mint);
        return;
      }
      const signature = result.signature;
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.EXEC,
        `LIGHTNING BUY submitted • ${allocation.entrySizeSol.toFixed(3)} SOL • ${signature.slice(0, 10)}…`,
        report.mint
      );
      const buyConfirmed = await this.lightningClient.awaitConfirmation(signature);
      this.recentConfirmationLatencyMs = Math.max(0, Date.now() - submissionStartedAt);
      if (!buyConfirmed) {
        releaseReservation = false;
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          `BUY confirmation timeout; reconciling reservation in background • ${signature.slice(0, 10)}…`,
          report.mint
        );
        void this.reconcileTimedOutBuyReservation(
          signature,
          allocation.walletAddress,
          allocation.reservedSol,
          report.mint
        );
        return;
      }

      const settlement = await this.lightningClient.getWalletSettlement(signature, allocation.walletAddress, report.mint);
      const actualSpendSol = settlement && settlement.walletDeltaSol < 0 ? -settlement.walletDeltaSol : null;
      const recordedCostSol = actualSpendSol ?? (allocation.entrySizeSol + this.estimatedSideFeeSol(config, allocation.entrySizeSol));
      if (!settlement) {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.WARN,
          `BUY SETTLEMENT UNAVAILABLE • using conservative estimated cost; verify transaction • ${signature.slice(0, 10)}…`,
          report.mint
        );
      }
      const entryMc = report.marketCapUsd;
      if (entryMc == null) return;

      const openResult = this.repository.openPosition({
        contractAddress: report.mint,
        symbol: report.symbol,
        pool,
        entryMarketCapUsd: entryMc,
        investedSol: recordedCostSol,
        isPaper: false,
        solPriceUsd: config.solPriceUsd,
        tokenName: report.tokenName,
        tokenImageUrl: report.imageUrl,
        maxEntriesPerMint: config.maxEntriesPerMint,
        maxExposurePerMintSol: config.maxExposurePerMintSol,
        principalSol: allocation.entrySizeSol,
        predictionId: report.predictionId,
      });

      if (openResult.ok) {
        const opened = openResult.position;
        const confirmedTokenDelta =
          settlement?.tokenAmountDelta != null && settlement.tokenAmountDelta > 0
            ? Math.abs(settlement.tokenAmountDelta)
            : null;
        this.repository.initializePositionHarvest(opened.id, confirmedTokenDelta);
        this.repository.attachPredictionToPosition(report.predictionId, opened.id);
        this.repository.recordExecution({
          positionId: opened.id,
          contractAddress: report.mint,
          symbol: report.symbol,
          side: 'BUY',
          mode: 'LIVE',
          pool,
          status: 'CONFIRMED',
          requestedAmountSol: allocation.entrySizeSol,
          walletDeltaSol: settlement?.walletDeltaSol ?? null,
          networkFeeSol: settlement?.networkFeeSol ?? null,
          requestedSlippagePct: allocation.slippagePct,
          requestedPriorityFeeSol: allocation.priorityFeeSol,
          estimatedPriceImpactPct: this.estimatePriceImpactPct(report.liquidityUsd, allocation.entrySizeSol, config),
          liquiditySnapshotUsd: report.liquidityUsd,
          transactionSignature: signature,
          tokenAmountDelta: settlement?.tokenAmountDelta ?? null,
          effectivePriceSolPerToken: settlement?.effectivePriceSolPerToken ?? null,
          parsedSlot: settlement?.slot ?? null,
          parsedBlockTime: settlement?.blockTime ?? null,
          parseStatus: settlement?.parseStatus ?? null,
          timestampMillis: Date.now(),
          notes: settlement == null ? 'Settlement unavailable; recorded cost uses estimate.' : 'Confirmed wallet settlement.',
        });
        const buyMarket = this.repository.getMarketTicks(report.mint, 1).slice(-1)[0];
        this.recordLifecycleSnapshot({
          positionId: opened.id,
          mint: report.mint,
          symbol: report.symbol,
          pool,
          mode: 'LIVE',
          eventType: 'BUY',
          executionPriceSolPerToken: settlement?.effectivePriceSolPerToken ?? null,
          tokenAmountDelta: settlement?.tokenAmountDelta ?? null,
          walletDeltaSol: settlement?.walletDeltaSol ?? null,
          networkFeeSol: settlement?.networkFeeSol ?? null,
          netPnlSol: null,
          marketPriceUsd: buyMarket?.priceUsd ?? null,
          marketCapUsd: entryMc,
          liquidityUsd: report.liquidityUsd,
          momentumPct: report.momentumPct,
          volatilityPct: report.volatilityPct,
          liquidityChangePct: report.liquidityChangePct,
          probabilityProfit: report.probabilityProfit,
          expectedNetReturnPct: report.expectedNetReturnPct,
          predictionId: report.predictionId,
          transactionSignature: signature,
          marketTimestampMillis: buyMarket?.timestampMillis ?? report.checkedAtMillis,
        });
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.PASS,
          `LIVE ENTRY confirmed ${report.symbol} • ${allocation.entrySizeSol.toFixed(3)} SOL • ${signature.slice(0, 10)}…`,
          report.mint
        );
      } else {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.ERROR,
          `Buy landed but position record failed: ${openResult.error}`,
          report.mint
        );
      }
    } finally {
      if (releaseReservation) {
        await this.withLiveReservationLock(async () => {
          this.reservedLiveEntrySol = Math.max(0.0, this.reservedLiveEntrySol - allocation.reservedSol);
        });
      }
    }
  }

  private capitalProfileName(walletBalanceSol: number, config: AgentConfig): string {
    const balanceUsd = walletBalanceSol * Math.max(1.0, config.solPriceUsd);
    if (balanceUsd < 20.0) return 'MICRO';
    if (balanceUsd < 100.0) return 'SMALL';
    return 'GROWTH';
  }

  private applyCapitalProfile(walletBalanceSol: number, config: AgentConfig): AgentConfig {
    if (!config.sniperAutoEnabled || !config.autoSizingEnabled) return config;
    const profile = this.capitalProfileName(walletBalanceSol, config);
    const priorityFeeCap = profile === 'MICRO' ? 0.00005 : profile === 'SMALL' ? 0.0001 : 0.0005;
    return { ...config, priorityFeeSol: Math.min(config.priorityFeeSol, priorityFeeCap) };
  }

  private calculateMaxConcurrentPositions(walletBalanceSol: number, config: AgentConfig): number {
    const ceiling = clamp(Math.trunc(config.maxConcurrentPositions), 1, 20);
    if (!config.autoMaxPositionsEnabled) return ceiling;
    const spendable = Math.max(0.0, walletBalanceSol - Math.max(0.0, config.walletReserveSol));
    if (spendable < 0.001) return 0;
    const targetPrincipalPerSlot = Math.min(Math.max(0.01, config.maxTradeSizeSol), spendable * 0.2);
    const slotBudget = targetPrincipalPerSlot + this.estimatedSideFeeSol(config, targetPrincipalPerSlot) * 2.0;
    if (slotBudget <= 0.0) return 0;
    return clamp(Math.floor(spendable / slotBudget), 0, ceiling);
  }

  private capEntryByMaxPriceImpact(
    report: AnalystAuditRecord,
    requestedSizeSol: number,
    config: AgentConfig
  ): number {
    const liquidityUsd = report.liquidityUsd;
    if (liquidityUsd == null || liquidityUsd <= 0 || config.solPriceUsd <= 0 || requestedSizeSol <= 0) return 0.0;
    const capped = Math.min(
      requestedSizeSol,
      UnifiedRiskExecutionEngine.dynamicExposureCap(
        requestedSizeSol,
        liquidityUsd,
        config.solPriceUsd,
        config.maxPriceImpactPct
      )
    );
    const maxImpactPct = clamp(config.maxPriceImpactPct, 0.5, 20.0);
    const oneSideReserveUsd = liquidityUsd / 2.0;
    const impact = (sizeSol: number) => {
      const notionalUsd = sizeSol * config.solPriceUsd;
      return (notionalUsd / (oneSideReserveUsd + notionalUsd)) * 100.0;
    };
    if (capped + 1e-9 < requestedSizeSol) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `DYNAMIC EXPOSURE REDUCED • requested ${requestedSizeSol.toFixed(4)} SOL • allowed ${capped.toFixed(4)} SOL • estimated impact ${impact(capped).toFixed(2)}% • ceiling ${maxImpactPct.toFixed(2)}%`,
        report.mint
      );
    } else if (capped >= 0.001) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `DYNAMIC EXPOSURE PASS • ${capped.toFixed(4)} SOL • estimated entry/exit impact ${impact(capped).toFixed(2)}% • pool TVL estimate $${formatCompact(liquidityUsd)}`,
        report.mint
      );
    }
    return capped;
  }

  private passesFeeBurdenCheck(report: AnalystAuditRecord, entrySizeSol: number, config: AgentConfig): boolean {
    const roundTripFeeSol = this.estimatedSideFeeSol(config, entrySizeSol) * 2.0;
    const feeBurdenPct = entrySizeSol > 0 ? (roundTripFeeSol / entrySizeSol) * 100.0 : Number.POSITIVE_INFINITY;
    if (!Number.isFinite(feeBurdenPct) || feeBurdenPct > 10.0) {
      const fixedRoundTripFeeSol = (Math.max(0.000001, config.priorityFeeSol) + 0.00001) * 2.0;
      const minimumEntrySol = fixedRoundTripFeeSol / 0.08;
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `FEE CHECK BLOCKED • entry ${entrySizeSol.toFixed(4)} SOL • round-trip fee ${roundTripFeeSol.toFixed(6)} SOL (${feeBurdenPct.toFixed(1)}%) • required entry ≥ ${minimumEntrySol.toFixed(4)} SOL`,
        report.mint
      );
      return false;
    }
    this.repository.addLog(
      AgentType.SNIPER,
      LogLevel.INFO,
      `FEE CHECK PASS • entry ${entrySizeSol.toFixed(4)} SOL • estimated round-trip ${roundTripFeeSol.toFixed(6)} SOL (${feeBurdenPct.toFixed(1)}%)`,
      report.mint
    );
    return true;
  }

  private estimatedSideFeeSol(config: AgentConfig, tradeSizeSol = 0.0): number {
    return Math.max(0.000001, config.priorityFeeSol) + 0.00001 + Math.max(0.0, tradeSizeSol) * 0.01;
  }

  private calculateEntrySize(
    report: AnalystAuditRecord,
    config: AgentConfig,
    walletBalanceSol: number,
    spendableSol: number,
    isLive: boolean
  ): number | null {
    if (spendableSol < 0.001) {
      this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'BUY BLOCKED • spendable balance is below 0.001 SOL', report.mint);
      return null;
    }
    if (config.autoSizingEnabled) {
      const adaptiveRisk = UnifiedRiskExecutionEngine.adaptiveRisk({
        spendableSol,
        walletBalanceSol,
        riskPerTradePct: config.riskPerTradePct,
        stopLossPct: config.stopLossPct,
        volatilityPct: report.volatilityPct ?? 0.0,
        liquidityChangePct: report.liquidityChangePct ?? 0.0,
        probabilityProfit: report.probabilityProfit,
      });
      let sized = Math.min(config.maxTradeSizeSol, adaptiveRisk.riskSizedSol, spendableSol);
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `ADAPTIVE RISK • base ${config.riskPerTradePct.toFixed(2)}% • multiplier ${adaptiveRisk.multiplier.toFixed(2)} • budget ${adaptiveRisk.riskBudgetSol.toFixed(6)} SOL • size ${sized.toFixed(4)} SOL`,
        report.mint
      );
      if (!isLive) {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.INFO,
          `SHADOW SIZING • legacy ${adaptiveRisk.legacyShadowSizeSol.toFixed(4)} SOL • adaptive ${sized.toFixed(4)} SOL • active=ADAPTIVE`,
          report.mint
        );
      }

      const closedForKelly = this.repository.getClosedPositions(!isLive);
      const resolvedReturns = closedForKelly.map((p) => p.pnlPct).filter((v) => Number.isFinite(v));
      const winsForKelly = resolvedReturns.filter((v) => v > 0.05);
      const lossesForKelly = resolvedReturns.filter((v) => v < -0.05);
      if (report.isReentryQuant && resolvedReturns.length >= 12 && winsForKelly.length > 0 && lossesForKelly.length > 0) {
        const kellyFraction =
          config.kellyMode === 'FULL' ? 1.0 : config.kellyMode === 'HALF' ? 0.5 : 0.25;
        const kelly = FractionalKellyEngine.calculate({
          probabilityProfit: report.probabilityProfit ?? 0.5,
          averageWinPct: winsForKelly.reduce((a, b) => a + b, 0) / winsForKelly.length,
          averageLossPct: lossesForKelly.reduce((a, b) => a + Math.abs(b), 0) / lossesForKelly.length,
          walletBalanceSol: spendableSol,
          riskPerTradePct: config.riskPerTradePct,
          stopLossPct: config.stopLossPct,
          maxTradeSizeSol: config.maxTradeSizeSol,
          spendableSol,
          fraction: kellyFraction,
          probabilityLoss: report.probabilityLoss,
        });
        sized = Math.min(sized, kelly.recommendedSizeSol);
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.INFO,
          `KELLY • n=${resolvedReturns.length} • full ${(kelly.fullKellyFraction * 100).toFixed(2)}% • applied ${(kelly.fractionalKellyFraction * 100).toFixed(2)}% • ${config.kellyMode} • size cap ${kelly.recommendedSizeSol.toFixed(4)} SOL`,
          report.mint
        );
      } else {
        this.repository.addLog(
          AgentType.SNIPER,
          LogLevel.INFO,
          'KELLY SHADOW • first entry or insufficient resolved re-entry history; legacy risk sizing remains active',
          report.mint
        );
      }
      if (!Number.isFinite(sized) || sized < 0.001) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, 'AUTO SIZE BLOCKED • risk/wallet limits produce entry below 0.001 SOL', report.mint);
        return null;
      }
      return sized;
    }

    if (config.tradeSizeSol > spendableSol) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `MANUAL BUY BLOCKED • requested ${config.tradeSizeSol.toFixed(3)} SOL exceeds spendable ${spendableSol.toFixed(3)} SOL`,
        report.mint
      );
      return null;
    }
    return config.tradeSizeSol;
  }

  private async executeLiveSell(
    position: PositionEntity,
    sellPercent: number,
    reason: string,
    config: AgentConfig,
    harvestTargetCumulativePct: number | null = null
  ): Promise<void> {
    if (this.pendingLiveSells.has(position.id)) return;
    this.pendingLiveSells.add(position.id);
    let claimed = false;
    let transactionSubmitted = false;

    try {
      claimed = this.repository.claimPositionForSell(position.id);
      if (!claimed) return;
      const apiKey = this.walletStore.apiKey();
      const walletAddress = this.walletStore.publicAddress();
      if (!apiKey || !walletAddress) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.ERROR, 'LIVE SELL blocked: Lightning wallet is not connected', position.contractAddress);
        return;
      }
      const percent = clamp(Math.trunc(sellPercent), 1, 100);
      if (harvestTargetCumulativePct != null && position.initialTokenAmount != null) {
        const trackedRemaining =
          position.remainingTokenAmount != null && Number.isFinite(position.remainingTokenAmount) && position.remainingTokenAmount > 0
            ? position.remainingTokenAmount
            : null;
        const chainRemaining = await this.lightningClient.getTokenBalance(walletAddress, position.contractAddress);
        if (trackedRemaining == null || chainRemaining == null) {
          this.repository.addLog(AgentType.RISK, LogLevel.ERROR, 'HARVEST BLOCKED • cannot verify on-chain token balance against Position ID', position.contractAddress);
          return;
        }
        const tolerance = Math.max(trackedRemaining * 0.001, 1e-9);
        if (Math.abs(chainRemaining - trackedRemaining) > tolerance) {
          this.repository.addLog(
            AgentType.RISK,
            LogLevel.ERROR,
            `HARVEST BLOCKED • on-chain balance differs from Position ID remainder • tracked ${trackedRemaining.toFixed(8)} • chain ${chainRemaining.toFixed(8)}`,
            position.contractAddress
          );
          return;
        }
      }

      const urgency =
        reason.toLowerCase().includes('panic') ||
        reason === 'SL' ||
        reason.toLowerCase().includes('trailing') ||
        reason === 'LIQUIDITY_COLLAPSE'
          ? 1.0
          : 0.65;
      const [sellFeatures, sellLiquidityUsd] = this.marketContextForMint(position.contractAddress);
      const executionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct,
        config.priorityFeeSol,
        (position.principalSol * percent) / 100.0,
        sellLiquidityUsd,
        sellFeatures.volatilityPct,
        urgency,
        this.networkCongestionEstimate()
      );
      this.repository.addLog(
        AgentType.RISK,
        LogLevel.INFO,
        `EXIT EXECUTION INTELLIGENCE • execution risk score ${executionQuote.executionRiskScorePct.toFixed(1)}% • slippage ${executionQuote.slippagePct.toFixed(1)}% • priority fee ${executionQuote.priorityFeeSol.toFixed(6)} SOL`,
        position.contractAddress
      );

      const isEmergencyExit = urgency >= 1.0;
      const submissionStartedAt = Date.now();
      let result = await this.lightningClient.trade({
        apiKey,
        action: 'sell',
        mint: position.contractAddress,
        amount: `${percent}%`,
        denominatedInSol: false,
        slippage: executionQuote.slippagePct,
        priorityFee: executionQuote.priorityFeeSol,
        pool: this.pumpPortalPool(position.pool),
      });
      if ((!result.isSuccess || !result.signature) && isEmergencyExit) {
        const retrySlippage = Math.min(99.0, Math.max(executionQuote.slippagePct * 1.5, executionQuote.slippagePct + 15.0));
        const retryPriorityFee = Math.min(0.01, Math.max(executionQuote.priorityFeeSol * 2.0, 0.0005));
        this.repository.addLog(
          AgentType.RISK,
          LogLevel.WARN,
          `EMERGENCY SELL RETRY • ${position.symbol} • escalating slippage ${retrySlippage.toFixed(1)}% • priority ${retryPriorityFee.toFixed(6)} SOL`,
          position.contractAddress
        );
        await delay(250);
        result = await this.lightningClient.trade({
          apiKey,
          action: 'sell',
          mint: position.contractAddress,
          amount: `${percent}%`,
          denominatedInSol: false,
          slippage: retrySlippage,
          priorityFee: retryPriorityFee,
          pool: this.pumpPortalPool(position.pool),
        });
      }
      if (!result.isSuccess || !result.signature) {
        this.repository.addLog(AgentType.SNIPER, LogLevel.ERROR, `LIGHTNING SELL failed: ${result.error}`, position.contractAddress);
        return;
      }
      transactionSubmitted = true;
      const signature = result.signature;
      this.repository.addLog(AgentType.SNIPER, LogLevel.EXEC, `LIGHTNING SELL submitted • ${signature.slice(0, 10)}…`, position.contractAddress);
      const sellConfirmed = await this.lightningClient.awaitConfirmation(signature);
      this.recentConfirmationLatencyMs = Math.max(0, Date.now() - submissionStartedAt);
      if (!sellConfirmed) {
        this.repository.addLog(AgentType.RISK, LogLevel.WARN, 'SELL confirmation timeout; checking transaction finality before releasing lock', position.contractAddress);
        void this.reconcileTimedOutSellClaim(position.id, signature, position.contractAddress);
        return;
      }

      const settlement = await this.lightningClient.getWalletSettlement(signature, walletAddress, position.contractAddress);
      if (!settlement) {
        this.repository.addLog(AgentType.RISK, LogLevel.ERROR, 'SELL CONFIRMED BUT SETTLEMENT UNAVAILABLE • position locked pending manual reconciliation', position.contractAddress);
        return;
      }

      const netReceivedSol = settlement.walletDeltaSol;
      const soldTokenAmount = settlement.tokenAmountDelta != null ? Math.abs(settlement.tokenAmountDelta) : null;
      const harvestEnabled = harvestTargetCumulativePct != null && position.initialTokenAmount != null;
      const remainingTokenAmount = position.remainingTokenAmount;
      if (
        harvestEnabled &&
        (soldTokenAmount == null ||
          (settlement.tokenAmountDelta ?? 0) >= 0 ||
          remainingTokenAmount == null ||
          remainingTokenAmount <= 0 ||
          soldTokenAmount > remainingTokenAmount + Math.max(remainingTokenAmount * 1e-8, 1e-12))
      ) {
        this.repository.addLog(AgentType.RISK, LogLevel.ERROR, 'HARVEST RECONCILIATION FAILED • confirmed token delta missing or inconsistent • position remains locked', position.contractAddress);
        return;
      }

      const fraction = harvestEnabled
        ? clamp(soldTokenAmount! / remainingTokenAmount!, 0.0, 1.0)
        : percent / 100.0;
      if (fraction <= 0.0) {
        this.repository.addLog(AgentType.RISK, LogLevel.ERROR, 'SELL settlement reported zero token movement • position remains locked', position.contractAddress);
        return;
      }

      const costBasisSoldSol = position.investedSol * fraction;
      const realizedNetPnlSol = netReceivedSol - costBasisSoldSol;
      const realizedNetPnlPct = costBasisSoldSol > 0 ? (realizedNetPnlSol / costBasisSoldSol) * 100.0 : -100.0;

      this.repository.recordExecution({
        positionId: position.id,
        contractAddress: position.contractAddress,
        symbol: position.symbol,
        side: 'SELL',
        mode: 'LIVE',
        pool: position.pool,
        status: 'CONFIRMED',
        requestedAmountSol: position.principalSol * fraction,
        walletDeltaSol: settlement.walletDeltaSol,
        networkFeeSol: settlement.networkFeeSol,
        requestedSlippagePct: executionQuote.slippagePct,
        requestedPriorityFeeSol: executionQuote.priorityFeeSol,
        estimatedPriceImpactPct: this.estimatePriceImpactPct(sellLiquidityUsd, position.principalSol * fraction, config),
        liquiditySnapshotUsd: sellLiquidityUsd,
        transactionSignature: signature,
        tokenAmountDelta: settlement.tokenAmountDelta,
        effectivePriceSolPerToken: settlement.effectivePriceSolPerToken,
        parsedSlot: settlement.slot,
        parsedBlockTime: settlement.blockTime,
        parseStatus: settlement.parseStatus,
        timestampMillis: Date.now(),
        notes: 'Confirmed SELL settlement; swap-level token delta and effective price are recorded when available.',
      });

      const sellMarket = this.repository.getMarketTicks(position.contractAddress, 1).slice(-1)[0];
      const harvestAfter = harvestEnabled
        ? DynamicHarvestPolicy.reconcile(position.initialTokenAmount!, position.confirmedSoldTokenAmount, soldTokenAmount!)
        : null;
      const harvestSoldAfter = harvestAfter?.sold ?? null;
      const harvestRemainingAfter = harvestAfter?.remaining ?? null;
      const harvestSoldPctAfter =
        harvestSoldAfter != null && position.initialTokenAmount! > 0
          ? (harvestSoldAfter / position.initialTokenAmount!) * 100.0
          : null;
      const captureAfter = harvestEnabled
        ? ProfitCaptureAnalytics.calculate(
            position.originalInvestedSol > 0 ? position.originalInvestedSol : position.investedSol,
            position.realizedPnlSol + realizedNetPnlSol,
            position.entryMarketCapUsd,
            position.peakMarketCapUsd
          )
        : null;

      this.recordLifecycleSnapshot({
        positionId: position.id,
        mint: position.contractAddress,
        symbol: position.symbol,
        pool: position.pool,
        mode: 'LIVE',
        eventType: 'SELL',
        executionPriceSolPerToken: settlement.effectivePriceSolPerToken,
        tokenAmountDelta: settlement.tokenAmountDelta,
        walletDeltaSol: settlement.walletDeltaSol,
        networkFeeSol: settlement.networkFeeSol,
        netPnlSol: realizedNetPnlSol,
        marketPriceUsd: sellMarket?.priceUsd ?? null,
        marketCapUsd: sellMarket?.marketCapUsd ?? position.currentMarketCapUsd,
        liquidityUsd: sellMarket?.liquidityUsd ?? null,
        momentumPct: sellFeatures.momentumPct,
        volatilityPct: sellFeatures.volatilityPct,
        liquidityChangePct: sellFeatures.liquidityChangePct,
        probabilityProfit: null,
        expectedNetReturnPct: null,
        predictionId: position.predictionId,
        transactionSignature: signature,
        marketTimestampMillis: sellMarket?.timestampMillis ?? null,
        initialTokenAmount: position.initialTokenAmount,
        cumulativeSoldTokenAmount: harvestSoldAfter,
        remainingTokenAmount: harvestRemainingAfter,
        cumulativeSoldPct: harvestSoldPctAfter,
        remainingPct: harvestSoldPctAfter != null ? clamp(100.0 - harvestSoldPctAfter, 0.0, 100.0) : null,
        lastQuantSellTargetPct: harvestTargetCumulativePct,
        peakMarketCapUsd: position.peakMarketCapUsd,
        profitCaptureEfficiencyPct: captureAfter?.efficiencyPct ?? null,
        missedUpsideSol:
          harvestTargetCumulativePct != null &&
          harvestTargetCumulativePct >= 100.0 &&
          harvestRemainingAfter != null &&
          harvestRemainingAfter <= Math.max((position.initialTokenAmount ?? 0) * 1e-8, 1e-12)
            ? captureAfter?.missedUpsideSol ?? null
            : null,
      });

      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `LIVE SETTLEMENT • net received ${netReceivedSol.toFixed(6)} SOL • network fee ${settlement.networkFeeSol.toFixed(6)} SOL • net PnL ${formatSignedSol(realizedNetPnlSol)}`,
        position.contractAddress
      );

      await this.processClosedPosition({
        position,
        exitPnlPct: realizedNetPnlPct,
        exitPnlSol: realizedNetPnlSol,
        sellFraction: fraction,
        reason,
        config,
        alreadyClaimed: true,
        harvestSoldTokenAmount: harvestEnabled ? soldTokenAmount : null,
        harvestTargetCumulativePct,
        harvestMarketCapUsd: sellMarket?.marketCapUsd ?? position.currentMarketCapUsd,
      });
    } finally {
      if (claimed && !transactionSubmitted) {
        this.repository.releasePositionSellClaim(position.id);
      }
      this.pendingLiveSells.delete(position.id);
    }
  }

  private estimatePriceImpactPct(liquidityUsd: number | null, orderSizeSol: number, config: AgentConfig): number | null {
    if (liquidityUsd == null || !Number.isFinite(liquidityUsd) || liquidityUsd <= 0) return null;
    if (orderSizeSol <= 0 || config.solPriceUsd <= 0) return null;
    const oneSideReserveUsd = liquidityUsd / 2.0;
    const notionalUsd = orderSizeSol * config.solPriceUsd;
    const pct = (notionalUsd / (oneSideReserveUsd + notionalUsd)) * 100.0;
    return Number.isFinite(pct) ? pct : null;
  }

  private marketContextForMint(mint: string): [MarketFeatures, number | null] {
    const history = this.repository.getMarketTicks(mint);
    const features = MarketIntelligenceEngine.analyze(
      history.map((it) => ({
        timestampMillis: it.timestampMillis,
        price: it.priceUsd != null && Number.isFinite(it.priceUsd) && it.priceUsd > 0 ? it.priceUsd : Number.NaN,
        liquidityUsd: it.liquidityUsd,
        buyVolumeUsd: it.buyVolumeUsd,
        sellVolumeUsd: it.sellVolumeUsd,
        buyCount: it.buyCount,
        sellCount: it.sellCount,
      }))
    );
    const lastLiq = history.length > 0 ? history[history.length - 1].liquidityUsd : null;
    return [features, lastLiq];
  }

  private networkCongestionEstimate(): number {
    return clamp((this.recentConfirmationLatencyMs - 1_000) / 9_000, 0.0, 1.0);
  }

  private syncSolPriceFromMarket(market: QuickNodeMarketData): void {
    const liveSolUsd = market.solPriceUsd;
    if (liveSolUsd == null || !Number.isFinite(liveSolUsd) || liveSolUsd <= 1.0) return;
    const now = Date.now();
    const prev = this.currentConfig.solPriceUsd;
    const pctDiff = prev > 0 ? Math.abs(liveSolUsd - prev) / prev : 1;
    if (now - this.lastSolPriceSyncAtMs >= 30_000 || pctDiff >= 0.01) {
      this.lastSolPriceSyncAtMs = now;
      this.settingsStore.updateSolPriceUsd(liveSolUsd);
    }
  }

  private async reconcileTimedOutBuyReservation(
    signature: string,
    walletAddress: string,
    reservedSol: number,
    mint: string
  ): Promise<void> {
    try {
      for (let attempt = 0; attempt < 3; attempt++) {
        await delay(12_000);
        const status = await this.quickNodeRpc.getSignatureStatus(signature);
        if (status?.err != null || status?.confirmationStatus === 'confirmed' || status?.confirmationStatus === 'finalized') {
          break;
        }
      }
      const freshBal = await this.lightningClient.getSolBalance(walletAddress);
      if (freshBal != null) {
        this.repository.setLiveWalletBalance(freshBal, this.currentConfig.solPriceUsd);
      }
    } catch {
      // Release reservation safely even if balance poll fails
    } finally {
      await this.withLiveReservationLock(async () => {
        this.reservedLiveEntrySol = Math.max(0.0, this.reservedLiveEntrySol - reservedSol);
      });
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.INFO,
        `BUY RESERVATION RECONCILED • released ${reservedSol.toFixed(4)} SOL hold • ${signature.slice(0, 10)}…`,
        mint
      );
    }
  }

  private async reconcileTimedOutSellClaim(positionId: number, signature: string, mint: string): Promise<void> {
    try {
      await delay(15_000);
      const status = await this.quickNodeRpc.getSignatureStatus(signature);
      if (status?.err != null || status == null) {
        this.repository.releasePositionSellClaim(positionId);
        this.repository.addLog(
          AgentType.RISK,
          LogLevel.WARN,
          `SELL CLAIM RELEASED • transaction did not succeed on-chain (${status?.err ? 'tx error' : 'expired/dropped'}) • ${signature.slice(0, 10)}…`,
          mint
        );
      }
    } catch {
      // Leave claim intact on RPC error to stay safe against duplicate sells
    }
  }

  private pumpPortalPool(pool: string): string {
    const lower = pool.toLowerCase();
    if (lower.includes('raydium')) return 'raydium';
    if (lower.includes('pumpswap')) return 'pump-amm';
    if (lower.includes('pump')) return 'pump';
    return 'auto';
  }

  private async pollOpenPositions(): Promise<void> {
    const baseConfig = this.currentConfig;
    const isPaper = !baseConfig.isLiveMode;
    const activePositions = this.repository.getActivePositions(isPaper).filter((p) => p.status === PositionStatus.OPEN);
    const seenOpen = new Set<string>();
    const openMints: string[] = [];
    for (const p of activePositions) {
      const k = p.contractAddress.toLowerCase();
      if (!seenOpen.has(k)) {
        seenOpen.add(k);
        openMints.push(p.contractAddress);
      }
    }

    const watchEntries = Array.from(this.reentryRiskWatchlist.entries())
      .filter(([, w]) => !w.settled)
      .sort((a, b) => a[1].queuedAtMillis - b[1].queuedAtMillis);

    if (openMints.length === 0 && watchEntries.length === 0) return;

    const prioritizedMints = Array.from(new Set([...openMints, ...watchEntries.map(([k]) => k)])).slice(0, 50);
    const snapshots = await this.jupiterRisk.fetchMarkets(prioritizedMints);

    for (const [mint, watch] of watchEntries) {
      const snapshot = snapshots.get(mint.toLowerCase());
      if (snapshot && !watch.settled) {
        watch.settled = true;
        watch.resolve({
          symbol: watch.symbol,
          liquidityUsd: snapshot.liquidityUsd,
          marketCapUsd: snapshot.marketCapUsd,
          priceUsd: snapshot.priceUsd,
          pool: watch.pool,
        });
      }
    }

    const now = Date.now();
    const maxSnapshotAgeMs = 5_000;
    const walletBalance = Math.max(0.0, this.repository.getWallet(isPaper).solBalance);
    const config = this.applyCapitalProfile(walletBalance, baseConfig);

    for (const position of activePositions) {
      const market = snapshots.get(position.contractAddress.toLowerCase());
      if (!market) {
        const lastWarning = this.lastRiskDataWarningAt.get(position.contractAddress) ?? 0;
        if (now - lastWarning >= 15_000) {
          this.lastRiskDataWarningAt.set(position.contractAddress, now);
          this.repository.addLog(
            AgentType.RISK,
            LogLevel.WARN,
            `RISK DATA UNAVAILABLE • ${position.symbol} • no valid Jupiter market snapshot; stale quote ignored`,
            position.contractAddress
          );
        }
        continue;
      }
      const ageMs = now - market.fetchedAtMillis;
      if (ageMs < 0 || ageMs > maxSnapshotAgeMs) {
        this.repository.addLog(
          AgentType.RISK,
          LogLevel.WARN,
          `RISK DATA STALE • ${position.symbol} • age ${ageMs}ms; exit evaluation skipped`,
          position.contractAddress
        );
        continue;
      }

      this.repository.recordMarketTick({
        mint: position.contractAddress,
        timestampMillis: Date.now(),
        priceUsd: market.priceUsd,
        marketCapUsd: market.marketCapUsd,
        liquidityUsd: market.liquidityUsd,
        buyVolumeUsd: 0.0,
        sellVolumeUsd: 0.0,
        buyCount: market.buys5m,
        sellCount: market.sells5m,
      });

      await this.evaluateRiskOnMarketUpdate(position, market.marketCapUsd, market.liquidityUsd, config);
    }
  }

  private async evaluateRiskOnMarketUpdate(
    position: PositionEntity,
    marketCapUsd: number,
    liquidityUsd: number,
    config: AgentConfig
  ): Promise<void> {
    const updated = this.repository.updatePositionMarketCap(position.id, marketCapUsd, config.solPriceUsd);
    if (!updated) return;

    const mintPositions = this.repository
      .getActivePositions(updated.isPaper)
      .filter((p) => p.contractAddress.toLowerCase() === updated.contractAddress.toLowerCase());
    const aggregateInvestedSol = mintPositions.reduce((a, b) => a + b.principalSol, 0);
    const aggregateValueSol = mintPositions.reduce((a, b) => a + b.currentValueSol, 0);
    const aggregatePnlSol = mintPositions.reduce((a, b) => a + b.pnlSol, 0);
    const aggregatePnlPct = aggregateInvestedSol > 0 ? (aggregatePnlSol / aggregateInvestedSol) * 100.0 : 0.0;
    const aggregateRiskSummary = `COIN RISK • exposure ${aggregateInvestedSol.toFixed(3)} SOL • value ${aggregateValueSol.toFixed(3)} SOL • PnL ${formatSignedSol(aggregatePnlSol)} (${formatSignedPct(aggregatePnlPct)})`;

    const drawdownFromPeakPct =
      updated.peakMarketCapUsd > 0
        ? ((updated.peakMarketCapUsd - updated.currentMarketCapUsd) / updated.peakMarketCapUsd) * 100.0
        : 0.0;

    const liquidityHistory = this.repository.getMarketTicks(updated.contractAddress, 8).map((t) => t.liquidityUsd);
    const liquidityAssessment = LiquidityAwareExitEngine.assess(liquidityHistory, liquidityUsd);
    if (liquidityAssessment.collapsed) {
      this.repository.addLog(
        AgentType.RISK,
        LogLevel.WARN,
        `LIQUIDITY COLLAPSE • ${updated.symbol} • drop ${liquidityAssessment.dropPct.toFixed(1)}% • liquidity ${formatCompact(liquidityUsd)} • emergency full exit requested`,
        updated.contractAddress
      );
    }

    const [exitFeatures] = this.marketContextForMint(updated.contractAddress);
    const exitPlan = DynamicExitPolicy.evaluate({
      pnlPct: updated.pnlPct,
      drawdownFromPeakPct,
      peakAboveEntry: updated.peakMarketCapUsd > updated.entryMarketCapUsd,
      liquidityCollapsed: liquidityAssessment.collapsed,
      stopLossPct: config.stopLossPct,
      maxDrawdownPct: config.maxDrawdownPct,
      trailingStopPct: config.trailingStopPct,
      takeProfitPct: config.takeProfitPct,
      takeProfitAlreadyTaken: (config.autoHarvestEnabled && updated.initialTokenAmount != null) || updated.closeReason === 'TP',
      configuredTakeProfitSellPct: config.sellPercentagePerSignal,
      momentumPct: exitFeatures.momentumPct,
      volatilityPct: exitFeatures.volatilityPct,
      liquidityDropPct: liquidityAssessment.dropPct,
      cumulativeSoldPct: updated.cumulativeSoldPct,
    });

    if (exitPlan) {
      const triggerReason =
        exitPlan.trigger === DynamicExitTrigger.LIQUIDITY_COLLAPSE
          ? 'LIQUIDITY_COLLAPSE'
          : exitPlan.trigger === DynamicExitTrigger.MAX_DRAWDOWN
          ? 'MAX_DRAWDOWN'
          : exitPlan.trigger === DynamicExitTrigger.STOP_LOSS
          ? 'SL'
          : exitPlan.trigger === DynamicExitTrigger.TRAILING_STOP
          ? 'TRAILING_STOP'
          : 'TP';
      const sellPercent = exitPlan.sellPercent;
      const fraction = sellPercent / 100.0;
      this.repository.addLog(
        AgentType.RISK,
        LogLevel.EXEC,
        `${triggerReason} triggered on ${updated.symbol} • full/legacy exit ${sellPercent}% • ${formatSignedPct(updated.pnlPct)}${
          exitPlan.effectiveMaxDrawdownPct != null
            ? ` • dynamic DD ${exitPlan.effectiveMaxDrawdownPct.toFixed(1)}% / hard cap ${config.maxDrawdownPct.toFixed(1)}%`
            : ''
        } • ${aggregateRiskSummary}`,
        updated.contractAddress
      );
      if (!updated.isPaper) {
        await this.executeLiveSell(
          updated,
          sellPercent,
          triggerReason,
          config,
          updated.initialTokenAmount != null ? 100.0 : null
        );
      } else {
        const remainingSynthetic = updated.remainingTokenAmount;
        await this.processClosedPosition({
          position: updated,
          exitPnlPct: updated.pnlPct,
          exitPnlSol: updated.pnlSol * fraction,
          sellFraction: fraction,
          reason: triggerReason,
          config,
          harvestSoldTokenAmount: remainingSynthetic != null && updated.initialTokenAmount != null ? remainingSynthetic : null,
          harvestTargetCumulativePct: updated.initialTokenAmount != null ? 100.0 : null,
          harvestMarketCapUsd: updated.currentMarketCapUsd,
        });
      }
      return;
    }

    const remainingCostBasisSol = Number.isFinite(updated.investedSol) && updated.investedSol > 0 ? updated.investedSol : 0.0;
    const remainingGrossPnlPct =
      remainingCostBasisSol > 0 && Number.isFinite(updated.currentValueSol)
        ? ((updated.currentValueSol - remainingCostBasisSol) / remainingCostBasisSol) * 100.0
        : null;

    const peakLearning = PeakCaptureLearning.calibrate(this.repository.getClosedPositions(updated.isPaper));
    const harvest =
      config.autoHarvestEnabled && exitFeatures.sampleCount >= 4 && remainingGrossPnlPct != null
        ? DynamicHarvestPolicy.evaluate({
            pnlPct: remainingGrossPnlPct,
            momentumPct: exitFeatures.momentumPct,
            volatilityPct: exitFeatures.volatilityPct,
            liquidityDropPct: liquidityAssessment.dropPct,
            initialTokenAmount: updated.initialTokenAmount ?? 0.0,
            confirmedSoldTokenAmount: updated.confirmedSoldTokenAmount,
            remainingTokenAmount: updated.remainingTokenAmount ?? 0.0,
            cumulativeSoldPct: updated.cumulativeSoldPct,
            lastQuantSellTargetPct: updated.lastQuantSellTargetPct,
            learnedHarvestBiasPct: peakLearning.harvestBiasPct,
          })
        : null;

    if (harvest) {
      const sellPercentOfRemainder = clamp(Math.ceil(harvest.sellFractionOfRemaining * 100.0), 0, 100);
      const executionSellFraction = sellPercentOfRemainder / 100.0;
      if (sellPercentOfRemainder < 1) {
        this.repository.addLog(
          AgentType.ANALYST,
          LogLevel.INFO,
          "DYNAMIC HARVEST • target increment is below PumpPortal's 1% execution granularity; waiting for a larger target",
          updated.contractAddress
        );
        return;
      }

      const proposedSellValueSol = updated.currentValueSol * executionSellFraction;
      const proposedExecutionQuote = AdaptiveExecutionPolicy.quote(
        config.slippagePct,
        config.priorityFeeSol,
        proposedSellValueSol,
        liquidityUsd,
        exitFeatures.volatilityPct,
        0.65,
        this.networkCongestionEstimate()
      );
      const proposedFeeConfig = { ...config, priorityFeeSol: proposedExecutionQuote.priorityFeeSol };
      const estimatedExitFeeSol = this.estimatedSideFeeSol(proposedFeeConfig, proposedSellValueSol);
      const proposedCostBasisSol = remainingCostBasisSol * executionSellFraction;
      const proposedGrossPnlSol = (updated.currentValueSol - remainingCostBasisSol) * executionSellFraction;
      const proposedNetPnlPct = DynamicHarvestPolicy.netProfitPctAfterExitFee(
        proposedGrossPnlSol,
        estimatedExitFeeSol,
        proposedCostBasisSol
      );
      if (proposedNetPnlPct == null || proposedNetPnlPct <= 0.0) {
        this.repository.addLog(
          AgentType.ANALYST,
          LogLevel.INFO,
          'DYNAMIC HARVEST WAIT • proposed tranche is not net-profitable after estimated SELL fee/priority fee',
          updated.contractAddress
        );
        return;
      }

      this.repository.addLog(
        AgentType.ANALYST,
        LogLevel.EXEC,
        `DYNAMIC NET HARVEST • tranche net PnL +${proposedNetPnlPct.toFixed(2)}% • est. SELL costs ${estimatedExitFeeSol.toFixed(6)} SOL • target ${harvest.targetCumulativePct.toFixed(2)}% cumulative • sold ${harvest.alreadySoldPct.toFixed(2)}% • next sell ${sellPercentOfRemainder}% of remaining • Peak Learning n=${peakLearning.sampleCount}`,
        updated.contractAddress
      );

      if (!updated.isPaper) {
        await this.executeLiveSell(updated, sellPercentOfRemainder, 'DYNAMIC_HARVEST', config, harvest.targetCumulativePct);
      } else {
        const syntheticSold = (updated.remainingTokenAmount ?? 0.0) * executionSellFraction;
        await this.processClosedPosition({
          position: updated,
          exitPnlPct: updated.pnlPct,
          exitPnlSol: updated.pnlSol * executionSellFraction,
          sellFraction: executionSellFraction,
          reason: 'DYNAMIC_HARVEST',
          config,
          harvestSoldTokenAmount: syntheticSold,
          harvestTargetCumulativePct: harvest.targetCumulativePct,
          harvestMarketCapUsd: updated.currentMarketCapUsd,
        });
      }
    }
  }

  private async processClosedPosition(params: {
    position: PositionEntity;
    exitPnlPct: number;
    exitPnlSol: number;
    sellFraction: number;
    reason: string;
    config: AgentConfig;
    alreadyClaimed?: boolean;
    harvestSoldTokenAmount?: number | null;
    harvestTargetCumulativePct?: number | null;
    harvestMarketCapUsd?: number | null;
  }): Promise<void> {
    const {
      position,
      exitPnlPct,
      exitPnlSol,
      sellFraction,
      reason,
      config,
      alreadyClaimed = false,
      harvestSoldTokenAmount = null,
      harvestTargetCumulativePct = null,
      harvestMarketCapUsd = null,
    } = params;

    const claimedHere = !alreadyClaimed && this.repository.claimPositionForSell(position.id);
    if (!alreadyClaimed && !claimedHere) return;

    const fractionForPolicy = clamp(sellFraction, 0.000001, 1.0);
    const sellUrgency =
      reason.toLowerCase().includes('panic') ||
      reason === 'SL' ||
      reason.toLowerCase().includes('trailing') ||
      reason === 'LIQUIDITY_COLLAPSE'
        ? 1.0
        : 0.65;
    const [sellFeatures, sellLiquidityUsd] = this.marketContextForMint(position.contractAddress);
    const executionQuote = AdaptiveExecutionPolicy.quote(
      config.slippagePct,
      config.priorityFeeSol,
      position.principalSol * fractionForPolicy,
      sellLiquidityUsd,
      sellFeatures.volatilityPct,
      sellUrgency,
      this.networkCongestionEstimate()
    );
    if (position.isPaper) {
      this.repository.addLog(
        AgentType.RISK,
        LogLevel.INFO,
        `PAPER EXIT EXECUTION INTELLIGENCE • execution risk score ${executionQuote.executionRiskScorePct.toFixed(1)}% • slippage ${executionQuote.slippagePct.toFixed(1)}%`,
        position.contractAddress
      );
    }
    const executionConfig = { ...config, priorityFeeSol: executionQuote.priorityFeeSol };
    const paperSettlement = position.isPaper
      ? PaperExecutionMath.settleSell(
          position.currentValueSol,
          position.investedSol,
          fractionForPolicy,
          this.estimatedSideFeeSol(executionConfig, position.currentValueSol * fractionForPolicy)
        )
      : null;

    const finalPnlPct = paperSettlement?.netPnlPct ?? exitPnlPct;
    const finalPnlSol = paperSettlement?.netPnlSol ?? exitPnlSol;
    const closed = this.repository.closePosition({
      positionId: position.id,
      exitPnlPct: finalPnlPct,
      exitPnlSol: finalPnlSol,
      sellFraction,
      reason,
      solPriceUsd: config.solPriceUsd,
      harvestSoldTokenAmount,
      harvestTargetCumulativePct,
      harvestMarketCapUsd,
    });
    if (!closed) {
      if (claimedHere) this.repository.releasePositionSellClaim(position.id);
      return;
    }

    if (closed.status === PositionStatus.CLOSED) {
      this.repository.resolvePrediction(position.predictionId, closed.pnlPct);
      const exitHistory = this.repository.getClosedPositions(position.isPaper);
      const exitQuality = ExitQualityEngine.summarize(
        exitHistory.map((it) => [it.pnlPct, it.maxFavorableExcursionPct, it.maxAdverseExcursionPct])
      );
      if (exitQuality.sampleCount >= 5) {
        this.repository.addLog(
          AgentType.RISK,
          LogLevel.INFO,
          `EXIT QUALITY • n=${exitQuality.sampleCount} • avg capture ${exitQuality.averageCapturePct.toFixed(1)}% of MFE • giveback ${exitQuality.averageGivebackPct.toFixed(1)}% • avg MAE ${exitQuality.averageAdverseExcursionPct.toFixed(1)}%`,
          closed.contractAddress
        );
      }
    }

    if (paperSettlement) {
      this.repository.recordExecution({
        positionId: position.id,
        contractAddress: position.contractAddress,
        symbol: position.symbol,
        side: 'SELL',
        mode: 'PAPER',
        pool: position.pool,
        status: 'SIMULATED',
        requestedAmountSol: position.principalSol * paperSettlement.sellFraction,
        walletDeltaSol: paperSettlement.netProceedsSol,
        networkFeeSol: paperSettlement.estimatedFeeSol,
        requestedSlippagePct: executionQuote.slippagePct,
        requestedPriorityFeeSol: executionQuote.priorityFeeSol,
        estimatedPriceImpactPct: this.estimatePriceImpactPct(
          sellLiquidityUsd,
          position.principalSol * paperSettlement.sellFraction,
          config
        ),
        liquiditySnapshotUsd: sellLiquidityUsd,
        transactionSignature: null,
        tokenAmountDelta: null,
        effectivePriceSolPerToken: null,
        parsedSlot: null,
        parsedBlockTime: null,
        parseStatus: null,
        timestampMillis: Date.now(),
        notes: 'Paper exit estimate; no on-chain transaction or actual slippage.',
      });

      const sellMarket = this.repository.getMarketTicks(position.contractAddress, 1).slice(-1)[0];
      this.recordLifecycleSnapshot({
        positionId: position.id,
        mint: position.contractAddress,
        symbol: position.symbol,
        pool: position.pool,
        mode: 'PAPER',
        eventType: 'SELL',
        executionPriceSolPerToken: null,
        tokenAmountDelta: null,
        walletDeltaSol: paperSettlement.netProceedsSol,
        networkFeeSol: paperSettlement.estimatedFeeSol,
        netPnlSol: finalPnlSol,
        marketPriceUsd: sellMarket?.priceUsd ?? null,
        marketCapUsd: sellMarket?.marketCapUsd ?? null,
        liquidityUsd: sellMarket?.liquidityUsd ?? null,
        momentumPct: sellFeatures.momentumPct,
        volatilityPct: sellFeatures.volatilityPct,
        liquidityChangePct: sellFeatures.liquidityChangePct,
        probabilityProfit: null,
        expectedNetReturnPct: null,
        predictionId: position.predictionId,
        transactionSignature: null,
        marketTimestampMillis: sellMarket?.timestampMillis ?? null,
        initialTokenAmount: closed.initialTokenAmount,
        cumulativeSoldTokenAmount: closed.confirmedSoldTokenAmount,
        remainingTokenAmount: closed.remainingTokenAmount,
        cumulativeSoldPct: closed.cumulativeSoldPct,
        remainingPct: closed.remainingPct,
        lastQuantSellTargetPct: closed.lastQuantSellTargetPct,
        peakMarketCapUsd: closed.peakMarketCapUsd,
        profitCaptureEfficiencyPct: closed.profitCaptureEfficiencyPct,
        missedUpsideSol: closed.missedUpsideSol,
      });
    }

    this.repository.addLog(
      AgentType.BANK,
      finalPnlSol >= 0 ? LogLevel.PASS : LogLevel.WARN,
      `Closed ${closed.symbol} (${reason}) • ${formatSignedPct(finalPnlPct)} (${formatSignedSol(finalPnlSol)})`,
      closed.contractAddress
    );

    if (config.autoCompoundEnabled && finalPnlSol > 0) {
      const reinvestRatio = clamp(config.profitReinvestRatePct / 100.0, 0.0, 1.0);
      const nextTradeSizeSol = config.tradeSizeSol + finalPnlSol * reinvestRatio;
      this.settingsStore.updateTradeSizeSol(nextTradeSizeSol);
      this.repository.addLog(
        AgentType.BANK,
        LogLevel.INFO,
        `Auto-compounded trade size: ${config.tradeSizeSol.toFixed(3)} -> ${nextTradeSizeSol.toFixed(3)} SOL`,
        closed.contractAddress
      );
    }

    if (
      closed.status === PositionStatus.CLOSED &&
      closed.realizedPnlSol > 0 &&
      !this.isTerminalReentryExit(reason) &&
      !this.repository.hasTerminalExitForMint(closed.contractAddress, closed.isPaper)
    ) {
      const latestConfig = this.currentConfig;
      if (latestConfig.engineEnabled) {
        void this.dispatchReentryToSniper(closed, latestConfig);
      }
    }
  }

  private isTerminalReentryExit(reason: string | null): boolean {
    if (!reason) return false;
    return ['SL', 'STOP_LOSS', 'MAX_DRAWDOWN', 'LIQUIDITY_COLLAPSE'].includes(reason.toUpperCase());
  }

  private async dispatchReentryToSniper(position: PositionEntity, config: AgentConfig): Promise<void> {
    if (
      this.isTerminalReentryExit(position.closeReason) ||
      this.repository.hasTerminalExitForMint(position.contractAddress, position.isPaper)
    ) {
      this.repository.addLog(
        AgentType.SNIPER,
        LogLevel.WARN,
        `RE-ENTRY PERMANENTLY BLOCKED • ${position.symbol} • terminal exit ${position.closeReason}`,
        position.contractAddress
      );
      return;
    }

    const mode = position.isPaper ? 'PAPER' : 'LIVE';
    const sellAnchor = this.repository.getLatestLifecycleSnapshot(position.contractAddress, mode, 'SELL');
    if (!sellAnchor) {
      this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, `RE-ENTRY BLOCKED • ${position.symbol} • last SELL snapshot unavailable`, position.contractAddress);
      return;
    }

    const history = this.repository.getMarketTicks(position.contractAddress, 120);
    const latestTick = history.length > 0 ? history[history.length - 1] : null;
    const tickAgeMs = latestTick ? Date.now() - latestTick.timestampMillis : null;
    const hasFreshLedgerTick =
      latestTick != null &&
      tickAgeMs != null &&
      tickAgeMs >= 0 &&
      tickAgeMs <= AgentOrchestrator.REENTRY_MARKET_SNAPSHOT_TTL_MS &&
      latestTick.marketCapUsd > 0 &&
      latestTick.liquidityUsd > 0;

    const currentMarketCapUsd = hasFreshLedgerTick
      ? latestTick!.marketCapUsd
      : sellAnchor.marketCapUsd && sellAnchor.marketCapUsd > 0
      ? sellAnchor.marketCapUsd
      : latestTick && latestTick.marketCapUsd > 0
      ? latestTick.marketCapUsd
      : null;
    const currentLiquidityUsd = hasFreshLedgerTick
      ? latestTick!.liquidityUsd
      : sellAnchor.liquidityUsd && sellAnchor.liquidityUsd > 0
      ? sellAnchor.liquidityUsd
      : latestTick && latestTick.liquidityUsd > 0
      ? latestTick.liquidityUsd
      : null;

    if (currentMarketCapUsd == null || currentLiquidityUsd == null) {
      this.repository.addLog(AgentType.SNIPER, LogLevel.WARN, `RE-ENTRY BLOCKED • ${position.symbol} • SELL snapshot lacks market cap/liquidity reference`, position.contractAddress);
      return;
    }

    const features = MarketIntelligenceEngine.analyze(
      history.map((it) => ({
        timestampMillis: it.timestampMillis,
        price: it.priceUsd != null && Number.isFinite(it.priceUsd) && it.priceUsd > 0 ? it.priceUsd : Number.NaN,
        liquidityUsd: it.liquidityUsd,
        buyVolumeUsd: it.buyVolumeUsd,
        sellVolumeUsd: it.sellVolumeUsd,
        buyCount: it.buyCount,
        sellCount: it.sellCount,
      }))
    );
    const anchorMarketCap = sellAnchor.marketCapUsd && sellAnchor.marketCapUsd > 0 ? sellAnchor.marketCapUsd : null;
    const moveSinceLastSellPct =
      hasFreshLedgerTick && anchorMarketCap != null ? (currentMarketCapUsd / anchorMarketCap - 1.0) * 100.0 : 0.0;

    const momentumInput = hasFreshLedgerTick ? features.momentumPct * 0.5 + moveSinceLastSellPct * 0.5 : sellAnchor.momentumPct ?? features.momentumPct;
    const volatilityInput = hasFreshLedgerTick ? features.volatilityPct : sellAnchor.volatilityPct ?? features.volatilityPct;
    const liquidityChangeInput = hasFreshLedgerTick ? features.liquidityChangePct : sellAnchor.liquidityChangePct ?? features.liquidityChangePct;

    const closedHistory = this.repository.getClosedPositions(position.isPaper);
    const lifecycleHistory = this.repository.getLifecycleHistory(position.contractAddress, mode, 200);
    const lifecycleBuys = new Map<number, typeof lifecycleHistory[number]>();
    for (const s of lifecycleHistory) {
      if (s.eventType === 'BUY' && s.positionId != null) lifecycleBuys.set(s.positionId, s);
    }
    let lifecycleWins = 0;
    let lifecycleLosses = 0;
    let lifecyclePairCount = 0;
    for (const sell of lifecycleHistory) {
      if (sell.eventType === 'SELL' && sell.positionId != null && lifecycleBuys.has(sell.positionId)) {
        if (sell.netPnlSol != null && Number.isFinite(sell.netPnlSol)) {
          lifecyclePairCount++;
          if (sell.netPnlSol > 0) lifecycleWins++;
          else if (sell.netPnlSol < 0) lifecycleLosses++;
        }
      }
    }

    const returns = closedHistory.map((p) => p.pnlPct).filter((v) => Number.isFinite(v));
    const wins = returns.filter((v) => v > 0.05);
    const losses = returns.filter((v) => v < -0.05);
    const baseProbability = ProbabilityEngine.estimate({
      wins: wins.length,
      losses: losses.length,
      other: returns.length - wins.length - losses.length,
      averageWinPct: wins.length > 0 ? wins.reduce((a, b) => a + b, 0) / wins.length : 0.0,
      averageLossPct: losses.length > 0 ? losses.reduce((a, b) => a + Math.abs(b), 0) / losses.length : 0.0,
      roundTripCostPct: 0.0,
    });
    const priorPredictions = this.repository.getRecentPredictions(500).filter(
      (it) => it.outcomeNetReturnPct != null && it.mode === mode
    );
    const probability = ProbabilityEngine.estimateConditioned({
      base: baseProbability,
      resolved: priorPredictions,
      mint: position.contractAddress,
      regime: features.regime,
      momentumPct: momentumInput,
      volatilityPct: volatilityInput,
      liquidityChangePct: liquidityChangeInput,
    });

    const predictionId = makeUuid();
    this.repository.recordPrediction({
      predictionId,
      mint: position.contractAddress,
      mode,
      createdAtMillis: Date.now(),
      marketRegime: features.regime,
      momentumPct: momentumInput,
      volatilityPct: volatilityInput,
      liquidityChangePct: liquidityChangeInput,
      probabilityProfit: probability.probabilityProfit,
      probabilityLoss: probability.probabilityLoss,
      probabilityOther: probability.probabilityOther,
      confidence: probability.confidence,
      expectedNetReturnPct: probability.expectedNetReturnPct,
      positionId: null,
      outcomeNetReturnPct: null,
      resolvedAtMillis: null,
    });

    this.repository.addLog(
      AgentType.SNIPER,
      LogLevel.INFO,
      `RE-ENTRY HISTORY • lifecycle pairs ${lifecyclePairCount} • snapshot W/L ${lifecycleWins}/${lifecycleLosses}`,
      position.contractAddress
    );
    this.repository.addLog(
      AgentType.SNIPER,
      LogLevel.INFO,
      `RE-ENTRY QUANT ${position.symbol} • ${probability.modelApplied ? '3-CLASS MODEL' : 'BAYESIAN BASELINE'} • evidence ${
        probability.evidenceSufficient ? 'VALIDATED' : 'INSUFFICIENT'
      } • SELL anchor MC ${formatCompact(anchorMarketCap ?? 0)} • current MC ${formatCompact(currentMarketCapUsd)} • since SELL ${formatSignedPct(
        moveSinceLastSellPct
      )} • momentum ${momentumInput.toFixed(2)}% • P(profit) ${(probability.probabilityProfit * 100).toFixed(1)}% • Net EV ${probability.expectedNetReturnPct.toFixed(
        2
      )}% • source ${hasFreshLedgerTick ? 'fresh ledger tick' : 'last SELL snapshot'}`,
      position.contractAddress
    );

    const report: AnalystAuditRecord = {
      mint: position.contractAddress,
      symbol: position.symbol,
      pool: position.pool,
      decision: AnalystDecision.PASS,
      riskLevel: 'Prior verification snapshot',
      riskScore: null,
      top10HoldersPct: null,
      devHoldingPct: null,
      insiderPct: null,
      liquidityUsd: currentLiquidityUsd,
      marketCapUsd: currentMarketCapUsd,
      reasons: ['Re-entry starts immediately from SELL snapshot; Jupiter refresh runs asynchronously'],
      tokenName: position.tokenName,
      imageUrl: position.tokenImageUrl,
      predictionId,
      isReentryQuant: true,
      momentumPct: momentumInput,
      volatilityPct: volatilityInput,
      liquidityChangePct: liquidityChangeInput,
      marketRegime: features.regime,
      probabilityProfit: probability.probabilityProfit,
      probabilityLoss: probability.probabilityLoss,
      expectedNetReturnPct: probability.expectedNetReturnPct,
      quantConfidence: probability.confidence,
      orderFlowAvailable: features.buyPressurePct != null,
      checkedAtMillis: Date.now(),
    };

    const key = position.contractAddress.toLowerCase();
    let watch = this.reentryRiskWatchlist.get(key);
    if (!watch) {
      let resolveFn: (data: JupiterRiskMarketData | null) => void = () => {};
      const promise = new Promise<JupiterRiskMarketData | null>((res) => {
        resolveFn = res;
      });
      watch = {
        symbol: position.symbol,
        pool: position.pool,
        queuedAtMillis: Date.now(),
        resolve: resolveFn,
        promise,
        settled: false,
      };
      this.reentryRiskWatchlist.set(key, watch);
    }

    this.repository.addLog(
      AgentType.SNIPER,
      LogLevel.INFO,
      `RE-ENTRY WATCHLIST • ${position.symbol} • waiting for shared RISK batch`,
      position.contractAddress
    );

    await this.triggerSniper(report, report.pool, config, watch);
  }

  private async refreshReentryMarketIfReady(
    report: AnalystAuditRecord,
    marketRefresh: ReentryRiskWatch | null,
    mode: string
  ): Promise<AnalystAuditRecord> {
    if (!marketRefresh) return report;
    const market = await Promise.race([
      marketRefresh.promise,
      delay(15_000).then(() => null),
    ]).finally(() => {
      this.reentryRiskWatchlist.delete(report.mint.toLowerCase());
    });
    if (!market || market.marketCapUsd <= 0 || market.liquidityUsd <= 0) return report;

    this.repository.recordMarketTick({
      mint: report.mint,
      timestampMillis: Date.now(),
      priceUsd: market.priceUsd,
      marketCapUsd: market.marketCapUsd,
      liquidityUsd: market.liquidityUsd,
      buyVolumeUsd: 0.0,
      sellVolumeUsd: 0.0,
      buyCount: 0,
      sellCount: 0,
    });

    const history = this.repository.getMarketTicks(report.mint, 120);
    const features = MarketIntelligenceEngine.analyze(
      history.map((it) => ({
        timestampMillis: it.timestampMillis,
        price: it.priceUsd != null && Number.isFinite(it.priceUsd) && it.priceUsd > 0 ? it.priceUsd : Number.NaN,
        liquidityUsd: it.liquidityUsd,
        buyVolumeUsd: it.buyVolumeUsd,
        sellVolumeUsd: it.sellVolumeUsd,
        buyCount: it.buyCount,
        sellCount: it.sellCount,
      }))
    );
    const closed = this.repository.getClosedPositions(mode === 'PAPER');
    const returns = closed.map((p) => p.pnlPct).filter((v) => Number.isFinite(v));
    const wins = returns.filter((v) => v > 0.05);
    const losses = returns.filter((v) => v < -0.05);
    const base = ProbabilityEngine.estimate({
      wins: wins.length,
      losses: losses.length,
      other: returns.length - wins.length - losses.length,
      averageWinPct: wins.length > 0 ? wins.reduce((a, b) => a + b, 0) / wins.length : 0.0,
      averageLossPct: losses.length > 0 ? losses.reduce((a, b) => a + Math.abs(b), 0) / losses.length : 0.0,
      roundTripCostPct: 0.0,
    });
    const prior = this.repository.getRecentPredictions(500).filter(
      (it) => it.outcomeNetReturnPct != null && it.mode === mode
    );
    const probability = ProbabilityEngine.estimateConditioned({
      base,
      resolved: prior,
      mint: report.mint,
      regime: features.regime,
      momentumPct: features.momentumPct,
      volatilityPct: features.volatilityPct,
      liquidityChangePct: features.liquidityChangePct,
    });
    const predictionId = makeUuid();
    this.repository.recordPrediction({
      predictionId,
      mint: report.mint,
      mode,
      createdAtMillis: Date.now(),
      marketRegime: features.regime,
      momentumPct: features.momentumPct,
      volatilityPct: features.volatilityPct,
      liquidityChangePct: features.liquidityChangePct,
      probabilityProfit: probability.probabilityProfit,
      probabilityLoss: probability.probabilityLoss,
      probabilityOther: probability.probabilityOther,
      confidence: probability.confidence,
      expectedNetReturnPct: probability.expectedNetReturnPct,
      positionId: null,
      outcomeNetReturnPct: null,
      resolvedAtMillis: null,
    });

    this.repository.addLog(
      AgentType.SNIPER,
      LogLevel.INFO,
      `RE-ENTRY JUPITER REFRESH • ${report.symbol} • ${probability.modelApplied ? '3-CLASS MODEL' : 'BAYESIAN BASELINE'} • evidence ${
        probability.evidenceSufficient ? 'VALIDATED' : 'INSUFFICIENT'
      } • MC ${formatCompact(market.marketCapUsd)} • liquidity ${formatCompact(market.liquidityUsd)} • P(profit) ${(
        probability.probabilityProfit * 100
      ).toFixed(1)}% • Net EV ${probability.expectedNetReturnPct.toFixed(2)}%`,
      report.mint
    );

    return {
      ...report,
      liquidityUsd: market.liquidityUsd,
      marketCapUsd: market.marketCapUsd,
      momentumPct: features.momentumPct,
      volatilityPct: features.volatilityPct,
      liquidityChangePct: features.liquidityChangePct,
      marketRegime: features.regime,
      probabilityProfit: probability.probabilityProfit,
      probabilityLoss: probability.probabilityLoss,
      expectedNetReturnPct: probability.expectedNetReturnPct,
      quantConfidence: probability.confidence,
      predictionId,
      checkedAtMillis: Date.now(),
    };
  }

  private recordLifecycleSnapshot(params: {
    positionId: number | null;
    mint: string;
    symbol: string;
    pool: string;
    mode: string;
    eventType: string;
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
    marketTimestampMillis: number | null;
    initialTokenAmount?: number | null;
    cumulativeSoldTokenAmount?: number | null;
    remainingTokenAmount?: number | null;
    cumulativeSoldPct?: number | null;
    remainingPct?: number | null;
    lastQuantSellTargetPct?: number | null;
    peakMarketCapUsd?: number | null;
    profitCaptureEfficiencyPct?: number | null;
    missedUpsideSol?: number | null;
  }): void {
    const capturedAt = Date.now();
    const payload = {
      ...params,
      capturedAtMillis: capturedAt,
      marketContextSource: 'Jupiter/last persisted market tick',
      executionSource: params.mode === 'LIVE' ? 'confirmed Solana transaction settlement' : 'paper simulation',
    };
    this.repository.recordLifecycleSnapshot({
      positionId: params.positionId,
      mint: params.mint,
      symbol: params.symbol,
      mode: params.mode,
      eventType: params.eventType,
      timestampMillis: capturedAt,
      executionPriceSolPerToken: params.executionPriceSolPerToken,
      tokenAmountDelta: params.tokenAmountDelta,
      walletDeltaSol: params.walletDeltaSol,
      networkFeeSol: params.networkFeeSol,
      netPnlSol: params.netPnlSol,
      marketPriceUsd: params.marketPriceUsd,
      marketCapUsd: params.marketCapUsd,
      liquidityUsd: params.liquidityUsd,
      momentumPct: params.momentumPct,
      volatilityPct: params.volatilityPct,
      liquidityChangePct: params.liquidityChangePct,
      probabilityProfit: params.probabilityProfit,
      expectedNetReturnPct: params.expectedNetReturnPct,
      predictionId: params.predictionId,
      transactionSignature: params.transactionSignature,
      snapshotJson: JSON.stringify(payload),
    });
  }
}
