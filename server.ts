import express from 'express';
import cors from 'cors';
import http from 'http';
import path from 'path';
import { fileURLToPath } from 'url';
import { createServer as createViteServer } from 'vite';
import { WebSocketServer, WebSocket } from 'ws';
import bs58 from 'bs58';
import {
  Connection,
  Keypair,
  PublicKey,
  SystemProgram,
  TransactionMessage,
  VersionedTransaction,
} from '@solana/web3.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const SOLANA_MAINNET_RPC = 'https://api.mainnet-beta.solana.com';
const PUMPPORTAL_WS_URL = 'wss://pumpportal.fun/api/data';
const SOLANA_ADDRESS_REGEX = /^[1-9A-HJ-NP-Za-km-z]{32,44}$/;

function keypairFromInput(value: string): Keypair {
  const decoded = bs58.decode(value.trim());
  if (decoded.length === 32) {
    return Keypair.fromSeed(decoded);
  }
  if (decoded.length === 64) {
    return Keypair.fromSecretKey(decoded);
  }
  throw new Error('Private key must be a Base58 Solana key (32 or 64 bytes)');
}

function parseSolToLamports(amountStr: string): bigint {
  const trimmed = amountStr.trim();
  if (!/^\d+(\.\d{1,9})?$/.test(trimmed)) {
    throw new Error('Invalid SOL amount format (max 9 decimals)');
  }
  const [whole, frac = ''] = trimmed.split('.');
  const paddedFrac = (frac + '000000000').slice(0, 9);
  const lamports = BigInt(whole) * 1_000_000_000n + BigInt(paddedFrac);
  if (lamports <= 0n) {
    throw new Error('Withdrawal amount must be greater than zero');
  }
  return lamports;
}

