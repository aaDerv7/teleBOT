import bs58 from 'bs58';
import { AnalystSecurityData } from '../types/agent';

export interface QuickNodeMarketData {
  mint: string;
  symbol: string;
  tokenName: string | null;
  imageUrl: string | null;
  pool: string;
  poolAddress: string;
  baseMint: string;
  quoteMint: string;
  lpMint: string;
  poolLpSupplyRaw: bigint;
  creator: string;
  baseReserve: number;
  quoteReserve: number;
  priceUsd: number;
  marketCapUsd: number;
  liquidityUsd: number;
  totalSupply: number;
  decimals: number;
  baseVault: string;
  quoteVault: string;
  tokenProgramId: string;
  solPriceUsd: number | null;
  rawSupply: bigint;
  mintDisabled: boolean;
  freezeDisabled: boolean;
  transferFeeBps: number | null;
  transferFeeAuthorityActive: boolean;
  permanentDelegateActive: boolean;
  transferHookActive: boolean;
}

export interface PoolState {
  address: string;
  poolCreator: string;
  creator: string;
  index: number;
  baseMint: string;
  quoteMint: string;
  lpMint: string;
  lpSupplyRaw: bigint;
  baseVault: string;
  quoteVault: string;
  virtualQuoteReservesRaw: bigint;
}

export class QuickNodeRpcClient {
  public lastError: string | null = null;

  constructor(
    private readonly endpointProvider: () => string | null,
    private readonly tokenProvider: () => string | null
  ) {}

  hasCredentials(): boolean {
    const endpoint = this.endpointProvider()?.trim() ?? '';
    if (!endpoint.toLowerCase().startsWith('https://')) return false;
    const token = this.tokenProvider()?.trim() ?? '';
    if (token) return true;
    try {
      const u = new URL(endpoint);
      return u.pathname.replace(/\/+/g, '').length > 0;
    } catch {
      return false;
    }
  }

  private async rpcCall(method: string, params: unknown[]): Promise<any | null> {
    const endpoint = this.endpointProvider()?.trim().replace(/\/+$/, '') ?? '';
    if (!endpoint.toLowerCase().startsWith('https://')) {
      this.lastError = 'QUICKNODE_ENDPOINT_NOT_CONFIGURED';
      return null;
    }
    const token = this.tokenProvider()?.trim() ?? '';
    let hasPathToken = false;
    try {
      hasPathToken = new URL(endpoint).pathname.replace(/\/+/g, '').length > 0;
    } catch {
      this.lastError = 'QUICKNODE_ENDPOINT_INVALID';
      return null;
    }
    if (!token && !hasPathToken) {
      this.lastError = 'QUICKNODE_TOKEN_MISSING';
      return null;
    }

    try {
      const response = await fetch('/api/quicknode', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ endpoint, token, method, params }),
        signal: AbortSignal.timeout(15000),
      });
      if (!response.ok) {
        let msg = `RPC_HTTP_${response.status}`;
        try {
          const errJson = await response.json();
          if (errJson?.error) msg += `: ${String(errJson.error).slice(0, 100)}`;
        } catch {
          // ignore non-json
        }
        this.lastError = msg;
        return null;
      }
      const root = await response.json();
      if (root?.error) {
        this.lastError = `RPC_ERROR: ${String(root.error?.message ?? JSON.stringify(root.error)).slice(0, 100)}`;
        return null;
      }
      this.lastError = null;
      return root?.result ?? null;
    } catch (err: any) {
      this.lastError = `RPC_NETWORK: ${err?.message ?? 'request failed'}`;
      return null;
    }
  }

  async testConnection(): Promise<{ ok: boolean; slot?: number; error?: string }> {
    const slot = await this.rpcCall('getSlot', [{ commitment: 'processed' }]);
    if (typeof slot === 'number' && Number.isFinite(slot)) {
      return { ok: true, slot };
    }
    return { ok: false, error: this.lastError ?? 'QuickNode RPC unreachable' };
  }

  async call(method: string, params: unknown[] = []): Promise<any | null> {
    const res = await this.rpcCall(method, params);
    return res != null && !Array.isArray(res) ? res : null;
  }

  async callArray(method: string, params: unknown[] = []): Promise<any[] | null> {
    const res = await this.rpcCall(method, params);
    return Array.isArray(res) ? res : null;
  }

  async getMultipleAccounts(
    addresses: string[],
    commitment = 'processed',
    minContextSlot?: number
  ): Promise<any | null> {
    if (addresses.length === 0 || addresses.length > 100) return null;
    const config: Record<string, unknown> = { encoding: 'base64', commitment };
    if (minContextSlot != null && minContextSlot > 0) {
      config.minContextSlot = minContextSlot;
    }
    return this.call('getMultipleAccounts', [addresses, config]);
  }

  async getSignatureStatus(signature: string): Promise<any | null> {
    const result = await this.call('getSignatureStatuses', [
      [signature],
      { searchTransactionHistory: true },
    ]);
    return result?.value?.[0] ?? null;
  }

  async getAccountInfo(address: string): Promise<any | null> {
    const result = await this.call('getAccountInfo', [
      address,
      { encoding: 'jsonParsed', commitment: 'confirmed' },
    ]);
    return result?.value ?? null;
  }

  async getAccountInfoBase64(address: string): Promise<any | null> {
    const result = await this.call('getAccountInfo', [
      address,
      { encoding: 'base64', commitment: 'processed' },
    ]);
    return result?.value ?? null;
  }

  async getTokenProgramAccounts(programId: string, mint: string): Promise<any[] | null> {
    return this.callArray('getProgramAccounts', [
      programId,
      {
        encoding: 'base64',
        commitment: 'confirmed',
        filters: [{ memcmp: { offset: 0, bytes: mint } }],
      },
    ]);
  }

  async getTokenSupply(mint: string): Promise<any | null> {
    const result = await this.call('getTokenSupply', [mint, { commitment: 'confirmed' }]);
    return result?.value ?? null;
  }

  async getTokenLargestAccounts(mint: string): Promise<any[] | null> {
    const result = await this.call('getTokenLargestAccounts', [mint, { commitment: 'confirmed' }]);
    return Array.isArray(result?.value) ? result.value : null;
  }

  async getTokenAccountsBalanceByOwner(owner: string, mint: string): Promise<bigint | null> {
    const result = await this.call('getTokenAccountsByOwner', [
      owner,
      { mint },
      { encoding: 'jsonParsed', commitment: 'confirmed' },
    ]);
    const list = result?.value;
    if (!Array.isArray(list)) return null;
    let total = 0n;
    for (const item of list) {
      const amountStr = item?.account?.data?.parsed?.info?.tokenAmount?.amount;
      if (typeof amountStr === 'string' && /^\d+$/.test(amountStr)) {
        total += BigInt(amountStr);
      }
    }
    return total;
  }

  async getPumpSwapPoolAccountsByBaseMint(mint: string): Promise<string[] | null> {
    const res = await this.callArray('getProgramAccounts', [
      QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID,
      {
        encoding: 'base64',
        commitment: 'processed',
        dataSlice: { offset: 0, length: 0 },
        filters: [{ memcmp: { offset: 43, bytes: mint } }],
      },
    ]);
    if (!res) return null;
    return res.map((item) => String(item?.pubkey ?? '')).filter(Boolean);
  }

  async getTransaction(signature: string): Promise<any | null> {
    return this.call('getTransaction', [
      signature,
      {
        encoding: 'json',
        commitment: 'confirmed',
        maxSupportedTransactionVersion: 0,
      },
    ]);
  }
}

