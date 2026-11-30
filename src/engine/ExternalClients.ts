import { SolanaTransactionParser } from './SolanaTransactionParser';

export interface LightningTradeResult {
  signature: string | null;
  error: string | null;
  isSuccess: boolean;
}

export interface SolanaWalletSettlement {
  walletDeltaSol: number;
  networkFeeSol: number;
  tokenAmountDelta: number | null;
  effectivePriceSolPerToken: number | null;
  slot: number | null;
  blockTime: number | null;
  parseStatus: string;
}

export interface JupiterRiskSnapshot {
  mint: string;
  priceUsd: number;
  marketCapUsd: number;
  liquidityUsd: number;
  volume5mUsd: number;
  buys5m: number;
  sells5m: number;
  fetchedAtMillis: number;
}

export interface PumpPortalNewPair {
  mint: string;
  pool: string;
  signature: string;
  cachedName: string | null;
  cachedSymbol: string | null;
}

export interface PumpPortalConnectionStatus {
  state: string;
  receivedMessages: number;
  migrationEvents: number;
  ignoredMessages: number;
  lastEventType: string;
  lastError: string | null;
  updatedAtMillis: number;
}

export interface WithdrawalQuote {
  balanceSol: number;
  networkFeeSol: number;
  maxSendableSol: number;
}

export interface WithdrawalResult {
  signature: string | null;
  confirmed: boolean;
  error: string | null;
}

const delay = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

export class PumpPortalLightningClient {
  private async solanaRpc(method: string, params: unknown[]): Promise<any | null> {
    try {
      const response = await fetch('/api/solana/rpc', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ method, params }),
        signal: AbortSignal.timeout(15000),
      });
      if (!response.ok) return null;
      return await response.json();
    } catch {
      return null;
    }
  }

  async trade(params: {
    apiKey: string;
    action: string;
    mint: string;
    amount: string | number;
    denominatedInSol: boolean;
    slippage: number;
    priorityFee: number;
    pool: string;
  }): Promise<LightningTradeResult> {
    const payload = {
      action: params.action,
      mint: params.mint,
      amount: params.amount,
      denominatedInSol: String(params.denominatedInSol),
      slippage: Math.min(99.0, Math.max(0.1, params.slippage)),
      priorityFee: Math.max(0.000001, params.priorityFee),
      pool: params.pool,
    };
    try {
      const response = await fetch('/api/pumpportal/trade', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ apiKey: params.apiKey, payload }),
        signal: AbortSignal.timeout(20000),
      });
      const text = await response.text();
      if (!response.ok) {
        return { signature: null, error: `PumpPortal HTTP ${response.status}: ${text.slice(0, 200)}`, isSuccess: false };
      }
      let data: any = null;
      try {
        data = JSON.parse(text);
      } catch {
        data = null;
      }
      const sig = typeof data?.signature === 'string' && data.signature.trim() && data.signature !== 'null'
        ? data.signature.trim()
        : null;
      if (sig) {
        return { signature: sig, error: null, isSuccess: true };
      }
      const errMsg = data?.errors ? JSON.stringify(data.errors) : data?.error || text.slice(0, 200);
      return { signature: null, error: errMsg || 'Unknown PumpPortal trade error', isSuccess: false };
    } catch (err: any) {
      return { signature: null, error: err?.message ?? 'PumpPortal request failed', isSuccess: false };
    }
  }

  async getTokenBalance(address: string, mint: string): Promise<number | null> {
    const root = await this.solanaRpc('getTokenAccountsByOwner', [
      address,
      { mint },
      { encoding: 'jsonParsed', commitment: 'confirmed' },
    ]);
    const accounts = root?.result?.value;
    if (!Array.isArray(accounts)) return null;
    let total = 0;
    for (const item of accounts) {
      const uiStr = item?.account?.data?.parsed?.info?.tokenAmount?.uiAmountString;
      if (typeof uiStr !== 'string' || !uiStr) continue;
      const num = Number(uiStr);
      if (Number.isFinite(num)) total += num;
    }
    return Number.isFinite(total) && total >= 0 ? total : null;
  }

  async getSolBalance(address: string): Promise<number | null> {
    const root = await this.solanaRpc('getBalance', [address, { commitment: 'confirmed' }]);
    const val = root?.result?.value;
    if (typeof val !== 'number' || val < 0) return null;
    return val / 1_000_000_000;
  }

  async awaitConfirmation(signature: string, timeoutMs = 20_000): Promise<boolean> {
    const end = Date.now() + timeoutMs;
    while (Date.now() < end) {
      const root = await this.solanaRpc('getSignatureStatuses', [
        [signature],
        { searchTransactionHistory: true },
      ]);
      const result = root?.result?.value?.[0];
      if (result) {
        if (result.err != null) return false;
        if (result.confirmationStatus === 'confirmed' || result.confirmationStatus === 'finalized') {
          return true;
        }
      }
      await delay(800);
    }
    return false;
  }

  async getWalletSettlement(
    signature: string,
    walletAddress: string,
    mint?: string | null
  ): Promise<SolanaWalletSettlement | null> {
    const root = await this.solanaRpc('getTransaction', [
      signature,
      {
        encoding: 'jsonParsed',
        commitment: 'confirmed',
        maxSupportedTransactionVersion: 0,
      },
    ]);
    if (!root) return null;
    if (mint && mint.trim()) {
      const parsed = SolanaTransactionParser.parse(root, walletAddress, mint);
      if (parsed) {
        return {
          walletDeltaSol: parsed.walletDeltaSol,
          networkFeeSol: parsed.networkFeeSol,
          tokenAmountDelta: parsed.tokenAmountDelta,
          effectivePriceSolPerToken: parsed.effectivePriceSolPerToken,
          slot: parsed.slot,
          blockTime: parsed.blockTime,
          parseStatus: parsed.tokenAmountDelta != null ? 'PARSED' : 'TOKEN_DELTA_UNAVAILABLE',
        };
      }
    }
    const tx = root?.result;
    const meta = tx?.meta;
    if (!tx || !meta || meta.err != null) return null;
    const keys = tx?.transaction?.message?.accountKeys;
    const pre = meta.preBalances;
    const post = meta.postBalances;
    if (!Array.isArray(keys) || !Array.isArray(pre) || !Array.isArray(post)) return null;
    let walletIndex = -1;
    for (let i = 0; i < keys.length; i++) {
      const item = keys[i];
      const pubkey = typeof item === 'string' ? item : item?.pubkey ?? '';
      if (pubkey === walletAddress) {
        walletIndex = i;
        break;
      }
    }
    if (walletIndex < 0 || walletIndex >= pre.length || walletIndex >= post.length) return null;
    const delta = (Number(post[walletIndex]) - Number(pre[walletIndex])) / 1_000_000_000;
    const fee = Math.max(0, Number(meta.fee ?? 0)) / 1_000_000_000;
    return {
      walletDeltaSol: delta,
      networkFeeSol: fee,
      tokenAmountDelta: null,
      effectivePriceSolPerToken: null,
      slot: null,
      blockTime: null,
      parseStatus: 'WALLET_ONLY',
    };
  }
}

