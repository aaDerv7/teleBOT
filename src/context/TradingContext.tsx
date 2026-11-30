import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import {
  AgentConfig,
  AgentLogEntity,
  AgentType,
  AnalystAuditRecord,
  LogLevel,
  OrchestratorStatus,
  PortfolioSnapshotEntity,
  PositionEntity,
  TIMEFRAME_META,
  Timeframe,
  TradeExecutionEntity,
  TradeSnapshotInfo,
  WalletBalanceEntity,
  WalletUiState,
} from '../types/agent';
import { AgentOrchestrator } from '../engine/AgentOrchestrator';
import {
  PumpPortalLightningClient,
  PumpPortalWebSocketClient,
  SolanaWithdrawalClient,
} from '../engine/ExternalClients';
import { SettingsStore, TradingRepository, WalletCredentialsStore } from '../engine/TradingRepository';

export interface DashboardUiState {
  config: AgentConfig;
  wallet: WalletBalanceEntity;
  activePositions: PositionEntity[];
  closedPositions: PositionEntity[];
  chartPoints: PortfolioSnapshotEntity[];
  selectedTimeframe: Timeframe;
  orchestratorStatus: OrchestratorStatus;
  totalBalanceUsd: number;
  totalPnlUsd: number;
  totalPnlPct: number;
  multiplier: number;
  isServiceRunning: boolean;
}

interface TradingContextValue {
  dashboardState: DashboardUiState;
  configState: AgentConfig;
  logsState: AgentLogEntity[];
  executionsState: TradeExecutionEntity[];
  closedSnapshotInfo: Record<number, TradeSnapshotInfo>;
  analystAudits: AnalystAuditRecord[];
  liveActivePositions: PositionEntity[];
  walletUiState: WalletUiState;
  jupiterApiKeySaved: boolean;
  quickNodeEndpoint: string;
  quickNodeCredentialsSaved: boolean;
  feedbackMessage: string | null;
  showFeedback: (message: string) => void;
  dismissFeedback: () => void;
  selectTimeframe: (tf: Timeframe) => void;
  toggleTradingMode: (isLive: boolean) => void;
  toggleEngineService: () => void;
  saveAgentSettings: (updated: AgentConfig) => void;
  resetPaperAccount: () => void;
  panicSell: (position: PositionEntity) => void;
  clearLogs: () => void;
  saveJupiterApiKey: (apiKey: string) => void;
  saveQuickNodeCredentials: (endpoint: string, token: string) => void;
  testQuickNodeConnection: () => Promise<{ ok: boolean; slot?: number; error?: string }>;
  saveLightningWallet: (publicAddress: string, apiKey: string) => void;
  saveRecipientAddress: (address: string) => void;
  verifyWithdrawalPrivateKey: (privateKey: string) => Promise<void>;
  withdrawSol: (amountSol: string) => Promise<void>;
  refreshLightningBalance: () => Promise<void>;
  disconnectLightningWallet: () => void;
}

const walletStore = new WalletCredentialsStore();
const settingsStore = new SettingsStore();
const repository = new TradingRepository();
const lightningClient = new PumpPortalLightningClient();
const pumpPortalWs = new PumpPortalWebSocketClient();
const withdrawalClient = new SolanaWithdrawalClient();
const orchestrator = new AgentOrchestrator(
  lightningClient,
  walletStore,
  repository,
  settingsStore,
  pumpPortalWs
);

const TradingContext = createContext<TradingContextValue | null>(null);

