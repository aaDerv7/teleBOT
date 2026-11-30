import React, { useEffect, useState } from 'react';
import { Copy, ExternalLink, Lock, RefreshCw, Wallet } from 'lucide-react';
import { useTrading } from '../context/TradingContext';
import { TerminalCard } from '../components/TerminalComponents';

function isSolanaAddress(value: string): boolean {
  return /^[1-9A-HJ-NP-Za-km-z]{32,44}$/.test(value);
}

const WalletSection: React.FC<{
  title: string;
  subtitle: string;
  children: React.ReactNode;
}> = ({ title, subtitle, children }) => (
  <TerminalCard>
    <div className="flex flex-col gap-2.5 p-4">
      <div className="text-sm font-bold text-[#F3F5F7]">{title}</div>
      <div className="text-xs text-[#949CA6]">{subtitle}</div>
      {children}
    </div>
  </TerminalCard>
);

export const WalletScreen: React.FC = () => {
  const {
    walletUiState,
    configState,
    dashboardState,
    liveActivePositions,
    saveLightningWallet,
    saveRecipientAddress,
    verifyWithdrawalPrivateKey,
    withdrawSol,
    refreshLightningBalance,
    disconnectLightningWallet,
    showFeedback,
  } = useTrading();

  const address = walletUiState.publicAddress;
  const apiKeySaved = walletUiState.apiKeySaved;
  const balanceSol = walletUiState.balanceSol;
  const refreshing = walletUiState.isRefreshing;
  const recipientAddress = walletUiState.recipientAddress;
  const solPriceUsd = configState.solPriceUsd;
  const withdrawalKeySaved = walletUiState.withdrawalKeySaved;
  const withdrawalBusy = walletUiState.withdrawalBusy;
  const withdrawalSignature = walletUiState.withdrawalSignature;
  const withdrawalError = walletUiState.withdrawalError;
  const withdrawalFeeSol = walletUiState.withdrawalFeeSol;
  const withdrawalMaxSendableSol = walletUiState.withdrawalMaxSendableSol;
  const canChangeWallet = !dashboardState.isServiceRunning && liveActivePositions.length === 0;

  const [addressInput, setAddressInput] = useState(address);
  const [keyInput, setKeyInput] = useState('');
  const [recipientInput, setRecipientInput] = useState(recipientAddress);
  const [editingRecipient, setEditingRecipient] = useState(!recipientAddress);
  const [showChangeDialog, setShowChangeDialog] = useState(false);
  const [withdrawalKeyInput, setWithdrawalKeyInput] = useState('');
  const [withdrawalAmount, setWithdrawalAmount] = useState('');
  const [confirmWithdrawal, setConfirmWithdrawal] = useState(false);

  useEffect(() => {
    setAddressInput(address);
  }, [address]);

  useEffect(() => {
    setRecipientInput(recipientAddress);
    setEditingRecipient(!recipientAddress);
  }, [recipientAddress]);

  const walletConnected = apiKeySaved && address.trim().length > 0;

  const copyText = async (val: string, msg: string) => {
    try {
      await navigator.clipboard.writeText(val);
    } catch {
      // Ignore clipboard failures
    }
    showFeedback(msg);
  };

  const numericAmount = Number(withdrawalAmount);
  const validAmount = withdrawalAmount.trim() !== '' && Number.isFinite(numericAmount) && numericAmount > 0;
  const decimalPlaces = withdrawalAmount.includes('.') ? withdrawalAmount.split('.')[1]?.length ?? 0 : 0;
  const usdEstimate = validAmount ? numericAmount * solPriceUsd : null;
  const totalDebit = validAmount ? numericAmount + (withdrawalFeeSol ?? 0) : null;

  return (
    <div className="flex flex-col gap-3.5">
      <div className="flex flex-col gap-1">
        <div className="text-xs font-bold tracking-wider text-[#22C55E]">WALLET CENTER</div>
        <h1 className="text-2xl font-bold text-[#F3F5F7]">Funds &amp; destinations</h1>
        <p className="text-xs text-[#949CA6]">
          Kelola wallet trading dan alamat tujuan profit dalam satu tempat.
        </p>
      </div>

      {/* Trading Wallet Balance */}
      <TerminalCard className="bg-[#1A1E22]/70">
        <div className="flex flex-col gap-3 p-4.5">
          <div className="flex items-center justify-between gap-3">
            <div className="flex flex-col gap-1">
              <span className="text-[11px] font-bold tracking-wider text-[#949CA6]">
                TRADING WALLET BALANCE
              </span>
              <span className="font-mono text-3xl font-bold text-[#F3F5F7]">
                {balanceSol != null ? `${balanceSol.toFixed(6)} SOL` : '— SOL'}
              </span>
              <span className="text-xs text-[#949CA6]">
                {walletConnected ? 'PumpPortal Lightning' : 'Wallet belum terhubung'}
              </span>
            </div>
            <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-2xl border border-[#22C55E]/30 bg-[#22C55E]/12 text-[#22C55E]">
              <Wallet className="h-5 w-5" />
            </div>
          </div>

          <button
            type="button"
            disabled={!walletConnected || refreshing}
            onClick={() => void refreshLightningBalance()}
            className="inline-flex w-full items-center justify-center gap-2 rounded-xl border border-[#22262B] bg-[#14171A] px-4 py-2.5 text-xs font-semibold text-[#F3F5F7] transition-colors hover:border-[#2F363E] disabled:cursor-not-allowed disabled:opacity-45"
          >
            <RefreshCw className={`h-4 w-4 ${refreshing ? 'animate-spin' : ''}`} />
            <span>{refreshing ? 'Refreshing...' : 'Refresh balance'}</span>
          </button>
        </div>
      </TerminalCard>

      {/* Deposit */}
      <WalletSection title="DEPOSIT" subtitle="Top up saldo trading menggunakan jaringan Solana.">
        <div className="text-xs font-medium text-[#949CA6]">Trading wallet address</div>
        <div className="break-all font-mono text-xs text-[#F3F5F7]">
          {address || 'Connect Lightning wallet untuk melihat alamat deposit.'}
        </div>
        {address && (
          <button
            type="button"
            onClick={() => void copyText(address, 'Deposit address disalin')}
            className="inline-flex w-full items-center justify-center gap-2 rounded-xl border border-[#22262B] bg-[#0B0D0E] px-4 py-2.5 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E]"
          >
            <Copy className="h-4 w-4" />
            <span>Copy deposit address</span>
          </button>
        )}
        <p className="text-xs text-[#949CA6]">
          Kirim SOL saja melalui Solana network. Periksa alamat sebelum transfer.
        </p>
      </WalletSection>

      {/* Trading Connection */}
      <WalletSection
        title="TRADING CONNECTION"
        subtitle="Kredensial PumpPortal dipakai Sniper untuk eksekusi trade."
      >
        {walletConnected ? (
          <>
            <div className="flex items-center gap-2 text-xs font-semibold text-[#22C55E]">
              <Lock className="h-4 w-4" />
              <span>Connection locked</span>
            </div>
            <div className="text-xs font-medium text-[#949CA6]">Public address</div>
            <div className="break-all font-mono text-xs text-[#F3F5F7]">{address}</div>
            <p className="text-xs text-[#949CA6]">
              API key tersimpan di browser storage dan tidak ditampilkan kembali.
            </p>
            <button
              type="button"
              disabled={!canChangeWallet}
              onClick={() => setShowChangeDialog(true)}
              className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-4 py-2.5 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E] disabled:cursor-not-allowed disabled:opacity-45"
            >
              Change trading wallet
            </button>
            {!canChangeWallet && (
              <p className="text-xs text-[#EF4444]">
                Matikan Engine dan tutup semua posisi aktif sebelum mengganti wallet.
              </p>
            )}
          </>
        ) : (
          <>
            <p className="text-xs text-[#949CA6]">
              Belum ada wallet yang tersimpan. Buat Lightning wallet, lalu masukkan pasangan address dan API key.
            </p>
            <a
              href="https://pumpportal.fun/trading-api/setup/"
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex w-full items-center justify-center gap-2 rounded-xl border border-[#22262B] bg-[#0B0D0E] px-4 py-2.5 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E]"
            >
              <span>Create PumpPortal Lightning wallet</span>
              <ExternalLink className="h-3.5 w-3.5" />
            </a>
            <label className="flex flex-col gap-1">
              <span className="text-xs font-medium text-[#949CA6]">Wallet public address</span>
              <input
                type="text"
                value={addressInput}
                onChange={(e) => setAddressInput(e.target.value)}
                placeholder="Solana public address"
                className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2 font-mono text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
              />
            </label>
            <label className="flex flex-col gap-1">
              <span className="text-xs font-medium text-[#949CA6]">PumpPortal API key</span>
              <input
                type="password"
                value={keyInput}
                onChange={(e) => setKeyInput(e.target.value)}
                placeholder="Paste PumpPortal API key"
                className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2 text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
              />
            </label>
            <button
              type="button"
              onClick={() => {
                const cleanAddress = addressInput.trim();
                const cleanKey = keyInput.trim();
                if (!isSolanaAddress(cleanAddress)) {
                  showFeedback('Format public address Solana tidak valid');
                } else if (!cleanKey) {
                  showFeedback('Masukkan PumpPortal API key');
                } else {
                  saveLightningWallet(cleanAddress, cleanKey);
                  setKeyInput('');
                  showFeedback('Trading wallet tersimpan dan dikunci');
                }
              }}
              className="w-full rounded-xl bg-[#22C55E] px-4 py-2.5 text-xs font-bold text-[#0B0D0E] hover:opacity-90"
            >
              Save &amp; lock wallet
            </button>
          </>
        )}
      </WalletSection>

      {/* Withdrawal Destination */}
      <WalletSection
        title="SOLANA WITHDRAWAL DESTINATION"
        subtitle="Alamat penerima SOL tersimpan dan terkunci sampai kamu memilih Change Address. Bisa berupa wallet pribadi atau alamat deposit exchange yang mendukung SOL di jaringan Solana."
      >
        {recipientAddress && !editingRecipient ? (
          <>
            <div className="flex items-center gap-2 text-xs font-semibold text-[#22C55E]">
              <Lock className="h-4 w-4" />
              <span>Destination locked</span>
            </div>
            <div className="text-xs font-medium text-[#949CA6]">Saved recipient address</div>
            <div className="break-all font-mono text-xs text-[#F3F5F7]">{recipientAddress}</div>
            <div className="grid grid-cols-2 gap-2">
              <button
                type="button"
                onClick={() => void copyText(recipientAddress, 'Alamat Solana disalin')}
                className="inline-flex items-center justify-center gap-1.5 rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2.5 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E]"
              >
                <Copy className="h-3.5 w-3.5" />
                <span>Copy address</span>
              </button>
              <button
                type="button"
                onClick={() => {
                  setRecipientInput(recipientAddress);
                  setEditingRecipient(true);
                }}
                className="rounded-xl bg-[#22C55E] px-3 py-2.5 text-xs font-bold text-[#0B0D0E] hover:opacity-90"
              >
                Change Address
              </button>
            </div>
          </>
        ) : (
          <>
            <p className="text-xs text-[#949CA6]">
              {!recipientAddress
                ? 'Tambahkan alamat penerima SOL.'
                : 'Masukkan alamat Solana baru. Setelah disimpan, alamat akan terkunci kembali.'}
            </p>
            <textarea
              rows={2}
              value={recipientInput}
              onChange={(e) => setRecipientInput(e.target.value)}
              placeholder="Paste Solana recipient address"
              className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2 font-mono text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
            />
            <div className="flex gap-2">
              {recipientAddress && (
                <button
                  type="button"
                  onClick={() => {
                    setRecipientInput(recipientAddress);
                    setEditingRecipient(false);
                  }}
                  className="flex-1 rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2.5 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E]"
                >
                  Cancel
                </button>
              )}
              <button
                type="button"
                onClick={() => {
                  const clean = recipientInput.trim();
                  if (!isSolanaAddress(clean)) {
                    showFeedback('Format alamat penerima Solana tidak valid');
                  } else {
                    saveRecipientAddress(clean);
                    setEditingRecipient(false);
                    showFeedback('Alamat penerima Solana tersimpan dan dikunci');
                  }
                }}
                className="flex-1 rounded-xl bg-[#22C55E] px-3 py-2.5 text-xs font-bold text-[#0B0D0E] hover:opacity-90"
              >
                Save address
              </button>
            </div>
          </>
        )}
        <div className="rounded-xl border border-[#F59E0B]/25 bg-[#F59E0B]/10 p-3 text-xs text-[#FCD34D]">
          Alamat penerima Solana tersimpan. WD akan diaktifkan setelah private key trading wallet terverifikasi dan
          transaksi transfer berhasil diuji.
        </div>
      </WalletSection>

      {/* Manual SOL Withdrawal */}
      <WalletSection
        title="MANUAL SOL WITHDRAWAL"
        subtitle="Kirim SOL dari trading wallet ke alamat penerima yang sudah dikunci. Tidak ada penarikan otomatis."
      >
        {!walletConnected ? (
          <p className="text-xs text-[#949CA6]">Hubungkan trading wallet terlebih dahulu.</p>
        ) : !withdrawalKeySaved ? (
          <>
            <p className="text-xs text-[#949CA6]">
              Masukkan private key Lightning wallet yang public address-nya sama dengan wallet trading. Kunci
              diverifikasi terhadap public address lalu disimpan.
            </p>
            <label className="flex flex-col gap-1">
              <span className="text-xs font-medium text-[#949CA6]">Lightning wallet private key (Base58)</span>
              <input
                type="password"
                value={withdrawalKeyInput}
                onChange={(e) => setWithdrawalKeyInput(e.target.value)}
                placeholder="Paste Base58 private key"
                className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2 text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
              />
            </label>
            <button
              type="button"
              onClick={() => {
                if (!withdrawalKeyInput.trim()) {
                  showFeedback('Masukkan private key Lightning wallet');
                } else {
                  void verifyWithdrawalPrivateKey(withdrawalKeyInput.trim());
                  setWithdrawalKeyInput('');
                  showFeedback('Memverifikasi private key terhadap public address...');
                }
              }}
              className="w-full rounded-xl bg-[#22C55E] px-4 py-2.5 text-xs font-bold text-[#0B0D0E] hover:opacity-90"
            >
              Verify &amp; save signing key
            </button>
            {withdrawalError && <p className="text-xs text-[#EF4444]">{withdrawalError}</p>}
          </>
        ) : (
          <>
            <div className="flex items-center gap-2 text-xs font-semibold text-[#22C55E]">
              <Lock className="h-4 w-4" />
              <span>Signing key verified</span>
            </div>
            <label className="flex flex-col gap-1">
              <span className="text-xs font-medium text-[#949CA6]">Withdrawal amount (SOL)</span>
              <input
                type="text"
                inputMode="decimal"
                value={withdrawalAmount}
                onChange={(e) => {
                  const val = e.target.value;
                  if (/^\d{0,9}(\.\d{0,9})?$/.test(val)) setWithdrawalAmount(val);
                }}
                placeholder="0.50"
                className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-3 py-2 font-mono text-xs text-[#F3F5F7] outline-none focus:border-[#22C55E]"
              />
            </label>
            <div className="font-mono text-xs text-[#949CA6]">
              {usdEstimate != null ? `≈ $${usdEstimate.toFixed(2)} USD` : 'USD estimate will appear here'}
            </div>
            <div className="font-mono text-xs text-[#949CA6]">
              {withdrawalFeeSol != null
                ? `Estimated network fee: ${withdrawalFeeSol.toFixed(9)} SOL (≈ $${(
                    withdrawalFeeSol * solPriceUsd
                  ).toFixed(4)})`
                : 'Network fee akan diambil dari Solana RPC saat transaksi disiapkan.'}
            </div>
            {totalDebit != null && (
              <div className="font-mono text-xs text-[#949CA6]">
                Wallet debit estimate: {totalDebit.toFixed(9)} SOL
                {withdrawalMaxSendableSol != null ? ` • Max sendable: ${withdrawalMaxSendableSol.toFixed(6)} SOL` : ''}
              </div>
            )}
            <button
              type="button"
              disabled={withdrawalBusy || withdrawalSignature.length > 0}
              onClick={() => {
                if (!recipientAddress) {
                  showFeedback('Simpan alamat penerima terlebih dahulu');
                } else if (!validAmount) {
                  showFeedback('Masukkan nominal SOL yang valid');
                } else if (decimalPlaces > 9) {
                  showFeedback('Maksimal 9 angka desimal SOL');
                } else {
                  setConfirmWithdrawal(true);
                }
              }}
              className="w-full rounded-xl bg-[#22C55E] px-4 py-2.5 text-xs font-bold text-[#0B0D0E] hover:opacity-90 disabled:cursor-not-allowed disabled:opacity-45"
            >
              {withdrawalBusy ? 'Submitting...' : 'Review & withdraw SOL'}
            </button>
            {withdrawalError && <p className="text-xs text-[#EF4444]">{withdrawalError}</p>}
            {withdrawalSignature && (
              <div className="flex flex-col gap-1.5 pt-1">
                <span className="text-xs font-medium text-[#949CA6]">Transaction signature</span>
                <span className="break-all font-mono text-xs text-[#F3F5F7]">{withdrawalSignature}</span>
                <button
                  type="button"
                  onClick={() => void copyText(withdrawalSignature, 'Transaction signature copied')}
                  className="w-full rounded-xl border border-[#22262B] bg-[#0B0D0E] px-4 py-2 text-xs font-semibold text-[#F3F5F7] hover:border-[#2F363E]"
                >
                  Copy transaction signature
                </button>
              </div>
            )}
          </>
        )}
      </WalletSection>

      <p className="text-xs text-[#636B75]">
        Private key dimasukkan hanya langsung di aplikasi. Pastikan alamat exchange mendukung SOL via Solana dan tidak
        memerlukan memo/tag tambahan.
      </p>

      {/* Confirm Withdrawal Modal */}
      {confirmWithdrawal && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
          <div className="w-full max-w-md rounded-2xl border border-[#22262B] bg-[#14171A] p-5 shadow-2xl">
            <h2 className="text-base font-bold text-[#F3F5F7]">Confirm SOL withdrawal</h2>
            <p className="mt-2 whitespace-pre-line text-xs leading-relaxed text-[#949CA6]">
              Penerima akan mendapat {withdrawalAmount} SOL (≈ $
              {((Number(withdrawalAmount) || 0) * solPriceUsd).toFixed(2)}). Estimasi fee jaringan:{' '}
              {withdrawalFeeSol != null ? `${withdrawalFeeSol.toFixed(9)} SOL` : 'dihitung sebelum kirim'}. Total debit
              wallet: {((Number(withdrawalAmount) || 0) + (withdrawalFeeSol ?? 0)).toFixed(9)} SOL.
              {'\n\n'}Tujuan:{'\n'}
              {recipientAddress}
              {'\n\n'}Transaksi dikirim ke Solana mainnet. Pastikan alamat benar.
            </p>
            <div className="mt-4 flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setConfirmWithdrawal(false)}
                className="rounded-xl border border-[#22262B] px-4 py-2 text-xs font-semibold text-[#949CA6] hover:text-[#F3F5F7]"
              >
                Cancel
              </button>
              <button
                type="button"
                onClick={() => {
                  setConfirmWithdrawal(false);
                  void withdrawSol(withdrawalAmount);
                }}
                className="rounded-xl bg-[#22C55E] px-4 py-2 text-xs font-bold text-[#0B0D0E]"
              >
                Send SOL
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Change Trading Wallet Modal */}
      {showChangeDialog && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
          <div className="w-full max-w-md rounded-2xl border border-[#22262B] bg-[#14171A] p-5 shadow-2xl">
            <h2 className="text-base font-bold text-[#F3F5F7]">Change trading wallet?</h2>
            <p className="mt-2 text-xs leading-relaxed text-[#949CA6]">
              Kredensial trading saat ini akan dilepas dari aplikasi. Pastikan Engine OFF dan tidak ada posisi aktif.
              Alamat penerima Solana tetap tersimpan.
            </p>
            <div className="mt-4 flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setShowChangeDialog(false)}
                className="rounded-xl border border-[#22262B] px-4 py-2 text-xs font-semibold text-[#949CA6] hover:text-[#F3F5F7]"
              >
                Cancel
              </button>
              <button
                type="button"
                onClick={() => {
                  setShowChangeDialog(false);
                  if (canChangeWallet) {
                    disconnectLightningWallet();
                    setAddressInput('');
                    setKeyInput('');
                    showFeedback('Trading wallet dilepas. Masukkan koneksi baru.');
                  } else {
                    showFeedback('Perubahan dibatalkan: matikan Engine dan tutup posisi live terlebih dahulu.');
                  }
                }}
                className="rounded-xl bg-[#EF4444] px-4 py-2 text-xs font-bold text-white"
              >
                Continue
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
