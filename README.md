# SolBot (Android APK)

Native Android (Kotlin + Jetpack Compose) 5-agent Solana PumpSwap automated trading terminal.

## Features
- **Dashboard**: Paper & Live mode toggle, portfolio balance & Bezier PnL curve (`LIVE`, `1H`, `4H`, `1D`, `1W`, `ALL`), and 5-agent status cards (`Scout`, `Analyst`, `Sniper`, `Risk`, `Bank`).
- **Native Analyst**: Direct PumpPortal WebSocket migration intake (`wss://pumpportal.fun/api/data`), QuickNode RPC security/market engines with path-token + `x-token` auth, PumpSwap Anchor pool decoding, live Pyth SOL/USD oracle auto-sync, anti-rug liquidity/WSOL reserve floor (`$2,000` / `5.0 SOL`), Token-2022 TLV trap detection (`TransferFee`, `PermanentDelegate`, `TransferHook`, on-chain `TokenMetadata`), and quantitative regime/EV scoring.
- **Sniper & Risk**: PumpPortal Lightning API execution (`https://pumpportal.fun/api/trade`), background Buy timeout reconciliation, 250ms emergency sell fast-retry with slippage/priority fee escalation + sell claim reconciliation, Jupiter v2 polling (`1,050ms` free-tier interval), Dynamic Exit Policy, Dynamic Net Harvest, and Fractional Kelly sizing.
- **Wallet Center**: Lightning balance refresh, deposit address, locked withdrawal destination, Base58 private key verification & native Ed25519 Solana SOL withdrawal.

## Build APK
1. Open this folder in **Android Studio** and run **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
2. Or push to GitHub — `.github/workflows/android-build.yml` automatically builds `app/build/outputs/apk/debug/app-debug.apk` (and verifies CI signing + tests).