const ED25519_P = (1n << 255n) - 19n;
const ED25519_D = ((-121665n % ED25519_P) + ED25519_P) % ED25519_P;

function modPow(base: bigint, exp: bigint, mod: bigint): bigint {
  let result = 1n;
  let b = ((base % mod) + mod) % mod;
  let e = exp;
  while (e > 0n) {
    if ((e & 1n) === 1n) result = (result * b) % mod;
    b = (b * b) % mod;
    e >>= 1n;
  }
  return result;
}

function modInverse(a: bigint, mod: bigint): bigint {
  return modPow(a, mod - 2n, mod);
}

const ED25519_D_FULL = (ED25519_D * modInverse(121666n, ED25519_P)) % ED25519_P;

function isEd25519Point(compressed: Uint8Array): boolean {
  if (compressed.length !== 32) return false;
  const encodedY = new Uint8Array(compressed);
  encodedY[31] = encodedY[31] & 0x7f;
  let y = 0n;
  for (let i = 31; i >= 0; i--) {
    y = (y << 8n) | BigInt(encodedY[i]);
  }
  if (y >= ED25519_P) return false;
  const y2 = (y * y) % ED25519_P;
  const numerator = (((y2 - 1n) % ED25519_P) + ED25519_P) % ED25519_P;
  const denominator = (ED25519_D_FULL * y2 + 1n) % ED25519_P;
  if (denominator === 0n) return false;
  const x2 = (numerator * modInverse(denominator, ED25519_P)) % ED25519_P;
  return x2 === 0n || modPow(x2, (ED25519_P - 1n) >> 1n, ED25519_P) === 1n;
}

function decodeBase58Safe(value: string): Uint8Array | null {
  try {
    return bs58.decode(value);
  } catch {
    return null;
  }
}

function encodeBase58(bytes: Uint8Array): string {
  return bs58.encode(bytes);
}

function decodeBase64(encoded: string): Uint8Array | null {
  try {
    const bin = atob(encoded);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  } catch {
    return null;
  }
}

function accountBytes(account: any): Uint8Array | null {
  const data = account?.data;
  const encoded = Array.isArray(data) ? data[0] : typeof data === 'string' ? data : null;
  if (typeof encoded !== 'string' || !encoded) return null;
  return decodeBase64(encoded);
}

function unsignedLittleEndian(bytes: Uint8Array): bigint {
  let result = 0n;
  for (let i = bytes.length - 1; i >= 0; i--) {
    result = (result << 8n) | BigInt(bytes[i]);
  }
  return result;
}

function signedLittleEndian(bytes: Uint8Array): bigint {
  const unsigned = unsignedLittleEndian(bytes);
  const bitWidth = BigInt(bytes.length * 8);
  const signBit = 1n << (bitWidth - 1n);
  if ((unsigned & signBit) !== 0n) {
    return unsigned - (1n << bitWidth);
  }
  return unsigned;
}

function bytesEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

async function sha256(bytes: Uint8Array): Promise<Uint8Array> {
  const copy = new Uint8Array(bytes);
  const buf = await crypto.subtle.digest('SHA-256', copy.buffer);
  return new Uint8Array(buf);
}

async function derivePda(seeds: Uint8Array[], programId: string): Promise<string | null> {
  const program = decodeBase58Safe(programId);
  if (!program) return null;
  const pdaMarker = new TextEncoder().encode('ProgramDerivedAddress');
  let seedLen = 0;
  for (const s of seeds) seedLen += s.length;

  const input = new Uint8Array(seedLen + 1 + program.length + pdaMarker.length);
  let pos = 0;
  for (const s of seeds) {
    input.set(s, pos);
    pos += s.length;
  }
  const bumpIdx = pos;
  pos += 1;
  input.set(program, pos);
  pos += program.length;
  input.set(pdaMarker, pos);

  for (let bump = 255; bump >= 0; bump--) {
    input[bumpIdx] = bump;
    const digest = await sha256(input);
    if (!isEd25519Point(digest)) {
      return encodeBase58(digest);
    }
  }
  return null;
}

