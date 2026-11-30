export interface ParsedSolanaSwap {
  walletDeltaSol: number;
  networkFeeSol: number;
  tokenAmountDelta: number | null;
  effectivePriceSolPerToken: number | null;
  slot: number | null;
  blockTime: number | null;
}

const LAMPORTS_PER_SOL = 1_000_000_000.0;

function tokenAmount(balances: any[] | undefined, owner: string, mint: string): number {
  if (!Array.isArray(balances)) return 0.0;
  let total = 0.0;
  for (const item of balances) {
    if (!item || item.mint !== mint || item.owner !== owner) continue;
    const amount = item.uiTokenAmount;
    if (!amount || !amount.amount) continue;
    const raw = Number(amount.amount);
    const decimals = Math.min(18, Math.max(0, Number(amount.decimals ?? 0)));
    if (Number.isFinite(raw)) {
      total += raw / Math.pow(10, decimals);
    }
  }
  return total;
}

export const SolanaTransactionParser = {
  parse(response: any, walletAddress: string, mint: string): ParsedSolanaSwap | null {
    const tx = response?.result;
    if (!tx) return null;
    const meta = tx.meta;
    if (!meta || meta.err != null) return null;
    const keys = tx.transaction?.message?.accountKeys;
    const pre = meta.preBalances;
    const post = meta.postBalances;
    if (!Array.isArray(keys) || !Array.isArray(pre) || !Array.isArray(post)) return null;

    let walletIndex = -1;
    for (let i = 0; i < keys.length; i++) {
      const item = keys[i];
      const key = typeof item === 'string' ? item : item?.pubkey ?? '';
      if (key === walletAddress) {
        walletIndex = i;
        break;
      }
    }
    if (walletIndex < 0 || walletIndex >= pre.length || walletIndex >= post.length) return null;

    const walletDelta = (Number(post[walletIndex]) - Number(pre[walletIndex])) / LAMPORTS_PER_SOL;
    const fee = Math.max(0, Number(meta.fee ?? 0)) / LAMPORTS_PER_SOL;
    const before = tokenAmount(meta.preTokenBalances, walletAddress, mint);
    const after = tokenAmount(meta.postTokenBalances, walletAddress, mint);
    const tokenDelta = after - before;
    const quantity = Math.abs(tokenDelta);

    let tradeSolMovement = Math.abs(walletDelta);
    if (tokenDelta > 0.0 && walletDelta < 0.0) {
      tradeSolMovement = Math.max(0.0, Math.abs(walletDelta) - fee);
    } else if (tokenDelta < 0.0 && walletDelta > 0.0) {
      tradeSolMovement = walletDelta + fee;
    }

    return {
      walletDeltaSol: walletDelta,
      networkFeeSol: fee,
      tokenAmountDelta: tokenDelta !== 0.0 ? tokenDelta : null,
      effectivePriceSolPerToken: quantity > 0.0 ? tradeSolMovement / quantity : null,
      slot: typeof tx.slot === 'number' && tx.slot > 0 ? tx.slot : null,
      blockTime: typeof tx.blockTime === 'number' && tx.blockTime > 0 ? tx.blockTime : null,
    };
  },
};