export class JupiterRiskClient {
  private static readonly MIN_REQUEST_INTERVAL_MS = 1_050;
  private static readonly MAX_MINTS_PER_BATCH = 50;
  private lastRequestAtMs = 0;

  constructor(private readonly apiKeyProvider: () => string | null) {}

  private async paceRequest(): Promise<void> {
    const waitMs = Math.max(0, JupiterRiskClient.MIN_REQUEST_INTERVAL_MS - (Date.now() - this.lastRequestAtMs));
    if (waitMs > 0) await delay(waitMs);
    this.lastRequestAtMs = Date.now();
  }

  async fetchMarkets(mints: string[]): Promise<Map<string, JupiterRiskSnapshot>> {
    const key = this.apiKeyProvider()?.trim();
    const out = new Map<string, JupiterRiskSnapshot>();
    if (!key) return out;

    const seen = new Set<string>();
    const uniqueMints: string[] = [];
    for (const raw of mints) {
      const clean = raw.trim();
      if (!clean) continue;
      const lower = clean.toLowerCase();
      if (!seen.has(lower)) {
        seen.add(lower);
        uniqueMints.push(clean);
      }
    }
    if (uniqueMints.length === 0) return out;

    const batch = uniqueMints.slice(0, JupiterRiskClient.MAX_MINTS_PER_BATCH);
    await this.paceRequest();
    const requested = new Map<string, string>(batch.map((m) => [m.toLowerCase(), m]));

    try {
      const response = await fetch('/api/jupiter/markets', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ apiKey: key, mints: batch }),
        signal: AbortSignal.timeout(7000),
      });
      if (!response.ok) return out;
      const tokens = await response.json();
      if (!Array.isArray(tokens)) return out;
      const fetchedAt = Date.now();
      for (const data of tokens) {
        if (!data || typeof data !== 'object') continue;
        const mint = String(data.id ?? '').trim();
        const canonicalMint = requested.get(mint.toLowerCase());
        if (!canonicalMint) continue;
        const price = Number(data.usdPrice);
        const marketCap = Number(data.mcap);
        const liquidity = Number(data.liquidity);
        if (!Number.isFinite(price) || price <= 0 || !Number.isFinite(marketCap) || marketCap <= 0) {
          continue;
        }
        const stats5m = data.stats5m ?? {};
        out.set(canonicalMint.toLowerCase(), {
          mint: canonicalMint,
          priceUsd: price,
          marketCapUsd: marketCap,
          liquidityUsd: Number.isFinite(liquidity) && liquidity > 0 ? liquidity : 0,
          volume5mUsd: Math.max(0, Number(stats5m.volume ?? 0) || 0),
          buys5m: Math.max(0, Math.trunc(Number(stats5m.numBuys ?? stats5m.buys ?? 0) || 0)),
          sells5m: Math.max(0, Math.trunc(Number(stats5m.numSells ?? stats5m.sells ?? 0) || 0)),
          fetchedAtMillis: fetchedAt,
        });
      }
    } catch {
      // Return partial/empty map on transient network failure
    }
    return out;
  }
}