export const TradingProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [configState, setConfigState] = useState<AgentConfig>(() => settingsStore.getConfig());
  const [dbTick, setDbTick] = useState(0);
  const [credTick, setCredTick] = useState(0);
  const [selectedTimeframe, setSelectedTimeframe] = useState<Timeframe>(Timeframe.LIVE);
  const [orchestratorStatus, setOrchestratorStatus] = useState<OrchestratorStatus>(() => orchestrator.getStatus());
  const [analystAudits, setAnalystAudits] = useState<AnalystAuditRecord[]>(() => orchestrator.getAnalystAudits());
  const [feedbackMessage, setFeedbackMessage] = useState<string | null>(null);
  const feedbackTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const [walletTransient, setWalletTransient] = useState({
    balanceSol: null as number | null,
    isRefreshing: false,
    withdrawalBusy: false,
    withdrawalSignature: '',
    withdrawalError: '',
    withdrawalFeeSol: null as number | null,
    withdrawalMaxSendableSol: null as number | null,
  });

  useEffect(() => {
    const unsubSettings = settingsStore.subscribe((next) => setConfigState(next));
    const unsubDb = repository.subscribe(() => setDbTick((t) => t + 1));
    const unsubCreds = walletStore.subscribe(() => setCredTick((t) => t + 1));
    const unsubStatus = orchestrator.onStatusChange((s) => setOrchestratorStatus(s));
    const unsubAudits = orchestrator.onAuditsChange((a) => setAnalystAudits(a));
    return () => {
      unsubSettings();
      unsubDb();
      unsubCreds();
      unsubStatus();
      unsubAudits();
    };
  }, []);

  const showFeedback = useCallback((message: string) => {
    setFeedbackMessage(message);
    if (feedbackTimerRef.current) clearTimeout(feedbackTimerRef.current);
    feedbackTimerRef.current = setTimeout(() => {
      setFeedbackMessage(null);
      feedbackTimerRef.current = null;
    }, 3200);
  }, []);

  const dismissFeedback = useCallback(() => {
    if (feedbackTimerRef.current) {
      clearTimeout(feedbackTimerRef.current);
      feedbackTimerRef.current = null;
    }
    setFeedbackMessage(null);
  }, []);

  const refreshLightningBalance = useCallback(async () => {
    const address = walletStore.publicAddress();
    if (!address) return;
    setWalletTransient((prev) => ({ ...prev, isRefreshing: true }));
    const balance = await lightningClient.getSolBalance(address);
    setWalletTransient((prev) => ({ ...prev, balanceSol: balance, isRefreshing: false }));
    if (balance != null) {
      repository.setLiveWalletBalance(balance, settingsStore.getConfig().solPriceUsd);
    }
  }, []);

  useEffect(() => {
    if (walletStore.publicAddress()) {
      void refreshLightningBalance();
    }
  }, [refreshLightningBalance]);

  const isPaper = !configState.isLiveMode;

  const {
    wallet,
    activePositions,
    closedPositions,
    snapshots,
    logsState,
    executionsState,
    liveActivePositions,
    closedSnapshotInfo,
  } = useMemo(() => {
    void dbTick;
    const active = repository.getActivePositions(isPaper);
    const closed = repository.getClosedPositions(isPaper);
    const snaps = repository.getPortfolioSnapshots(isPaper);
    const logs = repository.getLatestLogs();
    const execs = repository.getExecutions();
    const w = repository.getWallet(isPaper);
    const liveActive = repository.getActivePositions(false);

    const snapshotMap: Record<number, TradeSnapshotInfo> = {};
    for (const position of closed) {
      const snapshot = repository.getLatestLifecycleSnapshotForPosition(position.id);
      if (!snapshot) continue;
      let marketTimestamp: number | null = null;
      try {
        const parsed = JSON.parse(snapshot.snapshotJson);
        const ts = Number(parsed?.marketTimestampMillis ?? 0);
        if (Number.isFinite(ts) && ts > 0) marketTimestamp = ts;
      } catch {
        marketTimestamp = null;
      }
      const hasPrice = snapshot.marketPriceUsd != null && Number.isFinite(snapshot.marketPriceUsd) && snapshot.marketPriceUsd > 0;
      const hasMarketCap = snapshot.marketCapUsd != null && Number.isFinite(snapshot.marketCapUsd) && snapshot.marketCapUsd > 0;
      const hasLiquidity = snapshot.liquidityUsd != null && Number.isFinite(snapshot.liquidityUsd) && snapshot.liquidityUsd > 0;
      const ageMs = marketTimestamp != null ? Math.max(0, snapshot.timestampMillis - marketTimestamp) : null;
      let dataStatus = 'NO MARKET DATA';
      if (hasPrice && hasMarketCap && hasLiquidity && ageMs != null && ageMs <= 15_000) {
        dataStatus = 'FRESH';
      } else if (hasPrice && hasMarketCap && hasLiquidity && ageMs != null && ageMs <= 60_000) {
        dataStatus = 'DELAYED';
      } else if (hasPrice && hasMarketCap && hasLiquidity && ageMs == null) {
        dataStatus = 'TIME UNKNOWN';
      } else if (hasPrice && hasMarketCap && hasLiquidity) {
        dataStatus = 'STALE';
      } else if (hasPrice || hasMarketCap || hasLiquidity) {
        dataStatus = 'PARTIAL DATA';
      }
      snapshotMap[position.id] = {
        eventType: snapshot.eventType,
        capturedAtMillis: snapshot.timestampMillis,
        marketTimestampMillis: marketTimestamp,
        marketPriceUsd: snapshot.marketPriceUsd,
        marketCapUsd: snapshot.marketCapUsd,
        liquidityUsd: snapshot.liquidityUsd,
        dataStatus,
      };
    }

    return {
      wallet: w,
      activePositions: active,
      closedPositions: closed,
      snapshots: snaps,
      logsState: logs,
      executionsState: execs,
      liveActivePositions: liveActive,
      closedSnapshotInfo: snapshotMap,
    };
  }, [dbTick, isPaper]);

  const dashboardState = useMemo<DashboardUiState>(() => {
    const openValueSol = activePositions.reduce((acc, p) => acc + p.currentValueSol, 0);
    const totalSol = wallet.solBalance + openValueSol;
    const totalUsd = totalSol * configState.solPriceUsd;
    const initialSol = wallet.initialSolBalance > 0 ? wallet.initialSolBalance : totalSol;
    const pnlSol = totalSol - initialSol;
    const pnlUsd = pnlSol * configState.solPriceUsd;
    const pnlPct = initialSol > 0 ? (pnlSol / initialSol) * 100.0 : 0.0;
    const multiplier = initialSol > 0 ? totalSol / initialSol : 1.0;

    const now = Date.now();
    let filteredChart = snapshots;
    if (selectedTimeframe !== Timeframe.ALL) {
      const cutoff = now - TIMEFRAME_META[selectedTimeframe].durationMillis;
      const sliced = snapshots.filter((s) => s.timestampMillis >= cutoff);
      filteredChart = sliced.length > 0 ? sliced : snapshots.slice(-12);
    }

    return {
      config: configState,
      wallet,
      activePositions,
      closedPositions,
      chartPoints: filteredChart,
      selectedTimeframe,
      orchestratorStatus,
      totalBalanceUsd: totalUsd,
      totalPnlUsd: pnlUsd,
      totalPnlPct: pnlPct,
      multiplier,
      isServiceRunning: orchestratorStatus.isRunning,
    };
  }, [
    configState,
    wallet,
    activePositions,
    closedPositions,
    snapshots,
    selectedTimeframe,
    orchestratorStatus,
  ]);

  const {
    walletUiState,
    jupiterApiKeySaved,
    quickNodeEndpoint,
    quickNodeCredentialsSaved,
  } = useMemo(() => {
    void credTick;
    return {
      walletUiState: {
        publicAddress: walletStore.publicAddress() ?? '',
        apiKeySaved: walletStore.apiKey() != null,
        balanceSol: walletTransient.balanceSol,
        isRefreshing: walletTransient.isRefreshing,
        recipientAddress: walletStore.recipientAddress() ?? '',
        withdrawalKeySaved: walletStore.hasWithdrawalPrivateKey(),
        withdrawalBusy: walletTransient.withdrawalBusy,
        withdrawalSignature: walletTransient.withdrawalSignature,
        withdrawalError: walletTransient.withdrawalError,
        withdrawalFeeSol: walletTransient.withdrawalFeeSol,
        withdrawalMaxSendableSol: walletTransient.withdrawalMaxSendableSol,
      } satisfies WalletUiState,
      jupiterApiKeySaved: walletStore.hasJupiterApiKey(),
      quickNodeEndpoint: walletStore.quickNodeEndpoint() ?? '',
      quickNodeCredentialsSaved: walletStore.hasQuickNodeCredentials(),
    };
  }, [credTick, walletTransient]);

  const selectTimeframe = useCallback((tf: Timeframe) => {
    setSelectedTimeframe(tf);
  }, []);

  const toggleTradingMode = useCallback((isLive: boolean) => {
    settingsStore.setLiveMode(isLive);
    repository.addLog(
      AgentType.SCOUT,
      LogLevel.INFO,
      `Switched terminal to ${isLive ? 'LIVE MODE' : 'PAPER MODE'}`
    );
  }, []);

  const toggleEngineService = useCallback(() => {
    const currentlyRunning = orchestrator.getStatus().isRunning;
    settingsStore.setEngineEnabled(!currentlyRunning);
  }, []);

  const saveAgentSettings = useCallback((updated: AgentConfig) => {
    settingsStore.updateAllAgentSettings(updated);
    repository.addLog(AgentType.SYSTEM, LogLevel.INFO, 'Updated 5-agent configuration parameters');
  }, []);

  const resetPaperAccount = useCallback(() => {
    repository.resetPaperAccount(settingsStore.getConfig().solPriceUsd);
  }, []);

  const panicSell = useCallback((position: PositionEntity) => {
    void orchestrator.panicSell(position);
  }, []);

  const clearLogs = useCallback(() => {
    repository.clearLogs();
  }, []);

  const saveJupiterApiKey = useCallback((apiKey: string) => {
    walletStore.saveJupiterApiKey(apiKey);
  }, []);

  const saveQuickNodeCredentials = useCallback((endpoint: string, token: string) => {
    walletStore.saveQuickNodeCredentials(endpoint, token);
  }, []);

  const testQuickNodeConnection = useCallback(() => {
    return orchestrator.testQuickNodeConnection();
  }, []);

  const saveLightningWallet = useCallback(
    (publicAddress: string, apiKey: string) => {
      walletStore.save(publicAddress, apiKey);
      setWalletTransient((prev) => ({
        ...prev,
        balanceSol: null,
        isRefreshing: false,
      }));
      void refreshLightningBalance();
    },
    [refreshLightningBalance]
  );

  const saveRecipientAddress = useCallback((address: string) => {
    walletStore.saveRecipientAddress(address);
  }, []);

  const verifyWithdrawalPrivateKey = useCallback(async (privateKey: string) => {
    const publicAddress = walletStore.publicAddress();
    if (!publicAddress) {
      setWalletTransient((prev) => ({
        ...prev,
        withdrawalError: 'Connect your trading wallet first.',
      }));
      return;
    }
    const res = await withdrawalClient.verifyKey(privateKey, publicAddress);
    if (res.valid) {
      walletStore.saveWithdrawalPrivateKey(privateKey);
      const quote = await withdrawalClient.quote(publicAddress);
      setWalletTransient((prev) => ({
        ...prev,
        withdrawalError: '',
        withdrawalFeeSol: quote?.networkFeeSol ?? null,
        withdrawalMaxSendableSol: quote?.maxSendableSol ?? null,
      }));
      repository.addLog(AgentType.SYSTEM, LogLevel.INFO, 'Withdrawal signing key verified against trading wallet');
    } else {
      setWalletTransient((prev) => ({
        ...prev,
        withdrawalError: res.error || 'Private key does not match the trading wallet public address.',
        withdrawalFeeSol: null,
        withdrawalMaxSendableSol: null,
      }));
      repository.addLog(AgentType.SYSTEM, LogLevel.WARN, 'Withdrawal signing key verification failed');
    }
  }, []);

  const withdrawSol = useCallback(
    async (amountSol: string) => {
      const destination = walletStore.recipientAddress();
      const privateKey = walletStore.withdrawalPrivateKey();
      const expectedPublicAddress = walletStore.publicAddress();
      if (!destination || !privateKey || !expectedPublicAddress) return;

      setWalletTransient((prev) => ({
        ...prev,
        withdrawalBusy: true,
        withdrawalSignature: '',
        withdrawalError: '',
      }));

      const result = await withdrawalClient.withdraw({
        privateKey,
        expectedPublicAddress,
        destination,
        amountSol,
      });

      setWalletTransient((prev) => ({
        ...prev,
        withdrawalBusy: false,
        withdrawalSignature: result.signature ?? '',
        withdrawalError:
          result.error ??
          (!result.confirmed && result.signature
            ? 'Transaction submitted; confirmation is still pending. Do not retry until checked.'
            : ''),
      }));

      if (result.signature) {
        repository.addLog(
          AgentType.SYSTEM,
          LogLevel.EXEC,
          `Manual SOL withdrawal submitted: ${amountSol} SOL -> ${destination.slice(0, 6)}... (${result.signature.slice(0, 8)}...)`
        );
        await refreshLightningBalance();
      } else if (result.error) {
        repository.addLog(AgentType.SYSTEM, LogLevel.WARN, `Withdrawal failed: ${result.error}`);
      }
    },
    [refreshLightningBalance]
  );

  const disconnectLightningWallet = useCallback(() => {
    walletStore.clear();
    setWalletTransient({
      balanceSol: null,
      isRefreshing: false,
      withdrawalBusy: false,
      withdrawalSignature: '',
      withdrawalError: '',
      withdrawalFeeSol: null,
      withdrawalMaxSendableSol: null,
    });
  }, []);

  const value: TradingContextValue = {
    dashboardState,
    configState,
    logsState,
    executionsState,
    closedSnapshotInfo,
    analystAudits,
    liveActivePositions,
    walletUiState,
    jupiterApiKeySaved,
    quickNodeEndpoint,
    quickNodeCredentialsSaved,
    feedbackMessage,
    showFeedback,
    dismissFeedback,
    selectTimeframe,
    toggleTradingMode,
    toggleEngineService,
    saveAgentSettings,
    resetPaperAccount,
    panicSell,
    clearLogs,
    saveJupiterApiKey,
    saveQuickNodeCredentials,
    testQuickNodeConnection,
    saveLightningWallet,
    saveRecipientAddress,
    verifyWithdrawalPrivateKey,
    withdrawSol,
    refreshLightningBalance,
    disconnectLightningWallet,
  };

  return <TradingContext.Provider value={value}>{children}</TradingContext.Provider>;
};

export function useTrading(): TradingContextValue {
  const ctx = useContext(TradingContext);
  if (!ctx) throw new Error('useTrading must be used inside TradingProvider');
  return ctx;
}
