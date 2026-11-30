# SolBot

Solana PumpSwap 5-agent automated trading orchestration terminal built with React, TypeScript, Tailwind CSS, Vite, and Express.

## Features
- **Dashboard**: Paper & Live mode toggle, portfolio balance & PnL curve across `LIVE`, `1H`, `4H`, `1D`, `1W`, `ALL` timeframes, and 5-agent status cards (`Scout`, `Analyst`, `Sniper`, `Risk`, `Bank`).
- **Native Analyst**: Real-time PumpPortal migration intake audited through QuickNode RPC security/market engines, PumpSwap Anchor pool decoding, Pyth USD oracle verification, and quantitative regime/EV scoring (`COIN AUDITS` & `MARKET INTELLIGENCE`).
- **5-Agent Configuration**: Collapsible agent parameters, Fractional Kelly sizing, price-impact-aware exposure ceilings, dynamic drawdown hard ceiling, Auto Harvest toggle, QuickNode RPC credentials, and Jupiter API key settings.
- **Positions & Live Logs**: Active position cards with Panic Sell and harvest telemetry, expandable forensic closed-trade drawers (`LAST SELL`, `LAST SNAPSHOT INFO`, `HARVEST & EXIT QUALITY`, `EXECUTION LEDGER`), and live pipeline logs.
- **Wallet Center**: PumpPortal Lightning wallet balance refresh, deposit address, locked withdrawal destination management, and manual Solana SOL withdrawal with Base58 signing key verification.

## Scripts
- `npm run dev` — Starts the Express + Vite full-stack dev server on port 3000
- `npm run build` — Builds the production React bundle into `dist/`
- `npm start` — Serves the production build via `server.ts`
- `npm run lint` — Runs ESLint checks