export class PumpPortalWebSocketClient {
  private static readonly MAX_CACHE_ENTRIES = 5_000;
  private socket: WebSocket | null = null;
  private running = false;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private seenMigrations: string[] = [];
  private seenSet = new Set<string>();
  private pairListeners = new Set<(pair: PumpPortalNewPair) => void>();
  private statusListeners = new Set<(status: PumpPortalConnectionStatus) => void>();

  private status: PumpPortalConnectionStatus = {
    state: 'STOPPED',
    receivedMessages: 0,
    migrationEvents: 0,
    ignoredMessages: 0,
    lastEventType: '—',
    lastError: null,
    updatedAtMillis: Date.now(),
  };

  getConnectionStatus(): PumpPortalConnectionStatus {
    return this.status;
  }

  onNewPair(cb: (pair: PumpPortalNewPair) => void): () => void {
    this.pairListeners.add(cb);
    return () => this.pairListeners.delete(cb);
  }

  onStatusChange(cb: (status: PumpPortalConnectionStatus) => void): () => void {
    this.statusListeners.add(cb);
    cb(this.status);
    return () => this.statusListeners.delete(cb);
  }

  private updateStatus(patch: Partial<PumpPortalConnectionStatus>): void {
    this.status = {
      ...this.status,
      ...patch,
      updatedAtMillis: Date.now(),
    };
    this.statusListeners.forEach((cb) => cb(this.status));
  }

  start(): void {
    if (this.running) return;
    this.running = true;
    this.updateStatus({ state: 'CONNECTING', lastError: null });
    this.connect();
  }