function scaledBigIntToNumber(raw: bigint, decimals: number): number {
  const divisor = 10n ** BigInt(decimals);
  const whole = raw / divisor;
  const rem = raw % divisor;
  return Number(whole) + Number(rem) / Number(divisor);
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function hasNonZeroByte(bytes: Uint8Array, start: number, end: number): boolean {
  for (let i = start; i < end && i < bytes.length; i++) {
    if (bytes[i] !== 0) return true;
  }
  return false;
}

function readBorshString(bytes: Uint8Array, offset: number): { value: string; nextOffset: number } | null {
  if (offset + 4 > bytes.length) return null;
  const len = Number(unsignedLittleEndian(bytes.slice(offset, offset + 4)));
  const start = offset + 4;
  if (len < 0 || len > 512 || start + len > bytes.length) return null;
  const value = new TextDecoder().decode(bytes.slice(start, start + len)).replace(/\0/g, '').trim();
  return { value, nextOffset: start + len };
}

function parseToken2022MintExtensions(
  mintBytes: Uint8Array,
  isToken2022: boolean
): {
  transferFeeBps: number | null;
  transferFeeAuthorityActive: boolean;
  permanentDelegateActive: boolean;
  transferHookActive: boolean;
  onChainName: string | null;
  onChainSymbol: string | null;
} {
  const empty = {
    transferFeeBps: null,
    transferFeeAuthorityActive: false,
    permanentDelegateActive: false,
    transferHookActive: false,
    onChainName: null,
    onChainSymbol: null,
  };
  if (!isToken2022 || mintBytes.length <= 166 || mintBytes[165] !== 1) return empty;

  let transferFeeBps: number | null = null;
  let transferFeeAuthorityActive = false;
  let permanentDelegateActive = false;
  let transferHookActive = false;
  let onChainName: string | null = null;
  let onChainSymbol: string | null = null;

  let offset = 166;
  while (offset + 4 <= mintBytes.length) {
    const extType = Number(unsignedLittleEndian(mintBytes.slice(offset, offset + 2)));
    const extLen = Number(unsignedLittleEndian(mintBytes.slice(offset + 2, offset + 4)));
    const valStart = offset + 4;
    if (extType === 0 || extLen < 0 || valStart + extLen > mintBytes.length) break;

    if (extType === 1 && extLen >= 108) {
      // TransferFeeConfig: authority(32), withdrawAuthority(32), withheld(8), olderFee(18), newerFee(18)
      if (hasNonZeroByte(mintBytes, valStart, valStart + 32)) {
        transferFeeAuthorityActive = true;
      }
      const olderBps = Number(unsignedLittleEndian(mintBytes.slice(valStart + 88, valStart + 90)));
      const newerBps = Number(unsignedLittleEndian(mintBytes.slice(valStart + 106, valStart + 108)));
      transferFeeBps = Math.max(olderBps, newerBps);
    } else if (extType === 12 && extLen >= 32) {
      // PermanentDelegate: OptionalNonZeroPubkey(32)
      if (hasNonZeroByte(mintBytes, valStart, valStart + 32)) {
        permanentDelegateActive = true;
      }
    } else if (extType === 15 && extLen >= 64) {
      // TransferHook: authority(32), programId(32)
      if (hasNonZeroByte(mintBytes, valStart + 32, valStart + 64)) {
        transferHookActive = true;
      }
    } else if (extType === 19 && extLen >= 76) {
      // TokenMetadata: updateAuthority(32), mint(32), name(borsh), symbol(borsh)
      const slice = mintBytes.slice(valStart, valStart + extLen);
      const nameRes = readBorshString(slice, 64);
      if (nameRes) {
        if (nameRes.value) onChainName = nameRes.value;
        const symRes = readBorshString(slice, nameRes.nextOffset);
        if (symRes && symRes.value) onChainSymbol = symRes.value;
      }
    }
    offset = valStart + extLen;
  }

  return {
    transferFeeBps,
    transferFeeAuthorityActive,
    permanentDelegateActive,
    transferHookActive,
    onChainName,
    onChainSymbol,
  };
}

export class QuickNodeMarketEngine {
  static readonly PUMP_FUN_PROGRAM_ID = '6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P';
  static readonly PUMPSWAP_PROGRAM_ID = 'pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA';
  static readonly TOKEN_PROGRAM_ID = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';
  static readonly TOKEN_2022_PROGRAM_ID = 'TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb';
  static readonly WSOL_MINT = 'So11111111111111111111111111111111111111112';
  static readonly USDC_MINT = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
  static readonly USDT_MINT = 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB';
  static readonly PYTH_PUSH_ORACLE_PROGRAM_ID = 'pythWSnswVUd12oZpeFP8e9CVaEqJg25g1Vtc2biRsT';
  static readonly PYTH_RECEIVER_PROGRAM_ID = 'rec5EKMGg6MxZYaMdyBfgwp4d5rB9T1VQH5pJv5LtFJ';

  private static readonly SOL_USD_FEED = 'ef0d8b6fda2ceba41da15d4095d1da392a0d2f8ed0c6c7bc0f4cfac8c280b56d';
  private static readonly USDC_USD_FEED = 'eaa020c61cc479712813461ce153894a96a6c00b21ed0cfc2798d1f9a9e9c94a';
  private static readonly USDT_USD_FEED = '2b89b9dc8fdf9f34709a5b106b472f0f39bb6ca9ce04b0fd7f2e971688e2e53b';
  private static readonly POOL_ACCOUNT_SIZE = 243;
  private static readonly CREATE_POOL_DISCRIMINATOR = new Uint8Array([233, 146, 209, 142, 207, 104, 64, 188]);
  private static readonly PYTH_DISCRIMINATOR = new Uint8Array([34, 241, 35, 99, 157, 126, 244, 205]);

  private poolAccountDiscriminator: Uint8Array | null = null;
  private readonly pythPriceCache = new Map<string, { price: number; publishTime: number; cachedAtMs: number }>();

  constructor(private readonly rpc: QuickNodeRpcClient) {}

  private async getPoolDiscriminator(): Promise<Uint8Array> {
    if (!this.poolAccountDiscriminator) {
      const hash = await sha256(new TextEncoder().encode('account:Pool'));
      this.poolAccountDiscriminator = hash.slice(0, 8);
    }
    return this.poolAccountDiscriminator;
  }

  private async deriveCanonicalPumpSwapPools(mint: string): Promise<string[]> {
    const mintBytes = decodeBase58Safe(mint);
    const wsolBytes = decodeBase58Safe(QuickNodeMarketEngine.WSOL_MINT);
    if (!mintBytes || !wsolBytes) return [];
    const poolAuthority = await derivePda(
      [new TextEncoder().encode('pool-authority'), mintBytes],
      QuickNodeMarketEngine.PUMP_FUN_PROGRAM_ID
    );
    if (!poolAuthority) return [];
    const poolAuthorityBytes = decodeBase58Safe(poolAuthority);
    if (!poolAuthorityBytes) return [];

    const out: string[] = [];
    const pdaBase = await derivePda(
      [new TextEncoder().encode('pool'), new Uint8Array([0, 0]), poolAuthorityBytes, mintBytes, wsolBytes],
      QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID
    );
    if (pdaBase) out.push(pdaBase);
    const pdaQuote = await derivePda(
      [new TextEncoder().encode('pool'), new Uint8Array([0, 0]), poolAuthorityBytes, wsolBytes, mintBytes],
      QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID
    );
    if (pdaQuote && pdaQuote !== pdaBase) out.push(pdaQuote);
    return out;
  }

  async resolve(
    mint: string,
    migrationSignature: string | null,
    poolAddressHint: string | null = null,
    onDiagnostic: (reason: string) => void = () => {}
  ): Promise<QuickNodeMarketData | null> {
    if (!this.rpc.hasCredentials()) {
      onDiagnostic('QUICKNODE_CREDENTIALS_MISSING');
      return null;
    }

    let failureStage = 'RESOLVE_START';
    let state: PoolState | null = null;
    let mintAccount: any | null = null;
    let snapshotSlot = 0;

    const isSupportedQuoteMint = (q: string) =>
      q === QuickNodeMarketEngine.WSOL_MINT ||
      q === QuickNodeMarketEngine.USDC_MINT ||
      q === QuickNodeMarketEngine.USDT_MINT;

    const isAuthOrConfigError = (err: string | null) =>
      Boolean(
        err &&
          (err.startsWith('QUICKNODE_') ||
            err.startsWith('RPC_HTTP_401') ||
            err.startsWith('RPC_HTTP_403'))
      );

    const tryCandidates = async (candidates: string[]): Promise<boolean> => {
      const seen = Array.from(new Set(candidates)).slice(0, 99);
      if (seen.length === 0) return false;
      failureStage = 'POOL_ACCOUNT_READ';
      const batch = await this.rpc.getMultipleAccounts([mint, ...seen], 'processed');
      const values = batch?.value;
      if (!Array.isArray(values) || values.length !== seen.length + 1) return false;
      const mintState = values[0];
      if (!mintState) {
        failureStage = 'MINT_ACCOUNT_NULL';
        return false;
      }

      let unsupportedFallback: PoolState | null = null;
      for (let i = 0; i < seen.length; i++) {
        const key = seen[i];
        const poolAccount = values[i + 1];
        if (!poolAccount) continue;
        failureStage = 'POOL_ACCOUNT_VALIDATION';
        const candidate = await this.decodePool(key, poolAccount);
        if (!candidate) continue;
        if (candidate.baseMint !== mint && candidate.quoteMint !== mint) {
          failureStage = 'MINT_NOT_IN_POOL';
          continue;
        }
        const candQuoteMint = candidate.baseMint === mint ? candidate.quoteMint : candidate.baseMint;
        if (!isSupportedQuoteMint(candQuoteMint)) {
          unsupportedFallback = candidate;
          failureStage = `QUOTE_MINT_UNSUPPORTED:${candQuoteMint.slice(0, 8)}`;
          continue;
        }
        state = candidate;
        mintAccount = mintState;
        snapshotSlot = Number(batch?.context?.slot ?? 0);
        onDiagnostic(`POOL_MINT_SNAPSHOT_READY:${Date.now()}`);
        return true;
      }
      if (unsupportedFallback) {
        return false;
      }
      return false;
    };

    const loadVerifiedPoolCandidates = async (): Promise<string[] | null> => {
      if (!migrationSignature || !migrationSignature.trim()) {
        onDiagnostic('MIGRATION_SIGNATURE_MISSING');
        return null;
      }
      let signatureStatus = await this.rpc.getSignatureStatus(migrationSignature);
      for (let i = 0; i < 2; i++) {
        if (signatureStatus == null) {
          await delay(200);
          signatureStatus = await this.rpc.getSignatureStatus(migrationSignature);
        }
      }
      if (signatureStatus?.err != null) {
        onDiagnostic('MIGRATION_TRANSACTION_FAILED');
        return null;
      }
      if (signatureStatus?.confirmationStatus === 'processed') {
        await delay(200);
        signatureStatus = (await this.rpc.getSignatureStatus(migrationSignature)) ?? signatureStatus;
        if (signatureStatus?.err != null) {
          onDiagnostic('MIGRATION_TRANSACTION_FAILED');
          return null;
        }
      }
      const tx = await this.rpc.getTransaction(migrationSignature);
      if (!tx) {
        onDiagnostic('TRANSACTION_NOT_INDEXED');
        return null;
      }
      const txResult = tx.result ?? tx;
      const txMeta = txResult.meta;
      if (!txMeta) {
        onDiagnostic('TRANSACTION_META_MISSING');
        return null;
      }
      if (txMeta.err != null) {
        onDiagnostic('MIGRATION_TRANSACTION_FAILED');
        return null;
      }
      const keys = this.transactionKeys(tx);
      if (keys.length === 0 || !keys.includes(QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID)) {
        onDiagnostic('PUMPSWAP_PROGRAM_NOT_IN_TRANSACTION');
        return null;
      }
      const candidates = this.pumpSwapPoolCandidates(tx, keys);
      if (candidates.length === 0) {
        onDiagnostic('CREATE_POOL_INSTRUCTION_NOT_FOUND');
        return null;
      }
      return candidates;
    };

    const hintBytes = poolAddressHint ? decodeBase58Safe(poolAddressHint) : null;
    const usablePoolHint = poolAddressHint && hintBytes?.length === 32 ? poolAddressHint : null;
    let found = false;

    // 1. Fast path: deterministic Pump.fun -> PumpSwap canonical PDA + poolAddressHint (works at processed slot without waiting for getTransaction indexing)
    const canonicalPdas = await this.deriveCanonicalPumpSwapPools(mint);
    const fastCandidates = usablePoolHint ? [usablePoolHint, ...canonicalPdas] : canonicalPdas;
    if (fastCandidates.length > 0) {
      failureStage = 'CANONICAL_PDA_LOOKUP';
      found = await tryCandidates(fastCandidates);
      if (found) {
        onDiagnostic(`CANONICAL_PDA_VERIFIED:${Date.now()}`);
      } else if (isAuthOrConfigError(this.rpc.lastError)) {
        onDiagnostic(this.rpc.lastError!);
        return null;
      }
    }

    // 2. Fallback: parse migration transaction if canonical PDA lookup did not find an initialized pool yet
    if (!found) {
      const transactionCandidates = await loadVerifiedPoolCandidates();
      if (isAuthOrConfigError(this.rpc.lastError)) {
        onDiagnostic(this.rpc.lastError!);
        return null;
      }
      if (transactionCandidates && transactionCandidates.length > 0) {
        found = await tryCandidates(transactionCandidates);
        if (found) onDiagnostic(`TRANSACTION_VERIFIED:${Date.now()}`);
      }
    }

    // 3. Fallback: scan PumpSwap pool accounts by baseMint memcmp (handles non-canonical creators)
    if (!found) {
      const programCandidates = await this.rpc.getPumpSwapPoolAccountsByBaseMint(mint);
      if (isAuthOrConfigError(this.rpc.lastError)) {
        onDiagnostic(this.rpc.lastError!);
        return null;
      }
      if (programCandidates && programCandidates.length > 0) {
        found = await tryCandidates(programCandidates);
        if (found) onDiagnostic(`PROGRAM_ACCOUNT_VERIFIED:${Date.now()}`);
      }
    }

    if (!found) {
      onDiagnostic(this.rpc.lastError ? `${failureStage} (${this.rpc.lastError})` : failureStage);
      return null;
    }

    const poolState = state as PoolState | null;
    if (!poolState) {
      onDiagnostic('POOL_STATE_UNAVAILABLE');
      return null;
    }
    if (!mintAccount) {
      onDiagnostic('MINT_ACCOUNT_NULL');
      return null;
    }
    const mintOwner = String(mintAccount.owner ?? '');
    if (
      mintOwner !== QuickNodeMarketEngine.TOKEN_PROGRAM_ID &&
      mintOwner !== QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID
    ) {
      onDiagnostic('MINT_TOKEN_PROGRAM_UNSUPPORTED');
      return null;
    }
    const mintBytes = accountBytes(mintAccount);
    if (!mintBytes || mintBytes.length < 82) {
      onDiagnostic('MINT_LAYOUT_INVALID');
      return null;
    }
    const rawSupply = unsignedLittleEndian(mintBytes.slice(36, 44));
    const decimals = mintBytes[44] & 0xff;
    if (decimals < 0 || decimals > 18 || rawSupply <= 0n) {
      onDiagnostic('MINT_SUPPLY_OR_DECIMALS_INVALID');
      return null;
    }
    const mintAuthorityTag = Number(unsignedLittleEndian(mintBytes.slice(0, 4)));
    const freezeAuthorityTag = Number(unsignedLittleEndian(mintBytes.slice(46, 50)));
    if ((mintAuthorityTag !== 0 && mintAuthorityTag !== 1) || (freezeAuthorityTag !== 0 && freezeAuthorityTag !== 1)) {
      onDiagnostic('MINT_AUTHORITY_LAYOUT_INVALID');
      return null;
    }

    const tokenIsBase = poolState.baseMint === mint;
    const quoteMint = tokenIsBase ? poolState.quoteMint : poolState.baseMint;
    const tokenVaultAddress = tokenIsBase ? poolState.baseVault : poolState.quoteVault;
    const quoteVaultAddress = tokenIsBase ? poolState.quoteVault : poolState.baseVault;

    let quoteDecimals = 0;
    let quoteFeed = '';
    if (quoteMint === QuickNodeMarketEngine.WSOL_MINT) {
      quoteDecimals = 9;
      quoteFeed = QuickNodeMarketEngine.SOL_USD_FEED;
    } else if (quoteMint === QuickNodeMarketEngine.USDC_MINT) {
      quoteDecimals = 6;
      quoteFeed = QuickNodeMarketEngine.USDC_USD_FEED;
    } else if (quoteMint === QuickNodeMarketEngine.USDT_MINT) {
      quoteDecimals = 6;
      quoteFeed = QuickNodeMarketEngine.USDT_USD_FEED;
    } else {
      onDiagnostic('QUOTE_MINT_UNSUPPORTED');
      return null;
    }

    failureStage = 'VAULT_ACCOUNT_READ';
    const vaultBatch = await this.rpc.getMultipleAccounts(
      [tokenVaultAddress, quoteVaultAddress],
      'processed',
      snapshotSlot > 0 ? snapshotSlot : undefined
    );
    if (!vaultBatch) {
      onDiagnostic('VAULT_BATCH_UNAVAILABLE');
      return null;
    }
    const vaultValues = vaultBatch.value;
    if (!Array.isArray(vaultValues) || vaultValues.length !== 2) {
      onDiagnostic('VAULT_ACCOUNT_COUNT_MISMATCH');
      return null;
    }
    const rawTokenVault = await this.tokenAccountAmount(
      tokenVaultAddress,
      mint,
      decimals,
      vaultValues[0],
      poolState.address
    );
    if (rawTokenVault == null) {
      onDiagnostic('TOKEN_VAULT_VALIDATION_FAILED');
      return null;
    }
    const rawQuoteVault = await this.tokenAccountAmount(
      quoteVaultAddress,
      quoteMint,
      quoteDecimals,
      vaultValues[1],
      poolState.address
    );
    if (rawQuoteVault == null) {
      onDiagnostic('QUOTE_VAULT_VALIDATION_FAILED');
      return null;
    }

    const virtualQuoteDecimals = tokenIsBase ? quoteDecimals : decimals;
    const virtualQuote = scaledBigIntToNumber(poolState.virtualQuoteReservesRaw, virtualQuoteDecimals);
    const tokenVault = tokenIsBase ? rawTokenVault : rawTokenVault + virtualQuote;
    const quoteVault = tokenIsBase ? rawQuoteVault + virtualQuote : rawQuoteVault;

    failureStage = 'PYTH_PRICE_READ';
    const validQuoteUsdValue = await this.readVerifiedPythUsd(quoteFeed);
    if (validQuoteUsdValue == null) {
      onDiagnostic('PYTH_PRICE_UNAVAILABLE_OR_STALE');
      return null;
    }
    if (tokenVault <= 0 || quoteVault <= 0) {
      onDiagnostic('POOL_RESERVES_EMPTY');
      return null;
    }

    const supply = scaledBigIntToNumber(rawSupply, decimals);
    const priceUsd = (quoteVault * validQuoteUsdValue) / tokenVault;
    const marketCap = priceUsd * supply;
    const liquidity = tokenVault * priceUsd + quoteVault * validQuoteUsdValue;

    if (!Number.isFinite(priceUsd) || priceUsd <= 0 || !Number.isFinite(marketCap) || marketCap <= 0 || !Number.isFinite(liquidity) || liquidity <= 0) {
      onDiagnostic('MARKET_METRICS_NON_POSITIVE');
      return null;
    }

    const isToken2022 = mintOwner === QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID;
    const ext = parseToken2022MintExtensions(mintBytes, isToken2022);

    return {
      mint,
      symbol: ext.onChainSymbol ?? '',
      tokenName: ext.onChainName,
      imageUrl: null,
      pool: 'PumpSwap',
      poolAddress: poolState.address,
      baseMint: poolState.baseMint,
      quoteMint: poolState.quoteMint,
      lpMint: poolState.lpMint,
      poolLpSupplyRaw: poolState.lpSupplyRaw,
      creator: poolState.creator,
      baseReserve: tokenIsBase ? tokenVault : quoteVault,
      quoteReserve: tokenIsBase ? quoteVault : tokenVault,
      priceUsd,
      marketCapUsd: marketCap,
      liquidityUsd: liquidity,
      totalSupply: supply,
      decimals,
      baseVault: poolState.baseVault,
      quoteVault: poolState.quoteVault,
      tokenProgramId: mintOwner,
      solPriceUsd: quoteMint === QuickNodeMarketEngine.WSOL_MINT ? validQuoteUsdValue : null,
      rawSupply,
      mintDisabled: mintAuthorityTag === 0,
      freezeDisabled: freezeAuthorityTag === 0,
      transferFeeBps: ext.transferFeeBps,
      transferFeeAuthorityActive: ext.transferFeeAuthorityActive,
      permanentDelegateActive: ext.permanentDelegateActive,
      transferHookActive: ext.transferHookActive,
    };
  }

  async decodePool(address: string, suppliedAccount?: any): Promise<PoolState | null> {
    const account = suppliedAccount ?? (await this.rpc.getAccountInfoBase64(address));
    if (!account || account.owner !== QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID) return null;
    const bytes = accountBytes(account);
    if (!bytes || bytes.length < QuickNodeMarketEngine.POOL_ACCOUNT_SIZE) return null;
    const discriminator = await this.getPoolDiscriminator();
    if (!bytesEqual(bytes.slice(0, 8), discriminator)) return null;

    const index = Number(unsignedLittleEndian(bytes.slice(9, 11)));
    if (index !== 0) return null;

    let offset = 8 + 1 + 2;
    const readKey = () => {
      const k = encodeBase58(bytes.slice(offset, offset + 32));
      offset += 32;
      return k;
    };
    const poolCreator = readKey();
    const baseMint = readKey();
    const quoteMint = readKey();
    const lpMint = readKey();
    const baseVault = readKey();
    const quoteVault = readKey();
    const lpSupplyRaw = unsignedLittleEndian(bytes.slice(offset, offset + 8));
    offset += 8;
    const coinCreator = readKey();

    const virtualQuoteReservesRaw = bytes.length >= 261 ? signedLittleEndian(bytes.slice(245, 261)) : 0n;
    if ([poolCreator, baseMint, quoteMint, lpMint, baseVault, quoteVault, coinCreator].some((v) => !v)) {
      return null;
    }

    const poolCreatorBytes = decodeBase58Safe(poolCreator);
    const baseMintBytes = decodeBase58Safe(baseMint);
    const quoteMintBytes = decodeBase58Safe(quoteMint);
    if (!poolCreatorBytes || !baseMintBytes || !quoteMintBytes) return null;

    const expectedPda = await derivePda(
      [
        new TextEncoder().encode('pool'),
        new Uint8Array([0, 0]),
        poolCreatorBytes,
        baseMintBytes,
        quoteMintBytes,
      ],
      QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID
    );
    if (expectedPda !== address) return null;

    return {
      address,
      poolCreator,
      creator: coinCreator,
      index,
      baseMint,
      quoteMint,
      lpMint,
      lpSupplyRaw,
      baseVault,
      quoteVault,
      virtualQuoteReservesRaw,
    };
  }

  async tokenAccountAmount(
    address: string,
    expectedMint: string,
    decimals: number,
    suppliedAccount?: any,
    expectedAuthority?: string
  ): Promise<number | null> {
    if (decimals < 0 || decimals > 18) return null;
    const account = suppliedAccount ?? (await this.rpc.getAccountInfoBase64(address));
    if (
      !account ||
      (account.owner !== QuickNodeMarketEngine.TOKEN_PROGRAM_ID &&
        account.owner !== QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID)
    ) {
      return null;
    }
    const bytes = accountBytes(account);
    if (!bytes || bytes.length < 165) return null;
    if (encodeBase58(bytes.slice(0, 32)) !== expectedMint) return null;
    if (expectedAuthority != null && encodeBase58(bytes.slice(32, 64)) !== expectedAuthority) return null;
    const raw = unsignedLittleEndian(bytes.slice(64, 72));
    return scaledBigIntToNumber(raw, decimals);
  }

  private async readVerifiedPythUsd(feedIdHex: string): Promise<number | null> {
    const cacheNow = Date.now();
    const cached = this.pythPriceCache.get(feedIdHex);
    if (cached) {
      const nowSeconds = Math.floor(cacheNow / 1000);
      if (cacheNow - cached.cachedAtMs <= 15_000 && cached.publishTime <= nowSeconds && nowSeconds - cached.publishTime <= 120) {
        return cached.price;
      }
    }
    if (feedIdHex.length !== 64) return null;
    const feedId = new Uint8Array(32);
    for (let i = 0; i < 32; i++) {
      const parsed = parseInt(feedIdHex.slice(i * 2, i * 2 + 2), 16);
      if (Number.isNaN(parsed)) return null;
      feedId[i] = parsed;
    }
    const feedAddress = await derivePda(
      [new Uint8Array([0, 0]), feedId],
      QuickNodeMarketEngine.PYTH_PUSH_ORACLE_PROGRAM_ID
    );
    if (!feedAddress) return null;
    const account = await this.rpc.getAccountInfoBase64(feedAddress);
    if (!account || account.owner !== QuickNodeMarketEngine.PYTH_RECEIVER_PROGRAM_ID) return null;
    const bytes = accountBytes(account);
    if (!bytes || bytes.length < 125 || !bytesEqual(bytes.slice(0, 8), QuickNodeMarketEngine.PYTH_DISCRIMINATOR)) {
      return null;
    }
    if (bytes[40] !== 1) return null;
    if (!bytesEqual(bytes.slice(41, 73), feedId)) return null;

    const price = signedLittleEndian(bytes.slice(73, 81));
    const confidence = unsignedLittleEndian(bytes.slice(81, 89));
    const exponent = Number(signedLittleEndian(bytes.slice(89, 93)));
    const publishTime = Number(signedLittleEndian(bytes.slice(93, 101)));

    if (price <= 0n || exponent < -18 || exponent > 18) return null;
    const nowSeconds = Math.floor(Date.now() / 1000);
    if (publishTime > nowSeconds + 60 || nowSeconds - publishTime > 180) return null;
    if (confidence * 10_000n > price * 50n) return null;

    const value = Number(price) * Math.pow(10, exponent);
    if (!Number.isFinite(value) || value <= 0) return null;
    this.pythPriceCache.set(feedIdHex, { price: value, publishTime, cachedAtMs: Date.now() });
    return value;
  }

  private pumpSwapPoolCandidates(tx: any, keys: string[]): string[] {
    const result = tx?.result ?? tx;
    const message = result?.transaction?.message;
    if (!message) return [];
    const meta = result?.meta;
    const instructions: any[] = [];
    if (Array.isArray(message.instructions)) instructions.push(...message.instructions);
    if (Array.isArray(meta?.innerInstructions)) {
      for (const group of meta.innerInstructions) {
        if (Array.isArray(group?.instructions)) instructions.push(...group.instructions);
      }
    }

    const out: string[] = [];
    for (const instruction of instructions) {
      const programId =
        (typeof instruction?.programId === 'string' && instruction.programId) ||
        keys[Number(instruction?.programIdIndex ?? -1)];
      if (programId !== QuickNodeMarketEngine.PUMPSWAP_PROGRAM_ID) continue;
      const data = typeof instruction?.data === 'string' ? decodeBase58Safe(instruction.data) : null;
      if (!data || data.length < 8 || !bytesEqual(data.slice(0, 8), QuickNodeMarketEngine.CREATE_POOL_DISCRIMINATOR)) {
        continue;
      }
      const accounts = instruction?.accounts;
      if (!Array.isArray(accounts) || accounts.length === 0) continue;
      const first = accounts[0];
      if (typeof first === 'number') {
        if (keys[first]) out.push(keys[first]);
      } else if (first && typeof first === 'object' && typeof first.pubkey === 'string') {
        out.push(first.pubkey);
      } else if (typeof first === 'string' && first) {
        out.push(first);
      }
    }
    return out;
  }

  private transactionKeys(tx: any): string[] {
    const result = tx?.result ?? tx;
    const message = result?.transaction?.message;
    if (!message) return [];
    const keys: string[] = [];
    if (Array.isArray(message.accountKeys)) {
      for (const item of message.accountKeys) {
        const key = typeof item === 'string' ? item : item?.pubkey ?? '';
        if (key) keys.push(key);
      }
    }
    const loaded = result?.meta?.loadedAddresses;
    for (const field of ['writable', 'readonly']) {
      const arr = loaded?.[field];
      if (Array.isArray(arr)) {
        for (const k of arr) {
          if (typeof k === 'string' && k) keys.push(k);
        }
      }
    }
    return keys;
  }
}

const ZERO_ADDRESS = '11111111111111111111111111111111';

function percentageBigInt(part: bigint, whole: bigint): number | null {
  if (whole <= 0n || part < 0n) return null;
  const pct = Number((part * 100_000_000n) / whole) / 1_000_000;
  return Number.isFinite(pct) && pct >= 0 && pct <= 100.000001 ? pct : null;
}

export class QuickNodeSecurityEngine {
  constructor(private readonly rpc: QuickNodeRpcClient) {}

  async audit(mint: string, market?: QuickNodeMarketData | null): Promise<AnalystSecurityData | null> {
    let mintAuthority: boolean | null = market ? market.mintDisabled : null;
    let freezeAuthority: boolean | null = market ? market.freezeDisabled : null;
    let supplyRaw: bigint | null = market && market.rawSupply > 0n ? market.rawSupply : null;
    let decimals = market ? market.decimals : -1;
    let transferFeeBps = market ? market.transferFeeBps : null;
    let transferFeeAuthorityActive = market ? market.transferFeeAuthorityActive : false;
    let permanentDelegateActive = market ? market.permanentDelegateActive : false;
    let transferHookActive = market ? market.transferHookActive : false;

    if (mintAuthority === null || freezeAuthority === null || supplyRaw === null || decimals < 0 || decimals > 18) {
      const mintAccount = await this.rpc.getAccountInfoBase64(mint);
      if (!mintAccount) return null;
      if (
        mintAccount.owner !== QuickNodeMarketEngine.TOKEN_PROGRAM_ID &&
        mintAccount.owner !== QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID
      ) {
        return null;
      }
      const mintBytes = accountBytes(mintAccount);
      if (!mintBytes || mintBytes.length < 82) return null;
      const raw = unsignedLittleEndian(mintBytes.slice(36, 44));
      const dec = mintBytes[44] & 0xff;
      const mintTag = Number(unsignedLittleEndian(mintBytes.slice(0, 4)));
      const freezeTag = Number(unsignedLittleEndian(mintBytes.slice(46, 50)));
      if (dec < 0 || dec > 18 || raw <= 0n || (mintTag !== 0 && mintTag !== 1) || (freezeTag !== 0 && freezeTag !== 1)) {
        return null;
      }
      mintAuthority = mintTag === 0;
      freezeAuthority = freezeTag === 0;
      supplyRaw = raw;
      decimals = dec;
      const ext = parseToken2022MintExtensions(mintBytes, mintAccount.owner === QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID);
      transferFeeBps = ext.transferFeeBps;
      transferFeeAuthorityActive = ext.transferFeeAuthorityActive;
      permanentDelegateActive = ext.permanentDelegateActive;
      transferHookActive = ext.transferHookActive;
    }

    const excludedVaults = new Set<string>(
      [market?.baseVault, market?.quoteVault].filter((v): v is string => Boolean(v && v.trim()))
    );
    const holderBalances = await this.tokenOwnerBalances(mint, excludedVaults, market?.tokenProgramId);
    let topTenPct: number | null = null;
    let creatorPct: number | null = null;
    const creator = market?.creator && market.creator !== ZERO_ADDRESS ? market.creator : null;

    if (holderBalances && holderBalances.totalAmount === supplyRaw) {
      const ownerValues = Array.from(holderBalances.byOwner.values());
      const circulatingHolderSupply = ownerValues.reduce((a, b) => a + b, 0n);
      const top10Sum = ownerValues
        .sort((a, b) => (a > b ? -1 : a < b ? 1 : 0))
        .slice(0, 10)
        .reduce((a, b) => a + b, 0n);
      topTenPct = percentageBigInt(top10Sum, circulatingHolderSupply);
      const creatorRaw = creator ? holderBalances.byOwner.get(creator) ?? 0n : null;
      creatorPct = creator != null && creatorRaw != null ? percentageBigInt(creatorRaw, supplyRaw) : null;
    } else {
      // Fallback for QuickNode free-tier plans where getProgramAccounts is rate-limited
      const largest = await this.rpc.getTokenLargestAccounts(mint);
      if (largest && largest.length > 0) {
        let top10Raw = 0n;
        let count = 0;
        for (const item of largest) {
          const addr = String(item?.address ?? '');
          if (excludedVaults.has(addr)) continue;
          try {
            const amt = BigInt(String(item?.amount ?? '0'));
            top10Raw += amt;
            count++;
            if (count >= 10) break;
          } catch {
            // skip malformed entry
          }
        }
        topTenPct = percentageBigInt(top10Raw, supplyRaw);
      }
      if (creator != null) {
        const creatorBal = await this.rpc.getTokenAccountsBalanceByOwner(creator, mint);
        if (creatorBal != null) {
          creatorPct = percentageBigInt(creatorBal, supplyRaw);
        }
      }
    }

    const lpBurnPct =
      market?.lpMint && market.poolLpSupplyRaw > 0n
        ? await this.verifyLpBurn(market.lpMint, market.poolLpSupplyRaw)
        : null;

    const hasTransferFee = transferFeeBps != null && transferFeeBps > 0;
    const risks: string[] = [];
    if (mintAuthority === false) risks.push('DANGER: Mint authority is active');
    if (freezeAuthority === false) risks.push('DANGER: Freeze authority is active');
    if (hasTransferFee) risks.push(`DANGER: Token-2022 transfer fee active (${(transferFeeBps! / 100).toFixed(2)}%)`);
    if (permanentDelegateActive) risks.push('DANGER: Token-2022 permanent delegate active');
    if (transferHookActive) risks.push('DANGER: Token-2022 transfer hook active');
    if (transferFeeAuthorityActive && !hasTransferFee) risks.push('WARN: Token-2022 transfer fee authority active');
    if (mintAuthority === null) risks.push('UNKNOWN: Mint authority unavailable');
    if (freezeAuthority === null) risks.push('UNKNOWN: Freeze authority unavailable');
    if (topTenPct === null) risks.push('UNKNOWN: Top 10 owner concentration unavailable');
    if (creator === null) risks.push('UNKNOWN: Creator identity not verified from PumpSwap pool');
    else if (creatorPct === null) risks.push('UNKNOWN: Verified creator token balance unavailable');
    if (lpBurnPct === null) risks.push('UNKNOWN: LP mint supply did not reconcile with all LP token accounts');
    else if (lpBurnPct < 99.99) {
      risks.push(`WARN: only ${lpBurnPct.toFixed(2)}% of reference LP supply has been burned`);
    } else {
      risks.push(`LP burn verified from pool reference supply vs live LP mint supply: ${lpBurnPct.toFixed(2)}%`);
    }
    risks.push('NOT IMPLEMENTED: insider and bundler clustering');

    const requestedChecksComplete =
      mintAuthority !== null &&
      freezeAuthority !== null &&
      topTenPct !== null &&
      creatorPct !== null &&
      lpBurnPct !== null;

    let level = 'Partial';
    if (
      mintAuthority === false ||
      freezeAuthority === false ||
      hasTransferFee ||
      permanentDelegateActive ||
      transferHookActive
    ) {
      level = 'Danger';
    } else if (requestedChecksComplete && (lpBurnPct ?? 0) >= 99.99) {
      level = 'Good';
    } else if (requestedChecksComplete) {
      level = 'Warn';
    }

    return {
      name: market?.tokenName ?? '',
      symbol: market?.symbol || mint.slice(0, 6),
      riskLevel: level,
      riskScore: null,
      mintDisabled: mintAuthority,
      freezeDisabled: freezeAuthority,
      top10HoldersPct: topTenPct,
      devHoldingPct: creatorPct,
      insiderPct: null,
      risks,
      source: 'QuickNode',
    };
  }

  async auditWithRetry(
    mint: string,
    market?: QuickNodeMarketData | null,
    timeoutMs = 15_000,
    signal?: AbortSignal
  ): Promise<AnalystSecurityData | null> {
    const deadline = Date.now() + timeoutMs;
    let lastPartial: AnalystSecurityData | null = null;
    while (!signal?.aborted) {
      try {
        const result = await this.audit(mint, market);
        if (result) {
          if (result.riskLevel === 'Danger' || result.riskLevel === 'Good' || result.riskLevel === 'Warn') {
            return result;
          }
          lastPartial = result;
        }
      } catch {
        // Retry until deadline
      }
      const remaining = deadline - Date.now();
      if (remaining <= 0) return lastPartial;
      await delay(Math.min(1_050, remaining));
    }
    return lastPartial;
  }

  private async tokenOwnerBalances(
    mint: string,
    excludedTokenAccounts: Set<string>,
    verifiedProgramId?: string
  ): Promise<{ byOwner: Map<string, bigint>; totalAmount: bigint } | null> {
    const programs =
      verifiedProgramId === QuickNodeMarketEngine.TOKEN_PROGRAM_ID ||
      verifiedProgramId === QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID
        ? [verifiedProgramId]
        : [QuickNodeMarketEngine.TOKEN_PROGRAM_ID, QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID];

    const accountSets: any[][] = [];
    for (const program of programs) {
      const res = await this.rpc.getTokenProgramAccounts(program, mint);
      if (!res) return null;
      accountSets.push(res);
    }

    const byOwner = new Map<string, bigint>();
    let totalAmount = 0n;
    for (const accounts of accountSets) {
      for (const item of accounts) {
        if (!item || !item.account) return null;
        const accountAddress = String(item.pubkey ?? '');
        const bytes = accountBytes(item.account);
        if (!bytes || bytes.length < 165) return null;
        if (encodeBase58(bytes.slice(0, 32)) !== mint) return null;
        const owner = encodeBase58(bytes.slice(32, 64));
        const amount = unsignedLittleEndian(bytes.slice(64, 72));
        totalAmount += amount;
        if (!excludedTokenAccounts.has(accountAddress)) {
          byOwner.set(owner, (byOwner.get(owner) ?? 0n) + amount);
        }
      }
    }
    return { byOwner, totalAmount };
  }

  private async verifyLpBurn(lpMint: string, poolReferenceSupply: bigint): Promise<number | null> {
    if (poolReferenceSupply <= 0n) return null;
    const lpMintAccount = await this.rpc.getAccountInfo(lpMint);
    if (!lpMintAccount) return null;
    if (
      lpMintAccount.owner !== QuickNodeMarketEngine.TOKEN_PROGRAM_ID &&
      lpMintAccount.owner !== QuickNodeMarketEngine.TOKEN_2022_PROGRAM_ID
    ) {
      return null;
    }
    const supply = await this.rpc.getTokenSupply(lpMint);
    if (!supply || typeof supply.amount !== 'string') return null;
    let rawSupply: bigint;
    try {
      rawSupply = BigInt(supply.amount);
    } catch {
      return null;
    }
    if (rawSupply < 0n || rawSupply > poolReferenceSupply) return null;
    if (rawSupply === 0n) {
      return 100;
    }
    const owners = await this.tokenOwnerBalances(lpMint, new Set(), lpMintAccount.owner);
    if (owners && owners.totalAmount === rawSupply) {
      const burned = poolReferenceSupply - rawSupply;
      return percentageBigInt(burned, poolReferenceSupply);
    }
    // Fallback for QuickNode free-tier plans where getProgramAccounts is rate-limited
    const largest = await this.rpc.getTokenLargestAccounts(lpMint);
    if (!largest) return null;
    let totalAccounted = 0n;
    for (const item of largest) {
      try {
        totalAccounted += BigInt(String(item?.amount ?? '0'));
      } catch {
        // skip malformed entry
      }
    }
    if (totalAccounted !== rawSupply) return null;
    const burned = poolReferenceSupply - rawSupply;
    return percentageBigInt(burned, poolReferenceSupply);
  }
}