async function startServer() {
  const app = express();
  app.use(cors());
  app.use(express.json({ limit: '1mb' }));

  const solanaConnection = new Connection(SOLANA_MAINNET_RPC, 'confirmed');

  // Proxy for QuickNode JSON-RPC (avoids browser CORS issues and supports both path-token & x-token auth)
  app.post('/api/quicknode', async (req, res) => {
    try {
      const { endpoint, token, method, params } = req.body ?? {};
      if (typeof endpoint !== 'string' || !endpoint.trim().toLowerCase().startsWith('https://')) {
        return res.status(400).json({ error: 'Invalid QuickNode HTTPS endpoint' });
      }
      if (typeof method !== 'string' || !method.trim()) {
        return res.status(400).json({ error: 'Missing RPC method' });
      }
      const cleanEndpoint = endpoint.trim().replace(/\/+$/, '');
      const cleanToken = typeof token === 'string' ? token.trim() : '';
      let parsedUrl: URL;
      try {
        parsedUrl = new URL(cleanEndpoint);
      } catch {
        return res.status(400).json({ error: 'Malformed QuickNode HTTPS endpoint URL' });
      }
      const hasPathToken = parsedUrl.pathname.replace(/\/+/g, '').length > 0;
      if (!hasPathToken && !cleanToken) {
        return res.status(400).json({ error: 'Missing QuickNode token (provide x-token or full endpoint URL with path token)' });
      }

      const rpcBody = JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method,
        params: Array.isArray(params) ? params : [],
      });

      const sendRpc = async (url: string, useHeaderToken: boolean) => {
        const headers: Record<string, string> = {
          'Content-Type': 'application/json',
          Accept: 'application/json',
        };
        if (useHeaderToken && cleanToken) {
          headers['x-token'] = cleanToken;
        }
        return fetch(url, {
          method: 'POST',
          headers,
          body: rpcBody,
          signal: AbortSignal.timeout(15000),
        });
      };

      let response = hasPathToken
        ? await sendRpc(cleanEndpoint, false)
        : await sendRpc(cleanEndpoint, Boolean(cleanToken));
      if (response.status === 401 || response.status === 403) {
        if (hasPathToken && cleanToken) {
          response = await sendRpc(cleanEndpoint, true);
        } else if (!hasPathToken && cleanToken) {
          // Fallback: many QuickNode users paste their URL path token into the x-token field without enabling Header Auth
          response = await sendRpc(`${cleanEndpoint}/${encodeURIComponent(cleanToken)}`, false);
        }
      }

      const text = await response.text();
      if (!response.ok) {
        return res.status(response.status).json({ error: text.slice(0, 300) || `QuickNode HTTP ${response.status}` });
      }
      res.type('application/json').send(text);
    } catch (err: any) {
      res.status(502).json({ error: err?.message ?? 'QuickNode request failed' });
    }
  });

  // Proxy for Jupiter Tokens V2 search API
  app.post('/api/jupiter/markets', async (req, res) => {
    try {
      const { apiKey, mints } = req.body ?? {};
      if (typeof apiKey !== 'string' || !apiKey.trim()) {
        return res.status(400).json({ error: 'Missing Jupiter API key' });
      }
      if (!Array.isArray(mints) || mints.length === 0) {
        return res.json([]);
      }
      const batch = mints.slice(0, 50).map((m) => String(m).trim()).filter(Boolean);
      const query = encodeURIComponent(batch.join(','));
      const response = await fetch(`https://api.jup.ag/tokens/v2/search?query=${query}`, {
        headers: {
          Accept: 'application/json',
          'x-api-key': apiKey.trim(),
        },
        signal: AbortSignal.timeout(7000),
      });
      const text = await response.text();
      if (!response.ok) {
        return res.status(response.status).json({ error: text.slice(0, 250) });
      }
      res.type('application/json').send(text);
    } catch (err: any) {
      res.status(502).json({ error: err?.message ?? 'Jupiter request failed' });
    }
  });

  // Proxy for PumpPortal Lightning trade API
  app.post('/api/pumpportal/trade', async (req, res) => {
    try {
      const { apiKey, payload } = req.body ?? {};
      if (typeof apiKey !== 'string' || !apiKey.trim()) {
        return res.status(400).json({ error: 'Missing PumpPortal API key' });
      }
      const url = `https://pumpportal.fun/api/trade?api-key=${encodeURIComponent(apiKey.trim())}`;
      const response = await fetch(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
        },
        body: JSON.stringify(payload ?? {}),
        signal: AbortSignal.timeout(20000),
      });
      const text = await response.text();
      res.status(response.status).type('application/json').send(text);
    } catch (err: any) {
      res.status(502).json({ error: err?.message ?? 'PumpPortal trade request failed' });
    }
  });

  // Proxy for Solana mainnet public JSON-RPC
  app.post('/api/solana/rpc', async (req, res) => {
    try {
      const { method, params } = req.body ?? {};
      if (typeof method !== 'string' || !method.trim()) {
        return res.status(400).json({ error: 'Missing RPC method' });
      }
      const response = await fetch(SOLANA_MAINNET_RPC, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
        },
        body: JSON.stringify({
          jsonrpc: '2.0',
          id: 1,
          method,
          params: Array.isArray(params) ? params : [],
        }),
        signal: AbortSignal.timeout(15000),
      });
      const text = await response.text();
      res.status(response.status).type('application/json').send(text);
    } catch (err: any) {
      res.status(502).json({ error: err?.message ?? 'Solana RPC request failed' });
    }
  });

  // Verify Base58 private key matches connected trading wallet
  app.post('/api/solana/withdraw/verify', (req, res) => {
    try {
      const { privateKey, expectedPublicAddress } = req.body ?? {};
      if (typeof privateKey !== 'string' || typeof expectedPublicAddress !== 'string') {
        return res.status(400).json({ valid: false, error: 'Missing key or address' });
      }
      const keypair = keypairFromInput(privateKey);
      const derived = keypair.publicKey.toBase58();
      const valid = derived === expectedPublicAddress.trim();
      res.json({
        valid,
        publicKey: valid ? derived : null,
        error: valid ? null : 'Private key does not match the connected PumpPortal wallet',
      });
    } catch (err: any) {
      res.status(400).json({ valid: false, error: err?.message ?? 'Invalid private key' });
    }
  });

  // Quote SOL withdrawal fee & max sendable balance
  app.post('/api/solana/withdraw/quote', async (req, res) => {
    try {
      const { publicAddress } = req.body ?? {};
      if (typeof publicAddress !== 'string' || !SOLANA_ADDRESS_REGEX.test(publicAddress.trim())) {
        return res.status(400).json({ error: 'Invalid Solana public address' });
      }
      const pubkey = new PublicKey(publicAddress.trim());
      const [balanceLamports, latestBlockhash] = await Promise.all([
        solanaConnection.getBalance(pubkey, 'confirmed'),
        solanaConnection.getLatestBlockhash('confirmed'),
      ]);
      const ix = SystemProgram.transfer({
        fromPubkey: pubkey,
        toPubkey: pubkey,
        lamports: 1,
      });
      const messageV0 = new TransactionMessage({
        payerKey: pubkey,
        recentBlockhash: latestBlockhash.blockhash,
        instructions: [ix],
      }).compileToV0Message();
      const feeResp = await solanaConnection.getFeeForMessage(messageV0, 'confirmed');
      const feeLamports = feeResp?.value ?? 5000;
      const balanceSol = balanceLamports / 1_000_000_000;
      const networkFeeSol = feeLamports / 1_000_000_000;
      const maxSendableSol = Math.max(0, (balanceLamports - feeLamports) / 1_000_000_000);
      res.json({ balanceSol, networkFeeSol, maxSendableSol });
    } catch (err: any) {
      res.status(502).json({ error: err?.message ?? 'Failed to fetch withdrawal quote' });
    }
  });

  // Execute manual SOL withdrawal on Solana Mainnet
  app.post('/api/solana/withdraw/send', async (req, res) => {
    let signature: string | null = null;
    try {
      const { privateKey, expectedPublicAddress, destination, amountSol } = req.body ?? {};
      if (typeof destination !== 'string' || !SOLANA_ADDRESS_REGEX.test(destination.trim())) {
        return res.status(400).json({ error: 'Invalid Solana destination address' });
      }
      if (typeof privateKey !== 'string' || typeof expectedPublicAddress !== 'string') {
        return res.status(400).json({ error: 'Signing key has not been verified' });
      }
      const sender = keypairFromInput(privateKey);
      if (sender.publicKey.toBase58() !== expectedPublicAddress.trim()) {
        return res.status(400).json({ error: 'Stored signing key no longer matches the connected trading wallet' });
      }
      const receiver = new PublicKey(destination.trim());
      if (receiver.equals(sender.publicKey)) {
        return res.status(400).json({ error: 'Destination cannot be the trading wallet itself' });
      }
      const lamports = parseSolToLamports(String(amountSol ?? ''));
      const [balanceLamports, latestBlockhash] = await Promise.all([
        solanaConnection.getBalance(sender.publicKey, 'confirmed'),
        solanaConnection.getLatestBlockhash('confirmed'),
      ]);
      const ix = SystemProgram.transfer({
        fromPubkey: sender.publicKey,
        toPubkey: receiver,
        lamports,
      });
      const messageV0 = new TransactionMessage({
        payerKey: sender.publicKey,
        recentBlockhash: latestBlockhash.blockhash,
        instructions: [ix],
      }).compileToV0Message();
      const feeResp = await solanaConnection.getFeeForMessage(messageV0, 'confirmed');
      const feeLamports = BigInt(feeResp?.value ?? 5000);
      if (BigInt(balanceLamports) < lamports + feeLamports) {
        return res.status(400).json({ error: 'Insufficient SOL for amount plus network fee' });
      }
      const tx = new VersionedTransaction(messageV0);
      tx.sign([sender]);
      signature = await solanaConnection.sendTransaction(tx, { maxRetries: 3 });
      const confirmation = await solanaConnection.confirmTransaction(
        {
          signature,
          blockhash: latestBlockhash.blockhash,
          lastValidBlockHeight: latestBlockhash.lastValidBlockHeight,
        },
        'confirmed'
      );
      const confirmed = !confirmation.value.err;
      res.json({
        signature,
        confirmed,
        error: confirmation.value.err ? JSON.stringify(confirmation.value.err) : null,
      });
    } catch (err: any) {
      res.status(500).json({
        signature,
        confirmed: false,
        error: err?.message ?? 'Withdrawal failed',
      });
    }
  });

  // DexScreener proxy
  app.get('/api/dexscreener/:mint', async (req, res) => {
    try {
      const mint = encodeURIComponent(req.params.mint);
      const response = await fetch(`https://api.dexscreener.com/latest/dex/tokens/${mint}`, {
        headers: { Accept: 'application/json' },
        signal: AbortSignal.timeout(8000),
      });
      const text = await response.text();
      res.status(response.status).type('application/json').send(text);
    } catch (err: any) {
      res.status(502).json({ error: err?.message ?? 'DexScreener request failed' });
    }
  });

  const server = http.createServer(app);

  // WebSocket relay for PumpPortal migration stream
  const wss = new WebSocketServer({ noServer: true });
  let upstreamWs: WebSocket | null = null;
  let upstreamShouldRun = false;
  let reconnectTimer: NodeJS.Timeout | null = null;

  const broadcastToClients = (payload: Record<string, unknown>) => {
    const serialized = JSON.stringify(payload);
    wss.clients.forEach((client) => {
      if (client.readyState === WebSocket.OPEN) {
        client.send(serialized);
      }
    });
  };

  const connectUpstream = () => {
    if (!upstreamShouldRun || upstreamWs) return;
    broadcastToClients({ relayType: 'status', state: 'CONNECTING', lastError: null });
    const ws = new WebSocket(PUMPPORTAL_WS_URL);
    upstreamWs = ws;

    ws.on('open', () => {
      if (!upstreamShouldRun) {
        ws.close(1000, 'Stopped');
        return;
      }
      ws.send(JSON.stringify({ method: 'subscribeMigration' }));
      broadcastToClients({
        relayType: 'status',
        state: 'CONNECTED • SUBSCRIBE SENT',
        lastError: null,
      });
    });

    ws.on('message', (data) => {
      const raw = data.toString();
      broadcastToClients({ relayType: 'message', raw });
    });

    ws.on('error', (err) => {
      broadcastToClients({
        relayType: 'status',
        state: 'CONNECTION ERROR',
        lastError: err.message || 'WebSocket error',
      });
    });

    ws.on('close', (code, reason) => {
      if (upstreamWs === ws) upstreamWs = null;
      broadcastToClients({
        relayType: 'status',
        state: upstreamShouldRun ? 'DISCONNECTED' : 'STOPPED',
        lastError: upstreamShouldRun ? `WebSocket closed: ${code} ${reason.toString()}`.slice(0, 180) : null,
      });
      if (upstreamShouldRun && !reconnectTimer) {
        reconnectTimer = setTimeout(() => {
          reconnectTimer = null;
          connectUpstream();
        }, 5000);
      }
    });
  };

  const stopUpstream = () => {
    upstreamShouldRun = false;
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (upstreamWs) {
      upstreamWs.close(1000, 'Scout stopped');
      upstreamWs = null;
    }
    broadcastToClients({ relayType: 'status', state: 'STOPPED', lastError: null });
  };

  wss.on('connection', (client) => {
    client.on('message', (msg) => {
      try {
        const parsed = JSON.parse(msg.toString());
        if (parsed.action === 'start') {
          upstreamShouldRun = true;
          connectUpstream();
        } else if (parsed.action === 'stop') {
          stopUpstream();
        }
      } catch {
        // Ignore malformed control payloads
      }
    });
    client.on('close', () => {
      if (wss.clients.size === 0) {
        stopUpstream();
      }
    });
  });

  server.on('upgrade', (request, socket, head) => {
    const reqUrl = new URL(request.url || '/', `http://${request.headers.host || 'localhost'}`);
    if (reqUrl.pathname === '/ws/pumpportal') {
      wss.handleUpgrade(request, socket, head, (ws) => {
        wss.emit('connection', ws, request);
      });
    } else {
      socket.destroy();
    }
  });

  if (process.env.NODE_ENV !== 'production') {
    const vite = await createViteServer({
      server: { middlewareMode: true, hmr: false },
      appType: 'spa',
    });
    app.use(vite.middlewares);
  } else {
    const distPath = path.resolve(__dirname, 'dist');
    app.use(express.static(distPath));
    app.get('/{*path}', (_req, res) => {
      res.sendFile(path.join(distPath, 'index.html'));
    });
  }

  server.listen(3000, '0.0.0.0', () => {
    console.log('SolBot server listening on http://0.0.0.0:3000');
  });
}

startServer().catch((err) => {
  console.error('Failed to start server:', err);
  process.exit(1);
});