  stop(): void {
    this.running = false;
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.socket) {
      try {
        if (this.socket.readyState === WebSocket.OPEN) {
          this.socket.send(JSON.stringify({ action: 'stop' }));
        }
        this.socket.close(1000, 'Scout stopped');
      } catch {
        // Ignore close errors
      }
      this.socket = null;
    }
    this.updateStatus({ state: 'STOPPED' });
  }

  private connect(): void {
    if (!this.running || this.socket) return;
    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const ws = new WebSocket(`${protocol}//${window.location.host}/ws/pumpportal`);
    this.socket = ws;

    ws.onopen = () => {
      if (!this.running) {
        ws.close(1000, 'Stopped');
        return;
      }
      ws.send(JSON.stringify({ action: 'start' }));
    };

    ws.onmessage = (event) => {
      try {
        const envelope = JSON.parse(String(event.data));
        if (envelope?.relayType === 'status') {
          this.updateStatus({
            state: String(envelope.state ?? 'CONNECTED'),
            lastError: envelope.lastError ? String(envelope.lastError) : null,
          });
        } else if (envelope?.relayType === 'message' && typeof envelope.raw === 'string') {
          this.handleMessage(envelope.raw);
        }
      } catch {
        // Ignore malformed relay frames
      }
    };

    ws.onerror = () => {
      this.updateStatus({ state: 'CONNECTION ERROR', lastError: 'WebSocket relay error' });
    };

    ws.onclose = () => {
      if (this.socket === ws) this.socket = null;
      if (!this.running) return;
      this.updateStatus({ state: 'DISCONNECTED', lastError: 'Relay socket closed; reconnecting' });
      if (!this.reconnectTimer) {
        this.reconnectTimer = setTimeout(() => {
          this.reconnectTimer = null;
          this.connect();
        }, 5000);
      }
    };
  }

  private handleMessage(raw: string): void {
    try {
      const root = JSON.parse(raw);
      const payload = root?.data ?? root?.transaction ?? root;
      const firstString = (key: string): string => {
        const direct = typeof root?.[key] === 'string' ? root[key].trim() : '';
        if (direct && direct !== 'null') return direct;
        const nested = typeof payload?.[key] === 'string' ? payload[key].trim() : '';
        return nested && nested !== 'null' ? nested : '';
      };

      const rawType = ['txType', 'type', 'event', 'method'].map(firstString).find(Boolean) ?? '';
      this.updateStatus({
        receivedMessages: this.status.receivedMessages + 1,
        lastEventType: rawType || '(no event type)',
      });

      const eventType = (['txType', 'type', 'event'].map(firstString).find(Boolean) ?? '').toLowerCase();
      const isMigration = eventType === 'complete' || eventType === 'migration' || eventType === 'migrate' || eventType === 'migrated';

      if (!isMigration) {
        const nextState =
          rawType === ''
            ? 'CONNECTED • UNKNOWN MESSAGE SHAPE'
            : `CONNECTED • UNHANDLED EVENT: ${rawType}`;
        this.updateStatus({
          ignoredMessages: this.status.ignoredMessages + 1,
          state:
            this.status.state.startsWith('CONNECTED • UNHANDLED') ||
            this.status.state === 'CONNECTED • UNKNOWN MESSAGE SHAPE'
              ? this.status.state
              : nextState,
        });
        return;
      }

      const mint = firstString('mint') || firstString('tokenMint');
      if (!mint) {
        this.updateStatus({
          ignoredMessages: this.status.ignoredMessages + 1,
          state: 'MIGRATION EVENT WITHOUT MINT',
          lastError: 'Migration payload did not contain mint/tokenMint',
        });
        return;
      }

      const signature = firstString('signature') || firstString('txSignature');
      const dedupeKey = signature || mint;
      if (this.seenSet.has(dedupeKey)) {
        this.updateStatus({
          ignoredMessages: this.status.ignoredMessages + 1,
          state: 'DUPLICATE MIGRATION IGNORED',
        });
        return;
      }
      this.seenSet.add(dedupeKey);
      this.seenMigrations.push(dedupeKey);
      if (this.seenMigrations.length > PumpPortalWebSocketClient.MAX_CACHE_ENTRIES) {
        const oldest = this.seenMigrations.shift();
        if (oldest) this.seenSet.delete(oldest);
      }

      const pair: PumpPortalNewPair = {
        mint,
        pool: firstString('pool') || 'PumpSwap',
        signature,
        cachedName: firstString('name') || null,
        cachedSymbol: firstString('symbol') || null,
      };
      this.pairListeners.forEach((cb) => cb(pair));
      this.updateStatus({
        migrationEvents: this.status.migrationEvents + 1,
        state: 'MIGRATION RECEIVED',
        lastError: null,
      });
    } catch (err: any) {
      this.updateStatus({
        ignoredMessages: this.status.ignoredMessages + 1,
        state: 'MESSAGE PARSE ERROR',
        lastError: err?.message ?? 'Parse error',
      });
    }
  }
}

export class SolanaWithdrawalClient {
  async verifyKey(privateKey: string, expectedPublicAddress: string): Promise<{ valid: boolean; error?: string }> {
    try {
      const response = await fetch('/api/solana/withdraw/verify', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ privateKey, expectedPublicAddress }),
      });
      const data = await response.json();
      return { valid: Boolean(data?.valid), error: data?.error ?? undefined };
    } catch (err: any) {
      return { valid: false, error: err?.message ?? 'Verification request failed' };
    }
  }

  async quote(publicAddress: string): Promise<WithdrawalQuote | null> {
    try {
      const response = await fetch('/api/solana/withdraw/quote', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ publicAddress }),
      });
      if (!response.ok) return null;
      const data = await response.json();
      if (typeof data?.balanceSol !== 'number') return null;
      return {
        balanceSol: data.balanceSol,
        networkFeeSol: data.networkFeeSol,
        maxSendableSol: data.maxSendableSol,
      };
    } catch {
      return null;
    }
  }

  async withdraw(params: {
    privateKey: string;
    expectedPublicAddress: string;
    destination: string;
    amountSol: string;
  }): Promise<WithdrawalResult> {
    try {
      const response = await fetch('/api/solana/withdraw/send', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(params),
      });
      const data = await response.json();
      return {
        signature: data?.signature ?? null,
        confirmed: Boolean(data?.confirmed),
        error: data?.error ?? null,
      };
    } catch (err: any) {
      return {
        signature: null,
        confirmed: false,
        error: err?.message ?? 'Withdrawal request failed',
      };
    }
  }
}
